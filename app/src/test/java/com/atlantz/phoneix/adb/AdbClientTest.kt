package com.atlantz.phoneix.adb

import com.atlantz.phoneix.efex.BulkTransport
import com.atlantz.phoneix.efex.EfexError
import com.atlantz.phoneix.efex.EfexException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** ADB 主机端：CNXN 握手与 OPEN reboot:efex 的帧字节（小端头 + 逐字节校验和）、头和负载分开发、拆包与粘包、各种应答的处理 */
class AdbClientTest {
    /**
     * 可编排的传输层：按块回放设备发来的数据（块边界 = 一次 bulk 读），记录主机写出的内容（每次 bulkWrite 一项 = 一次 USB 传输）。
     * 默认在收到主机的第一条 CNXN 之后才开始吐数据；[ignoreCnxnCount]：前几次 CNXN 不回话（模拟设备还没准备好）。
     */
    private class ScriptedTransport(vararg val reads: ByteArray) : BulkTransport {
        private val queue = ArrayDeque(reads.toList())
        val writes = mutableListOf<ByteArray>()
        var closed = false
        var ignoreCnxnCount = 0

        /** false：不等主机的 CNXN，连上就把排好的数据吐出来（设备先发握手 / 卡着的旧应答） */
        var gateUntilCnxn = true

        /** true：第一块不等主机的 CNXN 就吐出来（设备一连上就自己发了握手），其余的照旧 */
        var firstReadUngated = false
        private var firstDelivered = false

        /** 非空时写入一律抛它（模拟 adbd 卡在等主机读走它的应答，或者设备已经不在了）；读到数据就清掉 */
        var writeError: IOException? = null
        private var seenCnxn = 0

        /** 写入尝试次数（含失败的） */
        var writeAttempts = 0

        /** 接下来这几次读直接失败（抛 IOException，等同传输层报错），不管有没有数据 */
        var failReads = 0

        /** 非空时每一次读都抛它（设备已经不在了） */
        var readError: IOException? = null
        private var muted = false
        override var isOpen: Boolean = true

        override fun bulkWrite(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
            writeAttempts++
            writeError?.let { throw it }
            writes += data.copyOfRange(offset, offset + length)
            if (length >= 4 && ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int == AdbClient.A_CNXN) {
                seenCnxn++
                muted = ignoreCnxnCount-- > 0
            }
        }

        override fun bulkRead(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            if (readError != null) throw readError!!
            if (failReads > 0) {
                failReads--
                throw IOException("USB 传输失败")
            }
            if (muted) return 0
            val ungated = firstReadUngated && !firstDelivered
            if (gateUntilCnxn && seenCnxn == 0 && !ungated) return 0
            val next = queue.removeFirstOrNull() ?: return 0
            firstDelivered = true
            next.copyInto(buffer, offset)
            // 主机把它等着的应答读走了，卡着的设备恢复收数据
            writeError = null
            return next.size
        }

        override fun close() {
            closed = true
            isOpen = false
        }
    }

    private class Sent(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray) {
        override fun toString() = "%c%c%c%c(%d, %d, %d bytes)".format(
            command shr 24, command shr 16, command shr 8, command, arg0, arg1, payload.size,
        )
    }

    /** 时间随查询往前走（每次 100ms），免得设备不回话时等待没有尽头；停顿不真的睡 */
    private fun client(transport: ScriptedTransport): AdbClient = AdbClient(transport, tickingClock(), {})

    private fun tickingClock(): () -> Long {
        var now = 0L
        return { now += 100; now }
    }

    private fun checksum(command: Int, payload: ByteArray): Int =
        if (command == AdbClient.A_CNXN || command == AdbClient.A_AUTH) payload.fold(0) { sum, b -> sum + (b.toInt() and 0xff) } else 0

    /** 设备侧的帧：小端头，CNXN / AUTH 带逐字节校验和，其余为 0 */
    private fun message(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(AdbClient.HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
            .putInt(checksum(command, payload)).putInt(command.inv())
            .put(payload).array()

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    private val identity = "device::ro.product.name=tina;ro.product.model=R328;"
    private val deviceCnxn = message(AdbClient.A_CNXN, 0x01000001, 4096, bytes(identity))

    /** R128 的 adbd：协议版本 0x01000000，每条消息都要带校验和 */
    private val oldDeviceCnxn = message(AdbClient.A_CNXN, 0x01000000, 4096, bytes(identity))

    private val gone = EfexException(EfexError.USB_DEVICE_NOT_FOUND, "设备在读取时断开")

    private fun byteSum(payload: ByteArray): Int = payload.fold(0) { sum, b -> sum + (b.toInt() and 0xff) }

    /** 主机写出的全部内容按 ADB 消息切开（不管它是分几次 USB 传输写出去的），并核对校验和是否符合对方的协议版本 */
    private fun sent(transport: ScriptedTransport, peerVersion: Int = AdbClient.A_VERSION): List<Sent> {
        val data = transport.writes.fold(ByteArray(0)) { all, write -> all + write }
        val out = mutableListOf<Sent>()
        var pos = 0
        while (pos < data.size) {
            val header = ByteBuffer.wrap(data, pos, AdbClient.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            val command = header.int
            val arg0 = header.int
            val arg1 = header.int
            val length = header.int
            val check = header.int
            val magic = header.int
            assertEquals(command.inv(), magic)
            val payload = data.copyOfRange(pos + AdbClient.HEADER_SIZE, pos + AdbClient.HEADER_SIZE + length)
            val expected = if (command == AdbClient.A_CNXN || command == AdbClient.A_AUTH || peerVersion < AdbClient.A_VERSION_SKIP_CHECKSUM) byteSum(payload) else 0
            assertEquals("data_check of ${command.toChar()}…", expected, check)
            out += Sent(command, arg0, arg1, payload)
            pos += AdbClient.HEADER_SIZE + length
        }
        return out
    }

    private fun cnxns(transport: ScriptedTransport) = sent(transport).count { it.command == AdbClient.A_CNXN }

    private val Sent.text get() = String(payload).trimEnd('\u0000')

    /** 握手 30 秒、每轮听 3 秒：设备一直不回话时 CNXN 发了大约 10 帧 */
    private fun assertRetriedForTheWholeHandshake(attempts: Int) = assertTrue("重发了 $attempts 次", attempts in 8..12)

    // ------------------------------------------------------------------ 握手

    @Test
    fun headerAndPayloadGoInSeparateUsbTransfers() {
        // 老式 adbd 在设备端是先读 24 字节的头、再读负载的：合成一个 USB 包发会撑爆它的读缓冲
        val transport = ScriptedTransport(deviceCnxn, message(AdbClient.A_OKAY, 5, 1))
        val adb = client(transport)
        adb.connect()
        adb.open(AdbClient.REBOOT_EFEX)

        var writes = 0
        for (frame in sent(transport)) {
            assertEquals(AdbClient.HEADER_SIZE, transport.writes[writes++].size)
            if (frame.payload.isNotEmpty()) assertArrayEquals(frame.payload, transport.writes[writes++])
        }
        assertEquals(transport.writes.size, writes)
    }

    @Test
    fun connectSendsCnxnAndReadsTheDeviceIdentity() {
        val transport = ScriptedTransport(deviceCnxn)
        val adb = client(transport)
        adb.connect()

        // 黄金字节：与电脑上对着真实 adbd 验证过的 CNXN 头一致（这里 maxdata 是 256KiB）
        assertEquals("434e584e01000001000004001c0000004d0a0000bcb1a7b1", hex(transport.writes[0]))
        assertArrayEquals(AdbClient.HOST_IDENTITY, transport.writes[1])
        assertEquals(2, transport.writes.size)
        assertEquals(4096, adb.maxPayload)
        assertEquals(identity, adb.deviceInfo)
    }

    @Test
    fun connectKeepsResendingCnxnUntilTheDeviceAnswers() {
        val transport = ScriptedTransport(deviceCnxn)
        // 前两帧 CNXN 没人理，第三帧才回
        transport.ignoreCnxnCount = 2
        val adb = client(transport)
        adb.connect()
        assertEquals(3, cnxns(transport))
        assertEquals(6, transport.writes.size)
    }

    @Test
    fun aTransportErrorDuringTheHandshakeIsRetried() {
        // 读超时等传输层报错是从 bulkRead 抛 IOException 上来的，不是 TimeoutException：同样要接着等
        val transport = ScriptedTransport(deviceCnxn)
        transport.failReads = 2 // 先读一次、握手后再读一次，都从传输层抛 IOException
        val adb = client(transport)
        adb.connect()
        assertEquals(1, cnxns(transport))
        assertEquals(identity, adb.deviceInfo)
    }

    @Test
    fun aCnxnTheDeviceSentOnItsOwnIsDrainedAndOursIsStillSent() {
        // 老式 adbd 一连上主机就自己发一帧 CNXN，但没见过主机的 CNXN 之前不算在线：这帧只清掉，不能当应答
        val transport = ScriptedTransport(deviceCnxn, deviceCnxn)
        transport.firstReadUngated = true
        val adb = client(transport)
        adb.connect()
        assertEquals(1, cnxns(transport))
        assertEquals(identity, adb.deviceInfo)
    }

    @Test
    fun anUnansweredCnxnIsNotMistakenForAConnection() {
        // 设备只发过自己那一帧，之后再不回话：不算连上
        val transport = ScriptedTransport(deviceCnxn)
        transport.gateUntilCnxn = false
        try {
            client(transport).connect()
            fail("expected timeout")
        } catch (e: AdbClient.TimeoutException) {
            assertRetriedForTheWholeHandshake(cnxns(transport))
        }
    }

    @Test
    fun anAuthRequestSentUnpromptedIsReported() {
        val transport = ScriptedTransport(message(AdbClient.A_AUTH, 1, 0, ByteArray(20)))
        transport.gateUntilCnxn = false
        try {
            client(transport).connect()
            fail("expected auth")
        } catch (e: AdbClient.AuthRequiredException) {
            assertTrue(transport.writes.isEmpty())
        }
    }

    @Test
    fun aDeviceStuckOnAnUnreadReplyIsUnblockedByReading() {
        // 上一轮的握手应答没被读走：设备不收写入，直到主机来读；读走之后再正常握手
        val transport = ScriptedTransport(deviceCnxn, deviceCnxn)
        transport.firstReadUngated = true
        transport.writeError = IOException("设备没有响应，USB 写入失败")
        val adb = client(transport)
        adb.connect()
        assertEquals(1, cnxns(transport))
        assertEquals(4096, adb.maxPayload)
    }

    @Test
    fun aDeviceThatRefusesWritesIsReportedAfterRetrying() {
        val transport = ScriptedTransport()
        transport.writeError = IOException("设备没有响应，USB 写入失败")
        try {
            client(transport).connect()
            fail("expected failure")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("写入"))
            assertRetriedForTheWholeHandshake(transport.writeAttempts)
        }
    }

    @Test
    fun aTransportErrorThatNeverClearsIsReported() {
        val transport = ScriptedTransport()
        transport.readError = IOException("USB 传输失败")
        try {
            client(transport).connect()
            fail("expected failure")
        } catch (e: IOException) {
            assertEquals("USB 传输失败", e.message)
            assertRetriedForTheWholeHandshake(cnxns(transport))
        }
    }

    @Test
    fun aDeviceThatDisappearsDuringTheHandshakeIsReportedAtOnce() {
        // 设备已经不在了再重发也没有意义：不用等满 30 秒
        val transport = ScriptedTransport(deviceCnxn)
        transport.readError = gone
        try {
            client(transport).connect()
            fail("expected failure")
        } catch (e: EfexException) {
            assertEquals(EfexError.USB_DEVICE_NOT_FOUND, e.error)
            assertTrue(transport.writes.isEmpty())
        }
    }

    @Test
    fun aDeviceThatDisappearsWhileWeAreSendingIsReportedAtOnce() {
        val transport = ScriptedTransport()
        transport.writeError = EfexException(EfexError.USB_DEVICE_NOT_FOUND, "设备在写入时断开")
        try {
            client(transport).connect()
            fail("expected failure")
        } catch (e: EfexException) {
            assertEquals(EfexError.USB_DEVICE_NOT_FOUND, e.error)
            assertEquals(1, transport.writeAttempts)
        }
    }

    @Test
    fun aDeviceAskingForAuthIsReported() {
        val transport = ScriptedTransport(message(AdbClient.A_AUTH, 1, 0, ByteArray(20)))
        try {
            client(transport).connect()
            fail("expected auth")
        } catch (e: AdbClient.AuthRequiredException) {
            assertTrue(e.message!!.contains("授权"))
        }
    }

    @Test
    fun aDeviceThatNeverAnswersTimesOut() {
        val transport = ScriptedTransport()
        val adb = client(transport)
        try {
            adb.connect()
            fail("expected timeout")
        } catch (e: AdbClient.TimeoutException) {
            assertRetriedForTheWholeHandshake(cnxns(transport))
        }
    }

    @Test
    fun aCorruptStreamIsRejected() {
        val bad = deviceCnxn.copyOf()
        bad[20] = 0 // magic
        try {
            client(ScriptedTransport(bad)).connect()
            fail("expected corruption")
        } catch (e: AdbClient.ProtocolException) {
            assertTrue(e.message!!.contains("错乱"))
        }
    }

    @Test
    fun deviceIdentityWithoutPayloadIsNull() {
        val transport = ScriptedTransport(message(AdbClient.A_CNXN, 0x01000001, 4096))
        val adb = client(transport)
        adb.connect()
        assertNull(adb.deviceInfo)
    }

    // ------------------------------------------------------------------ 打开 reboot:efex

    @Test
    fun rebootEfexIsOpenedAndTheStreamIsClosed() {
        val transport = ScriptedTransport(deviceCnxn, message(AdbClient.A_OKAY, 5, 1))
        val adb = client(transport)
        adb.connect()

        assertEquals(AdbClient.OpenResult.ACKNOWLEDGED, adb.open(AdbClient.REBOOT_EFEX))
        val (cnxn, open, clse) = sent(transport)
        assertEquals(AdbClient.A_CNXN, cnxn.command)
        // 本地 id 从 1 开始，远端 id 用设备给的
        assertEquals(listOf(AdbClient.A_OPEN, 1, 0), listOf(open.command, open.arg0, open.arg1))
        assertEquals("reboot:efex", open.text)
        assertTrue(open.payload.last() == 0.toByte())
        assertEquals(listOf(AdbClient.A_CLSE, 1, 5), listOf(clse.command, clse.arg0, clse.arg1))
    }

    @Test
    fun openWaitsALittleAfterTheHandshake() {
        val waits = mutableListOf<Long>()
        val transport = ScriptedTransport(deviceCnxn, message(AdbClient.A_OKAY, 5, 1))
        val adb = AdbClient(transport, tickingClock(), { waits += it })
        adb.connect()
        waits.clear()

        assertEquals(AdbClient.OpenResult.ACKNOWLEDGED, adb.open(AdbClient.REBOOT_EFEX))
        assertEquals(listOf(500L), waits)
    }

    @Test
    fun anOldDeviceGetsAChecksumOnEveryPacket() {
        // R128 的 adbd 报 0x01000000：OPEN 不带校验和它就当读失败、停掉接收线程；电脑上的 adb 按对方版本决定带不带
        val transport = ScriptedTransport(oldDeviceCnxn, message(AdbClient.A_OKAY, 5, 1))
        val adb = client(transport)
        adb.connect()

        assertEquals(AdbClient.OpenResult.ACKNOWLEDGED, adb.open(AdbClient.REBOOT_EFEX))
        val (cnxn, open, clse) = sent(transport, peerVersion = 0x01000000)
        assertEquals(AdbClient.A_CNXN, cnxn.command)
        assertEquals(AdbClient.A_OPEN, open.command)
        assertEquals(AdbClient.A_CLSE, clse.command)
    }

    @Test
    fun aRefusedServiceIsReported() {
        val transport = ScriptedTransport(deviceCnxn, message(AdbClient.A_CLSE, 5, 1))
        val adb = client(transport)
        adb.connect()

        assertEquals(AdbClient.OpenResult.REFUSED, adb.open(AdbClient.REBOOT_EFEX))
    }

    @Test
    fun silenceAfterTheCommandCountsAsSent() {
        val transport = ScriptedTransport(deviceCnxn)
        val adb = client(transport)
        adb.connect()

        // 设备收到 reboot 就去重启了，一个字都没回
        assertEquals(AdbClient.OpenResult.SENT, adb.open(AdbClient.REBOOT_EFEX))
        assertEquals(AdbClient.A_OPEN, sent(transport).last().command)
    }

    @Test
    fun aDisconnectAfterTheCommandCountsAsSent() {
        val transport = ScriptedTransport(deviceCnxn)
        val adb = client(transport)
        adb.connect()
        transport.readError = gone

        assertEquals(AdbClient.OpenResult.SENT, adb.open(AdbClient.REBOOT_EFEX))
    }

    @Test
    fun framesAreReassembledAcrossSplitAndCoalescedReads() {
        // CNXN 的负载被拆成三次读；随后 OKAY 和 CLSE（服务应答后立刻结束）粘在同一次读里
        val header = deviceCnxn.copyOf(24)
        val payload = deviceCnxn.copyOfRange(24, deviceCnxn.size)
        val transport = ScriptedTransport(
            header.copyOf(10),
            header.copyOfRange(10, 24) + payload.copyOfRange(0, 9),
            payload.copyOfRange(9, payload.size),
            message(AdbClient.A_OKAY, 7, 1) + message(AdbClient.A_CLSE, 7, 1),
        )
        val adb = client(transport)
        adb.connect()
        assertEquals(identity, adb.deviceInfo)

        assertEquals(AdbClient.OpenResult.ACKNOWLEDGED, adb.open(AdbClient.REBOOT_EFEX))
        val clse = sent(transport).last()
        assertEquals(listOf(AdbClient.A_CLSE, 1, 7), listOf(clse.command, clse.arg0, clse.arg1))
    }

    @Test
    fun unexpectedDataOnTheStreamIsAcknowledged() {
        // 设备先发了数据（WRTE）再应答 OKAY，两条粘在一起
        val transport = ScriptedTransport(deviceCnxn, message(AdbClient.A_WRTE, 7, 1, bytes("hi")) + message(AdbClient.A_OKAY, 7, 1))
        val adb = client(transport)
        adb.connect()

        assertEquals(AdbClient.OpenResult.ACKNOWLEDGED, adb.open(AdbClient.REBOOT_EFEX))
        val commands = sent(transport).drop(1).map { listOf(it.command, it.arg0, it.arg1) }
        assertEquals(
            listOf(
                listOf(AdbClient.A_OPEN, 1, 0),
                listOf(AdbClient.A_OKAY, 1, 7),
                listOf(AdbClient.A_CLSE, 1, 7),
            ),
            commands,
        )
    }

    @Test
    fun repliesForOtherStreamsAreIgnored() {
        // 别的流的 OKAY（远端 id 3 对应的本地 id 是 99）不该被当成我们这条流的应答
        val transport = ScriptedTransport(deviceCnxn, message(AdbClient.A_OKAY, 3, 99), message(AdbClient.A_CLSE, 4, 1))
        val adb = client(transport)
        adb.connect()

        assertEquals(AdbClient.OpenResult.REFUSED, adb.open(AdbClient.REBOOT_EFEX))
    }

    @Test
    fun closingTheClientClosesTheTransport() {
        val transport = ScriptedTransport()
        val adb = client(transport)
        adb.use { }
        assertFalse(transport.isOpen)
        assertTrue(transport.closed)
    }

    private fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it) }
}
