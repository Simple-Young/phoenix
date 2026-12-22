package com.atlantz.phoneix.firmware

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** 固件镜像的随机访问读源。Android 上由 SAF 文件描述符实现，JVM 测试里用本地文件实现。 */
interface ImageSource : Closeable {
    /** 镜像总字节数 */
    val size: Long

    /** 从 [position] 起读满 [length] 字节到 [dst][dstOffset]；读不满或越界抛 [IOException] */
    @Throws(IOException::class)
    fun readFully(position: Long, dst: ByteArray, dstOffset: Int, length: Int)
}

class FileInputStreamSource(file: File) : ImageSource {
    private val raf = RandomAccessFile(file, "r")

    override val size: Long = raf.length()

    override fun readFully(position: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        raf.seek(position)
        raf.readFully(dst, dstOffset, length)
    }

    override fun close() {
        raf.close()
    }
}
