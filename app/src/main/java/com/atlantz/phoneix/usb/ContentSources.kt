package com.atlantz.phoneix.usb

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import com.atlantz.phoneix.flash.FlashError
import com.atlantz.phoneix.flash.FlashErrorKind
import com.atlantz.phoneix.firmware.ImageSource
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException

/**
 * 通过 SAF 文档描述符按位置读固件（[Os.pread]）。
 *
 * fd 完全由 [ParcelFileDescriptor] 管理：不要把它交给 FileInputStream / FileChannel，
 * `detachFd()` 会让共享的 FileDescriptor 对象失效（Android 14 上实测报 Bad file descriptor），
 * 不 detach 又会有关两次 fd 的风险。
 */
class ContentImageSource(private val descriptor: ParcelFileDescriptor) : ImageSource {
    private val fd: FileDescriptor = descriptor.fileDescriptor

    @Volatile
    private var closed = false

    override val size: Long = try {
        Os.fstat(fd).st_size
    } catch (e: ErrnoException) {
        runCatching { descriptor.close() }
        closed = true
        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "无法读取固件文件: ${e.message}", e)
    }

    override fun readFully(position: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        var done = 0
        try {
            while (done < length) {
                val n = Os.pread(fd, dst, dstOffset + done, length - done, position + done)
                if (n <= 0) throw IOException("固件在偏移 ${position + done} 处意外结束")
                done += n
            }
        } catch (e: ErrnoException) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "读取固件失败（偏移 ${position + done}）: ${e.message}", e)
        } catch (e: InterruptedIOException) {
            throw IOException("读取固件被中断（偏移 ${position + done}）", e)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        descriptor.close()
    }
}

/** 打开 SAF 文档 Uri 指向的固件；没有读取权限、文件不存在或不可随机读取时给出可读的错误 */
fun ContentResolver.openImageSource(uri: Uri): ImageSource {
    val descriptor = try {
        openFileDescriptor(uri, "r")
    } catch (e: SecurityException) {
        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "没有固件文件的读取权限，请重新选择固件", e)
    } catch (e: IOException) {
        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "无法打开固件文件（可能已被移动或删除），请重新选择: ${e.message}", e)
    } ?: throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "无法打开固件文件，请重新选择")

    val source = ContentImageSource(descriptor)
    // 云盘 / 压缩包里的文档常常给的是不可随机读取的管道，fstat 得不到大小
    if (source.size <= 0) {
        source.close()
        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "无法获取固件大小，请先把固件复制到手机存储再选择")
    }
    return source
}
