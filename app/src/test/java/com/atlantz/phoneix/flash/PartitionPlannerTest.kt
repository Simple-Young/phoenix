package com.atlantz.phoneix.flash

import com.atlantz.phoneix.firmware.SunxiMbr
import com.atlantz.phoneix.firmware.TestImageBuilder
import com.atlantz.phoneix.firmware.TestImageBuilder.DlEntry
import com.atlantz.phoneix.firmware.TestImageBuilder.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PartitionPlannerTest {
    private val logs = mutableListOf<FlashEvent.Log>()
    private val reporter = FlashReporter { if (it is FlashEvent.Log) logs.add(it) }

    private fun request(mode: FlashMode, selected: List<String>? = null) =
        FlashRequest(mode, selected, verify = true, postAction = PostAction.NONE)

    private fun plan(built: FlashFixtures.Built, request: FlashRequest, block: (PartitionPlanner.Plan) -> Unit) {
        TestImageBuilder.withPacker(built.image) { packer ->
            val mbr = SunxiMbr.parse(packer.readFully(packer.findByName("mbr")!!))!!
            block(PartitionPlanner(reporter).prepare(packer, mbr, request))
        }
    }

    @Test
    fun dlinfoDrivesThePlanWithMbrAddressesAndVerifyFiles() {
        val built = FlashFixtures.build()
        plan(built, request(FlashMode.PARTITION_ERASE)) { p ->
            assertEquals(PartitionPlanner.Source.DLINFO, p.source)
            assertEquals(listOf("boot", "private", "UDISK"), p.partitions.map { it.partitionName })
            assertEquals(
                listOf(FlashFixtures.BOOT_SECTOR, FlashFixtures.PRIVATE_SECTOR, FlashFixtures.UDISK_SECTOR),
                p.partitions.map { it.partitionAddress },
            )
            assertEquals(listOf("boot.img", "private.img", "data_udisk.fex"), p.partitions.map { it.downloadFilename })
            assertEquals(
                listOf("BOOT_IMG00000000", "PRIVATE_IMG00000", "DATA_UDISK_FEX00"),
                p.partitions.map { it.downloadSubtype },
            )
            // 校验文件里的 add_sum 被读出来，供烧录前预检和烧录后比对
            assertEquals(
                listOf(TestImageBuilder.addSum(built.boot), TestImageBuilder.addSum(built.private), TestImageBuilder.addSum(built.udisk)),
                p.partitions.map { it.expectedChecksum },
            )
            assertEquals(listOf(150_000L, 3_000L, 70_000L), p.partitions.map { it.dataLength })
        }
        assertTrue(logs.any { it.message.contains("dlinfo.fex") })
    }

    @Test
    fun modesFilterTheDownloadList() {
        val built = FlashFixtures.build()
        plan(built, request(FlashMode.KEEP_DATA)) { p ->
            assertEquals(listOf("boot"), p.partitions.map { it.partitionName })
        }
        plan(built, request(FlashMode.PARTITION, listOf("UDISK", "boot"))) { p ->
            // 顺序跟随 dlinfo，而不是勾选顺序
            assertEquals(listOf("boot", "UDISK"), p.partitions.map { it.partitionName })
        }
        plan(built, request(FlashMode.PARTITION, emptyList())) { p -> assertTrue(p.partitions.isEmpty()) }
        for (mode in listOf(FlashMode.PARTITION_ERASE, FlashMode.FULL_ERASE)) {
            plan(built, request(mode)) { p -> assertEquals(3, p.partitions.size) }
        }
        assertTrue(logs.any { it.level == LogLevel.INFO && it.message.contains("保留数据升级") && it.message.contains("UDISK") })
        assertTrue(logs.any { it.level == LogLevel.INFO && it.message.contains("未勾选") && it.message.contains("private") })
    }

    @Test
    fun mbrIsAuthoritativeForAddresses() {
        // dlinfo 里的地址是错的，MBR 是对的
        val built = FlashFixtures.build(dlinfoEntries = listOf(DlEntry("boot", 0x9999, 2048, "BOOT_IMG00000000")))
        plan(built, request(FlashMode.FULL_ERASE)) { p ->
            assertEquals(FlashFixtures.BOOT_SECTOR, p.partitions.single().partitionAddress)
        }
        assertTrue(logs.any { it.level == LogLevel.WARN && it.message.contains("以 MBR 为准") })
    }

    @Test
    fun partitionsMissingFromTheMbrUseTheDlinfoAddress() {
        val built = FlashFixtures.build(
            dlinfoEntries = listOf(DlEntry("orphan", 0x7777, 1, "BOOT_IMG00000000")),
            extraEntries = emptyList(),
        )
        plan(built, request(FlashMode.FULL_ERASE)) { p ->
            assertEquals(0x7777L, p.partitions.single().partitionAddress)
        }
        assertTrue(logs.any { it.level == LogLevel.WARN && it.message.contains("不在 MBR 分区表里") })
    }

    @Test
    fun repeatedPacketSubtypesAreMatchedByOccurrence() {
        val envA = "env-a".toByteArray()
        val envB = "env-b".toByteArray()
        val built = FlashFixtures.build(
            dlinfoEntries = listOf(
                DlEntry("env", 32, 8, "ENV_FEX000000000"),
                DlEntry("env-redund", 40, 8, "ENV_FEX000000000"),
            ),
            mbr = TestImageBuilder.mbr(Triple("env", 32, 8), Triple("env-redund", 40, 8)),
            extraEntries = listOf(
                Entry("RFSFAT16", "ENV_FEX000000000", "env.fex", envA),
                Entry("RFSFAT16", "ENV_FEX000000000", "env.fex", envB),
            ),
        )
        // 两份 env.fex 分别配给 env 和 env-redund
        plan(built, request(FlashMode.FULL_ERASE)) { p ->
            assertEquals(listOf("env", "env-redund"), p.partitions.map { it.partitionName })
            assertNull(p.partitions[0].expectedChecksum)
            assertEquals(32L, p.partitions[0].partitionAddress)
            assertEquals(40L, p.partitions[1].partitionAddress)
        }
        TestImageBuilder.withPacker(built.image) { packer ->
            val mbr = SunxiMbr.parse(packer.readFully(packer.findByName("mbr")!!))!!
            val p = PartitionPlanner(reporter).prepare(packer, mbr, request(FlashMode.FULL_ERASE))
            assertEquals("env-a", String(packer.readFully(p.partitions[0].dataFile)))
            assertEquals("env-b", String(packer.readFully(p.partitions[1].dataFile)))
        }
    }

    @Test
    fun entriesWithoutAUsableImageAreSkipped() {
        val built = FlashFixtures.build(
            dlinfoEntries = listOf(
                DlEntry("boot", FlashFixtures.BOOT_SECTOR, 2048, "BOOT_IMG00000000"),
                DlEntry("ghost", FlashFixtures.PRIVATE_SECTOR, 16, "GHOST_IMG00000000"),
                DlEntry("nothing", FlashFixtures.UDISK_SECTOR, 16, ""),
            ),
        )
        plan(built, request(FlashMode.FULL_ERASE)) { p ->
            assertEquals(listOf("boot"), p.partitions.map { it.partitionName })
        }
        assertTrue(logs.any { it.level == LogLevel.WARN && it.message.contains("找不到分区 ghost") })
    }

    @Test
    fun fallsBackToSysPartitionWhenThereIsNoDlinfo() {
        val built = FlashFixtures.build(withDlinfo = false)
        plan(built, request(FlashMode.FULL_ERASE)) { p ->
            assertEquals(PartitionPlanner.Source.SYS_PARTITION, p.source)
            // hidden 没有下载文件
            assertEquals(listOf("boot", "private", "UDISK"), p.partitions.map { it.partitionName })
            assertEquals(FlashFixtures.UDISK_SECTOR, p.partitions[2].partitionAddress)
            assertEquals("DATA_UDISK_FEX00", p.partitions[2].downloadSubtype)
            // sys_partition 路径没有校验文件
            assertTrue(p.partitions.all { it.expectedChecksum == null })
        }
    }

    @Test
    fun withoutDlinfoAndSysPartitionNothingIsPlanned() {
        val built = FlashFixtures.build(withDlinfo = false, withSysPartition = false)
        plan(built, request(FlashMode.FULL_ERASE)) { p ->
            assertEquals(PartitionPlanner.Source.SYS_PARTITION, p.source)
            assertTrue(p.partitions.isEmpty())
        }
    }

    @Test
    fun userDataPartitionsAndModeRules() {
        for (name in listOf("UDISK", "udisk", "Private", "reserve")) assertTrue(PartitionPlanner.isUserDataPartition(name))
        assertTrue(!PartitionPlanner.isUserDataPartition("boot"))
        assertTrue(PartitionPlanner.shouldInclude(FlashMode.KEEP_DATA, null, "boot"))
        assertTrue(!PartitionPlanner.shouldInclude(FlashMode.KEEP_DATA, listOf("UDISK"), "UDISK"))
        assertTrue(PartitionPlanner.shouldInclude(FlashMode.PARTITION, listOf("boot"), "boot"))
        assertTrue(!PartitionPlanner.shouldInclude(FlashMode.PARTITION, listOf("boot"), "UDISK"))
        assertTrue(PartitionPlanner.shouldInclude(FlashMode.PARTITION, null, "UDISK"))
    }
}
