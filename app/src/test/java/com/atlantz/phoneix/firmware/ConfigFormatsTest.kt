package com.atlantz.phoneix.firmware

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigFormatsTest {
    private fun le32(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value shr 8).toByte()
        bytes[offset + 2] = (value shr 16).toByte()
        bytes[offset + 3] = (value shr 24).toByte()
    }

    private fun put(bytes: ByteArray, offset: Int, text: String) {
        val raw = text.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(raw, 0, bytes, offset, raw.size)
    }

    @Test
    fun boot0HeaderExposesRetAndRunAddresses() {
        val data = ByteArray(48)
        put(data, 4, "eGON.BT0")
        put(data, 40, "sun20iw1")
        le32(data, 16, 0x1234L)
        le32(data, 28, 0x00047000L)
        le32(data, 32, 0x00020000L)
        val head = Boot0Header.parse(data)!!
        assertEquals("eGON.BT0", head.magic)
        assertEquals(0x47000L, head.retAddr)
        assertEquals(0x20000L, head.runAddr)
        assertEquals(0x1234L, head.length)
        assertEquals("sun20iw1", head.platform)
        assertNull(Boot0Header.parse(data.copyOf(47)))
    }

    @Test
    fun ubootHeaderParsesAndPatchesWorkModeAtTheReferenceOffsets() {
        val data = ByteArray(UBootHeader.SIZE)
        put(data, 4, "uboot")
        le32(data, 44, 0x42000000L)
        le32(data, 224, 0x8L) // work_mode
        le32(data, 228, 0x1L) // storage_type
        data[1286] = 3 // secure_mode

        val head = UBootHeader.parse(data)!!
        assertEquals("uboot", head.magic)
        assertEquals(0x42000000L, head.runAddr)
        assertEquals(8L, head.workMode)
        assertEquals(1L, head.storageType)
        assertEquals(3L, head.secureMode)
        assertEquals(3L, UBootHeader.secureMode(data))

        UBootHeader.setWorkMode(data, UBootHeader.WORK_MODE_USB_PRODUCT)
        assertEquals(0x10L, UBootHeader.parse(data)!!.workMode)
        assertEquals(0x10, data[224].toInt())
        assertEquals(0, data[225].toInt())

        assertNull(UBootHeader.parse(data.copyOf(1295)))
        assertNull(UBootHeader.secureMode(ByteArray(100)))
    }

    @Test
    fun dramParamInfoRoundTrips() {
        val empty = DramParamInfo.createEmpty()
        assertEquals(DramParamInfo.SIZE, empty.size)
        val parsedEmpty = DramParamInfo.parse(empty)!!
        assertEquals(0L, parsedEmpty.dramInitFlag)

        val info = DramParamInfo(2L, 1L, LongArray(32) { (it.toLong() * 0x11111111L) and 0xffffffffL })
        val bytes = info.serialize()
        assertEquals(136, bytes.size)
        val back = DramParamInfo.parse(bytes)!!
        assertEquals(2L, back.dramInitFlag)
        assertEquals(1L, back.dramUpdateFlag)
        assertArrayEquals(info.dramPara, back.dramPara)
        assertNull(DramParamInfo.parse(bytes.copyOf(135)))
    }

    /** 构造一张 sunxi_mbr：32 字节头 + 若干 128 字节分区条目，补齐到 16KB */
    private fun mbr(partitions: List<Triple<String, Long, Long>>, magic: String = "softw411", partCount: Int = partitions.size): ByteArray {
        val data = ByteArray(SunxiMbr.SIZE)
        put(data, 8, magic)
        le32(data, 4, SunxiMbr.VERSION)
        le32(data, 24, partCount.toLong())
        partitions.forEachIndexed { i, (name, addr, len) ->
            val base = 32 + i * SunxiMbr.PARTITION_ENTRY_SIZE
            le32(data, base + 4, addr and 0xffffffffL)
            le32(data, base, addr ushr 32)
            le32(data, base + 12, len and 0xffffffffL)
            le32(data, base + 8, len ushr 32)
            put(data, base + 16, "DISK")
            put(data, base + 32, name)
            le32(data, base + 48, 0x8000L)
        }
        return data
    }

    @Test
    fun sunxiMbrParsesPartitionsInTableOrder() {
        val data = mbr(listOf(Triple("boot", 0x4000L, 0x2000L), Triple("UDISK", 0x1_0000_8000L, 0x100L)))
        assertTrue(SunxiMbr.isValid(data))
        val mbr = SunxiMbr.parse(data)!!
        assertEquals(2, mbr.partCount)
        assertEquals("softw411", mbr.magic)
        assertEquals(0x4000L, mbr.partitions[0].address)
        assertEquals(0x2000L, mbr.partitions[0].length)
        assertEquals("boot", mbr.partitions[0].name)
        assertEquals("DISK", mbr.partitions[0].className)
        assertEquals(0x8000L, mbr.partitions[0].userType)
        assertEquals(0x1_0000_8000L, mbr.partitions[1].address)
        assertFalse(mbr.partitions[0].readonly)
    }

    @Test
    fun sunxiMbrRejectsBadMagicShortDataAndOverflowingCounts() {
        assertFalse(SunxiMbr.isValid(ByteArray(100)))
        assertFalse(SunxiMbr.isValid(mbr(emptyList(), magic = "softw41x")))
        assertNull(SunxiMbr.parse(mbr(emptyList(), magic = "nope")))
        assertNull(SunxiMbr.parse(mbr(emptyList()).copyOf(16383)))
        assertNull(SunxiMbr.parse(mbr(emptyList(), partCount = 121)))
        // 整表放得下、magic 正确但不足 16KB：isValid 为真，parse 为假
        val almost = mbr(emptyList()).copyOf(15392)
        assertTrue(SunxiMbr.isValid(almost))
        assertNull(SunxiMbr.parse(almost))
    }

    @Test
    fun sysPartitionParsesSectionsCommentsAndNumbers() {
        val text = """
            ;partition table
            [partition_start]
            [partition]
            name        = boot
            size        = 0x8000000
            downloadfile = "boot.fex"
            user_type   = 0x8000
            keydata     = 1
            ;comment
            [partition]
            name = UDISK
            size = 40960
            downloadfile = data_udisk.fex
            // another comment
            [partition]
            name = empty
            downloadfile =
            [mbr]
            mbr_size = 16384
        """.trimIndent().toByteArray()
        val config = SysPartitionConfig.parse(text)
        assertEquals(listOf("boot", "UDISK", "empty"), config.partitions.map { it.name })
        val boot = config.find("boot")!!
        assertEquals(0x8000000L, boot.size)
        assertEquals("boot.fex", boot.downloadfile)
        assertEquals(0x8000L, boot.userType)
        assertEquals(1L, boot.keydata)
        assertEquals(0L, boot.ro)
        assertEquals(40960L, config.find("UDISK")!!.size)
        assertEquals("", config.find("empty")!!.downloadfile)
        assertNull(config.find("nope"))
    }

    @Test
    fun sysPartitionToleratesGarbage() {
        val config = SysPartitionConfig.parse(byteArrayOf(0, 0xff.toByte(), 0xfe.toByte(), 0x00))
        assertTrue(config.partitions.isEmpty())
    }

    @Test
    fun sparseHeaderIsDetectedByMagicVersionAndSizes() {
        val header = ByteArray(28)
        le32(header, 0, SparseFormat.HEADER_MAGIC)
        header[4] = 1
        header[8] = 28
        header[10] = 12
        le32(header, 12, 4096)
        le32(header, 16, 1024)
        le32(header, 20, 7)
        assertTrue(SparseFormat.isSparseFormat(header))
        val parsed = SparseFormat.parseHeader(header)!!
        assertEquals(4096L, parsed.blockSize)
        assertEquals(7L, parsed.totalChunks)
        assertEquals(1024L, parsed.totalBlocks)

        assertFalse(SparseFormat.isSparseFormat(header.copyOf(27)))
        assertFalse(SparseFormat.isSparseFormat(ByteArray(28)))
        val bad = header.copyOf().also { le32(it, 12, 1000) } // 块大小必须是 512 的倍数
        assertFalse(SparseFormat.isSparseFormat(bad))
        val zero = header.copyOf().also { le32(it, 12, 0) }
        assertFalse(SparseFormat.isSparseFormat(zero))
    }

    @Test
    fun addSumMatchesWordWiseLittleEndianAddition() {
        assertEquals(0L, SparseFormat.addSum(ByteArray(0), 0, 0, 0))
        // 01 02 03 04 → 0x04030201
        assertEquals(0x04030201L, SparseFormat.addSum(byteArrayOf(1, 2, 3, 4), 0, 4, 0))
        // 尾部 3 字节按 0 补齐 → 03 02 01 00 → 0x00030201
        assertEquals(0x00030201L, SparseFormat.addSum(byteArrayOf(1, 2, 3), 0, 3, 0))
        // 32 位回绕：0xffffffff + 2 = 1
        val data = ByteArray(4).also { le32(it, 0, 0xffffffffL) }
        assertEquals(1L, SparseFormat.addSum(data, 0, 4, 2))
        // 跨多块累加并支持 offset：只取第二个字（=2），再加初值 3
        val two = ByteArray(16).also { le32(it, 0, 1); le32(it, 4, 2); le32(it, 8, 3); le32(it, 12, 4) }
        assertEquals(5L, SparseFormat.addSum(two, 4, 4, 3))
        assertEquals(10L, SparseFormat.addSum(two, 0, 16, 0))
        // 前两个字（1+2）再加初值 3
        assertEquals(6L, SparseFormat.addSum(two, 0, 8, 3))
    }
}
