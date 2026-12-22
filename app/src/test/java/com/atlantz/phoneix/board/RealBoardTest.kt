package com.atlantz.phoneix.board

import com.atlantz.phoneix.efex.BulkTransport
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexError
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.flash.DeviceBackend
import com.atlantz.phoneix.flash.DeviceLocation
import com.atlantz.phoneix.flash.EfexSession
import com.atlantz.phoneix.flash.FlashError
import com.atlantz.phoneix.flash.FlashErrorKind
import com.atlantz.phoneix.flash.FlashEvent
import com.atlantz.phoneix.flash.FlashMode
import com.atlantz.phoneix.flash.FlashRequest
import com.atlantz.phoneix.flash.FlashSession
import com.atlantz.phoneix.flash.PostAction
import com.atlantz.phoneix.firmware.FileInputStreamSource
import com.atlantz.phoneix.firmware.FirmwarePacker
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 电脑上对着真实的全志板子跑 App 里的同一份代码：USB 经 `tools/usbproxy.py`（pyusb）转发到本地 TCP，
 * 协议、固件解析和烧录编排都和手机上一模一样。需要能读写 FEL 设备的 udev 规则（见 README）。
 *
 * ```bash
 * python3 -I tools/usbproxy.py &   # 板子（FEL / FES 模式）接在电脑上
 * ./gradlew testDebugUnitTest --tests '*RealBoardTest.verifyTheRealDevice*' -Pphoneix.board=/path/to/fw.img -i   # 只握手
 * ./gradlew testDebugUnitTest --tests '*RealBoardTest.flashTheRealDevice*' -Pphoneix.board=/path/to/fw.img -i      # 完整烧录
 * ```
 *
 * 可选：`-Pphoneix.boardLog=<文件>` 把日志和 USB 帧写出来；`-Pphoneix.boardMode=keep_data`（默认）；
 * `-Pphoneix.boardPost=reboot`（默认）。
 */
class RealBoardTest {
    private class Proxy : Closeable {
        private val socket = Socket()
        private val reader: BufferedReader
        private val writer: BufferedWriter

        init {
            val address = (System.getProperty("phoneix.proxy") ?: "127.0.0.1:8787").split(":")
            socket.connect(InetSocketAddress(address[0], address[1].toInt()), 5_000)
            // 代理自己按每次传输的时限返回；这里只是防它中途死掉
            socket.soTimeout = 180_000
            reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
            writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.US_ASCII))
        }

        @Synchronized
        fun command(line: String): String {
            writer.write(line)
            writer.newLine()
            writer.flush()
            return reader.readLine() ?: throw IOException("usbproxy 关闭了连接")
        }

        override fun close() = socket.close()
    }

    /** 把 bulk 读写交给代理；代理那边超时、设备掉线分别映射成 USB_TIMEOUT / USB_DEVICE_NOT_FOUND */
    private class ProxyTransport(
        private val proxy: Proxy,
        private val trace: (EfexClient.Direction, ByteArray, Int, Int) -> Unit,
    ) : BulkTransport {
        override var isOpen: Boolean = true
            private set

        override fun bulkWrite(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
            ensureOpen()
            trace(EfexClient.Direction.TX, data, offset, length)
            val reply = proxy.command("W $timeoutMs ${hex(data, offset, length)}")
            if (!reply.startsWith("OK")) throw failure(reply)
        }

        override fun bulkRead(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            ensureOpen()
            val reply = proxy.command("R $timeoutMs $length")
            if (reply == "EMPTY") return 0
            if (!reply.startsWith("OK ")) throw failure(reply)
            val payload = unhex(reply.substring(3))
            payload.copyInto(buffer, offset)
            trace(EfexClient.Direction.RX, payload, 0, payload.size)
            return payload.size
        }

        override fun close() {
            if (!isOpen) return
            isOpen = false
            runCatching { proxy.command("CLOSE") }
        }

        private fun ensureOpen() {
            if (!isOpen) throw EfexException(EfexError.USB_DEVICE_NOT_FOUND, "USB 连接已关闭")
        }

        private fun failure(reply: String): EfexException = when {
            reply.contains("timeout") -> EfexException(EfexError.USB_TIMEOUT, "USB 传输超时")
            reply.contains("no device") -> EfexException(EfexError.USB_DEVICE_NOT_FOUND, "设备已断开")
            else -> EfexException(EfexError.USB_TRANSFER, reply.removePrefix("ERR ").removePrefix("ERR"))
        }
    }

    private class ProxyBackend(private val proxy: Proxy, private val trace: (EfexClient.Direction, ByteArray, Int, Int) -> Unit) : DeviceBackend {
        override fun scanDevices(): List<DeviceLocation> =
            if (proxy.command("PRESENT") == "OK 1") listOf(DeviceLocation(1, "board")) else emptyList()

        override fun openDevice(location: DeviceLocation): EfexSession {
            val opened = proxy.command("OPEN")
            if (!opened.startsWith("OK")) throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "打开设备失败: $opened")
            val client = EfexClient(ProxyTransport(proxy, trace), trace = trace)
            try {
                val info = client.verifyDevice()
                println("verifyDevice: $info")
            } catch (e: Exception) {
                client.close()
                throw if (e is FlashError) e else FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "与设备握手失败: ${e.message}", e)
            }
            return EfexSession(location, client)
        }
    }

    private class Recorder(name: String?) : Closeable {
        private val file = name?.let { File(it).bufferedWriter() }
        private var start = System.nanoTime()

        @Synchronized
        fun line(text: String) {
            val stamped = "[%8.3fs] %s".format((System.nanoTime() - start) / 1e9, text)
            println(stamped)
            file?.let { it.write(stamped); it.newLine(); it.flush() }
        }

        fun event(event: FlashEvent) {
            when (event) {
                is FlashEvent.Log -> line("[${event.level}] ${event.message}")
                is FlashEvent.StageStarted -> line("==> 阶段 ${event.stage}")
                is FlashEvent.StageCompleted -> line("<== 阶段 ${event.stage} 完成")
                is FlashEvent.PartitionStarted -> line("    分区 ${event.name}（${event.index}/${event.total}，${event.bytes} 字节）")
                is FlashEvent.Finished -> line("结果：完成 postAction=${event.postAction} 校验未通过=${event.verificationFailures}")
                is FlashEvent.Failed -> line("结果：失败 ${event.error.kind}: ${event.error.message}")
                is FlashEvent.StagesDefined, is FlashEvent.Progress -> Unit
            }
        }

        fun frame(direction: EfexClient.Direction, data: ByteArray, offset: Int, length: Int) {
            line("      USB ${direction} $length 字节 ${hex(data, offset, minOf(length, 32))}${if (length > 32) "…" else ""}")
        }

        override fun close() {
            file?.close()
        }
    }

    private fun enabled(): Boolean {
        val image = System.getProperty("phoneix.board")
        assumeTrue("set -Pphoneix.board=<firmware.img> with the board attached and usbproxy.py running", image != null && File(image).exists())
        return true
    }

    private fun trace(recorder: Recorder): (EfexClient.Direction, ByteArray, Int, Int) -> Unit = { d, data, offset, length ->
        recorder.frame(d, data, offset, length)
    }

    /** 只握手：核对 AWUC / AWUS 帧和真实设备对不对得上 */
    @Test
    fun verifyTheRealDevice() {
        enabled()
        Recorder(System.getProperty("phoneix.boardLog")).use { recorder ->
            Proxy().use { proxy ->
                val session = ProxyBackend(proxy, trace(recorder)).openDevice(DeviceLocation(1, "board"))
                session.use { recorder.line("mode=${it.mode}") }
            }
        }
    }

    @Test
    fun flashTheRealDevice() {
        enabled()
        val events = CopyOnWriteArrayList<FlashEvent>()
        Recorder(System.getProperty("phoneix.boardLog")).use { recorder ->
            FirmwarePacker.open(FileInputStreamSource(File(System.getProperty("phoneix.board")!!))).use { packer ->
                val request = FlashRequest(
                    mode = FlashMode.fromId(System.getProperty("phoneix.boardMode")),
                    selectedPartitions = null,
                    verify = true,
                    postAction = PostAction.valueOf(System.getProperty("phoneix.boardPost") ?: "REBOOT"),
                )
                Proxy().use { proxy ->
                    val backend = ProxyBackend(proxy, trace(recorder))
                    FlashSession(packer, request, backend, { event ->
                        events += event
                        recorder.event(event)
                    }).run()
                }
            }
        }
        val last = events.last()
        if (last is FlashEvent.Failed) fail("flash failed: ${last.error.kind}: ${last.error.message}")
        assertTrue("unexpected last event $last", last is FlashEvent.Finished)
    }

}

private fun hex(data: ByteArray, offset: Int, length: Int): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(length * 2)
    for (i in offset until offset + length) {
        val v = data[i].toInt() and 0xff
        out.append(digits[v shr 4]).append(digits[v and 15])
    }
    return out.toString()
}

private fun unhex(text: String): ByteArray {
    val out = ByteArray(text.length / 2)
    for (i in out.indices) out[i] = text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    return out
}
