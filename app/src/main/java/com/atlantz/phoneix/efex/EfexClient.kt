package com.atlantz.phoneix.efex

import java.io.Closeable
import java.io.IOException

/**
 * 一台已打开的全志设备的协议客户端。
 *
 * 对应 libefex 的 sunxi_efex_ctx_t 及其 FEL / FES 命令（efex-common.c、efex-fel.c、efex-fes.c）。
 * 打开后必须先调用 [verifyDevice] 握手，后续命令会检查设备是否处于对应模式。
 *
 * 两层超时：[timeoutMs] 是单次 bulk 传输的上限；FEL 操作还可以传 [timeoutMs] 参数指定整个操作
 * （含全部 64KB 分块）的总期限，设备挂死时能像参考实现一样及时失败，而不是每块各等一次。
 * 客户端由单个烧录线程使用，不做并发保护。
 */
class EfexClient(
    private val transport: BulkTransport,
    private val timeoutMs: Int = Efex.DEFAULT_TIMEOUT_MS,
    private val trace: (Direction, ByteArray, Int, Int) -> Unit = { _, _, _, _ -> },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : Closeable {
    enum class Direction { TX, RX }

    /** 最近一次 [verifyDevice] 的结果；null 表示尚未握手 */
    @Volatile
    var deviceInfo: DeviceInfo? = null
        private set

    val deviceMode: Int
        get() = deviceInfo?.mode ?: Efex.DeviceMode.NULL

    override fun close() {
        transport.close()
    }

    // ---------------------------------------------------------------- 握手

    /** EFEX_CMD_VERIFY_DEVICE：读 32 字节设备信息和 8 字节状态 */
    fun verifyDevice(): DeviceInfo {
        val buffer = ByteArray(Efex.DEVICE_RESP_SIZE)
        sendEfexRequest(Efex.CMD_VERIFY_DEVICE, 0L, 0L)
        usbRead(buffer, 0, buffer.size)
        readEfexStatus()
        val info = Efex.parseDeviceResponse(buffer)
        deviceInfo = info
        return info
    }

    private fun requireMode(expected: Int, op: String) {
        val current = deviceInfo?.mode ?: throw EfexException(EfexError.INVALID_STATE, "$op before verifyDevice")
        if (current != expected) {
            throw EfexException(EfexError.INVALID_DEVICE_MODE, "$op requires device mode $expected, got $current")
        }
    }

    // ---------------------------------------------------------------- FEL（BROM）

    /** FEL 写内存：按 64KB 分块，每块 = 命令 + 数据 + 状态；[timeoutMs] 为整个操作的总期限 */
    fun felWrite(addr: Long, data: ByteArray, offset: Int = 0, length: Int = data.size - offset, timeoutMs: Long? = null) {
        requireMode(Efex.DeviceMode.FEL, "FEL write")
        within(timeoutMs) {
            var address = addr
            var pos = offset
            var remain = length
            while (remain > 0) {
                val n = minOf(remain, Efex.CODE_MAX_SIZE)
                sendEfexRequest(Efex.CMD_FEL_WRITE, address, n.toLong())
                usbWrite(data, pos, n)
                readEfexStatus()
                address += n
                pos += n
                remain -= n
            }
        }
    }

    /** FEL 读内存：按 64KB 分块 */
    fun felRead(addr: Long, length: Int, timeoutMs: Long? = null): ByteArray {
        requireMode(Efex.DeviceMode.FEL, "FEL read")
        val out = ByteArray(length)
        within(timeoutMs) {
            var address = addr
            var pos = 0
            while (pos < length) {
                val n = minOf(length - pos, Efex.CODE_MAX_SIZE)
                sendEfexRequest(Efex.CMD_FEL_READ, address, n.toLong())
                usbRead(out, pos, n)
                readEfexStatus()
                address += n
                pos += n
            }
        }
        return out
    }

    /** FEL 执行：设备只应答跳转命令，是否启动成功靠之后的重连确认 */
    fun felExec(addr: Long, timeoutMs: Long? = null) {
        requireMode(Efex.DeviceMode.FEL, "FEL exec")
        within(timeoutMs) {
            sendEfexRequest(Efex.CMD_FEL_EXEC, addr, 0)
            readEfexStatus()
        }
    }

    private fun sendEfexRequest(cmd: Int, addr: Long, len: Long) {
        usbWrite(Efex.efexRequest(cmd, addr, len), 0, Efex.EFEX_REQUEST_SIZE)
    }

    private fun readEfexStatus(): Int {
        val status = ByteArray(Efex.EFEX_STATUS_SIZE)
        usbRead(status, 0, status.size)
        // 与 libefex 一致：这里只看传输是否成功，不因非零 status 中断
        return Efex.efexStatus(status)
    }

    // ---------------------------------------------------------------- FES（U-Boot）

    /** FES 下载：数据按 64KB 分块，末块带 FINISH 标志 */
    fun fesDown(
        addr: Int,
        dataType: Int,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        onProgress: ((transferred: Long) -> Unit)? = null,
    ) {
        var pos = offset
        fesUpDown(Efex.CMD_FES_DOWN, addr, dataType, length.toLong(), onProgress, isCancelled = null) { buffer, n ->
            System.arraycopy(data, pos, buffer, 0, n)
            pos += n
        }
    }

    /**
     * FES 流式下载：每块数据由 [fill] 现场填充（必须填满请求的字节数），
     * 这样多 GB 的分区不必整体读进内存。
     */
    fun fesDownStream(
        addr: Int,
        dataType: Int,
        totalLength: Long,
        onProgress: ((transferred: Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
        fill: (buffer: ByteArray, count: Int) -> Unit,
    ) {
        fesUpDown(Efex.CMD_FES_DOWN, addr, dataType, totalLength, onProgress, isCancelled, fill)
    }

    /** FES 上传：把设备侧数据读回来（v1 仅保留给调试/回读） */
    fun fesUp(addr: Int, dataType: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        var pos = 0
        fesUpDown(Efex.CMD_FES_UP, addr, dataType, length.toLong(), null, null) { buffer, n ->
            System.arraycopy(buffer, 0, out, pos, n)
            pos += n
        }
        return out
    }

    /**
     * sunxi_efex_fes_up_down：按 64KB 循环发送/接收，地址按字节或按扇区递增。
     * 数据类型标签(0x7xxx)与裸存储命令按字节寻址，FLASH(0x8000) 按 512 字节扇区寻址。
     */
    private fun fesUpDown(
        cmd: Int,
        addr: Int,
        dataType: Int,
        totalLength: Long,
        onProgress: ((transferred: Long) -> Unit)?,
        isCancelled: (() -> Boolean)?,
        data: (buffer: ByteArray, count: Int) -> Unit,
    ) {
        if (totalLength <= 0) throw EfexException(EfexError.INVALID_PARAM, "FES transfer length must be positive: $totalLength")
        requireMode(Efex.DeviceMode.SRV, "FES transfer")

        val byteAddressed = (dataType and Efex.DataType.DATA_TYPE_MASK) != 0
        val send = cmd == Efex.CMD_FES_DOWN
        val buffer = ByteArray(Efex.CODE_MAX_SIZE)
        var remain = totalLength
        var addrCur = addr
        var transferred = 0L

        while (remain > 0) {
            if (isCancelled?.invoke() == true) throw FlashCancelledException()
            val n = minOf(remain, Efex.CODE_MAX_SIZE.toLong()).toInt()
            remain -= n

            var flags = dataType
            if (remain == 0L) flags = flags or Efex.DataType.TRANS_FINISH_TAG

            val header = Efex.fesTrans(addrCur, n, flags)
            if (send) {
                data(buffer, n)
                fesXfer(cmd, Efex.XferType.SEND, header, buffer, n)
            } else {
                fesXfer(cmd, Efex.XferType.RECV, header, buffer, n)
                data(buffer, n)
            }

            addrCur += if (byteAddressed) n else n / 512
            transferred += n
            onProgress?.invoke(transferred)
        }
    }

    /** sunxi_usb_fes_xfer：20 字节命令头 → 负载 → AWUS 应答 */
    private fun fesXfer(
        cmd: Int,
        type: Int,
        payload: ByteArray?,
        buffer: ByteArray?,
        length: Int,
    ) {
        val header = Efex.fesXfer(cmd, payload)
        val timeout = transferTimeout()
        transport.bulkWrite(header, 0, header.size, timeout)
        trace(Direction.TX, header, 0, header.size)

        if (type == Efex.XferType.SEND && length > 0) {
            val b = requireNotNull(buffer)
            transport.bulkWrite(b, 0, length, transferTimeout())
            trace(Direction.TX, b, 0, length)
        } else if (type == Efex.XferType.RECV && length > 0) {
            val b = requireNotNull(buffer)
            readExactly(b, 0, length)
        }

        val status = readUsbResponse()
        if (status != 0) throw EfexException(EfexError.PROTOCOL, "FES command 0x${cmd.toString(16)} rejected, status=$status")
    }

    private fun queryU32(cmd: Int): Long {
        val out = ByteArray(4)
        fesXfer(cmd, Efex.XferType.RECV, null, out, out.size)
        return Efex.u32(out, 0)
    }

    fun fesQueryStorage(): Int = queryU32(Efex.CMD_FES_QUERY_STORAGE).toInt()

    /** 存储类型位掩码：bit0 NAND / bit1 eMMC / bit2 SPI NOR / bit3 UFS；老 U-Boot 不支持时抛异常 */
    fun fesQueryStorageList(): Int {
        val out = ByteArray(1)
        fesXfer(Efex.CMD_FES_QUERY_STORAGE_LIST, Efex.XferType.RECV, null, out, 1)
        return out[0].toInt() and 0xff
    }

    fun fesQuerySecure(): Int = queryU32(Efex.CMD_FES_QUERY_SECURE).toInt()

    /** 返回值单位为 512 字节扇区 */
    fun fesProbeFlashSize(): Long = queryU32(Efex.CMD_FES_FLASH_SIZE_PROBE)

    fun fesFlashSetOnOff(storageType: Int, on: Boolean) {
        val cmd = if (on) Efex.CMD_FES_FLASH_SET_ON else Efex.CMD_FES_FLASH_SET_OFF
        fesXfer(cmd, Efex.XferType.NONE, Efex.fesFlashType(storageType), null, 0)
    }

    fun fesFlashSwitch(flashType: Int) {
        fesXfer(Efex.CMD_FES_FLASH_SWITCH, Efex.XferType.NONE, Efex.fesFlashType(flashType), null, 0)
    }

    fun fesVerifyValue(addr: Long, size: Long): VerifyResponse {
        val out = ByteArray(Efex.VERIFY_RESP_SIZE)
        fesXfer(Efex.CMD_FES_VERIFY_VALUE, Efex.XferType.RECV, Efex.fesVerifyValue(addr, size), out, out.size)
        return Efex.parseVerifyResponse(out)
    }

    fun fesVerifyStatus(tag: Int): VerifyResponse {
        val out = ByteArray(Efex.VERIFY_RESP_SIZE)
        fesXfer(Efex.CMD_FES_VERIFY_STATUS, Efex.XferType.RECV, Efex.fesVerifyStatus(tag), out, out.size)
        return Efex.parseVerifyResponse(out)
    }

    fun fesToolMode(toolMode: Int, nextMode: Int) {
        fesXfer(Efex.CMD_FES_TOOL_MODE, Efex.XferType.NONE, Efex.fesToolMode(toolMode, nextMode), null, 0)
    }

    // ---------------------------------------------------------------- AWUC / AWUS 底层读写

    /** sunxi_usb_write：请求头(WRITE, len) → 数据 → AWUS 应答 */
    private fun usbWrite(data: ByteArray, offset: Int, length: Int) {
        val request = Efex.usbRequest(Efex.AW_USB_WRITE, length)
        transport.bulkWrite(request, 0, request.size, transferTimeout())
        trace(Direction.TX, request, 0, request.size)
        transport.bulkWrite(data, offset, length, transferTimeout())
        trace(Direction.TX, data, offset, length)
        val status = readUsbResponse()
        if (status != 0) throw EfexException(EfexError.PROTOCOL, "USB write of $length bytes rejected, status=$status")
    }

    /** sunxi_usb_read：请求头(READ, len) → 数据 → AWUS 应答 */
    private fun usbRead(buffer: ByteArray, offset: Int, length: Int) {
        val request = Efex.usbRequest(Efex.AW_USB_READ, length)
        transport.bulkWrite(request, 0, request.size, transferTimeout())
        trace(Direction.TX, request, 0, request.size)
        readExactly(buffer, offset, length)
        val status = readUsbResponse()
        if (status != 0) throw EfexException(EfexError.PROTOCOL, "USB read of $length bytes rejected, status=$status")
    }

    private fun readExactly(buffer: ByteArray, offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val n = transport.bulkRead(buffer, offset + done, length - done, transferTimeout())
            if (n < 0) throw EfexException(EfexError.USB_TRANSFER, "bulk read failed at $done/$length bytes")
            if (n == 0) throw EfexException(EfexError.USB_TIMEOUT, "timed out reading ${length - done} bytes")
            done += n
        }
        trace(Direction.RX, buffer, offset, done)
    }

    private fun readUsbResponse(): Int {
        val response = ByteArray(Efex.USB_RESPONSE_SIZE)
        readExactly(response, 0, response.size)
        return Efex.usbResponseStatus(response)
    }

    // ---------------------------------------------------------------- 操作总期限

    /** 当前操作的总期限（[clock] 时间戳）；0 表示不限制 */
    private var deadline = 0L

    private inline fun <T> within(totalTimeoutMs: Long?, block: () -> T): T {
        val saved = deadline
        if (totalTimeoutMs != null) deadline = clock() + totalTimeoutMs
        try {
            return block()
        } finally {
            deadline = saved
        }
    }

    /** 单次 bulk 传输的超时：不超过当前操作的剩余时间；操作已超时直接抛 USB_TIMEOUT */
    private fun transferTimeout(): Int {
        if (deadline == 0L) return timeoutMs
        val remaining = deadline - clock()
        if (remaining <= 0) throw EfexException(EfexError.USB_TIMEOUT, "operation timed out")
        return minOf(timeoutMs.toLong(), remaining).toInt().coerceAtLeast(1)
    }
}
