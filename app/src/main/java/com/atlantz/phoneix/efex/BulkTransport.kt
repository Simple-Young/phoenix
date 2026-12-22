package com.atlantz.phoneix.efex

import java.io.IOException

/**
 * 一次 USB bulk 端点的最小抽象。
 *
 * Android 侧由 UsbDeviceConnection 实现，单元测试里用假设备回放。
 * 所有方法都是阻塞的，并且必须在同一线程上串行调用（协议本身是严格一问一答的）。
 */
interface BulkTransport : AutoCloseable {
    /** 写满 [length] 字节，否则抛 [IOException] */
    @Throws(IOException::class)
    fun bulkWrite(data: ByteArray, offset: Int = 0, length: Int = data.size - offset, timeoutMs: Int)

    /**
     * 尽量读到 [length] 字节，返回实际读到的字节数；短包即表示设备本次发送结束。
     * 返回 0 表示超时且没有数据。
     */
    @Throws(IOException::class)
    fun bulkRead(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset, timeoutMs: Int): Int

    val isOpen: Boolean
}
