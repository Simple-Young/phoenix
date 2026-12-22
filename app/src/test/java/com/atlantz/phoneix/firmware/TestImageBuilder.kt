package com.atlantz.phoneix.firmware

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random

/**
 * 测试夹具：构造 IMAGEWTY 镜像及其内部的各种小格式
 * （镜像布局见 FirmwarePacker，MBR / sparse 见 ConfigFormats，dlinfo 见 DownloadInfo）。
 */
object TestImageBuilder {
    class Entry(val maintype: String, val subtype: String, val filename: String, val data: ByteArray)

    class DlEntry(
        val name: String,
        val address: Long,
        val length: Long,
        val packet: String,
        val verify: String = "",
        val hasVerify: Int = if (verify.isEmpty()) 0 else 1,
    )

    fun le(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value shr 8).toByte()
        bytes[offset + 2] = (value shr 16).toByte()
        bytes[offset + 3] = (value shr 24).toByte()
    }

    fun u32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    fun u16(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    fun put(bytes: ByteArray, offset: Int, text: String, length: Int) {
        val raw = text.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(raw, 0, bytes, offset, minOf(raw.size, length))
    }

    /** 设备侧 add_sum：小端 u32 逐字累加，末尾不足 4 字节按 0 补齐 */
    fun addSum(data: ByteArray): Long {
        var sum = 0L
        var i = 0
        while (i + 4 <= data.size) {
            sum += u32(data, i)
            i += 4
        }
        if (i < data.size) {
            val tail = ByteArray(4)
            System.arraycopy(data, i, tail, 0, data.size - i)
            sum += u32(tail, 0)
        }
        return sum and 0xffffffffL
    }

    /** 构造一个 IMAGEWTY 镜像：镜像头 + 文件头表 + 数据（512 字节对齐） */
    fun image(v3: Boolean = true, entries: List<Entry>, headerVersion: Long = if (v3) 0x0300 else 0x0100): ByteArray {
        val tableEnd = (entries.size + 1) * 1024
        var dataEnd = tableEnd
        val offsets = entries.map { e ->
            val at = dataEnd
            dataEnd += (e.data.size + 511) / 512 * 512
            at
        }
        val image = ByteArray(dataEnd)

        put(image, 0, "IMAGEWTY", 8)
        le(image, 8, headerVersion)
        le(image, 12, if (v3) 0x60 else 0x50)
        le(image, 16, 0x04d00000L)
        le(image, 20, 0x100234L)
        val base = if (v3) 4 else 0 // v3 的 image_size 占 lo/hi 两个 u32，比 v1 多 4 字节，后面的字段整体后移
        le(image, 24, image.size.toLong())
        le(image, 28 + base, 0x400L) // align
        le(image, 32 + base, 0x1234L) // pid
        le(image, 36 + base, 0x8743L) // vid
        le(image, 40 + base, 0x100L) // hardware id
        le(image, 44 + base, 0x100L) // firmware id
        le(image, 48 + base, 1L) // file attr
        le(image, 52 + base, 0x400L) // file size
        le(image, 56 + base, entries.size.toLong()) // file count

        entries.forEachIndexed { i, e ->
            val h = 1024 * (i + 1)
            le(image, h, 256L)
            le(image, h + 4, 1024L)
            put(image, h + 8, e.maintype, 8)
            put(image, h + 16, e.subtype, 16)
            if (v3) {
                put(image, h + 36, e.filename, 256)
                le(image, h + 292, e.data.size.toLong())
                le(image, h + 300, e.data.size.toLong())
                le(image, h + 308, offsets[i].toLong())
            } else {
                le(image, h + 36, e.data.size.toLong())
                le(image, h + 40, e.data.size.toLong())
                le(image, h + 44, offsets[i].toLong())
                put(image, h + 52, e.filename, 256)
            }
            System.arraycopy(e.data, 0, image, offsets[i], e.data.size)
        }
        return image
    }

    fun <T> withTempFile(bytes: ByteArray, block: (File) -> T): T {
        val file = File.createTempFile("phoneix-test", ".img")
        try {
            file.writeBytes(bytes)
            return block(file)
        } finally {
            file.delete()
        }
    }

    /** 写入临时文件、打开成 [FirmwarePacker]，用完关闭并删除 */
    fun <T> withPacker(bytes: ByteArray, block: (FirmwarePacker) -> T): T = withTempFile(bytes) { file ->
        FirmwarePacker.open(FileInputStreamSource(file)).use(block)
    }

    /** 与 "xxx.img" 对应的镜像条目 subtype */
    fun subtypeOf(filename: String): String = (filename.uppercase().replace('.', '_') + "0000000000").substring(0, 16)

    /** 一张合法的 sunxi_mbr：32 字节头 + 128 字节分区条目，补齐到 16KB；地址与长度单位为扇区 */
    fun mbr(vararg partitions: Triple<String, Long, Long>): ByteArray {
        val data = ByteArray(SunxiMbr.SIZE)
        put(data, 8, SunxiMbr.MAGIC, 8)
        le(data, 4, SunxiMbr.VERSION)
        le(data, 24, partitions.size.toLong())
        partitions.forEachIndexed { i, (name, addr, len) ->
            val base = 32 + i * SunxiMbr.PARTITION_ENTRY_SIZE
            le(data, base, addr ushr 32)
            le(data, base + 4, addr and 0xffffffffL)
            le(data, base + 8, len ushr 32)
            le(data, base + 12, len and 0xffffffffL)
            put(data, base + 16, "DISK", 16)
            put(data, base + 32, name, 16)
            le(data, base + 48, 0x8000L)
        }
        return data
    }

    /** dlinfo.fex：32 字节头 + 72 字节条目，64 位值高字在前 */
    fun dlinfo(entries: List<DlEntry>): ByteArray {
        val data = ByteArray(DownloadInfo.HEADER_SIZE + entries.size * DownloadInfo.ENTRY_SIZE)
        le(data, 0, 0xdeadbeefL)
        le(data, 4, 0x200L)
        put(data, 8, DownloadInfo.MAGIC, 8)
        le(data, 16, entries.size.toLong())
        entries.forEachIndexed { i, e ->
            val b = DownloadInfo.HEADER_SIZE + i * DownloadInfo.ENTRY_SIZE
            put(data, b, e.name, 16)
            le(data, b + 16, e.address ushr 32)
            le(data, b + 20, e.address and 0xffffffffL)
            le(data, b + 24, e.length ushr 32)
            le(data, b + 28, e.length and 0xffffffffL)
            put(data, b + 32, e.packet, 16)
            put(data, b + 48, e.verify, 16)
            le(data, b + 64, 0L)
            le(data, b + 68, e.hasVerify.toLong())
        }
        return data
    }

    /** Vxxx.fex 校验文件：4 字节小端 add_sum */
    fun verifyFile(sum: Long) = ByteArray(4).also { le(it, 0, sum) }

    /** fes1.fex：eGON.BT0 头 + 填充 */
    fun fes1(runAddr: Long, retAddr: Long, size: Int = 0x2000, seed: Long = 1): ByteArray {
        val data = random(size, seed)
        put(data, 4, Boot0Header.MAGIC, 8)
        le(data, 16, size.toLong())
        le(data, 28, retAddr)
        le(data, 32, runAddr)
        put(data, 40, "sun20iw1", 8)
        return data
    }

    /** u-boot.fex：基础头 + 数据头 + 填充 */
    fun uboot(runAddr: Long, size: Int = 0x8000, workMode: Int = 0, secureMode: Int = 0, seed: Long = 2): ByteArray {
        require(size >= UBootHeader.SIZE)
        val data = random(size, seed)
        data.fill(0, 4, 12)
        put(data, 4, UBootHeader.MAGIC, 8)
        le(data, 20, size.toLong())
        le(data, 44, runAddr)
        le(data, 224, workMode.toLong())
        le(data, 228, 3L)
        data[1286] = secureMode.toByte()
        return data
    }

    fun random(size: Int, seed: Long) = ByteArray(size).also { Random(seed).nextBytes(it) }

    class SparseChunk(val type: Int, val blocks: Long, val payload: ByteArray = ByteArray(0), val value: Long = 0)

    /**
     * 构造 Android sparse 镜像。[SparseChunk.value] 是 FILL 块的填充值（按块展开），
     * CRC32 块只带 4 字节 [SparseChunk.value]。
     */
    fun sparse(blockSize: Int, chunks: List<SparseChunk>): ByteArray {
        val totalBlocks = chunks.sumOf { it.blocks }
        val out = ByteArrayOutputStream()
        val header = ByteArray(SparseFormat.HEADER_SIZE)
        le(header, 0, SparseFormat.HEADER_MAGIC)
        header[4] = SparseFormat.HEADER_MAJOR_VER.toByte()
        header[8] = SparseFormat.HEADER_SIZE.toByte()
        header[10] = SparseFormat.CHUNK_HEADER_SIZE.toByte()
        le(header, 12, blockSize.toLong())
        le(header, 16, totalBlocks)
        le(header, 20, chunks.size.toLong())
        out.write(header)
        for (chunk in chunks) {
            val extra = when (chunk.type) {
                SparseFormat.CHUNK_TYPE_RAW -> (chunk.blocks * blockSize).toInt().also { require(chunk.payload.size == it) }
                SparseFormat.CHUNK_TYPE_FILL, SparseFormat.CHUNK_TYPE_CRC32 -> 4
                else -> 0
            }
            val h = ByteArray(SparseFormat.CHUNK_HEADER_SIZE)
            h[0] = (chunk.type and 0xff).toByte()
            h[1] = (chunk.type shr 8).toByte()
            le(h, 4, chunk.blocks)
            le(h, 8, (SparseFormat.CHUNK_HEADER_SIZE + extra).toLong())
            out.write(h)
            when (chunk.type) {
                SparseFormat.CHUNK_TYPE_RAW -> out.write(chunk.payload)
                SparseFormat.CHUNK_TYPE_FILL, SparseFormat.CHUNK_TYPE_CRC32 -> out.write(ByteArray(4).also { le(it, 0, chunk.value) })
            }
        }
        return out.toByteArray()
    }

    /** sparse 镜像展开后的内容（DONT_CARE 展开为 0） */
    fun expandSparse(blockSize: Int, chunks: List<SparseChunk>): ByteArray {
        val out = ByteArrayOutputStream()
        for (chunk in chunks) {
            when (chunk.type) {
                SparseFormat.CHUNK_TYPE_RAW -> out.write(chunk.payload)
                SparseFormat.CHUNK_TYPE_FILL -> {
                    val block = ByteArray(blockSize)
                    var i = 0
                    while (i < blockSize) {
                        le(block, i, chunk.value)
                        i += 4
                    }
                    repeat(chunk.blocks.toInt()) { out.write(block) }
                }
                SparseFormat.CHUNK_TYPE_DONT_CARE -> out.write(ByteArray((chunk.blocks * blockSize).toInt()))
            }
        }
        return out.toByteArray()
    }
}
