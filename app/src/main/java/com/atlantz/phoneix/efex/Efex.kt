package com.atlantz.phoneix.efex

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** libefex 的错误码（efex-protocol.h），用于把失败归到可读的类别 */
enum class EfexError(val code: Int) {
    SUCCESS(0),
    INVALID_PARAM(-1),
    NULL_PTR(-2),
    MEMORY(-3),
    NOT_SUPPORT(-4),
    USB_INIT(-10),
    USB_DEVICE_NOT_FOUND(-11),
    USB_OPEN(-12),
    USB_TRANSFER(-13),
    USB_TIMEOUT(-14),
    USB_WRONG_DRIVER(-15),
    PROTOCOL(-20),
    INVALID_RESPONSE(-21),
    UNEXPECTED_STATUS(-22),
    INVALID_STATE(-23),
    INVALID_DEVICE_MODE(-24),
    OPERATION_FAILED(-30),
    DEVICE_BUSY(-31),
    DEVICE_NOT_READY(-32),
    FLASH_ACCESS(-40),
    FLASH_SIZE_PROBE(-41),
    FLASH_SET_ONOFF(-42),
    VERIFICATION(-50),
    CRC_MISMATCH(-51),
    FILE_OPEN(-60),
    FILE_READ(-61),
    FILE_WRITE(-62),
    FILE_SIZE(-63);

    companion object {
        fun fromCode(code: Int): EfexError = entries.firstOrNull { it.code == code } ?: OPERATION_FAILED
    }
}

class EfexException(
    val error: EfexError,
    message: String,
    cause: Throwable? = null,
) : IOException(if (cause != null) "$message (${error})" else "$message (${error})", cause)

/** VERIFY_DEVICE 的应答：设备 id、固件版本、当前模式等 */
data class DeviceInfo(
    val magic: String,
    val id: Long,
    val firmware: Long,
    val mode: Int,
    val dataFlag: Int,
    val dataLength: Int,
    val dataStartAddress: Long,
)

/** VERIFY_VALUE / VERIFY_STATUS 的应答 */
data class VerifyResponse(val flag: Long, val fesCrc: Long, val mediaCrc: Long) {
    val isCrcValid: Boolean get() = flag == Efex.CRC32_VALID_FLAG
}

/**
 * 全志 EFEX / FEL / FES 线上协议的常量与帧编解码。
 *
 * 移植自 libefex（MIT）的 efex-protocol.h / efex-usb.c / efex-common.c，所有字段一律小端。
 * 帧格式与经典的 FEL 协议同构：32 字节 "AWUC" 请求头、13 字节 "AWUS" 应答、
 * 16 字节命令体（0x101 写 / 0x102 执行 / 0x103 读）。
 */
object Efex {
    const val VENDOR_ID = 0x1f3a
    const val PRODUCT_ID = 0xefe8

    /** "AWUC"：主机 → 设备的请求头 magic */
    const val USB_REQ_MAGIC = 0x43555741L
    /** "AWUS"：设备 → 主机的应答头 magic */
    const val USB_RSP_MAGIC = 0x53555741L

    const val USB_REQUEST_SIZE = 32
    const val USB_RESPONSE_SIZE = 13
    const val EFEX_REQUEST_SIZE = 16
    const val EFEX_STATUS_SIZE = 8
    const val FES_XFER_SIZE = 20
    const val FES_XFER_PAYLOAD_SIZE = 12
    const val DEVICE_RESP_SIZE = 32
    const val VERIFY_RESP_SIZE = 12

    /** FEL 与 FES 单次传输的最大负载 */
    const val CODE_MAX_SIZE = 64 * 1024

    /** libusb 后端单次 bulk 传输的默认超时 */
    const val DEFAULT_TIMEOUT_MS = 60_000

    /** 设备回报"校验通过"的标志值 */
    const val CRC32_VALID_FLAG = 0x6a617603L

    const val AW_USB_READ = 0x11
    const val AW_USB_WRITE = 0x12

    const val CMD_VERIFY_DEVICE = 0x0001
    const val CMD_FEL_WRITE = 0x0101
    const val CMD_FEL_EXEC = 0x0102
    const val CMD_FEL_READ = 0x0103
    const val CMD_FES_DOWN = 0x0206
    const val CMD_FES_UP = 0x0207
    const val CMD_FES_QUERY_STORAGE = 0x0209
    const val CMD_FES_FLASH_SET_ON = 0x020a
    const val CMD_FES_FLASH_SET_OFF = 0x020b
    const val CMD_FES_VERIFY_VALUE = 0x020c
    const val CMD_FES_VERIFY_STATUS = 0x020d
    const val CMD_FES_FLASH_SIZE_PROBE = 0x020e
    const val CMD_FES_TOOL_MODE = 0x020f
    const val CMD_FES_QUERY_SECURE = 0x0230
    const val CMD_FES_QUERY_STORAGE_LIST = 0x0232
    const val CMD_FES_FLASH_SWITCH = 0x0233

    object DeviceMode {
        const val NULL = 0
        const val FEL = 1
        const val SRV = 2
        const val UPDATE_COOL = 3
        const val UPDATE_HOT = 4
    }

    object ToolMode {
        const val NORMAL = 1
        const val REBOOT = 2
        const val POWEROFF = 3
    }

    object XferType {
        const val SEND = 0
        const val RECV = 1
        const val NONE = 2
    }

    /** FES 下载的数据类型标签；0x7xxx 按字节寻址，FLASH(0x8000) 按 512 字节扇区寻址 */
    object DataType {
        const val NONE = 0x0
        const val DRAM = 0x7f00
        const val MBR = 0x7f01
        const val BOOT1 = 0x7f02
        const val BOOT0 = 0x7f03
        const val ERASE = 0x7f04
        const val PREBOOT = 0x7f08
        const val FULL_IMG_SIZE = 0x7f10
        const val EXT4_UBIFS = 0x7ff0
        const val FLASH = 0x8000

        const val DATA_TYPE_MASK = 0x7fff
        const val TRANS_START_TAG = 0x20000
        const val TRANS_FINISH_TAG = 0x10000
    }

    private fun le(capacity: Int): ByteBuffer = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)

    /** struct sunxi_usb_request_t：AWUC 请求头，cmd_package[0] 为读/写方向 */
    fun usbRequest(type: Int, length: Int): ByteArray {
        val buf = le(USB_REQUEST_SIZE)
        buf.putInt(USB_REQ_MAGIC.toInt()) // magics
        buf.putInt(0) // tab
        buf.putInt(length) // data_length
        buf.putShort(0) // resvered1
        buf.put(0) // resvered2
        // libefex 的怪癖：cmd_length 被改成 data_length 的低字节，设备并不校验它
        buf.put((length and 0xff).toByte())
        buf.put(type.toByte()) // cmd_package[0]
        return buf.array()
    }

    /** 解析 struct sunxi_usb_response_t（13 字节 AWUS 应答），返回 status */
    fun usbResponseStatus(data: ByteArray): Int {
        if (data.size < USB_RESPONSE_SIZE) throw EfexException(EfexError.INVALID_RESPONSE, "USB response too short: ${data.size}")
        val magic = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).int
        if (magic.toLong() != USB_RSP_MAGIC) {
            throw EfexException(
                EfexError.INVALID_RESPONSE,
                "bad USB response magic 0x${magic.toUInt().toString(16)} (expected AWUS)",
            )
        }
        return data[12].toInt() and 0xff
    }

    /** struct sunxi_efex_request_t：FEL 命令体（cmd / tag / address / len / flags） */
    fun efexRequest(cmd: Int, addr: Long, len: Long): ByteArray =
        le(EFEX_REQUEST_SIZE)
            .putShort(cmd.toShort())
            .putShort(0)
            .putInt(addr.toInt())
            .putInt(len.toInt())
            .putInt(0)
            .array()

    /** 8 字节 FEL 状态应答里的 status */
    fun efexStatus(data: ByteArray): Int {
        if (data.size < EFEX_STATUS_SIZE) throw EfexException(EfexError.INVALID_RESPONSE, "EFEX status too short: ${data.size}")
        return data[4].toInt() and 0xff
    }

    /** struct sunxi_fes_xfer_t：FES 命令头 = cmd / tag / 12 字节参数 / "AWUC" */
    fun fesXfer(cmd: Int, payload: ByteArray? = null): ByteArray {
        require(payload == null || payload.size <= FES_XFER_PAYLOAD_SIZE) { "FES payload too long: ${payload?.size}" }
        val buf = le(FES_XFER_SIZE)
        buf.putShort(cmd.toShort())
        buf.putShort(0)
        if (payload != null) buf.put(payload)
        buf.position(FES_XFER_SIZE - 4)
        buf.putInt(USB_REQ_MAGIC.toInt())
        return buf.array()
    }

    /** struct sunxi_fes_trans_t：FES 传输参数（addr / len / flags） */
    fun fesTrans(addr: Int, len: Int, flags: Int): ByteArray =
        le(12).putInt(addr).putInt(len).putInt(flags).array()

    /** struct sunxi_fes_verify_value_t：addr(4) + size(8) */
    fun fesVerifyValue(addr: Long, size: Long): ByteArray = le(12).putInt(addr.toInt()).putLong(size).array()

    /** struct sunxi_fes_verify_status_t：addr=0 / size=0 / tag */
    fun fesVerifyStatus(tag: Int): ByteArray = le(12).putInt(0).putInt(0).putInt(tag).array()

    /** struct sunxi_fes_set_tool_mode_t：tool_mode / next_mode / 0 */
    fun fesToolMode(toolMode: Int, nextMode: Int): ByteArray = le(12).putInt(toolMode).putInt(nextMode).putInt(0).array()

    /** struct sunxi_fes_flash_t 里真正发到线上的前 4 字节：flash_type */
    fun fesFlashType(flashType: Int): ByteArray = le(12).putInt(flashType).array()

    fun parseVerifyResponse(data: ByteArray): VerifyResponse {
        if (data.size < VERIFY_RESP_SIZE) throw EfexException(EfexError.INVALID_RESPONSE, "verify response too short: ${data.size}")
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return VerifyResponse(
            flag = buf.int.toLong() and 0xffffffffL,
            fesCrc = buf.int.toLong() and 0xffffffffL,
            mediaCrc = buf.int.toLong() and 0xffffffffL,
        )
    }

    fun parseDeviceResponse(data: ByteArray): DeviceInfo {
        if (data.size < DEVICE_RESP_SIZE) throw EfexException(EfexError.INVALID_RESPONSE, "device response too short: ${data.size}")
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { buf.get(it) }
        val magicText = magic.copyOf().also { bytes ->
            val end = bytes.indexOf(0.toByte()).let { if (it < 0) bytes.size else it }
            java.util.Arrays.fill(bytes, end, bytes.size, 0)
        }.toString(Charsets.ISO_8859_1)
        val id = buf.int.toLong() and 0xffffffffL
        val firmware = buf.int.toLong() and 0xffffffffL
        val mode = buf.short.toInt() and 0xffff
        val dataFlag = buf.get().toInt() and 0xff
        val dataLength = buf.get().toInt() and 0xff
        val dataStartAddress = buf.int.toLong() and 0xffffffffL
        return DeviceInfo(magicText, id, firmware, mode, dataFlag, dataLength, dataStartAddress)
    }

    /** u32 小端读成无符号 Long */
    fun u32(data: ByteArray, offset: Int): Long {
        val v = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return v.toLong() and 0xffffffffL
    }
}

/** 用户主动取消 */
class FlashCancelledException : IOException("flash cancelled")
