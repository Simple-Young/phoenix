package com.atlantz.phoneix.firmware

import com.atlantz.phoneix.flash.FlashFixtures
import com.atlantz.phoneix.flash.FlashError
import com.atlantz.phoneix.flash.FlashErrorKind
import com.atlantz.phoneix.flash.FirmwareOverview
import com.atlantz.phoneix.flash.PartitionPlanner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileInputStream
import java.io.IOException

class FileChannelImageSourceTest {
    @Test
    fun readsByPositionAndReportsSize() {
        val data = TestImageBuilder.random(100_003, 5)
        TestImageBuilder.withTempFile(data) { file ->
            val channel = FileInputStream(file).channel
            FileChannelImageSource(channel).use { source ->
                assertEquals(data.size.toLong(), source.size)
                val buffer = ByteArray(70_000)
                source.readFully(30_000, buffer, 0, 70_000)
                assertArrayEquals(data.copyOfRange(30_000, 100_000), buffer)
                // 从头读、带偏移写入目标
                source.readFully(0, buffer, 10, 4096)
                assertArrayEquals(data.copyOfRange(0, 4096), buffer.copyOfRange(10, 4106))
            }
            assertFalse(channel.isOpen)
        }
    }

    @Test
    fun readsPastTheEndFail() {
        TestImageBuilder.withTempFile(ByteArray(1000)) { file ->
            FileChannelImageSource(FileInputStream(file).channel).use { source ->
                try {
                    source.readFully(900, ByteArray(200), 0, 200)
                    fail("expected EOF")
                } catch (e: IOException) {
                    assertTrue(e.message!!.contains("意外结束"))
                }
            }
        }
    }

    @Test
    fun overviewListsMbrPartitionsWithImageAvailability() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val overview = FirmwareOverview.load(packer)
            assertEquals(PartitionPlanner.Source.DLINFO, overview.planSource)
            assertEquals(listOf("boot", "private", "UDISK"), overview.partitions.map { it.name })
            assertTrue(overview.partitions.all { it.hasImage })
            assertEquals(listOf(150_000L, 3_000L, 70_000L), overview.partitions.map { it.imageBytes })
            assertEquals(listOf(false, true, true), overview.partitions.map { it.isUserData })
            assertEquals(FlashFixtures.BOOT_SECTOR, overview.partitions[0].address)
            assertEquals(2048 * 512L, overview.partitions[0].capacityBytes)
            // UDISK 的长度为 0：一直写到存储末尾
            assertEquals(0L, overview.partitions[2].capacityBytes)
            assertEquals(3, overview.flashable.size)
        }

        // 没有 dlinfo 时走 sys_partition；没有镜像的分区标出来
        val legacy = FlashFixtures.build(withDlinfo = false)
        TestImageBuilder.withPacker(legacy.image) { packer ->
            val overview = FirmwareOverview.load(packer)
            assertEquals(PartitionPlanner.Source.SYS_PARTITION, overview.planSource)
            assertEquals(3, overview.flashable.size)
        }

        // MBR 里有分区但一个镜像都没有
        val empty = TestImageBuilder.image(
            entries = listOf(
                TestImageBuilder.Entry("12345678", "1234567890___MBR", "sunxi_mbr.fex", TestImageBuilder.mbr(Triple("boot", 0x1000, 2048))),
            ),
        )
        TestImageBuilder.withPacker(empty) { packer ->
            val overview = FirmwareOverview.load(packer)
            assertEquals(listOf("boot"), overview.partitions.map { it.name })
            assertFalse(overview.partitions[0].hasImage)
            assertTrue(overview.flashable.isEmpty())
        }

        // 连 MBR 都没有
        val noMbr = TestImageBuilder.image(entries = listOf(TestImageBuilder.Entry("COMMON  ", "SYS_CONFIG_BIN00", "config.fex", ByteArray(16))))
        TestImageBuilder.withPacker(noMbr) { packer ->
            try {
                FirmwareOverview.load(packer)
                fail("expected rejection")
            } catch (e: FlashError) {
                assertEquals(FlashErrorKind.FIRMWARE_ENTRY_MISSING, e.kind)
            }
        }
    }
}
