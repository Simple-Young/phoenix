package com.atlantz.phoneix.firmware

import com.atlantz.phoneix.firmware.TestImageBuilder.Entry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadInfoTest {
    private val entries = listOf(
        TestImageBuilder.DlEntry("env", 32, 8, "ENV_FEX000000000", "VENV_FEX00000000"),
        TestImageBuilder.DlEntry("rv-lpsram", 0x1_0000_0800L, 4000, "RTOS_RISCV_FEX00"),
        TestImageBuilder.DlEntry("UDISK", 25800, 0x1_0000_0000L, "DATA_UDISK_FEX00", "VDATA_UDISK_FEX0"),
    )

    @Test
    fun parsesHeaderAndEntries() {
        val data = TestImageBuilder.dlinfo(entries)
        assertEquals(32 + 3 * 72, data.size)
        val info = DownloadInfo.parse(data)
        assertNotNull(info)
        info!!
        assertEquals(0xdeadbeefL, info.crc32)
        assertEquals(0x200L, info.version)
        assertEquals(3, info.entries.size)

        assertEquals(listOf("env", "rv-lpsram", "UDISK"), info.entries.map { it.partitionName })
        assertEquals(listOf("ENV_FEX000000000", "RTOS_RISCV_FEX00", "DATA_UDISK_FEX00"), info.entries.map { it.packetSubtype })
        assertEquals(listOf("VENV_FEX00000000", "", "VDATA_UDISK_FEX0"), info.entries.map { it.verifySubtype })
        assertEquals(listOf(1L, 0L, 1L), info.entries.map { it.hasVerify })
        assertEquals(listOf(0L, 0L, 0L), info.entries.map { it.verify })

        assertEquals(32L, info.entries[0].address)
        assertEquals(8L, info.entries[0].length)
        // 64 位值高字在前
        assertEquals(0x1_0000_0800L, info.entries[1].address)
        assertEquals(4000L, info.entries[1].length)
        assertEquals(25800L, info.entries[2].address)
        assertEquals(0x1_0000_0000L, info.entries[2].length)
    }

    @Test
    fun rejectsDataThatIsNotDlinfo() {
        assertNull(DownloadInfo.parse(ByteArray(0)))
        assertNull(DownloadInfo.parse(ByteArray(31)))
        // magic 不对
        assertNull(DownloadInfo.parse(ByteArray(64)))
        val valid = TestImageBuilder.dlinfo(entries)
        // 条目数超出数据长度
        val tooMany = valid.copyOf().also { TestImageBuilder.le(it, 16, 100) }
        assertNull(DownloadInfo.parse(tooMany))
        val absurd = valid.copyOf().also { TestImageBuilder.le(it, 16, 0xffffffffL) }
        assertNull(DownloadInfo.parse(absurd))
        // 空清单是合法的
        assertEquals(0, DownloadInfo.parse(TestImageBuilder.dlinfo(emptyList()))!!.entries.size)
    }

    @Test
    fun verifyFileIsALittleEndianAddSum() {
        assertArrayEquals(byteArrayOf(0xad.toByte(), 0x08.toByte(), 0x30.toByte(), 0x21.toByte()), TestImageBuilder.verifyFile(0x213008adL))
        assertEquals(0x213008adL, DownloadInfo.parseChecksum(byteArrayOf(0xad.toByte(), 0x08.toByte(), 0x30.toByte(), 0x21.toByte())))
        // 条目是按 512 字节对齐存放的，后面是填充
        assertEquals(0x213008adL, DownloadInfo.parseChecksum(byteArrayOf(0xad.toByte(), 0x08.toByte(), 0x30.toByte(), 0x21.toByte(), 0, 0, 0, 0)))
        assertNull(DownloadInfo.parseChecksum(byteArrayOf(0xad.toByte(), 0x08.toByte(), 0x30.toByte())))
        assertNull(DownloadInfo.parseChecksum(ByteArray(0)))
    }

    @Test
    fun dlinfoIsFoundByItsMaintypeAndSubtypeInsideAnImage() {
        val data = TestImageBuilder.dlinfo(entries)
        val image = TestImageBuilder.image(
            entries = listOf(
                Entry("COMMON  ", "SYS_CONFIG100000", "sys_config.fex", "; x".toByteArray()),
                Entry("12345678", "1234567890DLINFO", "dlinfo.fex", data),
            ),
        )
        TestImageBuilder.withPacker(image) { packer ->
            val file = packer.find(DownloadInfo.MAINTYPE, DownloadInfo.SUBTYPE)
            assertNotNull(file)
            assertEquals("dlinfo.fex", file!!.filename)
            assertEquals(3, DownloadInfo.parse(packer.readFully(file))!!.entries.size)
        }
    }
}
