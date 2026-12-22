package com.atlantz.phoneix.firmware

import com.atlantz.phoneix.flash.IncrementalChecksum
import com.atlantz.phoneix.flash.PartitionPlanner
import com.atlantz.phoneix.firmware.TestImageBuilder.Entry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FirmwarePackerTest {
    private fun buildImage(v3: Boolean, entries: List<Entry>, headerVersion: Long = if (v3) 0x0300 else 0x0100): ByteArray =
        TestImageBuilder.image(v3, entries, headerVersion)

    private fun entries() = listOf(
        Entry("COMMON  ", "SYS_CONFIG100000", "sys_config.fex", "cfg".toByteArray()),
        Entry("FES     ", "FES_1-0000000000", "fes1.fex", ByteArray(48) { it.toByte() }),
        Entry("12345678", "UBOOT_0000000000", "u-boot.fex", ByteArray(1296) { (it * 3).toByte() }),
        Entry("12345678", "1234567890___MBR", "sunxi_mbr.fex", ByteArray(16 * 1024)),
        Entry("RFSFAT16", "SYSTEM_IMG000000", "system.img", "system-payload".toByteArray()),
        Entry("RFSFAT16", "ENV_FEX000000000", "env.fex", "env-a".toByteArray()),
        Entry("RFSFAT16", "ENV_FEX000000000", "env.fex", "env-b".toByteArray()),
    )

    private fun withTempFile(bytes: ByteArray, block: (File) -> Unit) = TestImageBuilder.withTempFile(bytes, block)

    private fun open(file: File): FirmwarePacker = FirmwarePacker.open(FileInputStreamSource(file))

    @Test
    fun parsesV1AndV3ImagesIdentically() {
        for (v3 in listOf(false, true)) {
            withTempFile(buildImage(v3, entries())) { file ->
                open(file).use { packer ->
                    assertEquals(if (v3) 0x300 else 0x100, packer.info.headerVersion)
                    assertEquals(entries().size, packer.info.numFiles)
                    assertEquals(7, packer.files.size)
                    assertEquals(0x1234L, packer.info.pid)
                    assertEquals(0x8743L, packer.info.vid)
                    assertEquals(0x100234L, packer.info.formatVersion)
                    assertEquals(48L, packer.findByName("fes")!!.originalLength)
                    assertEquals(1296L, packer.findByName("uboot")!!.originalLength)
                    assertEquals("RFSFAT16", packer.findByFilename("system.img")!!.maintype)
                }
            }
        }
    }

    @Test
    fun lookupsResolveByTypeSubtypeFilenameAndLogicalName() {
        withTempFile(buildImage(true, entries())) { file ->
            open(file).use { packer ->
                assertEquals("fes1.fex", packer.find("FES", "FES_1-0000000000")!!.filename)
                assertEquals("fes1.fex", packer.findByName("fes")!!.filename)
                assertEquals("sunxi_mbr.fex", packer.findByName("mbr")!!.filename)
                assertNull(packer.findByName("gpt"))
                assertEquals("system.img", packer.findBySubtype("SYSTEM_IMG000000")!!.filename)
                // 同名文件取第一个
                val env = packer.findByFilename("env.fex")!!
                assertEquals("env-a", String(packer.readFully(env)))
                assertEquals("COMMON", packer.findByName("sys_config")!!.maintype)
                assertEquals("uboot", ImageEntries.named("uboot")!!.name)
                assertNull(ImageEntries.named("nope"))
            }
        }
    }

    @Test
    fun subtypeIsBuiltFromFilenameAndTruncatedTo16() {
        withTempFile(buildImage(true, entries())) { file ->
            open(file).use { packer ->
                assertEquals("SYSTEM_IMG000000", packer.buildSubtypeByFilename("system.img"))
                assertEquals("BOOT_IMG00000000", packer.buildSubtypeByFilename("boot.img"))
                assertEquals("RECOVERY_IMG0000", packer.buildSubtypeByFilename("recovery.img"))
                assertEquals("DATA_UDISK_FEX00", packer.buildSubtypeByFilename("data_udisk.fex"))
            }
        }
    }

    @Test
    fun dataIsReadableInFullByRangeAndSequentially() {
        withTempFile(buildImage(true, entries())) { file ->
            open(file).use { packer ->
                val uboot = packer.findByName("uboot")!!
                val all = packer.readFully(uboot)
                assertEquals(1296, all.size)
                assertEquals(0x09060300L, ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN).int.toLong())
                assertArrayEquals(all.copyOfRange(100, 200), packer.readRange(uboot, 100, 100))

                val reader = packer.openReader(uboot)
                val buffer = ByteArray(500)
                val first = reader.read(buffer, 0, 500)
                assertEquals(500, first)
                assertArrayEquals(all.copyOfRange(0, 500), buffer.copyOf(500))
                assertEquals(500, reader.read(buffer, 0, 500))
                assertEquals(296, reader.read(buffer, 0, 500))
                assertEquals(-1, reader.read(buffer, 0, 500))
            }
        }
    }

    @Test
    fun rangeReadsOutsideTheEntryAreRejected() {
        withTempFile(buildImage(true, entries())) { file ->
            open(file).use { packer ->
                val system = packer.findByFilename("system.img")!!
                try {
                    packer.readRange(system, system.originalLength - 1, 10)
                    fail("expected rejection")
                } catch (e: FirmwareFormatException) {
                    assertTrue(e.message!!.contains("outside"))
                }
                try {
                    packer.readRange(system, -1, 1)
                    fail("expected rejection")
                } catch (e: FirmwareFormatException) {
                    // expected
                }
            }
        }
    }

    @Test
    fun rejectsNonImagewtyAndUnknownVersions() {
        withTempFile(ByteArray(4096)) { file ->
            try {
                open(file)
                fail("expected rejection")
            } catch (e: FirmwareFormatException) {
                assertEquals(FirmwarePacker.ENCRYPTED_MESSAGE, e.message)
            }
        }
        withTempFile(buildImage(true, entries(), headerVersion = 0x0400)) { file ->
            try {
                open(file)
                fail("expected rejection")
            } catch (e: FirmwareFormatException) {
                assertTrue(e.message!!.contains("0x400"))
            }
        }
        // 文件头表比文件本身还大
        val truncated = buildImage(true, entries()).copyOf(3000)
        withTempFile(truncated) { file ->
            try {
                open(file)
                fail("expected rejection")
            } catch (e: IOException) {
                // 读文件头时越界
            }
        }
    }

    @Test
    fun parsesTheRealR128SampleImage() {
        val path = System.getProperty("phoneix.testImage")
        assumeTrue("set -Pphoneix.testImage=<path> to run against a real image", path != null && File(path).exists())
        FirmwarePacker.open(FileInputStreamSource(File(path))).use { packer ->
            val info = packer.info
            assertEquals(0x300, info.headerVersion)
            assertEquals(96, info.headerSize)
            assertEquals(38, info.numFiles)
            assertEquals(0x1234L, info.pid)
            assertEquals(0x8743L, info.vid)
            assertEquals(0x100L, info.hardwareId)
            assertEquals(0x100L, info.firmwareId)
            assertEquals(0xb22400L, info.imageSize)
            assertEquals(0x400L, info.align)
            assertFalse(info.isEncrypted)

            val config = packer.files[1]
            assertEquals("COMMON", config.maintype)
            assertEquals("SYS_CONFIG_BIN00", config.subtype)
            assertEquals("config.fex", config.filename)
            assertEquals(0xe000L, config.offset)
            assertEquals(0x3000L, config.originalLength)

            val fes1 = packer.files[10]
            assertEquals("FES", fes1.maintype)
            assertEquals("FES_1-0000000000", fes1.subtype)
            assertEquals("fes1.fex", fes1.filename)
            assertEquals(0x6f400L, fes1.offset)
            assertEquals(0x59e0L, fes1.originalLength)
            val boot0 = Boot0Header.parse(packer.readFully(fes1))
            assertNotNull(boot0)
            assertEquals(Boot0Header.MAGIC, boot0!!.magic)
            println("fes1 run_addr=0x${boot0.runAddr.toString(16)} ret_addr=0x${boot0.retAddr.toString(16)} len=${boot0.length}")
            assertTrue(boot0.runAddr != 0L && boot0.retAddr != 0L)

            val mbrFile = packer.files[19]
            assertEquals("12345678", mbrFile.maintype)
            assertEquals("1234567890___MBR", mbrFile.subtype)
            assertEquals("sunxi_mbr_nor.fex", mbrFile.filename)
            assertEquals(0x17e400L, mbrFile.offset)
            assertEquals(0x4000L, mbrFile.originalLength)
            val mbrBytes = packer.readFully(mbrFile)
            assertTrue(SunxiMbr.isValid(mbrBytes))
            val mbr = SunxiMbr.parse(mbrBytes)
            assertNotNull(mbr)
            val names = mbr!!.partitions.map { it.name }
            println("mbr partCount=${mbr.partCount} partitions=" + mbr.partitions.joinToString { "${it.name}@${it.address}+${it.length}" })
            assertTrue(names.contains("UDISK"))

            val sysPartition = SysPartitionConfig.parse(packer.readFully(packer.findByName("sys_partition")!!))
            println("sys_partition=" + sysPartition.partitions.joinToString { "${it.name}->${it.downloadfile}" })
            assertNotNull(sysPartition.find("env"))
            assertNotNull(sysPartition.find("rtosA"))
            assertEquals("data_udisk.fex", sysPartition.find("UDISK")!!.downloadfile)

            val ubootBytes = packer.readFully(packer.findByName("uboot")!!)
            val uboot = UBootHeader.parse(ubootBytes)
            assertNotNull(uboot)
            assertEquals(UBootHeader.MAGIC, uboot!!.magic)
            println("uboot run_addr=0x${uboot.runAddr.toString(16)} work_mode=${uboot.workMode} storage_type=${uboot.storageType} secure_mode=${uboot.secureMode} platform=${uboot.platform}")
            assertEquals(0L, UBootHeader.secureMode(ubootBytes))

            // 这份固件的 sys_partition.fex 是过期模板（里面还有 rtosA），真正与 MBR 对得上的是 dlinfo.fex
            val dlinfo = DownloadInfo.parse(packer.readFully(packer.find(DownloadInfo.MAINTYPE, DownloadInfo.SUBTYPE)!!))
            assertNotNull(dlinfo)
            assertEquals(0x200L, dlinfo!!.version)
            assertEquals(9, dlinfo.entries.size)
            assertEquals(
                listOf("env", "env-redund", "arm-lpsram", "rv-lpsram", "dsp-hpsram", "rtos-xip", "recovery", "config", "UDISK"),
                dlinfo.entries.map { it.partitionName },
            )
            assertEquals(mbr.partitions.map { it.address }, dlinfo.entries.map { it.address })
            // env / env-redund 共用同一种下载条目，各取一份 env.fex
            assertEquals("ENV_FEX000000000", dlinfo.entries[0].packetSubtype)
            assertEquals("ENV_FEX000000000", dlinfo.entries[1].packetSubtype)
            assertEquals("VENV_FEX00000000", dlinfo.entries[0].verifySubtype)
            assertEquals(1L, dlinfo.entries[0].hasVerify)
            // rv-lpsram 没有校验文件
            assertEquals("", dlinfo.entries[3].verifySubtype)
            assertEquals(0L, dlinfo.entries[3].hasVerify)
            assertEquals(12000L, dlinfo.entries[5].length)

            // 每个校验文件都是对应镜像文件的 add_sum（两份真实固件 V2021 / V2022 都核对过）
            for (entry in dlinfo.entries) {
                val occurrence = dlinfo.entries.takeWhile { it !== entry }.count { it.packetSubtype == entry.packetSubtype }
                val dataFile = PartitionPlanner.nthBySubtype(packer, entry.packetSubtype, occurrence)
                assertNotNull("no image for ${entry.partitionName}", dataFile)
                val checksum = IncrementalChecksum()
                val reader = packer.openReader(dataFile!!)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = reader.read(buffer, 0, buffer.size)
                    if (n < 0) break
                    checksum.update(buffer, 0, n)
                }
                val local = checksum.finalize()
                if (entry.verifySubtype.isNotEmpty()) {
                    val verifyFile = packer.findBySubtype(entry.verifySubtype)!!
                    assertEquals(4L, verifyFile.originalLength)
                    assertEquals("verify file of ${entry.partitionName}", local, DownloadInfo.parseChecksum(packer.readFully(verifyFile)))
                } else {
                    // rv-lpsram 没有校验文件
                    assertNull(entry.partitionName, packer.findByFilename("V" + entry.packetSubtype))
                }
            }
        }
    }
}
