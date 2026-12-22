package com.atlantz.phoneix.adb

import com.atlantz.phoneix.efex.BulkTransport
import com.atlantz.phoneix.efex.EfexError
import com.atlantz.phoneix.efex.EfexException
import java.io.Closeable
import java.io.IOException

/**
 * ADB 线协议里最小的一段主机端：握手，然后打开一个服务。
 *
 * 只为 PhoenixSuit 的"一键刷机"服务：电脑端它执行 `adb reboot efex`，线上就是一次 CNXN 交换加一条
 * OPEN `reboot:efex`。协议按 Android adbd 的 adb.h / transport.h 照搬：24 字节的头直接按结构体内存布局发出
 * （小端），校验和是逐字节求和而不是 CRC32；版本 0x01000001 起只有 CNXN / AUTH 还带校验和，更老的设备则每条都带。
 * 不做 RSA 认证：全志 RTOS / Tina 的 adbd 本身不要求授权，遇到要求授权的设备直接报 [AuthRequiredException]。
 * 基于 [BulkTransport]，所以单元测试里可以换成假设备。
 */
class AdbClient(
    private val transport: BulkTransport,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) : Closeable {
    /** 打开服务的结果 */
    enum class OpenResult {
        /** 设备回了 OKAY */
        ACKNOWLEDGED,

        /** 命令已经写出，但设备没有应答就没了动静：对 reboot 来说多半是已经在重启 */
        SENT,

        /** 设备回了 CLSE：没有这个服务或拒绝了命令 */
        REFUSED,
    }

    class AuthRequiredException : IOException("设备要求 ADB 授权（AUTH），本应用没有实现密钥认证")

    /** 收到的不是合法的 ADB 消息 */
    class ProtocolException(message: String) : IOException(message)

    class TimeoutException(message: String) : IOException(message)

    /** 设备在 CNXN 里声明的最大负载 */
    var maxPayload: Int = MAX_PAYLOAD
        private set

    /** 设备在 CNXN 里报告的身份（型号等），没有则为 null */
    var deviceInfo: String? = null
        private set

    /** 上一条消息多读出来的字节 */
    private var leftover = ByteArray(0)

    /** 对方在 CNXN 里声明的协议版本；握手之前按自己的版本算校验和 */
    private var peerVersion = A_VERSION
    private val chunk = ByteArray(READ_CHUNK)
    private var nextLocalId = 1

    /**
     * 握手：发 CNXN 直到设备回 CNXN；设备要求授权时抛 [AuthRequiredException]。
     *
     * 刚连上先读一小会儿，把设备自己发的握手和上一轮没被读走的应答清掉——但不算连上：老式 adbd（全志 RTOS 上这版）
     * 一连上主机就自己发一帧 CNXN，而它没见过主机的 CNXN 之前不算在线，这时的 OPEN 它不处理，之后也不再收数据
     * （R128 上实测）。所以连没连上以我们发出 CNXN 之后收到的应答为准，和电脑上的 adb 一样。
     * 之后每一轮发一帧 CNXN 再听上几秒，直到整段时限用完，整个过程里连接一直开着：
     * 实测有的 adbd 对第一帧 CNXN 不回话，第二帧才回。传输层的错误（读超时、写不进去）只结束这一轮，不算失败；
     * 设备已经不在了、数据流本身是坏的、要求授权，这三种才直接抛出去。
     */
    @Throws(IOException::class)
    fun connect() {
        leftover = ByteArray(0)
        val deadline = clock() + HANDSHAKE_TIMEOUT_MS
        var lastError: IOException? = null
        var writeError: IOException? = null
        try {
            drain(clock() + DRAIN_TIMEOUT_MS)
        } catch (e: IOException) {
            if (isFatal(e)) throw e
            lastError = e
        }

        while (clock() < deadline) {
            try {
                sendMessage(A_CNXN, A_VERSION, MAX_PAYLOAD, HOST_IDENTITY)
            } catch (e: IOException) {
                // 写不进去：设备多半正等着主机把它上一条应答读走，下面这一轮读会把它读掉
                if (isFatal(e)) throw e
                lastError = e
                writeError = e
            }
            val until = minOf(clock() + REPLY_TIMEOUT_MS, deadline)
            while (true) {
                try {
                    if (awaitReply(until)) return
                } catch (e: TimeoutException) {
                    // 这一轮的窗口过完了：重发 CNXN 再听一轮
                    break
                } catch (e: IOException) {
                    // 传输层报错：窗口还没过，接着听；之前读到的半截数据丢掉
                    if (isFatal(e)) throw e
                    lastError = e
                    leftover = ByteArray(0)
                }
            }
        }
        // 写都写不进去比"没等到应答"更能说明问题，优先报它
        throw writeError ?: lastError ?: TimeoutException("设备没有回应 ADB 握手")
    }

    /** 读到 [deadline] 为止，读到的全部丢掉；设备要求授权、数据流错乱照样往外抛 */
    private fun drain(deadline: Long) {
        while (true) {
            val reply = try {
                readMessage(deadline)
            } catch (e: TimeoutException) {
                return
            }
            if (reply.command == A_AUTH) throw AuthRequiredException()
        }
    }

    /** 握手里没法靠重试解决的错误：设备没了、数据流错乱、要求授权 */
    private fun isFatal(e: IOException): Boolean = when {
        e is AuthRequiredException || e is ProtocolException -> true
        e is EfexException -> e.error == EfexError.USB_DEVICE_NOT_FOUND
        else -> false
    }

    /**
     * 等一条握手应答：CNXN 返回 true（已连上），AUTH 抛 [AuthRequiredException]，别的消息跳过；
     * 到 [deadline] 还没有就抛 [TimeoutException]。
     */
    private fun awaitReply(deadline: Long): Boolean {
        while (true) {
            val reply = readMessage(deadline)
            when (reply.command) {
                A_CNXN -> {
                    peerVersion = reply.arg0
                    maxPayload = reply.arg1.takeIf { it in MIN_PAYLOAD..MAX_MESSAGE } ?: MAX_PAYLOAD
                    deviceInfo = text(reply.payload)
                    return true
                }

                // 设备要求 RSA 签名授权；RTOS 的 adbd 一般不会走到这里
                A_AUTH -> throw AuthRequiredException()

                else -> Unit
            }
        }
    }

    /**
     * 打开 [destination] 服务（如 `reboot:efex`）并等它的第一个应答。
     * 发之前留一点余量：电脑上的 adb 从不会在握手应答之后紧接着发命令，这里也不抢这一下。
     */
    @Throws(IOException::class)
    fun open(destination: String): OpenResult {
        sleeper(OPEN_DELAY_MS)
        val localId = nextLocalId++
        sendMessage(A_OPEN, localId, 0, destination.toByteArray(Charsets.UTF_8) + byteArrayOf(0))
        val deadline = clock() + REPLY_TIMEOUT_MS
        try {
            while (true) {
                val reply = readMessage(deadline)
                if (reply.command == A_WRTE && reply.arg1 == localId) {
                    // 不期望有数据；按协议确认掉，继续等 OKAY / CLSE
                    sendMessage(A_OKAY, localId, reply.arg0, ByteArray(0))
                    continue
                }
                if (reply.arg1 != localId) continue
                when (reply.command) {
                    A_OKAY -> {
                        // 自己这一侧关掉流；设备如果已经在重启，这次写会失败，无所谓
                        runCatching { sendMessage(A_CLSE, localId, reply.arg0, ByteArray(0)) }
                        return OpenResult.ACKNOWLEDGED
                    }

                    A_CLSE -> return OpenResult.REFUSED
                }
            }
        } catch (e: IOException) {
            // 命令已经写出：之后超时或断开都说明设备在重启，而不是命令没送到
            return OpenResult.SENT
        }
    }

    override fun close() = transport.close()

    // ---------------------------------------------------------------- 帧收发

    /**
     * 发一条消息。头和负载分两次 USB 传输：老式 adbd（全志 RTOS 移植的那一版）在设备端是先读 24 字节的头、
     * 再读负载的，合成一个包发会读错位，之后它再也不收数据，直到板子重新枚举。安卓自带的 adb 主机
     * 也是分两次写的。
     *
     * 校验和按对方的协议版本决定：0x01000001 起只有 CNXN / AUTH 还带；更老的设备（R128 的 adbd 报 0x01000000）
     * 每一条都校验，校验不对就当读失败、直接停掉接收线程。电脑上的 adb（AOSP send_packet）也是这么做的。
     */
    private fun sendMessage(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        // 握手之前对方版本未知，所以 CNXN / AUTH 一直带着
        val check = if (command == A_CNXN || command == A_AUTH || peerVersion < A_VERSION_SKIP_CHECKSUM) byteSum(payload) else 0
        val header = ByteArray(HEADER_SIZE)
        putU32(header, 0, command)
        putU32(header, 4, arg0)
        putU32(header, 8, arg1)
        putU32(header, 12, payload.size)
        putU32(header, 16, check)
        putU32(header, 20, command xor -1)
        transport.bulkWrite(header, timeoutMs = WRITE_TIMEOUT_MS)
        if (payload.isNotEmpty()) transport.bulkWrite(payload, timeoutMs = WRITE_TIMEOUT_MS)
    }

    private fun byteSum(payload: ByteArray): Int = payload.fold(0) { sum, b -> sum + (b.toInt() and 0xff) }

    private class Reply(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    /** 读一条完整消息；超时抛 [TimeoutException]，数据流错乱抛 [IOException] */
    private fun readMessage(deadline: Long): Reply {
        val header = take(HEADER_SIZE, deadline)
        val command = u32(header, 0)
        val length = u32(header, 12)
        if (u32(header, 20) != (command xor -1)) throw ProtocolException("ADB 数据流错乱（magic 不匹配）")
        if (length > MAX_MESSAGE) throw ProtocolException("ADB 消息过长：$length 字节")
        return Reply(command, u32(header, 4), u32(header, 8), if (length > 0) take(length, deadline) else ByteArray(0))
    }

    /** 取出接下来的 [count] 字节；一次 bulk 读可能横跨多条消息，也可能只有半条 */
    private fun take(count: Int, deadline: Long): ByteArray {
        while (leftover.size < count) {
            val remaining = deadline - clock()
            if (remaining <= 0) throw TimeoutException("等待 ADB 数据超时")
            val received = transport.bulkRead(chunk, 0, chunk.size, remaining.toInt().coerceAtMost(READ_TIMEOUT_MS))
            if (received > 0) leftover += chunk.copyOf(received)
        }
        val head = leftover.copyOf(count)
        leftover = leftover.copyOfRange(count, leftover.size)
        return head
    }

    private fun text(bytes: ByteArray) = bytes.toString(Charsets.UTF_8).trimEnd('\u0000').ifEmpty { null }

    private fun putU32(data: ByteArray, offset: Int, value: Int) {
        for (i in 0 until 4) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun u32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or
            ((data[offset + 1].toInt() and 0xff) shl 8) or
            ((data[offset + 2].toInt() and 0xff) shl 16) or
            ((data[offset + 3].toInt() and 0xff) shl 24)

    companion object {
        const val A_CNXN = 0x4E584E43
        const val A_AUTH = 0x48545541
        const val A_OPEN = 0x4E45504F
        const val A_OKAY = 0x59414B4F
        const val A_CLSE = 0x45534C43
        const val A_WRTE = 0x45545257

        const val HEADER_SIZE = 24

        /** 协议版本：从这一版起除 CNXN / AUTH 外不再带校验和；对方的版本比它低时每条消息都要带 */
        const val A_VERSION = 0x01000001
        const val A_VERSION_SKIP_CHECKSUM = 0x01000001

        /** 我们能接收的最大负载 */
        const val MAX_PAYLOAD = 256 * 1024
        const val MIN_PAYLOAD = 512
        const val MAX_MESSAGE = 1024 * 1024

        /** 主机身份：系统名:主机名:特性；旧 adbd 不解析它 */
        val HOST_IDENTITY: ByteArray = "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.UTF_8)

        /** 全志设备重启进烧录模式的服务，等同 `adb reboot efex` */
        const val REBOOT_EFEX = "reboot:efex"

        /** 整个握手的时限：期间每隔 REPLY_TIMEOUT_MS 重发一次 CNXN（实测有的 adbd 对第一帧不回话，第二帧才回） */
        private const val HANDSHAKE_TIMEOUT_MS = 30_000L

        /** 单次 USB 写的时限；CNXN 很短，写不进去多半是设备没在收 */
        private const val WRITE_TIMEOUT_MS = 2_000

        /** 刚连上时先读这么久，把设备自己发的握手、卡着的旧应答清掉 */
        private const val DRAIN_TIMEOUT_MS = 600L

        /** 握手应答之后、发第一条命令之前的停顿 */
        private const val OPEN_DELAY_MS = 500L

        private const val REPLY_TIMEOUT_MS = 3_000L
        private const val READ_CHUNK = 4 * 1024
        private const val READ_TIMEOUT_MS = 2_000
    }
}
