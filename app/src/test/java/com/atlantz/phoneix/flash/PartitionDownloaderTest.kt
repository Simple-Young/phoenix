package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.FakeEfexDevice
import com.atlantz.phoneix.efex.FlashCancelledException
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.ImageFileInfo
import com.atlantz.phoneix.firmware.SparseFormat
import com.atlantz.phoneix.firmware.TestImageBuilder
import com.atlantz.phoneix.firmware.TestImageBuilder.Entry
import com.atlantz.phoneix.firmware.TestImageBuilder.SparseChunk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 在一台假 FES 设备上跑分区下载器（raw 与 sparse 两种路径） */
class PartitionDownloaderTest {
    private val events = mutableListOf<FlashEvent>()
    private val reporter = FlashReporter { events.add(it) }
    private val block = 4096

    private val raw1 = TestImageBuilder.random(2 * block, 31)
    private val raw2 = TestImageBuilder.random(block, 32)

    private val mixedChunks = listOf(
        SparseChunk(SparseFormat.CHUNK_TYPE_RAW, 2, raw1),
        SparseChunk(SparseFormat.CHUNK_TYPE_FILL, 3, value = 0x11223344L),
        SparseChunk(SparseFormat.CHUNK_TYPE_DONT_CARE, 2),
        SparseChunk(SparseFormat.CHUNK_TYPE_RAW, 1, raw2),
        SparseChunk(SparseFormat.CHUNK_TYPE_CRC32, 0, value = 0x1234L),
    )

    /** 用 [entries] 构造镜像并打开，在一台已握手的假 FES 设备上执行 [action] */
    private fun <T> withDownloader(
        entries: List<Entry>,
        setup: (FakeEfexDevice) -> Unit = {},
        cancelled: () -> Boolean = { false },
        action: (FirmwarePacker, EfexClient, PartitionDownloader) -> T,
    ): Pair<T, FakeEfexDevice> {
        lateinit var device: FakeEfexDevice
        val result = TestImageBuilder.withPacker(TestImageBuilder.image(entries = entries)) { packer ->
            device = FakeEfexDevice(Efex.DeviceMode.SRV)
            setup(device)
            val client = EfexClient(device)
            client.verifyDevice()
            try {
                action(packer, client, PartitionDownloader(client, packer, reporter, cancelled))
            } finally {
                client.close()
            }
        }
        return result to device
    }

    private fun info(file: ImageFileInfo, name: String = "system", sector: Long = 0x1000, expected: Long? = null) =
        PartitionDownloadInfo(name, sector, file.filename, file.subtype, file, expectedChecksum = expected)

    private fun sparseEntry(data: ByteArray) = Entry("RFSFAT16", "SYSTEM_IMG000000", "system.img", data)

    private fun expectFormatError(message: String, action: () -> Unit) {
        try {
            action()
            fail("expected FlashError")
        } catch (e: FlashError) {
            assertEquals(FlashErrorKind.FIRMWARE_FORMAT, e.kind)
            assertTrue(e.message, e.message!!.contains(message))
        }
    }

    private fun logs(level: LogLevel, text: String) =
        events.filterIsInstance<FlashEvent.Log>().filter { it.level == level && it.message.contains(text) }

    // ------------------------------------------------------------------ raw

    @Test
    fun rawPartitionsAreWrittenAndVerifiedAgainstTheDevice() {
        val boot = TestImageBuilder.random(150_000, 21)
        val (result, device) = withDownloader(listOf(Entry("RFSFAT16", "BOOT_IMG00000000", "boot.img", boot))) { packer, _, downloader ->
            val progress = mutableListOf<Long>()
            val outcome = downloader.execute(listOf(info(packer.files.single(), "boot", 0x1000, TestImageBuilder.addSum(boot))), true) { progress.add(it) }
            outcome to progress
        }
        val (outcome, progress) = result

        assertEquals(150_000L, outcome.writtenBytes)
        assertEquals(0, outcome.verificationFailures)
        // 最后一次进度就是分区大小，且单调不减
        assertEquals(150_000L, progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })

        assertEquals(
            listOf(
                Efex.CMD_FES_FLASH_SET_ON,
                Efex.CMD_FES_DOWN, Efex.CMD_FES_DOWN, Efex.CMD_FES_DOWN,
                Efex.CMD_FES_VERIFY_VALUE,
                Efex.CMD_FES_FLASH_SET_OFF,
            ),
            device.fes.map { it.cmd },
        )
        val downs = device.fesCommands(Efex.CMD_FES_DOWN)
        assertEquals(listOf(0x1000L, 0x1080L, 0x1100L), downs.map { it.addr })
        assertEquals(listOf(65_536, 65_536, 18_928), downs.map { it.length })
        assertEquals(listOf(false, false, true), downs.map { it.isFinish })
        val verify = device.fesCommands(Efex.CMD_FES_VERIFY_VALUE).single()
        assertEquals(0x1000L, verify.addr)
        assertEquals(150_000L, FakeEfexDevice.u32(verify.param, 4))
        // 设备上收到的内容和镜像一致
        assertArrayEquals(boot, device.readFlash(0x1000, 293).copyOfRange(0, 150_000))
        assertEquals(1, events.count { it is FlashEvent.PartitionStarted })
        assertTrue(logs(LogLevel.SUCCESS, "校验通过").isNotEmpty())
    }

    @Test
    fun theVerifyFileChecksumWinsOverDeviceVerification() {
        val boot = TestImageBuilder.random(150_000, 21)
        val (failures, _) = withDownloader(listOf(Entry("RFSFAT16", "BOOT_IMG00000000", "boot.img", boot))) { packer, _, downloader ->
            // 校验文件写错了：即使设备回读一致（verify=false），也算失败
            downloader.execute(listOf(info(packer.files.single(), expected = 0xdeadbeefL)), false) {}.verificationFailures
        }
        assertEquals(1, failures)
        assertTrue(logs(LogLevel.ERROR, "固件自带的").isNotEmpty())
    }

    @Test
    fun matchingVerifyFileWithoutReadbackIsReportedAsConsistent() {
        val boot = TestImageBuilder.random(150_000, 21)
        val (failures, _) = withDownloader(listOf(Entry("RFSFAT16", "BOOT_IMG00000000", "boot.img", boot))) { packer, _, downloader ->
            downloader.execute(listOf(info(packer.files.single(), expected = TestImageBuilder.addSum(boot))), false) {}.verificationFailures
        }
        assertEquals(0, failures)
        assertTrue(logs(LogLevel.SUCCESS, "镜像校验和与固件一致").isNotEmpty())
    }

    @Test
    fun deviceMismatchCountsAsAFailure() {
        val boot = TestImageBuilder.random(150_000, 21)
        val (failures, _) = withDownloader(
            listOf(Entry("RFSFAT16", "BOOT_IMG00000000", "boot.img", boot)),
            setup = { it.corruptWrites = true },
        ) { packer, _, downloader ->
            downloader.execute(listOf(info(packer.files.single())), true) {}.verificationFailures
        }
        assertEquals(1, failures)
        assertTrue(logs(LogLevel.ERROR, "校验和不匹配").isNotEmpty())
    }

    @Test
    fun emptyPartitionsAreSkipped() {
        val (outcome, device) = withDownloader(listOf(Entry("RFSFAT16", "EMPTY_IMG0000000", "empty.img", ByteArray(0)))) { packer, _, downloader ->
            downloader.execute(listOf(info(packer.files.single())), true) {}
        }
        assertEquals(0L, outcome.writtenBytes)
        assertTrue(device.fesCommands(Efex.CMD_FES_DOWN).isEmpty())
        assertTrue(logs(LogLevel.SUCCESS, "为空").isNotEmpty())
    }

    @Test
    fun sectorsOutOfRangeAreRejectedBeforeWriting() {
        withDownloader(listOf(Entry("RFSFAT16", "BOOT_IMG00000000", "boot.img", ByteArray(512)))) { packer, _, downloader ->
            expectFormatError("扇区范围") {
                downloader.execute(listOf(info(packer.files.single(), sector = 0x1_0000_0000L)), false) {}
            }
            val wrapped = info(packer.files.single(), sector = 0x1_0000_0000L).copy(wrapAddress = true)
            downloader.execute(listOf(wrapped), false) {}
        }
    }

    // ------------------------------------------------------------------ sparse

    @Test
    fun sparseImagesAreStreamedRunByRunAndVerified() {
        val image = TestImageBuilder.sparse(block, mixedChunks)
        val (result, device) = withDownloader(listOf(sparseEntry(image))) { packer, _, downloader ->
            val progress = mutableListOf<Long>()
            val outcome = downloader.execute(listOf(info(packer.files.single())), true) { progress.add(it) }
            outcome to progress.toList()
        }
        val (outcome, progress) = result

        assertEquals(8192L + 12288L + 4096L, outcome.writtenBytes)
        assertEquals(0, outcome.verificationFailures)
        // 进度按源文件字节计，停在最后一段 RAW 结束处：头 + 前四块的块头与数据 + CRC32 块头
        assertEquals(28L + (12 + 8192) + (12 + 4) + 12 + 12 + 4096, progress.last())

        val downs = device.fesCommands(Efex.CMD_FES_DOWN)
        assertEquals(listOf(0x1000L, 0x1010L, 0x1038L), downs.map { it.addr })
        assertEquals(listOf(8192, 12288, 4096), downs.map { it.length })
        // 两段 RAW 各回读校验一次；FILL 展开后下发
        val verifies = device.fesCommands(Efex.CMD_FES_VERIFY_VALUE)
        assertEquals(listOf(0x1000L to 8192L, 0x1038L to 4096L), verifies.map { it.addr to FakeEfexDevice.u32(it.param, 4) })
        assertArrayEquals(raw1, device.readFlash(0x1000, 16))
        assertArrayEquals(
            TestImageBuilder.expandSparse(block, mixedChunks).copyOfRange(8192, 8192 + 12288),
            device.readFlash(0x1010, 24),
        )
        assertArrayEquals(raw2, device.readFlash(0x1038, 8))
        // DONT_CARE 区域没有写
        assertArrayEquals(ByteArray(8192), device.readFlash(0x1028, 16))
        assertTrue(logs(LogLevel.INFO, "sparse 格式").isNotEmpty())
    }

    @Test
    fun largeRawRunsAreSplitInto256kPiecesUnderOneChecksum() {
        val big = TestImageBuilder.random(70 * block, 33)
        val image = TestImageBuilder.sparse(block, listOf(SparseChunk(SparseFormat.CHUNK_TYPE_RAW, 70, big)))
        val (_, device) = withDownloader(listOf(sparseEntry(image))) { packer, _, downloader ->
            downloader.execute(listOf(info(packer.files.single())), true) {}
        }
        // 每个 256KiB 段内部再按 64KiB 分块，FINISH 标志打在每段的最后一块上
        val downs = device.fesCommands(Efex.CMD_FES_DOWN)
        assertEquals(listOf(65_536, 65_536, 65_536, 65_536, 70 * block - 256 * 1024), downs.map { it.length })
        assertEquals(listOf(0x1000L, 0x1080L, 0x1100L, 0x1180L, 0x1200L), downs.map { it.addr })
        assertEquals(listOf(false, false, false, true, true), downs.map { it.isFinish })
        val verify = device.fesCommands(Efex.CMD_FES_VERIFY_VALUE).single()
        assertEquals(70 * block.toLong(), FakeEfexDevice.u32(verify.param, 4))
        assertArrayEquals(big, device.readFlash(0x1000, 70 * block / 512))
    }

    @Test
    fun aBrokenWriteInsideARunStopsTheDownload() {
        val image = TestImageBuilder.sparse(block, mixedChunks)
        val (_, device) = withDownloader(listOf(sparseEntry(image)), setup = { it.corruptWrites = true }) { packer, _, downloader ->
            try {
                downloader.execute(listOf(info(packer.files.single())), true) {}
                fail("expected verification failure")
            } catch (e: FlashError) {
                assertEquals(FlashErrorKind.VERIFY_FAILED, e.kind)
            }
        }
        // 第一段 RAW 之后的段间校验就中止了，后面的块没有下发
        assertEquals(1, device.fesCommands(Efex.CMD_FES_DOWN).size)
        // flash 访问无论如何都会关闭
        assertEquals(1, device.fesCommands(Efex.CMD_FES_FLASH_SET_OFF).size)
    }

    @Test
    fun theLastRunReportsMismatchAsAFailureInsteadOfThrowing() {
        val image = TestImageBuilder.sparse(block, listOf(SparseChunk(SparseFormat.CHUNK_TYPE_RAW, 1, raw2)))
        val (failures, device) = withDownloader(listOf(sparseEntry(image)), setup = { it.corruptWrites = true }) { packer, _, downloader ->
            downloader.execute(listOf(info(packer.files.single())), true) {}.verificationFailures
        }
        assertEquals(1, failures)
        assertEquals(1, device.fesCommands(Efex.CMD_FES_VERIFY_VALUE).size)
    }

    @Test
    fun withoutVerifyNoReadbackIsDone() {
        val image = TestImageBuilder.sparse(block, mixedChunks)
        val (outcome, device) = withDownloader(listOf(sparseEntry(image))) { packer, _, downloader ->
            downloader.execute(listOf(info(packer.files.single())), false) {}
        }
        assertEquals(0, outcome.verificationFailures)
        assertTrue(device.fesCommands(Efex.CMD_FES_VERIFY_VALUE).isEmpty())
    }

    @Test
    fun nonSparseDataIsWrittenAsIs() {
        val (outcome, device) = withDownloader(listOf(sparseEntry(ByteArray(64)))) { packer, _, downloader ->
            downloader.execute(listOf(info(packer.files.single())), false) {}
        }
        assertEquals(64L, outcome.writtenBytes)
        assertEquals(64, device.fesCommands(Efex.CMD_FES_DOWN).single().length)
    }

    @Test
    fun anInvalidSparseHeaderIsRejectedByTheSparseDownloader() {
        val header = TestImageBuilder.sparse(block, mixedChunks).copyOf(SparseFormat.HEADER_SIZE).also { it[4] = 2 }
        withDownloader(listOf(sparseEntry(header))) { packer, client, _ ->
            val file = packer.files.single()
            expectFormatError("sparse 镜像头无效") {
                SparseDownloader(client, reporter).execute(info(file), packer.openReader(file), false) {}
            }
        }
    }

    private fun expectSparseError(message: String, image: ByteArray) {
        withDownloader(listOf(sparseEntry(image))) { packer, _, downloader ->
            expectFormatError(message) {
                downloader.execute(listOf(info(packer.files.single())), true) {}
            }
        }
    }

    @Test
    fun sparseChunkErrorsAreReported() {
        val good = TestImageBuilder.sparse(block, mixedChunks)

        // 块数比实际多：读到文件尾
        expectSparseError("数据不完整", good.copyOf().also { TestImageBuilder.le(it, 20, 6) })
        // 逻辑块数与头不符
        expectSparseError("逻辑块数不符", good.copyOf().also { TestImageBuilder.le(it, 16, 99) })
        // 未知块类型
        expectSparseError("未知的 sparse 块类型", TestImageBuilder.sparse(block, listOf(SparseChunk(0x1234, 1))))
        // RAW 块的 total_sz 不对
        expectSparseError("RAW 块长度字段不一致", good.copyOf().also { TestImageBuilder.le(it, 28 + 8, (12 + 8192 + 1).toLong()) })
        // FILL 块的 total_sz 不对
        val fill = TestImageBuilder.sparse(block, listOf(SparseChunk(SparseFormat.CHUNK_TYPE_FILL, 1, value = 1)))
        expectSparseError("FILL 块长度字段不一致", fill.copyOf().also { TestImageBuilder.le(it, 28 + 8, 20) })
        // CRC32 块带了数据块
        expectSparseError(
            "CRC32 块长度字段不一致",
            TestImageBuilder.sparse(block, listOf(SparseChunk(SparseFormat.CHUNK_TYPE_CRC32, 1, value = 1))),
        )
        // 数据被截断
        expectSparseError("数据不完整", good.copyOf(good.size - 100))
    }

    @Test
    fun cancellationStopsBetweenBlocks() {
        val (_, device) = withDownloader(
            listOf(Entry("RFSFAT16", "BOOT_IMG00000000", "boot.img", TestImageBuilder.random(200_000, 5))),
            cancelled = { true },
        ) { packer, _, downloader ->
            try {
                downloader.execute(listOf(info(packer.files.single())), false) {}
                fail("expected cancellation")
            } catch (e: FlashCancelledException) {
                // expected
            }
        }
        assertTrue(device.fesCommands(Efex.CMD_FES_DOWN).isEmpty())
        assertEquals(1, device.fesCommands(Efex.CMD_FES_FLASH_SET_OFF).size)
    }
}
