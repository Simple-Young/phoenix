package com.atlantz.phoneix.efex

import com.atlantz.phoneix.firmware.TestImageBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 用假设备回放协议客户端的每条命令 */
class EfexClientTest {
    private fun open(mode: Int, block: (FakeEfexDevice, EfexClient) -> Unit) {
        val device = FakeEfexDevice(mode)
        val client = EfexClient(device)
        try {
            client.verifyDevice()
            block(device, client)
        } finally {
            client.close()
        }
    }

    private fun fesCommand(cmd: Int, param: ByteArray) = ByteArray(Efex.FES_XFER_SIZE).also {
        FakeEfexDevice.le32(it, 0, cmd.toLong())
        System.arraycopy(param, 0, it, 4, param.size)
        FakeEfexDevice.le32(it, 16, Efex.USB_REQ_MAGIC)
    }

    /** 设备收到的所有 AWUC 请求头的 data_length */
    private fun requestLengths(device: FakeEfexDevice) =
        device.writes.filter { it.size == Efex.USB_REQUEST_SIZE && FakeEfexDevice.u32(it, 0) == Efex.USB_REQ_MAGIC }
            .map { FakeEfexDevice.u32(it, 8) }

    @Test
    fun verifyDeviceSendsTheReferenceFrames() {
        val device = FakeEfexDevice(Efex.DeviceMode.FEL)
        val client = EfexClient(device)
        val info = client.verifyDevice()
        assertEquals(Efex.DeviceMode.FEL, info.mode)
        assertEquals(Efex.DeviceMode.FEL, client.deviceMode)
        assertEquals("AWUSBEFE", info.magic)
        assertEquals(Efex.USB_REQ_MAGIC, FakeEfexDevice.u32(device.writes[0], 0))
        assertArrayEquals(Efex.efexRequest(Efex.CMD_VERIFY_DEVICE, 0, 0), device.writes[1])
        assertEquals(Efex.AW_USB_READ, device.writes[2][16].toInt())
        assertEquals(Efex.DEVICE_RESP_SIZE.toLong(), FakeEfexDevice.u32(device.writes[2], 8))
        assertEquals(Efex.EFEX_STATUS_SIZE.toLong(), FakeEfexDevice.u32(device.writes[3], 8))
        // 每个请求后都跟着一次 13 字节的 AWUS 应答
        assertEquals(listOf(13, 32, 13, 8, 13), device.reads)
        client.close()
        assertFalse(device.isOpen)
    }

    @Test
    fun felWriteIsSplitInto64kBlocksWithIncrementingAddresses() {
        open(Efex.DeviceMode.FEL) { device, client ->
            val data = TestImageBuilder.random(150_000, 7)
            client.felWrite(0x2000_0000L, data)

            // 每块各发一条 FEL 写命令，带自己的地址和长度
            val writes = device.fel.filter { it.cmd == Efex.CMD_FEL_WRITE }
            assertEquals(
                listOf(0x2000_0000L to 65_536, 0x2001_0000L to 65_536, 0x2002_0000L to 18_928),
                writes.map { it.addr to it.length },
            )
            assertArrayEquals(data, writes.flatMap { it.data.toList() }.toByteArray())
            // 65536 + 65536 + 18928，三块分别落在递增的地址上
            assertEquals(listOf(0x2000_0000L, 0x2001_0000L, 0x2002_0000L), device.memory.keys.toList())
            assertArrayEquals(data.copyOf(65_536), device.memory[0x2000_0000L])
            assertArrayEquals(data.copyOfRange(131_072, 150_000), device.memory[0x2002_0000L])

            // 握手（写命令、读 32 字节设备信息、读状态）之后，每块 = 命令(16 字节) + 数据 + 状态读取(8 字节)
            assertEquals(
                listOf(16L, 32L, 8L, 16L, 65_536L, 8L, 16L, 65_536L, 8L, 16L, 18_928L, 8L),
                requestLengths(device),
            )
            // libefex 的怪癖：cmd_length 是 data_length 的低字节
            assertEquals(0, device.writes[11][15].toInt() and 0xff)
            assertEquals(0xf0, device.writes[16][15].toInt() and 0xff)
        }
    }

    @Test
    fun felReadAndExecUseTheSameFraming() {
        open(Efex.DeviceMode.FEL) { device, client ->
            client.felWrite(0x47000, ByteArray(136))
            device.fel.clear()
            device.writes.clear()

            val read = client.felRead(0x47000, 136)
            assertEquals(136, read.size)
            assertEquals(Efex.CMD_FEL_READ, device.fel.single().cmd)
            assertEquals(0x47000L, device.fel.single().addr)
            assertArrayEquals(Efex.efexRequest(Efex.CMD_FEL_READ, 0x47000, 136), device.writes[1])
            assertEquals(listOf(16L, 136L, 8L), requestLengths(device))

            device.writes.clear()
            client.felExec(0x20000)
            assertEquals(Efex.CMD_FEL_EXEC, device.fel.last().cmd)
            assertEquals(0x20000L, device.fel.last().addr)
            assertArrayEquals(Efex.efexRequest(Efex.CMD_FEL_EXEC, 0x20000, 0), device.writes[1])
            assertEquals(listOf(16L, 8L), requestLengths(device))
        }
    }

    @Test
    fun operationsRespectTheirOverallDeadline() {
        val device = FakeEfexDevice(Efex.DeviceMode.FEL)
        // 可控时钟：第 jumpAt 次读时钟时时间跳变
        var now = 0L
        var calls = 0
        var jumpAt = -1
        val client = EfexClient(device, clock = {
            calls++
            if (calls == jumpAt) now += 100_000
            now
        })
        client.verifyDevice()

        // 期限 10 秒：期间每次 bulk 传输的超时都是剩余时间（时钟不动 → 10 秒）
        device.timeouts.clear()
        client.felExec(0x20000, timeoutMs = 10_000)
        assertEquals(List(6) { 10_000 }, device.timeouts)

        // 不传期限：单次传输的默认超时
        device.timeouts.clear()
        client.felExec(0x20000)
        assertEquals(List(6) { Efex.DEFAULT_TIMEOUT_MS }, device.timeouts)

        // 操作刚开始时钟就跳过期限：什么都不发，直接报超时
        calls = 0
        jumpAt = 2
        device.writes.clear()
        try {
            client.felWrite(0x2000, ByteArray(16), timeoutMs = 3_000)
            fail("expected timeout")
        } catch (e: EfexException) {
            assertEquals(EfexError.USB_TIMEOUT, e.error)
        }
        assertTrue(device.writes.isEmpty())

        // 操作做到一半超时：已发出的照常，剩余的不再发
        calls = 0
        jumpAt = 5
        device.writes.clear()
        try {
            client.felExec(0x20000, timeoutMs = 3_000)
            fail("expected timeout")
        } catch (e: EfexException) {
            assertEquals(EfexError.USB_TIMEOUT, e.error)
        }
        // AWUC 请求头和 16 字节命令已发出、AWUS 也读到了；读 FEL 状态时超时，它的读请求没有发出
        assertEquals(2, device.writes.size)
        client.close()
    }

    @Test
    fun fesDownChunksFlashDataInto64kBlocksAndMarksTheLastOneFinish() {
        open(Efex.DeviceMode.SRV) { device, client ->
            val data = TestImageBuilder.random(150_000, 9)
            val progress = mutableListOf<Long>()
            client.fesDown(0x1000, Efex.DataType.FLASH, data, onProgress = { progress.add(it) })

            val downs = device.fesCommands(Efex.CMD_FES_DOWN)
            assertEquals(listOf(65_536, 65_536, 18_928), downs.map { it.length })
            // FLASH 类型按 512 字节扇区寻址：65536 / 512 = 128
            assertEquals(listOf(0x1000L, 0x1080L, 0x1100L), downs.map { it.addr })
            assertEquals(listOf(false, false, true), downs.map { it.isFinish })
            assertEquals(listOf(Efex.DataType.FLASH, Efex.DataType.FLASH, Efex.DataType.FLASH), downs.map { it.dataType })
            assertEquals(listOf(65_536L, 131_072L, 150_000L), progress)

            // 20 字节命令头与最后一块数据逐字节正确
            val last = device.writes.size - 1
            assertArrayEquals(
                fesCommand(Efex.CMD_FES_DOWN, Efex.fesTrans(0x1100, 18_928, Efex.DataType.FLASH or Efex.DataType.TRANS_FINISH_TAG)),
                device.writes[last - 1],
            )
            assertArrayEquals(data.copyOfRange(131_072, 150_000), device.writes[last])

            // 设备上收到的内容和发出去的一致
            assertArrayEquals(data.copyOf(65_536), device.readFlash(0x1000, 128))
            // 每块后面读一次 13 字节 AWUS 应答（前面 5 次是握手）
            assertEquals(listOf(13, 13, 13), device.reads.drop(5))
        }
    }

    @Test
    fun fesDownWithATagTypeIsByteAddressed() {
        open(Efex.DeviceMode.SRV) { device, client ->
            client.fesDown(0x40, Efex.DataType.MBR, ByteArray(100_000))
            val downs = device.fesCommands(Efex.CMD_FES_DOWN)
            assertEquals(listOf(0x40L, 0x40L + 65_536), downs.map { it.addr })
            assertEquals(listOf(false, true), downs.map { it.isFinish })
        }
    }

    @Test
    fun fesDownStreamPullsDataFromTheCallback() {
        open(Efex.DeviceMode.SRV) { device, client ->
            val data = TestImageBuilder.random(70_000, 3)
            var pos = 0
            client.fesDownStream(0x800, Efex.DataType.FLASH, 70_000L) { buffer, count ->
                System.arraycopy(data, pos, buffer, 0, count)
                pos += count
            }
            assertEquals(70_000, pos)
            assertArrayEquals(data.copyOfRange(0, 65_536), device.readFlash(0x800, 128))
            assertArrayEquals(data.copyOfRange(65_536, 70_000), device.readFlash(0x880, 9).copyOfRange(0, 4_464))
            assertEquals(listOf(65_536, 4_464), device.fesCommands(Efex.CMD_FES_DOWN).map { it.length })
        }
    }

    @Test
    fun fesCommandsQueryVerifyAndSwitch() {
        open(Efex.DeviceMode.SRV) { device, client ->
            device.storageType = 3
            device.storageListMask = 0x15
            device.secureMode = 4
            device.flashSizeSectors = 32_768
            assertEquals(3, client.fesQueryStorage())
            assertEquals(0x15, client.fesQueryStorageList())
            assertEquals(4, client.fesQuerySecure())
            assertEquals(32_768L, client.fesProbeFlashSize())

            val data = TestImageBuilder.random(5_000, 11)
            client.fesDown(0x10, Efex.DataType.FLASH, data)
            val verify = client.fesVerifyValue(0x10, 5_000)
            assertTrue(verify.isCrcValid)
            // 设备按 add_sum 算 media_crc
            assertEquals(TestImageBuilder.addSum(data), verify.mediaCrc)

            device.verifyStatusMediaCrc = 7
            assertEquals(7L, client.fesVerifyStatus(Efex.DataType.ERASE).mediaCrc)

            client.fesFlashSetOnOff(0, true)
            client.fesFlashSetOnOff(0, false)
            client.fesFlashSwitch(3)
            client.fesToolMode(Efex.ToolMode.NORMAL, Efex.ToolMode.REBOOT)
            assertArrayEquals(fesCommand(Efex.CMD_FES_TOOL_MODE, Efex.fesToolMode(1, 2)), device.writes.last())
            assertEquals(1, device.fesCommands(Efex.CMD_FES_FLASH_SET_ON).size)
            assertEquals(1, device.fesCommands(Efex.CMD_FES_FLASH_SET_OFF).size)
            assertEquals(3L, device.fesCommands(Efex.CMD_FES_FLASH_SWITCH).single().addr)

            val up = client.fesUp(0, Efex.DataType.FLASH, 512)
            assertEquals(512, up.size)
        }
    }

    @Test
    fun nonZeroStatusIsAProtocolError() {
        open(Efex.DeviceMode.SRV) { device, client ->
            device.usbStatus = 1
            try {
                client.fesQueryStorage()
                fail("expected rejection")
            } catch (e: EfexException) {
                assertEquals(EfexError.PROTOCOL, e.error)
            }
        }
        open(Efex.DeviceMode.FEL) { device, client ->
            device.usbStatus = 2
            try {
                client.felWrite(0x2000, ByteArray(64))
                fail("expected rejection")
            } catch (e: EfexException) {
                assertEquals(EfexError.PROTOCOL, e.error)
            }
        }
    }

    @Test
    fun partialBulkReadsAreReassembled() {
        open(Efex.DeviceMode.SRV) { device, client ->
            device.maxReadPiece = 5
            device.returned.clear()
            client.fesDown(0x1000, Efex.DataType.FLASH, ByteArray(1_000))
            assertEquals(1_000, device.fesCommands(Efex.CMD_FES_DOWN).single().data.size)
            // 13 字节应答被拆成 5+5+3 三次短读，客户端循环读满
            assertEquals(listOf(5, 5, 3), device.returned)
        }
    }

    @Test
    fun commandsRequireTheMatchingDeviceMode() {
        open(Efex.DeviceMode.SRV) { _, client ->
            try {
                client.felWrite(0x2000, ByteArray(16))
                fail("expected rejection")
            } catch (e: EfexException) {
                assertEquals(EfexError.INVALID_DEVICE_MODE, e.error)
            }
        }
        open(Efex.DeviceMode.FEL) { _, client ->
            try {
                client.fesDown(0, Efex.DataType.MBR, ByteArray(16))
                fail("expected rejection")
            } catch (e: EfexException) {
                assertEquals(EfexError.INVALID_DEVICE_MODE, e.error)
            }
        }
        val fresh = EfexClient(FakeEfexDevice())
        try {
            fresh.felWrite(0x2000, ByteArray(16))
            fail("expected rejection")
        } catch (e: EfexException) {
            assertEquals(EfexError.INVALID_STATE, e.error)
        }
    }

    @Test
    fun cancellationAndBadLengthsStopBeforeAnythingIsSent() {
        open(Efex.DeviceMode.SRV) { device, client ->
            device.writes.clear()
            try {
                client.fesDownStream(0, Efex.DataType.FLASH, 4_096L, isCancelled = { true }) { _, _ -> }
                fail("expected cancellation")
            } catch (e: FlashCancelledException) {
                // expected
            }
            try {
                client.fesDownStream(0, Efex.DataType.FLASH, 0L) { _, _ -> }
                fail("expected rejection")
            } catch (e: EfexException) {
                assertEquals(EfexError.INVALID_PARAM, e.error)
            }
            assertTrue(device.writes.isEmpty())
        }
    }
}
