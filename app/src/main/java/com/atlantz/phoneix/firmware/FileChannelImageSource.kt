package com.atlantz.phoneix.firmware

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * 基于 [FileChannel] 的镜像来源：按位置读、不把固件整体读进内存。
 * 安卓上给 SAF 文档描述符（ParcelFileDescriptor → FileChannel）用，JVM 单测里给临时文件用。
 */
class FileChannelImageSource(private val channel: FileChannel) : ImageSource {
    init {
        require(channel.isOpen) { "file channel is closed" }
    }

    override val size: Long = try {
        channel.size()
    } catch (e: IOException) {
        // 云盘/压缩包里的文档常常给的是不可随机读取的管道
        throw FirmwareFormatException("无法获取固件大小，请先把固件复制到手机存储再选择: ${e.message}", e)
    }

    override fun readFully(position: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val buffer = ByteBuffer.wrap(dst, dstOffset + done, length - done)
            val n = try {
                channel.read(buffer, position + done)
            } catch (e: IOException) {
                throw IOException("读取固件失败（偏移 ${position + done}）: ${e.message}", e)
            }
            if (n < 0) throw IOException("固件在偏移 ${position + done} 处意外结束")
            done += n
        }
    }

    override fun close() {
        channel.close()
    }
}
