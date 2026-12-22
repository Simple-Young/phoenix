package com.atlantz.phoneix.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.SystemClock
import com.atlantz.phoneix.efex.BulkTransport
import com.atlantz.phoneix.efex.EfexError
import com.atlantz.phoneix.efex.EfexException

/** 设备描述符里的一对 bulk 端点及其所在的接口 */
open class BulkEndpoints(val iface: UsbInterface, val out: UsbEndpoint, val input: UsbEndpoint) {
    companion object {
        /** 与 libefex 一致：按接口顺序找第一对 bulk OUT / IN 端点（全志 FEL 与 FES 设备都是单接口） */
        fun find(device: UsbDevice): BulkEndpoints? = findBulkPair(device) { true }
    }
}

/** ADB 接口（class 255 / subclass 66 / protocol 1）上的一对 bulk 端点；本质还是一对 bulk 端点，可以直接交给 [AndroidUsbTransport] */
class AdbEndpoints(iface: UsbInterface, out: UsbEndpoint, input: UsbEndpoint) : BulkEndpoints(iface, out, input) {
    companion object {
        const val CLASS = 0xff
        const val SUBCLASS = 0x42
        const val PROTOCOL = 0x01

        fun find(device: UsbDevice): AdbEndpoints? =
            findBulkPair(device) { it.interfaceClass == CLASS && it.interfaceSubclass == SUBCLASS && it.interfaceProtocol == PROTOCOL }
                ?.let { AdbEndpoints(it.iface, it.out, it.input) }
    }
}

/** 按接口顺序找第一个满足 [accept] 且同时带 bulk OUT / IN 端点的接口 */
private fun findBulkPair(device: UsbDevice, accept: (UsbInterface) -> Boolean): BulkEndpoints? {
    for (i in 0 until device.interfaceCount) {
        val iface = device.getInterface(i)
        if (!accept(iface)) continue
        var out: UsbEndpoint? = null
        var input: UsbEndpoint? = null
        for (j in 0 until iface.endpointCount) {
            val endpoint = iface.getEndpoint(j)
            if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (endpoint.direction == UsbConstants.USB_DIR_OUT) out = endpoint else input = endpoint
        }
        if (out != null && input != null) return BulkEndpoints(iface, out, input)
    }
    return null
}

/**
 * 基于 UsbDeviceConnection.bulkTransfer 的 [BulkTransport]。
 *
 * Android 9 之前的系统会把超过 16KiB 的 bulk 传输截断，返回值也可能只是部分传输：
 * 因此每次物理传输都不超过 [MAX_PHYSICAL_TRANSFER]，协议层的 64KiB 分块由 EfexClient 负责。
 * 传进来的 [timeoutMs] 是一次逻辑传输的总时限，按剩余时间分摊到各物理分块上。
 */
class AndroidUsbTransport(
    private val connection: UsbDeviceConnection,
    private val endpoints: BulkEndpoints,
    /** 传输失败时用来区分"设备掉了"和"其它错误" */
    private val isDevicePresent: () -> Boolean = { true },
) : BulkTransport {
    @Volatile
    override var isOpen: Boolean = true
        private set

    override fun bulkWrite(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
        ensureOpen()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var done = 0
        while (done < length) {
            val piece = minOf(length - done, MAX_PHYSICAL_TRANSFER)
            val sent = connection.bulkTransfer(endpoints.out, data, offset + done, piece, remaining(deadline))
            if (sent <= 0) throw writeFailure(sent)
            done += sent
        }
    }

    /**
     * 一次最多读一个物理分块；返回 0 表示这次没读到（超时），由上层决定是否重试。
     *
     * 安卓 10 及更早的系统上，读超时同样返回 -1，和真正的错误分不开：只要设备还在就按"没读到"处理，
     * 交给上层按它自己的时限继续等；只有设备已经不在了才算断开。
     */
    override fun bulkRead(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        ensureOpen()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val piece = minOf(length, MAX_PHYSICAL_TRANSFER)
        val received = connection.bulkTransfer(endpoints.input, buffer, offset, piece, remaining(deadline))
        if (received < 0) {
            if (!isDevicePresent()) throw EfexException(EfexError.USB_DEVICE_NOT_FOUND, "设备在读取时断开")
            return 0
        }
        return received
    }

    override fun close() {
        isOpen = false
        connection.close()
    }

    private fun ensureOpen() {
        if (!isOpen) throw EfexException(EfexError.USB_DEVICE_NOT_FOUND, "USB 连接已关闭")
    }

    private fun remaining(deadline: Long): Int {
        val left = deadline - SystemClock.elapsedRealtime()
        if (left <= 0) throw EfexException(EfexError.USB_TIMEOUT, "USB 传输超时")
        return left.toInt()
    }

    /** 写不进去就是失败：设备掉了算断开，否则多半是设备不应答（写超时在老系统上也返回 -1） */
    private fun writeFailure(result: Int): EfexException =
        if (!isDevicePresent()) {
            EfexException(EfexError.USB_DEVICE_NOT_FOUND, "设备在写入时断开")
        } else {
            EfexException(EfexError.USB_TIMEOUT, "设备没有响应，USB 写入失败（bulkTransfer 返回 $result）")
        }

    companion object {
        const val MAX_PHYSICAL_TRANSFER = 16 * 1024
    }
}
