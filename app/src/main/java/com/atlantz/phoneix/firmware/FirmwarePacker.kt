package com.atlantz.phoneix.firmware

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 固件格式无法解析（或已加密） */
class FirmwareFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** 镜像头 + 文件表里的一条记录；[offset] 是该文件数据在镜像内的绝对偏移 */
data class ImageFileInfo(
    val index: Int,
    val maintype: String,
    val subtype: String,
    val filename: String,
    val storedLength: Long,
    val originalLength: Long,
    val offset: Long,
)

/** IMAGEWTY 镜像头信息 */
data class ImageInfo(
    val headerVersion: Int,
    val headerSize: Int,
    val formatVersion: Long,
    val attr: Long,
    val imageSize: Long,
    val align: Long,
    val pid: Long,
    val vid: Long,
    val hardwareId: Long,
    val firmwareId: Long,
    val numFiles: Int,
    val isEncrypted: Boolean,
)

/** 固件内固定条目的逻辑名 → maintype/subtype（移植自 OpenixCLI image_data.rs） */
object ImageEntries {
    data class Entry(val name: String, val maintype: String, val subtype: String)

    val ALL: List<Entry> = listOf(
        Entry("fes", "FES", "FES_1-0000000000"),
        Entry("uboot", "12345678", "UBOOT_0000000000"),
        Entry("uboot_crash", "12345678", "UBOOT_CRASH_0000"),
        Entry("mbr", "12345678", "1234567890___MBR"),
        Entry("gpt", "12345678", "1234567890___GPT"),
        Entry("sys_config", "COMMON", "SYS_CONFIG100000"),
        Entry("sys_config_bin", "COMMON", "SYS_CONFIG_BIN00"),
        Entry("sys_partition", "COMMON", "SYS_CONFIG000000"),
        Entry("board_config", "COMMON", "BOARD_CONFIG_BIN"),
        Entry("dtb", "COMMON", "DTB_CONFIG000000"),
        Entry("boot0_nand", "BOOT", "BOOT0_0000000000"),
        Entry("boot0_card", "12345678", "1234567890BOOT_0"),
        Entry("boot0_nor", "12345678", "1234567890BNOR_0"),
        Entry("bootpkg", "12345678", "BOOTPKG-00000000"),
        Entry("bootpkg_nor", "12345678", "BOOTPKG-NOR00000"),
    )

    fun named(name: String): Entry? = ALL.firstOrNull { it.name == name }
}

/**
 * 全志 IMAGEWTY 固件镜像的读取器（移植自 OpenixCLI firmware/packer.rs 与 types.rs）。
 *
 * 布局：1024 字节镜像头 + numFiles 个 1024 字节文件头 + 各文件数据（偏移取自文件头）。
 * 头版本 0x0100/0x0200 使用 32 位长度字段，0x0300 使用 lo/hi 拆分的 64 位字段。
 */
class FirmwarePacker private constructor(
    private val source: ImageSource,
    val info: ImageInfo,
    val files: List<ImageFileInfo>,
) : Closeable {

    override fun close() {
        source.close()
    }

    /** 按 maintype + subtype 找第一条匹配（同一文件名可能出现多次，如两个 env.fex） */
    fun find(maintype: String, subtype: String): ImageFileInfo? =
        files.firstOrNull { it.maintype == maintype && it.subtype == subtype }

    fun findByFilename(filename: String): ImageFileInfo? = files.firstOrNull { it.filename == filename }

    /** 只按 subtype 找，忽略 maintype */
    fun findBySubtype(subtype: String): ImageFileInfo? = files.firstOrNull { it.subtype == subtype }

    /** 按 [ImageEntries] 里的逻辑名找（fes / uboot / mbr / gpt / dtb / sys_config_bin / ...） */
    fun findByName(name: String): ImageFileInfo? =
        ImageEntries.named(name)?.let { find(it.maintype, it.subtype) }

    /** 把分区下载文件名变成镜像里的 subtype："system.img" → "SYSTEM_IMG000000" */
    fun buildSubtypeByFilename(filename: String): String {
        var subtype = filename.uppercase().replace('.', '_') + PARTITION_DOWNLOADFILE_SUFFIX
        if (subtype.length > 16) subtype = subtype.substring(0, 16)
        return subtype
    }

    /** 整个文件读进内存，仅用于 fes1 / u-boot / MBR 这类小文件 */
    @Throws(IOException::class)
    fun readFully(file: ImageFileInfo): ByteArray {
        val length = file.originalLength
        if (length > Int.MAX_VALUE) throw FirmwareFormatException("${file.filename} too large to load: $length bytes")
        return readRange(file, 0, length.toInt())
    }

    /** 读文件数据中 [start, start+length) 这一段 */
    @Throws(IOException::class)
    fun readRange(file: ImageFileInfo, start: Long, length: Int): ByteArray {
        val end = start + length
        if (start < 0 || length < 0 || end > file.originalLength) {
            throw FirmwareFormatException("range $start+$length outside ${file.filename} (${file.originalLength} bytes)")
        }
        val out = ByteArray(length)
        source.readFully(file.offset + start, out, 0, length)
        return out
    }

    /** 顺序读取文件数据的流式读器，给分区下载用，避免把整个分区读进内存 */
    fun openReader(file: ImageFileInfo): EntryReader = EntryReader(this, file)

    class EntryReader internal constructor(
        private val packer: FirmwarePacker,
        val file: ImageFileInfo,
    ) {
        private var position = 0L

        val remaining: Long get() = file.originalLength - position

        /** 读满 [length] 字节；不足时读出剩余部分并返回实际字节数，已到末尾返回 -1 */
        @Throws(IOException::class)
        fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= file.originalLength) return -1
            val n = minOf(length.toLong(), remaining).toInt()
            packer.source.readFully(file.offset + position, buffer, offset, n)
            position += n
            return n
        }
    }

    companion object {
        const val MAGIC = "IMAGEWTY"
        const val HEADER_LEN = 1024
        private const val FORMAT_VERSION = 0x100234L
        private const val PARTITION_DOWNLOADFILE_SUFFIX = "0000000000"

        /**
         * 解析镜像。magic 不是 IMAGEWTY 时视为加密固件（OpenixCLI 同样不支持），
         * 抛出的 [FirmwareFormatException] 带 isEncrypted 信息。
         */
        @Throws(IOException::class)
        fun open(source: ImageSource): FirmwarePacker {
            val magic = ByteArray(8)
            source.readFully(0, magic, 0, magic.size)
            if (String(magic, Charsets.ISO_8859_1) != MAGIC) {
                throw FirmwareFormatException(ENCRYPTED_MESSAGE)
            }

            val header = ByteArray(HEADER_LEN)
            source.readFully(0, header, 0, HEADER_LEN)
            val headerVersion = u32(header, 8)
            if (headerVersion !in SUPPORTED_VERSIONS) {
                throw FirmwareFormatException("unknown image header version: 0x${headerVersion.toString(16)}")
            }
            val isV3 = headerVersion == VERSION_V3
            val numFiles = u32(header, if (isV3) 60 else 56)
            val headersSize = (numFiles + 1) * HEADER_LEN
            if (headersSize > source.size) {
                throw FirmwareFormatException("file header table exceeds firmware size")
            }
            if (numFiles > MAX_FILES) {
                throw FirmwareFormatException("unreasonable file count: $numFiles")
            }

            val info = if (isV3) {
                ImageInfo(
                    headerVersion = headerVersion.toInt(),
                    headerSize = u32(header, 12).toInt(),
                    formatVersion = u32(header, 20),
                    attr = u32(header, 16),
                    imageSize = u32(header, 24) or (u32(header, 28) shl 32),
                    align = u32(header, 32),
                    pid = u32(header, 36),
                    vid = u32(header, 40),
                    hardwareId = u32(header, 44),
                    firmwareId = u32(header, 48),
                    numFiles = numFiles.toInt(),
                    isEncrypted = false,
                )
            } else {
                ImageInfo(
                    headerVersion = headerVersion.toInt(),
                    headerSize = u32(header, 12).toInt(),
                    formatVersion = u32(header, 20),
                    attr = u32(header, 16),
                    imageSize = u32(header, 24),
                    align = u32(header, 28),
                    pid = u32(header, 32),
                    vid = u32(header, 36),
                    hardwareId = u32(header, 40),
                    firmwareId = u32(header, 44),
                    numFiles = numFiles.toInt(),
                    isEncrypted = false,
                )
            }

            val fileHeader = ByteArray(HEADER_LEN)
            val files = ArrayList<ImageFileInfo>(numFiles.toInt())
            for (i in 0 until numFiles.toInt()) {
                source.readFully(HEADER_LEN * (i + 1).toLong(), fileHeader, 0, HEADER_LEN)
                files += parseFileHeader(i, fileHeader, isV3)
            }
            return FirmwarePacker(source, info, files)
        }

        private fun parseFileHeader(index: Int, h: ByteArray, isV3: Boolean): ImageFileInfo {
            val stored: Long
            val original: Long
            val offset: Long
            val filenameAt: Int
            if (isV3) {
                filenameAt = 36
                stored = u32(h, 292) or (u32(h, 296) shl 32)
                original = u32(h, 300) or (u32(h, 304) shl 32)
                offset = u32(h, 308) or (u32(h, 312) shl 32)
            } else {
                stored = u32(h, 36)
                original = u32(h, 40)
                offset = u32(h, 44)
                filenameAt = 52
            }
            return ImageFileInfo(
                index = index,
                maintype = fixedString(h, 8, 8),
                subtype = fixedString(h, 16, 16),
                filename = cString(h, filenameAt, 256),
                storedLength = stored,
                originalLength = original,
                offset = offset,
            )
        }

        /** 定长字段：去掉末尾的 NUL 和空格 */
        private fun fixedString(data: ByteArray, offset: Int, length: Int): String {
            var end = offset + length
            while (end > offset && (data[end - 1] == 0.toByte() || data[end - 1] == ' '.code.toByte())) end--
            return String(data, offset, end - offset, Charsets.ISO_8859_1)
        }

        private fun cString(data: ByteArray, offset: Int, maxLength: Int): String {
            var end = offset
            val limit = offset + maxLength
            while (end < limit && data[end] != 0.toByte()) end++
            return String(data, offset, end - offset, Charsets.ISO_8859_1)
        }

        private fun u32(data: ByteArray, offset: Int): Long =
            ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL

        private val SUPPORTED_VERSIONS = setOf(0x0100L, 0x0200L, 0x0300L)
        private const val VERSION_V3 = 0x0300L
        private const val MAX_FILES = 4096L
        const val ENCRYPTED_MESSAGE = "firmware is encrypted or not an IMAGEWTY image"
    }
}
