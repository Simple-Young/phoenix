package com.atlantz.phoneix.firmware

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 固件内几种配置/引导格式的解析。
 *
 * 移植自 OpenixCLI（MIT）的 config/boot_header.rs、config/sys_config.rs、config/mbr_parser.rs、
 * config/partition.rs 与 firmware/sparse.rs；所有整数字段一律小端。
 */

private fun u32(data: ByteArray, offset: Int): Long {
    val v = (data[offset].toLong() and 0xff) or
        ((data[offset + 1].toLong() and 0xff) shl 8) or
        ((data[offset + 2].toLong() and 0xff) shl 16) or
        ((data[offset + 3].toLong() and 0xff) shl 24)
    return v
}

private fun u16(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)

private fun le32(data: ByteArray, offset: Int, value: Long) {
    data[offset] = value.toByte()
    data[offset + 1] = (value shr 8).toByte()
    data[offset + 2] = (value shr 16).toByte()
    data[offset + 3] = (value shr 24).toByte()
}

/** 定长字段转成字符串并去掉末尾的 NUL（"uboot\0\0\0" 与 "eGON.BT0" 都能得到干净的结果） */
private fun rawString(data: ByteArray, offset: Int, length: Int): String {
    val end = minOf(offset + length, data.size)
    var stop = end
    while (stop > offset && data[stop - 1] == 0.toByte()) stop--
    return String(data, offset, (stop - offset).coerceAtLeast(0), Charsets.ISO_8859_1)
}

/** 整段文本（sys_partition.fex 之类），不裁剪 */
private fun fullText(data: ByteArray): String = String(data, Charsets.ISO_8859_1)

// ------------------------------------------------------------------ fes1 / Boot0 头（eGON.BT0）

/** struct boot_file_head_t：fes1.fex / boot0 的公共头，里面的 ret_addr / run_addr 决定 FEL 加载位置 */
class Boot0Header(
    val jumpInstruction: Long,
    val magic: String,
    val checkSum: Long,
    val length: Long,
    val pubHeadSize: Long,
    val pubHeadVsn: ByteArray,
    /** DRAM 参数邮箱地址：fes1 在这里回报初始化结果 */
    val retAddr: Long,
    /** fes1 的执行入口 */
    val runAddr: Long,
    val bootCpu: Long,
    val platform: String,
) {
    companion object {
        const val MAGIC = "eGON.BT0"
        const val SIZE = 48

        /** 与 OpenixCLI 一致：只要求长度足够，不校验 magic（调用方自行告警） */
        fun parse(data: ByteArray): Boot0Header? {
            if (data.size < SIZE) return null
            return Boot0Header(
                jumpInstruction = u32(data, 0),
                magic = rawString(data, 4, 8),
                checkSum = u32(data, 12),
                length = u32(data, 16),
                pubHeadSize = u32(data, 20),
                pubHeadVsn = data.copyOfRange(24, 28),
                retAddr = u32(data, 28),
                runAddr = u32(data, 32),
                bootCpu = u32(data, 36),
                platform = rawString(data, 40, 8),
            )
        }
    }
}

// ------------------------------------------------------------------ U-Boot 头

/** U-Boot（u-boot-efex / Boot1）头：基础头 + 数据头，work_mode 字段用于把它切到 USB 烧录模式 */
class UBootHeader(
    val jumpInstruction: Long,
    val magic: String,
    val checkSum: Long,
    val alignSize: Long,
    val length: Long,
    val ubootLength: Long,
    val version: String,
    val platform: String,
    val runAddr: Long,
    val workMode: Long,
    val storageType: Long,
    val secureMode: Long,
) {
    companion object {
        const val MAGIC = "uboot"

        /** WORK_MODE_USB_PRODUCT：让 U-Boot 以 USB 烧录（FES/EFEX）模式启动 */
        const val WORK_MODE_USB_PRODUCT = 0x10

        /** 基础头 struct spare_boot_head_t */
        const val BASE_HEADER_SIZE = 48

        /** 完整头（基础头 + 数据头）长度 */
        const val SIZE = 1296

        private const val OFF_MAGIC = 4
        private const val OFF_CHECK_SUM = 12
        private const val OFF_ALIGN_SIZE = 16
        private const val OFF_LENGTH = 20
        private const val OFF_UBOOT_LENGTH = 24
        private const val OFF_VERSION = 28
        private const val OFF_PLATFORM = 36
        private const val OFF_RUN_ADDR = 44

        // 数据头 struct spare_boot_data_head（接在基础头后面）
        private const val OFF_WORK_MODE = 224
        private const val OFF_STORAGE_TYPE = 228
        private const val OFF_SECURE_MODE = 1286

        /** 数据不足以容纳完整头（1296 字节）时返回 null */
        fun parse(data: ByteArray): UBootHeader? {
            if (data.size < SIZE) return null
            return UBootHeader(
                jumpInstruction = u32(data, 0),
                magic = rawString(data, OFF_MAGIC, 8),
                checkSum = u32(data, OFF_CHECK_SUM),
                alignSize = u32(data, OFF_ALIGN_SIZE),
                length = u32(data, OFF_LENGTH),
                ubootLength = u32(data, OFF_UBOOT_LENGTH),
                version = rawString(data, OFF_VERSION, 8),
                platform = rawString(data, OFF_PLATFORM, 8),
                runAddr = u32(data, OFF_RUN_ADDR),
                workMode = u32(data, OFF_WORK_MODE),
                storageType = u32(data, OFF_STORAGE_TYPE),
                secureMode = data[OFF_SECURE_MODE].toLong() and 0xff,
            )
        }

        /** 把 [workMode] 写回 U-Boot 镜像的数据头；长度不足抛 [FirmwareFormatException] */
        fun setWorkMode(data: ByteArray, workMode: Int) {
            if (data.size < SIZE) throw FirmwareFormatException("U-Boot 头太短，无法写入 work_mode")
            le32(data, OFF_WORK_MODE, workMode.toLong() and 0xffffffffL)
        }

        /** 头里标记的安全启动模式；头太短时返回 null */
        fun secureMode(data: ByteArray): Long? {
            if (data.size < SIZE) return null
            return data[OFF_SECURE_MODE].toLong() and 0xff
        }
    }
}

// ------------------------------------------------------------------ DRAM 参数邮箱

/** fes1 回报 DRAM 初始化结果用的邮箱：dram_init_flag(0=进行中 1=失败 其他=成功) + dram_update_flag + 32 个参数 */
class DramParamInfo(
    val dramInitFlag: Long,
    val dramUpdateFlag: Long,
    val dramPara: LongArray,
) {
    fun serialize(): ByteArray {
        val out = ByteArray(SIZE)
        le32(out, 0, dramInitFlag)
        le32(out, 4, dramUpdateFlag)
        for (i in dramPara.indices) le32(out, 8 + i * 4, dramPara[i])
        return out
    }

    companion object {
        const val SIZE = 136
        private const val PARA_COUNT = 32

        /** 全零：下载 fes1 之前先把邮箱清掉 */
        fun createEmpty(): ByteArray = ByteArray(SIZE)

        /** 长度不足返回 null */
        fun parse(data: ByteArray): DramParamInfo? {
            if (data.size < SIZE) return null
            val para = LongArray(PARA_COUNT) { u32(data, 8 + it * 4) }
            return DramParamInfo(u32(data, 0), u32(data, 4), para)
        }
    }
}

// ------------------------------------------------------------------ sunxi_mbr.fex 分区表

/** sunxi_mbr 里的一条分区：起始扇区与长度都以 512 字节扇区为单位 */
class SunxiMbrPartition(
    val name: String,
    val className: String,
    val addrLo: Long,
    val addrHi: Long,
    val lenLo: Long,
    val lenHi: Long,
    val userType: Long,
    val keydata: Long,
    val ro: Long,
) {
    /** 起始扇区号（64 位拼接） */
    val address: Long get() = addrLo or (addrHi shl 32)

    /** 长度，单位扇区 */
    val length: Long get() = lenLo or (lenHi shl 32)

    val readonly: Boolean get() = ro != 0L
}

/** 全志私有分区表（magic "softw411"，16KB） */
class SunxiMbr(
    val crc32: Long,
    val version: Long,
    val magic: String,
    val copy: Long,
    val index: Long,
    val partCount: Int,
    val stamp: Long,
    /** 仅包含 part_count 范围内的分区，按表内顺序 */
    val partitions: List<SunxiMbrPartition>,
) {
    companion object {
        const val MAGIC = "softw411"
        const val VERSION = 0x00000200L
        const val SIZE = 16 * 1024
        const val MAX_PARTITIONS = 120

        /** 分区条目固定 128 字节：addrhi/addrlo/lenhi/lenlo, classname[16], name[16], user_type, keydata, ro, reserved[68] */
        const val PARTITION_ENTRY_SIZE = 128

        /** 固定部分的长度：32 字节头 + 120 条分区 */
        private const val RAW_SIZE = 32 + MAX_PARTITIONS * PARTITION_ENTRY_SIZE

        /** 长度足够放下整张表且 magic 正确；不校验 CRC（与 OpenixCLI 一致） */
        fun isValid(data: ByteArray): Boolean =
            data.size >= RAW_SIZE && rawString(data, 8, 8) == MAGIC

        /** 解析失败返回 null */
        fun parse(data: ByteArray): SunxiMbr? {
            if (data.size < SIZE) return null
            val magic = rawString(data, 8, 8)
            if (magic != MAGIC) return null
            val partCount = u32(data, 24)
            if (partCount > MAX_PARTITIONS) return null
            val partitions = ArrayList<SunxiMbrPartition>(partCount.toInt())
            for (i in 0 until partCount.toInt()) {
                val base = 32 + i * PARTITION_ENTRY_SIZE
                partitions += SunxiMbrPartition(
                    addrHi = u32(data, base),
                    addrLo = u32(data, base + 4),
                    lenHi = u32(data, base + 8),
                    lenLo = u32(data, base + 12),
                    className = rawString(data, base + 16, 16),
                    name = rawString(data, base + 32, 16),
                    userType = u32(data, base + 48),
                    keydata = u32(data, base + 52),
                    ro = u32(data, base + 56),
                )
            }
            return SunxiMbr(
                crc32 = u32(data, 0),
                version = u32(data, 4),
                magic = magic,
                copy = u32(data, 16),
                index = u32(data, 20),
                partCount = partCount.toInt(),
                stamp = u32(data, 28),
                partitions = partitions,
            )
        }
    }
}

// ------------------------------------------------------------------ sys_partition.fex

/** sys_partition.fex 里一个 [partition] 段 */
class PartitionConfig(
    val name: String,
    /** 分区大小（字节），未给出为 0 */
    val size: Long,
    /** 要下载的镜像文件名；为空表示该分区不下载 */
    val downloadfile: String,
    val userType: Long,
    val keydata: Long,
    val encrypt: Long,
    val verify: Long,
    val ro: Long,
)

/** INI 风格的 sys_partition.fex 解析结果 */
class SysPartitionConfig(val partitions: List<PartitionConfig>) {
    fun find(name: String): PartitionConfig? = partitions.firstOrNull { it.name == name }

    companion object {
        /** 按 OpenixCLI config/partition.rs 的规则解析（`;` / `//` 注释，key = value，数值支持 0x 前缀） */
        fun parse(data: ByteArray): SysPartitionConfig {
            val text = fullText(data)
            val partitions = mutableListOf<PartitionConfig>()
            var inPartitionSection = false
            var name = ""
            var size = 0L
            var downloadfile = ""
            var userType = 0L
            var keydata = 0L
            var encrypt = 0L
            var verify = 0L
            var ro = 0L

            fun flush() {
                if (inPartitionSection && name.isNotEmpty()) {
                    partitions += PartitionConfig(name, size, downloadfile, userType, keydata, encrypt, verify, ro)
                }
                name = ""
                size = 0L
                downloadfile = ""
                userType = 0L
                keydata = 0L
                encrypt = 0L
                verify = 0L
                ro = 0L
            }

            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith(';') || line.startsWith("//")) continue

                if (line == "[partition_start]") {
                    inPartitionSection = true
                    continue
                }
                if (line == "[partition]") {
                    flush()
                    inPartitionSection = true
                    continue
                }
                if (line.startsWith('[') && line.endsWith(']')) {
                    if (line != "[partition]" && line != "[partition_start]" && line != "[mbr]") {
                        if (inPartitionSection) flush()
                        inPartitionSection = false
                    }
                    continue
                }
                if (!inPartitionSection) continue

                val eq = line.indexOf('=')
                if (eq < 0) continue
                val key = line.substring(0, eq).trim()
                var value = line.substring(eq + 1).trim()
                value = value.trim('"')
                when (key) {
                    "name" -> name = value
                    "size" -> size = parseNumber(value)
                    "downloadfile" -> downloadfile = value
                    "user_type" -> userType = parseNumber(value)
                    "keydata" -> keydata = if (value != "0") 1L else 0L
                    "encrypt" -> encrypt = if (value != "0") 1L else 0L
                    "verify" -> verify = if (value != "0") 1L else 0L
                    "ro" -> ro = if (value != "0") 1L else 0L
                }
            }
            flush()
            return SysPartitionConfig(partitions)
        }

        /** 0x 前缀按十六进制，否则十进制；解析不了记 0 */
        private fun parseNumber(value: String): Long = try {
            if (value.startsWith("0x") || value.startsWith("0X")) java.lang.Long.parseUnsignedLong(value.substring(2), 16)
            else java.lang.Long.parseUnsignedLong(value)
        } catch (e: NumberFormatException) {
            0L
        }
    }
}

// ------------------------------------------------------------------ Android sparse 镜像

object SparseFormat {
    const val HEADER_MAGIC = 0xed26ff3aL
    const val HEADER_MAJOR_VER = 1
    const val CHUNK_TYPE_RAW = 0xcac1
    const val CHUNK_TYPE_FILL = 0xcac2
    const val CHUNK_TYPE_DONT_CARE = 0xcac3
    const val CHUNK_TYPE_CRC32 = 0xcac4

    const val HEADER_SIZE = 28
    const val CHUNK_HEADER_SIZE = 12
    const val SECTOR_SIZE = 512L
    const val MIN_DOWNLOAD_SIZE = 8 * 1024
    const val ALIGNMENT_SIZE = 4 * 1024
    const val MAX_FILL_COUNT = 4096L

    /** 镜像头的字段视图 */
    class Header(
        val magic: Long,
        val majorVersion: Int,
        val minorVersion: Int,
        val fileHeaderSize: Int,
        val chunkHeaderSize: Int,
        val blockSize: Long,
        val totalBlocks: Long,
        val totalChunks: Long,
        val imageChecksum: Long,
    ) {
        val isValid: Boolean
            get() = magic == HEADER_MAGIC &&
                majorVersion == HEADER_MAJOR_VER &&
                fileHeaderSize == HEADER_SIZE &&
                chunkHeaderSize == CHUNK_HEADER_SIZE &&
                blockSize != 0L &&
                blockSize % SECTOR_SIZE == 0L
    }

    /** 前 [HEADER_SIZE] 字节是否像一个合法的 sparse 头 */
    fun isSparseFormat(data: ByteArray): Boolean = parseHeader(data)?.isValid == true

    fun parseHeader(data: ByteArray): Header? {
        if (data.size < HEADER_SIZE) return null
        return Header(
            magic = u32(data, 0),
            majorVersion = u16(data, 4),
            minorVersion = u16(data, 6),
            fileHeaderSize = u16(data, 8),
            chunkHeaderSize = u16(data, 10),
            blockSize = u32(data, 12),
            totalBlocks = u32(data, 16),
            totalChunks = u32(data, 20),
            imageChecksum = u32(data, 24),
        )
    }

    /** 按 add_sum 规则计算校验：小端 u32 逐字累加，末尾不足 4 字节按 0 补齐；32 位回绕 */
    fun addSum(data: ByteArray, offset: Int, length: Int, initial: Long): Long {
        var sum = initial
        var pos = offset
        val alignedEnd = offset + (length and 0x3.inv())
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        while (pos < alignedEnd) {
            sum += buf.getInt(pos).toLong() and 0xffffffffL
            pos += 4
        }
        val tail = ByteArray(4)
        System.arraycopy(data, alignedEnd, tail, 0, length and 0x3)
        sum += u32(tail, 0)
        return sum and 0xffffffffL
    }
}
