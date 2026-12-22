package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.FakeEfexDevice
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.TestImageBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用假设备回放整条烧录流程：FEL 引导 → 重连 → FES 烧写 → 收尾 */
class FlashSessionTest {
    private val events = mutableListOf<FlashEvent>()
    private var now = 0L
    private val sleeps = mutableListOf<Long>()

    private val sleeper: (Long) -> Unit = { sleeps.add(it); now += it }

    private fun request(
        mode: FlashMode,
        selected: List<String>? = null,
        verify: Boolean = true,
        postAction: PostAction = PostAction.REBOOT,
    ) = FlashRequest(mode, selected, verify, postAction)

    /** 可脚本化的设备后端：设备被关掉（FEL 设备执行 U-Boot 后消失）后，过 [reappearDelayMs] 以 [reappearsAs] 重新出现 */
    private inner class Backend : DeviceBackend {
        var attached: FakeEfexDevice? = FlashFixtures.felDevice()
        var reappearsAs: FakeEfexDevice? = fesDevice()
        var reappearDelayMs = 3_000L

        /** 打开时直接失败（USB 授权被拒 / 握手一直失败） */
        var openFailure: FlashError? = null
        private var reappearAt: Long? = null

        /** 下一台要接入的设备，见 [attachLater] */
        private var nextDevice: FakeEfexDevice? = null
        var openCalls = 0

        /** 第一次尝试打开设备的时刻 */
        var firstOpenAt: Long? = null

        fun fesDevice() = FakeEfexDevice(Efex.DeviceMode.SRV)

        /** 正在正常运行（ADB 接口）的设备：收到 reboot efex 后过 [reappearDelayMs] 以 [reappearsAs] 出现 */
        var adbAttached = false
        var adbResult: EfexTrigger = EfexTrigger.ACKNOWLEDGED

        /** reboot efex 直接失败 */
        var adbFailure: FlashError? = null
        val adbTriggers = mutableListOf<Int>()

        /** 模拟拔插：失败次数到达这个数之后，设备先消失两次扫描再回来（id 不变），之后 reboot efex 就能成功 */
        var replugAfterFailures = 0
        private var replugGap = 0

        override fun scanAdbDevices(): List<DeviceLocation> {
            if (replugGap > 0) {
                replugGap--
                return emptyList()
            }
            if (replugAfterFailures > 0 && adbTriggers.size >= replugAfterFailures) {
                replugAfterFailures = 0
                replugGap = 2
                adbFailure = null
                return emptyList()
            }
            return if (adbAttached) listOf(DeviceLocation(2, "running")) else emptyList()
        }

        override fun rebootToEfex(location: DeviceLocation): EfexTrigger {
            adbTriggers += location.id
            adbFailure?.let { throw it }
            adbAttached = false
            reappearAt = now + reappearDelayMs
            return adbResult
        }

        /** 现在没有设备，过 [delayMs] 才接上 [device]；它之后断开时再以 [thenReappearsAs] 出现 */
        fun attachLater(delayMs: Long, device: FakeEfexDevice, thenReappearsAs: FakeEfexDevice? = fesDevice()) {
            attached = null
            nextDevice = device
            reappearsAs = thenReappearsAs
            reappearAt = now + delayMs
        }

        override fun scanDevices(): List<DeviceLocation> {
            if (attached?.isOpen == false && reappearAt == null) {
                attached = null
                reappearAt = now + reappearDelayMs
            }
            val due = reappearAt
            if (attached == null && due != null && now >= due) {
                attached = nextDevice ?: reappearsAs
                nextDevice = null
                reappearAt = null
            }
            return attached?.let { listOf(DeviceLocation(1, "fake")) } ?: emptyList()
        }

        override fun openDevice(location: DeviceLocation): EfexSession {
            openCalls++
            if (firstOpenAt == null) firstOpenAt = now
            openFailure?.let { throw it }
            val device = attached ?: throw FlashError(FlashErrorKind.DEVICE_DISCONNECTED, "设备已断开")
            val client = EfexClient(device)
            try {
                client.verifyDevice()
            } catch (e: Exception) {
                client.close()
                throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "握手失败: ${e.message}", e)
            }
            return EfexSession(location, client)
        }
    }

    private fun Backend.start(packer: FirmwarePacker, request: FlashRequest) {
        FlashSession(packer, request, this, { events.add(it) }, sleeper, clock = { now }).run()
    }

    private fun stages() = events.filterIsInstance<FlashEvent.StageStarted>().map { it.stage }

    /** 依次发出的阶段列表：连上设备前是"准备 → 连接"，连上后才是完整列表 */
    private fun definedStages() = events.filterIsInstance<FlashEvent.StagesDefined>().map { it.stages }

    private fun failure(): FlashError {
        val last = events.last()
        if (last !is FlashEvent.Failed) throw AssertionError("last event is $last; logs:\n" + events.filterIsInstance<FlashEvent.Log>().joinToString("\n") { it.message })
        return last.error
    }

    private fun logs(text: String) = events.filterIsInstance<FlashEvent.Log>().filter { it.message.contains(text) }

    private fun partitionNames() = events.filterIsInstance<FlashEvent.PartitionStarted>().map { it.name }

    /** 阶段事件的先后顺序，如 Started:INIT, Started:CONNECT_DEVICE, Completed:INIT … */
    private fun stageEvents() = events.mapNotNull {
        when (it) {
            is FlashEvent.StageStarted -> "Started:${it.stage}"
            is FlashEvent.StageCompleted -> "Completed:${it.stage}"
            else -> null
        }
    }

    /** 把 FES 命令序列压缩成标签：下载标出数据类型，其余标出命令字 */
    private fun shape(device: FakeEfexDevice) = device.fes.map { c ->
        if (c.cmd == Efex.CMD_FES_DOWN) "DOWN:${c.dataType.toString(16)}" else "CMD:${c.cmd.toString(16)}"
    }

    private val fullFesShape = listOf(
        "CMD:230", "CMD:209", "CMD:20e",
        "DOWN:7f04", "CMD:20d",
        "DOWN:7f01", "CMD:20d",
        "CMD:20a",
        "DOWN:8000", "DOWN:8000", "DOWN:8000", "CMD:20c",
        "DOWN:8000", "CMD:20c",
        "DOWN:8000", "DOWN:8000", "CMD:20c",
        "CMD:20b",
        "DOWN:7f02", "CMD:20d",
        "DOWN:7f03", "CMD:20d",
        "CMD:20f",
    )

    /** 日志第一行写明选项：导出的报告离了界面也看得出是哪种模式烧的 */
    @Test
    fun theLogBeginsWithTheChosenOptions() {
        val cases = listOf(
            request(FlashMode.PARTITION, selected = listOf("boot", "UDISK")) to "烧录选项：指定分区（2 个）；回读校验开；烧后重启",
            request(FlashMode.KEEP_DATA) to "烧录选项：保留数据升级；回读校验开；烧后重启",
            request(FlashMode.PARTITION_ERASE, verify = false) to "烧录选项：分区擦除升级；回读校验关；烧后重启",
            request(FlashMode.FULL_ERASE, postAction = PostAction.POWEROFF) to "烧录选项：全盘擦除升级；回读校验开；烧后关机",
            request(FlashMode.FULL_ERASE, postAction = PostAction.NONE) to "烧录选项：全盘擦除升级；回读校验开；烧后保持现状",
        )
        for ((flashRequest, expected) in cases) {
            events.clear()
            val built = FlashFixtures.build()
            TestImageBuilder.withPacker(built.image) { packer -> Backend().start(packer, flashRequest) }
            assertTrue("last event for $expected", events.last() is FlashEvent.Finished)
            assertEquals(expected, events.filterIsInstance<FlashEvent.Log>().first().message)
        }
    }

    @Test
    fun aFelDeviceIsBootedThroughFesAndFlashedEndToEnd() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fel = backend.attached!!
            backend.start(packer, request(FlashMode.PARTITION_ERASE))
            val fes = backend.reappearsAs!!

            // --- 事件序列
            assertEquals(listOf(Stage.UNTIL_DEVICE, Stage.FOR_FEL), definedStages())
            assertEquals(
                listOf("Started:INIT", "Completed:INIT", "Started:CONNECT_DEVICE", "Completed:CONNECT_DEVICE"),
                stageEvents().take(4),
            )
            assertEquals(Stage.FOR_FEL, stages())
            assertEquals(Stage.FOR_FEL, events.filterIsInstance<FlashEvent.StageCompleted>().map { it.stage })
            val finished = events.last() as FlashEvent.Finished
            assertEquals(PostAction.REBOOT, finished.postAction)
            assertEquals(0, finished.verificationFailures)
            assertEquals(listOf("boot", "private", "UDISK"), partitionNames())
            assertTrue(events.filterIsInstance<FlashEvent.Progress>().all { it.overallPercent in 0f..100f })
            assertTrue(logs("固件完整性检查通过").isNotEmpty())

            // --- FEL 阶段：邮箱清零 → fes1 → 执行 → 轮询 → 配置槽位 → U-Boot（已打补丁）→ 执行
            val fes1 = packer.readFully(packer.findByName("fes")!!)
            val uboot = packer.readFully(packer.findByName("uboot")!!)
            val dtb = packer.readFully(packer.findByName("dtb")!!)
            val sysConfig = packer.readFully(packer.findByName("sys_config_bin")!!)
            assertEquals(
                listOf(
                    Efex.CMD_VERIFY_DEVICE to 0L,
                    Efex.CMD_FEL_WRITE to FlashFixtures.FES_RET,
                    Efex.CMD_FEL_WRITE to FlashFixtures.FES_RUN,
                    Efex.CMD_FEL_EXEC to FlashFixtures.FES_RUN,
                    Efex.CMD_FEL_READ to FlashFixtures.FES_RET,
                    Efex.CMD_FEL_READ to FlashFixtures.FES_RET,
                    Efex.CMD_FEL_READ to FlashFixtures.FES_RET,
                    Efex.CMD_FEL_WRITE to FlashFixtures.UBOOT_RUN + 2 * 1024 * 1024,
                    Efex.CMD_FEL_WRITE to FlashFixtures.UBOOT_RUN + 3 * 1024 * 1024,
                    Efex.CMD_FEL_WRITE to FlashFixtures.UBOOT_RUN,
                    Efex.CMD_FEL_EXEC to FlashFixtures.UBOOT_RUN,
                ),
                fel.fel.map { it.cmd to it.addr },
            )
            val writes = fel.fel.filter { it.cmd == Efex.CMD_FEL_WRITE }
            assertArrayEquals(ByteArray(136), writes[0].data)
            assertArrayEquals(fes1, writes[1].data)
            assertArrayEquals(dtb, writes[2].data)
            assertArrayEquals(sysConfig, writes[3].data)
            // work_mode 被改成 USB 烧录模式，其余字节不变
            assertArrayEquals(uboot.copyOf().also { it[224] = 0x10 }, writes[4].data)
            assertFalse(fel.isOpen)
            // FEL 设备只握手一次，重连后与 FES 设备握手一次
            assertEquals(2, backend.openCalls)
            // DRAM 轮询间隔 1 秒；重连前先等 2 秒，之后每秒重试
            assertEquals(listOf(1_000L, 1_000L, 1_000L), sleeps.take(3))
            assertEquals(2_000L, sleeps[3])

            // --- FES 阶段：查询 → 擦除标志 → MBR → 分区 → Boot 组件 → 重启
            assertEquals(fullFesShape, shape(fes))
            val downs = fes.fesCommands(Efex.CMD_FES_DOWN)
            // 分区擦除升级的擦除标志是 1
            assertArrayEquals(byteArrayOf(1, 0, 0, 0) + ByteArray(12), downs[0].data)
            assertArrayEquals(packer.readFully(packer.findByName("mbr")!!), downs[1].data)
            // Boot1 = U-Boot，Boot0 = SPI NOR 版 boot0
            assertArrayEquals(uboot, downs[8].data)
            assertArrayEquals(packer.readFully(packer.findByName("boot0_nor")!!), downs[9].data)
            assertArrayEquals(Efex.fesToolMode(Efex.ToolMode.NORMAL, Efex.ToolMode.REBOOT), fes.fes.last().param)
            val verifies = fes.fesCommands(Efex.CMD_FES_VERIFY_VALUE)
            assertEquals(
                listOf(FlashFixtures.BOOT_SECTOR to 150_000L, FlashFixtures.PRIVATE_SECTOR to 3_000L, FlashFixtures.UDISK_SECTOR to 70_000L),
                verifies.map { it.addr to FakeEfexDevice.u32(it.param, 4) },
            )

            // 设备 flash 上的内容就是镜像里的分区
            assertArrayEquals(built.boot, fes.readFlash(FlashFixtures.BOOT_SECTOR, 294).copyOfRange(0, built.boot.size))
            assertArrayEquals(built.private, fes.readFlash(FlashFixtures.PRIVATE_SECTOR, 6).copyOfRange(0, built.private.size))
            assertArrayEquals(built.udisk, fes.readFlash(FlashFixtures.UDISK_SECTOR, 137).copyOfRange(0, built.udisk.size))
            assertFalse(fes.isOpen)
        }
    }

    @Test
    fun aDeviceAlreadyInFesModeSkipsTheFelStages() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fes = backend.fesDevice()
            backend.attached = fes
            backend.start(packer, request(FlashMode.KEEP_DATA, postAction = PostAction.NONE))

            assertEquals(listOf(Stage.UNTIL_DEVICE, Stage.FOR_FES), definedStages())
            assertEquals(Stage.FOR_FES, stages())
            assertEquals(1, backend.openCalls)
            // 保留数据升级：不烧 UDISK 和 private，擦除标志为 0，不做任何操作（NONE）时不发 tool_mode
            assertEquals(listOf("boot"), partitionNames())
            assertArrayEquals(ByteArray(16), fes.fesCommands(Efex.CMD_FES_DOWN).first().data)
            assertFalse(shape(fes).contains("CMD:20f"))
        }
    }

    @Test
    fun partitionModeSendsNoEraseFlagAndOnlyTheSelectedPartitions() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fes = backend.fesDevice()
            backend.attached = fes
            backend.start(packer, request(FlashMode.PARTITION, listOf("UDISK"), verify = false, postAction = PostAction.POWEROFF))

            assertEquals(listOf("UDISK"), partitionNames())
            assertFalse(shape(fes).contains("DOWN:7f04"))
            assertTrue(fes.fesCommands(Efex.CMD_FES_VERIFY_STATUS).none { FakeEfexDevice.u32(it.param, 8) == Efex.DataType.ERASE.toLong() })
            // 关闭校验时没有回读
            assertTrue(fes.fesCommands(Efex.CMD_FES_VERIFY_VALUE).isEmpty())
            assertArrayEquals(Efex.fesToolMode(Efex.ToolMode.NORMAL, Efex.ToolMode.POWEROFF), fes.fes.last().param)
        }
    }

    @Test
    fun anIntegrityFailureStopsBeforeTheDeviceIsTouched() {
        val built = FlashFixtures.build(bootVerifySum = 0xdeadbeefL)
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.start(packer, request(FlashMode.FULL_ERASE))

            assertEquals(FlashErrorKind.FIRMWARE_FORMAT, failure().kind)
            assertTrue(failure().message!!.contains("完整性检查"))
            assertTrue(failure().message!!.contains("boot"))
            assertEquals(0, backend.openCalls)
            assertTrue(backend.attached!!.fel.isEmpty())
            // 坏固件在"准备固件"阶段就被拦下，不会进入"连接设备"
            assertEquals(listOf(Stage.INIT), stages())
        }
    }

    @Test
    fun aDeviceAttachedAfterStartIsPickedUpAutomatically() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fes = backend.fesDevice()
            // 点"开始烧录"时还没有设备，5 秒后才以 FES 模式接上
            backend.attachLater(5_000, fes)
            backend.start(packer, request(FlashMode.PARTITION_ERASE))

            assertEquals(listOf(Stage.UNTIL_DEVICE, Stage.FOR_FES), definedStages())
            assertEquals(1, backend.openCalls)
            assertEquals(
                listOf("Started:INIT", "Completed:INIT", "Started:CONNECT_DEVICE", "Completed:CONNECT_DEVICE"),
                stageEvents().take(4),
            )
            assertTrue(logs("等待设备接入").isNotEmpty())
            // 等待期间每秒看一次，设备一出现（第 5 秒）就打开，不再多等
            assertEquals(listOf(1_000L, 1_000L, 1_000L, 1_000L, 1_000L), sleeps.take(5))
            assertEquals(5_000L, backend.firstOpenAt)
            assertTrue(events.last() is FlashEvent.Finished)
            assertEquals(fullFesShape, shape(fes))
        }
    }

    @Test
    fun aFelDeviceAttachedAfterStartIsBootedNormally() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.attachLater(2_000, FlashFixtures.felDevice())
            backend.start(packer, request(FlashMode.FULL_ERASE))

            assertEquals(Stage.FOR_FEL, stages())
            assertEquals(2_000L, backend.firstOpenAt)
            // FEL 设备握手一次，重连后与 FES 设备握手一次
            assertEquals(2, backend.openCalls)
            assertTrue(events.last() is FlashEvent.Finished)
        }
    }

    @Test
    fun denyingUsbPermissionStopsTheWaitImmediately() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend().apply { openFailure = FlashError(FlashErrorKind.PERMISSION_DENIED, "未获得 USB 设备访问权限") }
            backend.start(packer, request(FlashMode.FULL_ERASE))

            assertEquals(FlashErrorKind.PERMISSION_DENIED, failure().kind)
            // 不会反复弹授权
            assertEquals(1, backend.openCalls)
            assertTrue(sleeps.isEmpty())
        }
    }

    @Test
    fun cancellingWhileWaitingForADeviceOpensNothing() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.attached = null
            backend.reappearsAs = null
            lateinit var session: FlashSession
            // 第一次等待就要求取消
            session = FlashSession(packer, request(FlashMode.FULL_ERASE), backend, { events.add(it) }, { session.cancel() }, clock = { now })
            session.run()

            assertEquals(FlashErrorKind.CANCELLED, failure().kind)
            assertEquals(0, backend.openCalls)
        }
    }

    @Test
    fun aDramInitFailureIsReported() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.attached!!.dramInitFail = true
            backend.start(packer, request(FlashMode.FULL_ERASE))

            assertEquals(FlashErrorKind.DRAM_INIT_FAILED, failure().kind)
            // 失败在第 3 次轮询时被发现，之后没有再碰设备
            assertEquals(3, backend.attached!!.fel.count { it.cmd == Efex.CMD_FEL_READ })
            assertFalse(backend.attached!!.fel.any { it.cmd == Efex.CMD_FEL_WRITE && it.addr == FlashFixtures.UBOOT_RUN })
        }
    }

    @Test
    fun ubootNotComingBackTimesOut() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            // 设备再也不出现
            Backend().apply {
                reappearsAs = null
                reappearDelayMs = 10_000
            }.start(packer, request(FlashMode.FULL_ERASE))
            assertEquals(FlashErrorKind.UBOOT_STARTUP_TIMEOUT, failure().kind)
            assertTrue(failure().message!!.contains("U-Boot 启动超时"))

            // 设备回来了但一直是 FEL 模式
            events.clear()
            sleeps.clear()
            Backend().apply { reappearsAs = FlashFixtures.felDevice() }.start(packer, request(FlashMode.FULL_ERASE))
            assertEquals(FlashErrorKind.UBOOT_STARTUP_TIMEOUT, failure().kind)
            assertTrue(failure().message!!.contains("重新连接/授权超时"))
        }
    }

    @Test
    fun aBadFlashIsReportedAsVerificationFailuresNotAsAnError() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fes = backend.fesDevice().also { it.corruptWrites = true }
            backend.reappearsAs = fes
            backend.attached = fes
            backend.start(packer, request(FlashMode.FULL_ERASE))

            val finished = events.last() as FlashEvent.Finished
            assertEquals(3, finished.verificationFailures)
            assertTrue(logs("回读校验没有通过").isNotEmpty())
        }
    }

    @Test
    fun cancellingBeforeTheRunOpensNothing() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val session = FlashSession(packer, request(FlashMode.FULL_ERASE), backend, { events.add(it) }, sleeper, clock = { now })
            session.cancel()
            session.run()
            assertEquals(FlashErrorKind.CANCELLED, failure().kind)
            assertEquals(0, backend.openCalls)
        }
    }

    @Test
    fun aRunningDeviceIsRebootedIntoFlashModeOverAdb() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fes = backend.fesDevice()
            backend.attached = null
            backend.reappearsAs = fes
            backend.adbAttached = true
            backend.start(packer, request(FlashMode.PARTITION_ERASE))

            // PhoenixSuit 的"一键刷机"：先让运行中的设备 reboot efex，它重启后以 FES 模式出现，接着照常烧写
            assertEquals(listOf(2), backend.adbTriggers)
            assertTrue(logs("reboot efex").isNotEmpty())
            assertTrue(logs("设备已接受 reboot efex").isNotEmpty())
            assertEquals(3_000L, backend.firstOpenAt)
            assertEquals(1, backend.openCalls)
            assertEquals(Stage.FOR_FES, stages())
            assertEquals(fullFesShape, shape(fes))
            assertTrue(events.last() is FlashEvent.Finished)
        }
    }

    @Test
    fun anAdbFailureIsRetriedAFewTimesAndThenLeftToTheUser() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.attached = null
            backend.reappearsAs = null
            backend.adbAttached = true
            backend.adbFailure = FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "设备没有响应 ADB（超时）")
            backend.start(packer, request(FlashMode.FULL_ERASE))

            // ADB 这条路走不通不算烧录失败：仍然等用户手动让设备进烧录模式，直到超时
            assertEquals(FlashErrorKind.NO_DEVICE, failure().kind)
            assertEquals(FlashSession.ADB_TRIGGER_ATTEMPTS, backend.adbTriggers.size)
            assertEquals(FlashSession.ADB_TRIGGER_ATTEMPTS, logs("通过 ADB 让设备进入烧录模式失败").size)
            assertEquals(1, logs("请手动让设备进入 FEL 或烧录模式").size)
            assertEquals(0, backend.openCalls)
        }
    }

    @Test
    fun aRepluggedDeviceGetsFreshAttempts() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fes = backend.fesDevice()
            backend.attached = null
            backend.reappearsAs = fes
            backend.adbAttached = true
            backend.adbFailure = FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "设备没有响应 ADB（超时）")
            backend.replugAfterFailures = FlashSession.ADB_TRIGGER_ATTEMPTS
            backend.start(packer, request(FlashMode.PARTITION_ERASE))

            // 三次都失败之后用户把板子拔插了一遍：id 没变，但算重新接入，再给一轮机会，这次成功
            assertEquals(List(FlashSession.ADB_TRIGGER_ATTEMPTS + 1) { 2 }, backend.adbTriggers)
            assertEquals(1, logs("重新接入").size)
            assertTrue(logs("设备已接受 reboot efex").isNotEmpty())
            assertEquals(1, logs("请手动让设备进入 FEL 或烧录模式").size)
            assertEquals(1, backend.openCalls)
            assertTrue(events.last() is FlashEvent.Finished)
        }
    }

    @Test
    fun aDeviceAlreadyInFlashModeIsNotRebootedOverAdb() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.attached = backend.fesDevice()
            backend.adbAttached = true
            backend.start(packer, request(FlashMode.KEEP_DATA))

            // 已经在烧录模式的设备直接用，不绕 ADB
            assertTrue(backend.adbTriggers.isEmpty())
            assertEquals(1, backend.openCalls)
            assertTrue(events.last() is FlashEvent.Finished)
        }
    }

    @Test
    fun missingEntriesAndMissingDevicesAreReported() {
        TestImageBuilder.withPacker(TestImageBuilder.image(entries = emptyList())) { packer ->
            Backend().start(packer, request(FlashMode.FULL_ERASE))
            assertEquals(FlashErrorKind.FIRMWARE_ENTRY_MISSING, failure().kind)
            assertTrue(failure().message!!.contains("fes1"))
        }
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            events.clear()
            Backend().apply {
                attached = null
                reappearsAs = null
            }.start(packer, request(FlashMode.FULL_ERASE))
            // 一直没有设备：等满时限后报"未检测到设备"
            assertEquals(FlashErrorKind.NO_DEVICE, failure().kind)
            assertTrue(failure().message!!.contains("超时"))
            assertEquals(FlashSession.DEVICE_WAIT_MAX_MS, now)
        }
    }

    @Test
    fun anEmptySelectionIsRejectedUpFront() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.start(packer, request(FlashMode.PARTITION, emptyList()))
            assertEquals(FlashErrorKind.FIRMWARE_ENTRY_MISSING, failure().kind)
            assertTrue(failure().message!!.contains("没有勾选"))
            assertEquals(0, backend.openCalls)
        }
    }

    @Test
    fun aDeviceThatCannotBeOpenedFailsAfterTheGracePeriod() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            backend.attached = backend.fesDevice()
            backend.openFailure = FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "与设备握手失败")
            backend.start(packer, request(FlashMode.FULL_ERASE))
            // 每秒重试，宽限期一到就报错，不占满整个等待时限
            assertEquals(FlashErrorKind.DEVICE_OPEN_FAILED, failure().kind)
            assertTrue(failure().message!!.contains("设备已连接，但无法与它通信"))
            assertEquals(FlashSession.UNUSABLE_DEVICE_MAX_MS, now)
            assertEquals(61L, backend.openCalls.toLong())
        }
    }

    @Test
    fun aDeviceThatDropsMidWayIsReportedAsDisconnected() {
        val built = FlashFixtures.build()
        TestImageBuilder.withPacker(built.image) { packer ->
            val backend = Backend()
            val fes = backend.fesDevice()
            backend.attached = fes
            // 擦除标志一下发设备就掉线
            fes.dropAfterCmd = Efex.CMD_FES_DOWN
            backend.start(packer, request(FlashMode.FULL_ERASE))
            assertEquals(FlashErrorKind.DEVICE_DISCONNECTED, failure().kind)
        }
    }
}
