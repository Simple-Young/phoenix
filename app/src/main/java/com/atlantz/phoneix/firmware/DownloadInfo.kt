package com.atlantz.phoneix.firmware

/**
 * dlinfo.fex：打包工具生成的下载清单（magic "softw411"，版本 0x200）。
 *
 * 镜像条目为 12345678/1234567890DLINFO。它是"分区 → 下载哪个条目 → 用哪个校验文件"的权威来源；
 * 新一些的 RTOS 固件里 sys_partition.fex 只是过期模板，只有 dlinfo 与 MBR 对得上。
 *
 * 布局：32 字节头（crc32, version, magic[8], count, 3 个保留字）+ count 个 72 字节条目：
 * partname[16], addrhi, addrlo, lenhi, lenlo, pkt_name[16], verify_file[16], verify, has_verify。
 * 其中 addr/len 的单位是扇区，64 位值高字在前；verify 恒为 0，has_verify 为 1 表示 verify_file 有效。
 * 校验文件（Vxxx.fex）是 4 字节小端的 add_sum 值。
 */
class DownloadInfo(
    val crc32: Long,
    val version: Long,
    val entries: List<Entry>,
) {
    class Entry(
        val partitionName: String,
        val addrLo: Long,
        val addrHi: Long,
        val lenLo: Long,
        val lenHi: Long,
        /** 要下载的镜像条目的 subtype */
        val packetSubtype: String,
        /** 校验文件条目的 subtype；没有校验文件时为空 */
        val verifySubtype: String,
        val verify: Long,
        val hasVerify: Long,
    ) {
        /** 起始扇区（以 MBR 为准时此值仅作参考） */
        val address: Long get() = addrLo or (addrHi shl 32)

        /** 长度，单位扇区 */
        val length: Long get() = lenLo or (lenHi shl 32)
    }

    companion object {
        const val MAINTYPE = "12345678"
        const val SUBTYPE = "1234567890DLINFO"
        const val MAGIC = "softw411"
        const val HEADER_SIZE = 32
        const val ENTRY_SIZE = 72

        /** 不像 dlinfo 时返回 null */
        fun parse(data: ByteArray): DownloadInfo? {
            if (data.size < HEADER_SIZE) return null
            val magic = fixed(data, 8, 8)
            if (magic != MAGIC) return null
            val count = u32(data, 16)
            if (count > MAX_ENTRIES || data.size < HEADER_SIZE + count * ENTRY_SIZE) return null
            val entries = ArrayList<Entry>(count.toInt())
            for (i in 0 until count.toInt()) {
                val b = HEADER_SIZE + i * ENTRY_SIZE
                entries += Entry(
                    partitionName = fixed(data, b, 16),
                    // 64 位值按"高字在前"存放：@16/@24 是高 32 位，@20/@28 是低 32 位（与 R128 固件的 MBR 地址逐项核对过）
                    addrHi = u32(data, b + 16),
                    addrLo = u32(data, b + 20),
                    lenHi = u32(data, b + 24),
                    lenLo = u32(data, b + 28),
                    packetSubtype = fixed(data, b + 32, 16),
                    verifySubtype = fixed(data, b + 48, 16),
                    verify = u32(data, b + 64),
                    hasVerify = u32(data, b + 68),
                )
            }
            return DownloadInfo(crc32 = u32(data, 0), version = u32(data, 4), entries = entries)
        }

        /** 校验文件内容：4 字节小端 add_sum；长度不是 4 字节返回 null */
        fun parseChecksum(verifyFile: ByteArray): Long? =
            if (verifyFile.size >= 4) u32(verifyFile, 0) else null

        private const val MAX_ENTRIES = 4096L

        private fun u32(data: ByteArray, offset: Int): Long =
            (data[offset].toLong() and 0xff) or
                ((data[offset + 1].toLong() and 0xff) shl 8) or
                ((data[offset + 2].toLong() and 0xff) shl 16) or
                ((data[offset + 3].toLong() and 0xff) shl 24)

        private fun fixed(data: ByteArray, offset: Int, length: Int): String {
            val end = minOf(offset + length, data.size)
            var stop = end
            while (stop > offset && data[stop - 1] == 0.toByte()) stop--
            return String(data, offset, (stop - offset).coerceAtLeast(0), Charsets.ISO_8859_1)
        }
    }
}
