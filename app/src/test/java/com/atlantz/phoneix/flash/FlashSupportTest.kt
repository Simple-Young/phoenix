package com.atlantz.phoneix.flash

import com.atlantz.phoneix.firmware.TestImageBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 烧录层的纯计算部件：校验和、超时公式、进度跟踪 */
class FlashSupportTest {
    @Test
    fun incrementalChecksumMatchesTheWordWiseSumAcrossArbitraryChunkBoundaries() {
        val data = TestImageBuilder.random(100_003, 42)
        val expected = TestImageBuilder.addSum(data)
        assertEquals(expected, IncrementalChecksum().apply { update(data, 0, data.size) }.finalize())

        // 1 / 3 / 7 字节一块地喂，字被拆在块边界上也要算对
        for (piece in listOf(1, 3, 7, 64 * 1024)) {
            val checksum = IncrementalChecksum()
            var pos = 0
            while (pos < data.size) {
                val n = minOf(piece, data.size - pos)
                checksum.update(data, pos, n)
                pos += n
            }
            assertEquals("piece=$piece", expected, checksum.finalize())
        }

        // 不足 4 字节的尾部按 0 补齐；32 位回绕
        assertEquals(0x00030201L, IncrementalChecksum().apply { update(byteArrayOf(1, 2, 3), 0, 3) }.finalize())
        val wrap = IncrementalChecksum().apply {
            update(TestImageBuilder.verifyFile(0xffffffffL), 0, 4)
            update(TestImageBuilder.verifyFile(2), 0, 4)
        }
        assertEquals(1L, wrap.finalize())
        assertEquals(0L, IncrementalChecksum().finalize())
    }

    @Test
    fun timeoutsFollowTheReferenceFormula() {
        assertEquals(3_000L, Timeouts.transfer(0))
        assertEquals(3_000L, Timeouts.transfer(1))
        assertEquals(3_000L, Timeouts.transfer(64 * 1024))
        // 按 64KiB 向上取整，但仍不低于 3 秒下限；超过 3 块后多 1 字节就多 1 秒
        assertEquals(3_000L, Timeouts.transfer(2 * 64 * 1024 + 1))
        assertEquals(4_000L, Timeouts.transfer(3 * 64 * 1024 + 1))
        assertEquals(3_000L, Timeouts.FEL_EXEC_MS)
        // U-Boot 的下限是 10 秒
        assertEquals(10_000L, Timeouts.transfer(64 * 1024, Timeouts.MIN_UBOOT_TRANSFER_MS))
        assertEquals(11_000L, Timeouts.transfer(700 * 1024, Timeouts.MIN_UBOOT_TRANSFER_MS))
        assertEquals(20_000L, Timeouts.transfer(0, 20_000))
    }

    @Test
    fun progressTrackerReportsMonotonicOverallPercent() {
        val events = mutableListOf<FlashEvent>()
        var now = 0L
        val tracker = ProgressTracker(FlashReporter { events.add(it) }, clock = { now })
        val stages = Stage.FOR_FEL
        tracker.define(stages)
        tracker.begin(Stage.INIT)
        tracker.complete(Stage.INIT)
        var last = 0f
        tracker.begin(Stage.FES_PARTITIONS)
        for (i in 1..10) {
            now += 1_000
            tracker.bytes(i * 100_000L, 1_000_000L)
        }
        tracker.complete(Stage.FES_PARTITIONS)
        tracker.begin(Stage.FES_BOOT)
        tracker.complete(Stage.FES_BOOT)
        for (stage in listOf(Stage.CONNECT_DEVICE, Stage.FEL_DRAM, Stage.FEL_UBOOT, Stage.FEL_RECONNECT, Stage.FES_QUERY, Stage.FES_ERASE, Stage.FES_MBR, Stage.FES_MODE)) {
            tracker.begin(stage)
            tracker.complete(stage)
        }
        val reports = events.filterIsInstance<FlashEvent.Progress>()
        for (report in reports) {
            assertTrue("${report.overallPercent} < $last", report.overallPercent >= last)
            last = report.overallPercent
        }
        assertEquals(100f, reports.last().overallPercent, 0.01f)

        // 速度：每 400ms 以上上报一次；1 秒 100MB → 100000 字节/秒
        val withSpeed = events.filterIsInstance<FlashEvent.Progress>().filter { it.stageTotal > 0 && it.bytesPerSecond > 0 }
        assertTrue(withSpeed.isNotEmpty())
        assertEquals(100_000L, withSpeed.last().bytesPerSecond)

        // 阶段事件
        for (stage in stages) {
            assertTrue(events.any { it is FlashEvent.StageStarted && it.stage == stage })
            assertTrue(events.any { it is FlashEvent.StageCompleted && it.stage == stage })
        }
    }

    @Test
    fun provisionalStagesReportNoOverallPercent() {
        val events = mutableListOf<FlashEvent>()
        val tracker = ProgressTracker(FlashReporter { events.add(it) }, clock = { 0L })
        // 设备连上之前只有"准备 → 连接"两项，权重还不算数
        tracker.define(Stage.UNTIL_DEVICE, provisional = true)
        tracker.begin(Stage.INIT)
        tracker.complete(Stage.INIT)
        tracker.begin(Stage.CONNECT_DEVICE)
        assertTrue(events.filterIsInstance<FlashEvent.Progress>().all { it.overallPercent == 0f })

        // 连上后换成完整列表，已完成的阶段重新计入
        tracker.define(Stage.FOR_FES)
        tracker.complete(Stage.CONNECT_DEVICE)
        val last = events.filterIsInstance<FlashEvent.Progress>().last()
        assertTrue(last.overallPercent > 0f && last.overallPercent < 10f)
    }

    @Test
    fun enumsRoundTrip() {
        assertEquals(0x12, FlashMode.FULL_ERASE.eraseFlag)
        assertEquals(FlashMode.KEEP_DATA, FlashMode.fromId(null))
        assertEquals(FlashMode.PARTITION, FlashMode.fromId("partition"))
        assertEquals(StorageType.SPINOR, StorageType.fromValue(3))
        assertEquals(StorageType.AUTO, StorageType.fromValue(99))
        assertEquals("普通启动文件", BootFileMode.name(BootFileMode.NORMAL))
        assertEquals("启动包", BootFileMode.name(BootFileMode.PKG))
    }

    @Test
    fun bootComponentsAreChosenByBootModeAndStorage() {
        assertEquals("12345678" to "UBOOT_0000000000", FesFlasher.boot1Entry(BootFileMode.NORMAL, 3))
        assertEquals("12345678" to "BOOTPKG-NOR00000", FesFlasher.boot1Entry(BootFileMode.PKG, StorageType.SPINOR.value))
        assertEquals("12345678" to "BOOTPKG-00000000", FesFlasher.boot1Entry(BootFileMode.PKG, StorageType.NAND.value))
        assertEquals("12345678" to "TOC1_00000000000", FesFlasher.boot1Entry(BootFileMode.TOC, 3))
        assertEquals(null, FesFlasher.boot1Entry(7, 3))

        assertEquals("12345678" to "1234567890BNOR_0", FesFlasher.boot0Entry(BootFileMode.NORMAL, StorageType.SPINOR.value))
        assertEquals("BOOT" to "BOOT0_0000000000", FesFlasher.boot0Entry(BootFileMode.NORMAL, StorageType.NAND.value))
        assertEquals("12345678" to "1234567890BOOT_0", FesFlasher.boot0Entry(BootFileMode.NORMAL, StorageType.SDCARD.value))
        assertEquals("12345678" to "TOC0_SPINOR00000", FesFlasher.boot0Entry(BootFileMode.TOC, StorageType.SPINOR.value))
        assertEquals("12345678" to "TOC0_NAND0000000", FesFlasher.boot0Entry(BootFileMode.TOC, StorageType.SPINAND.value))

        assertTrue(FesFlasher.isUbifsSkipped("UDISK"))
        assertTrue(FesFlasher.isUbifsSkipped("private"))
        assertTrue(!FesFlasher.isUbifsSkipped("system"))
    }
}
