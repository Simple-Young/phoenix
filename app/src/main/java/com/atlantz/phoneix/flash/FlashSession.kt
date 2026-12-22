package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.Efex.DeviceMode
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.efex.FlashCancelledException
import com.atlantz.phoneix.firmware.FirmwareFormatException
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.ImageFileInfo
import java.io.IOException

/**
 * 一次完整烧录的编排（移植自 OpenixCLI flash/mod.rs 的 Flasher）。
 *
 * 顺序：先在固件侧把一切准备好（必需条目、MBR、分区规划、完整性预检），再打开设备；
 * 这样坏固件在碰到板子之前就会被拒绝。
 *
 * [run] 是阻塞的，必须在单独的烧录线程上调用；界面通过 [emit] 收到全部事件。
 * 平台差异（USB 权限、设备发现）都藏在 [DeviceBackend] 里。
 */
class FlashSession(
    private val firmware: FirmwarePacker,
    private val request: FlashRequest,
    private val backend: DeviceBackend,
    private val emit: (FlashEvent) -> Unit,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /** 固件侧预先准备好的数据 */
    private class Prepared(
        val fes: ByteArray,
        val uboot: ByteArray,
        val dtb: ByteArray?,
        val sysConfig: ByteArray,
        val boardConfig: ByteArray?,
        val mbrData: ByteArray,
        val plan: PartitionPlanner.Plan,
    )

    private val log = FlashReporter(emit)
    private val progress = ProgressTracker(log, clock)

    @Volatile
    private var cancelled = false

    /** 请求取消；下一次检查点（每个 64KB 块之间、每个阶段之间）生效 */
    fun cancel() {
        cancelled = true
    }

    fun run() {
        try {
            runInner()
        } catch (t: Throwable) {
            emit(FlashEvent.Failed(FlashError.from(t)))
        }
    }

    private fun runInner() {
        // 设备处于什么模式要连上才知道：先按"准备 → 连接"显示，连上后再换成完整列表
        emit(FlashEvent.StagesDefined(Stage.UNTIL_DEVICE))
        progress.define(Stage.UNTIL_DEVICE, provisional = true)

        log.info(describeRequest(request))
        progress.begin(Stage.INIT)
        val prepared = prepareFirmware()
        log.info("固件已就绪：${prepared.plan.partitions.size} 个分区，共 ${prepared.plan.partitions.sumOf { it.dataLength }} 字节")
        progress.complete(Stage.INIT)

        var session = openFirstDevice()
        val stages = if (session.mode == DeviceMode.FEL) Stage.FOR_FEL else Stage.FOR_FES
        emit(FlashEvent.StagesDefined(stages))
        progress.define(stages)

        if (session.mode == DeviceMode.FEL) {
            session = bootToFes(session, prepared)
        } else if (session.mode != DeviceMode.SRV) {
            session.close()
            throw FlashError(
                FlashErrorKind.INVALID_DEVICE_MODE,
                "设备模式 ${session.mode} 不受支持，请让设备进入 FEL 或 FES 模式",
            )
        }

        val outcome = try {
            runFes(session.client, prepared)
        } finally {
            runCatching { session.close() }
        }

        log.success(
            when (request.postAction) {
                PostAction.REBOOT -> "烧录完成，设备将重启"
                PostAction.POWEROFF -> "烧录完成，设备将关机"
                PostAction.NONE -> "烧录完成"
            },
        )
        emit(FlashEvent.Finished(request.postAction, outcome.verificationFailures))
    }

    // ---------------------------------------------------------------- 固件侧准备

    /** 日志的第一行：这次按什么选项烧。导出的报告离了界面也要看得出模式（分区清单因模式而异） */
    private fun describeRequest(request: FlashRequest): String {
        val mode = when (request.mode) {
            FlashMode.PARTITION -> "指定分区（${request.selectedPartitions?.size ?: 0} 个）"
            FlashMode.KEEP_DATA -> "保留数据升级"
            FlashMode.PARTITION_ERASE -> "分区擦除升级"
            FlashMode.FULL_ERASE -> "全盘擦除升级"
        }
        val post = when (request.postAction) {
            PostAction.REBOOT -> "重启"
            PostAction.POWEROFF -> "关机"
            PostAction.NONE -> "保持现状"
        }
        return "烧录选项：$mode；回读校验${if (request.verify) "开" else "关"}；烧后$post"
    }

    /** ⓪ 解析 MBR、规划分区、按校验文件预检；任何一步失败都不会打开设备 */
    private fun prepareFirmware(): Prepared {
        log.info("正在准备固件…")
        val fes = readFully(namedEntry("fes", "fes1（FES/FES_1-0000000000）"), "fes1")
        val uboot = readFully(namedEntry("uboot", "U-Boot（12345678/UBOOT_0000000000）"), "U-Boot")
        val dtb = firmware.findByName("dtb")?.let { readFully(it, "DTB") }
        val sysConfig = readFully(namedEntry("sys_config_bin", "sys_config.bin（COMMON/SYS_CONFIG_BIN00）"), "sys_config.bin")
        val boardConfig = firmware.findByName("board_config")?.let { readFully(it, "board_config") }
        val mbrData = readFully(namedEntry("mbr", "分区表 sunxi_mbr（12345678/1234567890___MBR）"), "sunxi_mbr")
        checkCancelled()

        val check = FirmwarePreflight.planAndCheck(firmware, mbrData, request, log, ::isCancelled)
        checkCancelled()

        return Prepared(fes, uboot, dtb, sysConfig, boardConfig, mbrData, check.plan)
    }

    // ---------------------------------------------------------------- 设备

    /**
     * ① 等设备接入并打开。
     *
     * 和 PhoenixSuit 一样，可以先点"开始烧录"、再让设备进入烧录模式：这里每秒看一次，
     * 出现能握手的设备就自动继续，最多等 [DEVICE_WAIT_MAX_MS]。
     * 期间看到正在正常运行的全志设备（ADB 接口），就像 PhoenixSuit 那样让它 `reboot efex`。
     * 设备看得到却一直打不开（握手失败、被别的程序占用）时，重试 [UNUSABLE_DEVICE_MAX_MS] 后报错；
     * 用户拒绝 USB 授权则立即停止。
     */
    private fun openFirstDevice(): EfexSession {
        progress.begin(Stage.CONNECT_DEVICE)
        val waitDeadline = clock() + DEVICE_WAIT_MAX_MS
        var lastError: FlashError? = null
        var unusableSince = NOT_WAITING
        var attempt = 0

        // 通过 ADB 让运行中的设备重启进烧录模式：每台设备最多试几次，两次之间留出重启时间。
        // 拔插之后设备的 id 不变（按 USB 口算的），所以按"上一次扫描时在不在"认出重新接入的设备，重新给它机会
        val adbAttempts = mutableMapOf<Int, Int>()
        var runningSeen = emptySet<Int>()
        var lastTriggerAt: Long? = null
        while (true) {
            checkCancelled()
            attempt++
            val devices = try {
                backend.scanDevices()
            } catch (e: Exception) {
                emptyList()
            }
            val now = clock()
            if (devices.isEmpty()) {
                unusableSince = NOT_WAITING
                if (attempt == 1) log.info("等待设备接入…")
                val running = try {
                    backend.scanAdbDevices()
                } catch (e: Exception) {
                    emptyList()
                }
                val target = running.firstOrNull()
                val ids = running.map { it.id }.toSet()
                for (id in ids - runningSeen) {
                    if (adbAttempts.remove(id) != null && target != null && target.id == id) {
                        log.info("运行中的设备 ${target.name} 重新接入，再试一次让它进入烧录模式")
                    }
                }
                runningSeen = ids
                val sinceLast = lastTriggerAt?.let { now - it } ?: Long.MAX_VALUE
                val nextTries = target?.let { (adbAttempts[it.id] ?: 0) + 1 } ?: 0
                if (target != null && nextTries <= ADB_TRIGGER_ATTEMPTS && sinceLast >= adbTriggerGapMs(nextTries)) {
                    adbAttempts[target.id] = nextTries
                    lastTriggerAt = now
                    triggerEfexOverAdb(target, nextTries)
                }
            } else {
                if (unusableSince == NOT_WAITING) {
                    unusableSince = now
                    log.info("检测到设备，正在连接…")
                }
                // 烧录模式的设备在时不去看 ADB 设备；之后再看时一律当作刚接入
                runningSeen = emptySet()
                val result = tryOpen(devices, attempt)
                lastError = result.error
                val session = result.session
                if (session != null) {
                    log.debug("已打开设备 ${session.location.name}，模式=${modeName(session.mode)}")
                    progress.complete(Stage.CONNECT_DEVICE)
                    return session
                }
                if (now - unusableSince >= UNUSABLE_DEVICE_MAX_MS) {
                    throw FlashError(
                        FlashErrorKind.DEVICE_OPEN_FAILED,
                        "设备已连接，但无法与它通信（重试了 $attempt 次）: ${lastError?.message ?: "无法与设备握手"}",
                        lastError,
                    )
                }
            }
            if (now >= waitDeadline) {
                throw FlashError(FlashErrorKind.NO_DEVICE, "等待设备超时（${DEVICE_WAIT_MAX_MS / 60_000} 分钟内没有检测到可烧录的全志设备）")
            }
            sleeper(DEVICE_POLL_MS)
        }
    }

    /**
     * PhoenixSuit"一键刷机"的核心：对正在运行的设备执行 `adb reboot efex`，让它自己重启进烧录模式。
     * 失败不算整个烧录失败：用户仍然可以手动让设备进 FEL / 烧录模式。
     */
    private fun triggerEfexOverAdb(target: DeviceLocation, tries: Int) {
        log.info("检测到正在运行的设备 ${target.name}，通过 ADB 让它重启进入烧录模式（reboot efex）…")
        try {
            when (backend.rebootToEfex(target)) {
                EfexTrigger.ACKNOWLEDGED -> log.info("设备已接受 reboot efex，等待它以烧录模式重新出现…")
                EfexTrigger.SENT -> log.info("reboot efex 已发出（设备没有应答，应该正在重启）…")
            }
        } catch (e: FlashError) {
            log.warn("通过 ADB 让设备进入烧录模式失败：${e.message}")
            if (tries >= ADB_TRIGGER_ATTEMPTS) log.warn("不再重试，请手动让设备进入 FEL 或烧录模式")
        }
    }

    /** 一次扫描里的打开结果 */
    private class OpenAttempt(val session: EfexSession?, val error: FlashError?)

    /**
     * 逐台打开并握手，返回第一台能用的；多台时优先已经处于 FES 模式的，每台设备只打开一次。
     * 上次烧录中断后设备可能还停在 U-Boot（FES）里：遇到就直接用，否则记住第一台 FEL 设备。
     */
    private fun tryOpen(devices: List<DeviceLocation>, attempt: Int): OpenAttempt {
        var lastError: FlashError? = null
        var felSession: EfexSession? = null
        for (device in devices) {
            val session = try {
                backend.openDevice(device)
            } catch (e: FlashError) {
                // 用户明确拒绝授权：再弹下去没有意义
                if (e.kind == FlashErrorKind.PERMISSION_DENIED) throw e
                lastError = e
                log.debug("第 $attempt 次连接：打开设备 ${device.name} 失败: ${e.message}")
                continue
            } catch (e: EfexException) {
                lastError = FlashError.from(e)
                log.debug("第 $attempt 次连接：与设备 ${device.name} 握手失败: ${e.message}")
                continue
            }
            when (session.mode) {
                DeviceMode.SRV -> {
                    felSession?.close()
                    return OpenAttempt(session, null)
                }

                DeviceMode.FEL -> {
                    if (felSession == null) {
                        felSession = session
                    } else {
                        session.close()
                    }
                }

                else -> session.close()
            }
        }
        felSession?.let { return OpenAttempt(it, null) }
        return OpenAttempt(null, lastError ?: FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "无法与设备握手"))
    }

    private fun bootToFes(felSession: EfexSession, prepared: Prepared): EfexSession {
        val booter = FelBooter(felSession.client, log, sleeper, clock)

        progress.begin(Stage.FEL_DRAM)
        booter.initDram(prepared.fes)
        progress.complete(Stage.FEL_DRAM)

        progress.begin(Stage.FEL_UBOOT)
        booter.downloadUboot(prepared.uboot, prepared.dtb, prepared.sysConfig, prepared.boardConfig)
        log.info("U-Boot 已传输（${prepared.uboot.size} 字节）")
        progress.complete(Stage.FEL_UBOOT)

        progress.begin(Stage.FEL_RECONNECT)
        runCatching { felSession.close() }
        val session = reconnectFes()
        progress.complete(Stage.FEL_RECONNECT)
        return session
    }

    /**
     * ⑤ 等 U-Boot 起来后设备以 FES 模式重新出现。
     * 设备消失超过 [UBOOT_STARTUP_TIMEOUT_MS] 视为启动失败；整体上限 [RECONNECT_MAX_MS]
     * 留给用户在系统弹窗里授予 USB 权限。
     */
    private fun reconnectFes(): EfexSession {
        log.info("等待 U-Boot 启动并以 FES 模式重新出现…")
        if (RECONNECT_INITIAL_DELAY_MS > 0) sleeper(RECONNECT_INITIAL_DELAY_MS)

        val overallDeadline = clock() + RECONNECT_MAX_MS
        var lastSeen = clock()
        var attempt = 0
        while (true) {
            checkCancelled()
            attempt++
            val devices = try {
                backend.scanDevices()
            } catch (e: Exception) {
                emptyList()
            }
            if (devices.isNotEmpty()) lastSeen = clock()

            for (device in devices) {
                val session = try {
                    backend.openDevice(device)
                } catch (e: FlashError) {
                    log.debug("重连第 $attempt 次：打开 ${device.name} 失败: ${e.message}")
                    continue
                } catch (e: EfexException) {
                    log.debug("重连第 $attempt 次：与 ${device.name} 握手失败: ${e.message}")
                    continue
                }
                if (session.mode == DeviceMode.SRV) {
                    log.debug("设备已以 FES 模式出现（第 $attempt 次尝试）")
                    return session
                }
                session.close()
            }

            val now = clock()
            if (now - lastSeen > UBOOT_STARTUP_TIMEOUT_MS) {
                throw FlashError(
                    FlashErrorKind.UBOOT_STARTUP_TIMEOUT,
                    "等待 U-Boot 启动超时（${UBOOT_STARTUP_TIMEOUT_MS / 1000} 秒）：设备没有以 FES 模式重新出现",
                )
            }
            if (now > overallDeadline) {
                throw FlashError(
                    FlashErrorKind.UBOOT_STARTUP_TIMEOUT,
                    "等待设备重新连接/授权超时（${RECONNECT_MAX_MS / 1000} 秒）",
                )
            }
            sleeper(RECONNECT_RETRY_DELAY_MS)
        }
    }

    // ---------------------------------------------------------------- FES

    /** ⑥–⑪；返回各分区的写入量与回读校验失败数 */
    private fun runFes(client: EfexClient, prepared: Prepared): PartitionDownloader.Outcome {
        val flasher = FesFlasher(client, firmware, log, sleeper)

        progress.begin(Stage.FES_QUERY)
        lastQuery = flasher.query { FesFlasher.secureModeFromFirmware(firmware) }
        progress.complete(Stage.FES_QUERY)

        progress.begin(Stage.FES_ERASE)
        if (request.mode == FlashMode.PARTITION) {
            log.info("指定分区模式，不发送擦除标志")
        } else {
            flasher.eraseFlag(request.mode)
        }
        progress.complete(Stage.FES_ERASE)

        progress.begin(Stage.FES_MBR)
        flasher.configureUbifs(prepared.plan.partitions, lastQuery.storageType)
        flasher.downloadMbr(prepared.mbrData)
        progress.complete(Stage.FES_MBR)

        progress.begin(Stage.FES_PARTITIONS)
        val partitions = prepared.plan.partitions
        val totalBytes = partitions.sumOf { it.dataLength }
        progress.resetSpeed()
        val outcome = PartitionDownloader(client, firmware, log, ::isCancelled).execute(partitions, request.verify) { written ->
            progress.bytes(written, totalBytes)
        }
        progress.complete(Stage.FES_PARTITIONS)

        progress.begin(Stage.FES_BOOT)
        flasher.downloadBoot(lastQuery.secure, lastQuery.storageType)
        progress.complete(Stage.FES_BOOT)

        progress.begin(Stage.FES_MODE)
        applyPostAction(client)
        progress.complete(Stage.FES_MODE)

        return outcome
    }

    /** FES_QUERY 的结果，供后面的阶段使用 */
    private var lastQuery: FesFlasher.DeviceQuery = FesFlasher.DeviceQuery(0, 0, 0)

    private fun applyPostAction(client: EfexClient) {
        when (request.postAction) {
            PostAction.NONE -> log.info("保持设备当前状态")
            PostAction.REBOOT -> {
                client.fesToolMode(Efex.ToolMode.NORMAL, Efex.ToolMode.REBOOT)
                log.info("已通知设备重启")
            }
            PostAction.POWEROFF -> {
                client.fesToolMode(Efex.ToolMode.NORMAL, Efex.ToolMode.POWEROFF)
                log.info("已通知设备关机")
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun namedEntry(name: String, description: String) =
        firmware.findByName(name) ?: throw FlashError(FlashErrorKind.FIRMWARE_ENTRY_MISSING, "固件里找不到 $description")

    private fun readFully(entry: ImageFileInfo, what: String): ByteArray =
        try {
            firmware.readFully(entry)
        } catch (e: FirmwareFormatException) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "$what 无效: ${e.message}", e)
        } catch (e: IOException) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "读取 $what 失败: ${e.message}", e)
        }

    private fun isCancelled() = cancelled

    private fun checkCancelled() {
        if (cancelled) throw FlashCancelledException()
    }

    private fun modeName(mode: Int) = when (mode) {
        DeviceMode.FEL -> "FEL (USB Boot)"
        DeviceMode.SRV -> "FES (U-Boot)"
        DeviceMode.UPDATE_COOL -> "Update (cool)"
        DeviceMode.UPDATE_HOT -> "Update (hot)"
        else -> "未知 ($mode)"
    }

    companion object {
        /** 点了"开始烧录"后等待设备接入的最长时间 */
        internal const val DEVICE_WAIT_MAX_MS = 10 * 60 * 1000L

        /** 设备看得到、却一直打不开时，重试这么久后报错 */
        internal const val UNUSABLE_DEVICE_MAX_MS = 60 * 1000L

        internal const val DEVICE_POLL_MS = 1_000L

        /**
         * 通过 ADB 让运行中的设备重启进烧录模式：最多试几次，间隔从 [ADB_TRIGGER_INTERVAL_MS] 起每次翻倍。
         * 板子冷启动后 adbd 有时要过一两分钟才开始收数据（实测电脑上的 adb 也会先超时几分钟），所以越往后隔得越久
         */
        internal const val ADB_TRIGGER_ATTEMPTS = 5
        internal const val ADB_TRIGGER_INTERVAL_MS = 10_000L
        internal const val ADB_TRIGGER_MAX_INTERVAL_MS = 80_000L

        /** 第 [tries] 次尝试之前要留出的间隔 */
        internal fun adbTriggerGapMs(tries: Int): Long {
            var gap = ADB_TRIGGER_INTERVAL_MS
            repeat((tries - 1).coerceAtLeast(0)) { gap = minOf(gap * 2, ADB_TRIGGER_MAX_INTERVAL_MS) }
            return gap
        }

        private const val RECONNECT_INITIAL_DELAY_MS = 2_000L
        private const val RECONNECT_RETRY_DELAY_MS = 1_000L
        private const val UBOOT_STARTUP_TIMEOUT_MS = 60_000L
        private const val RECONNECT_MAX_MS = 300_000L

        /** [openFirstDevice] 里"还没开始重试"的标记 */
        private const val NOT_WAITING = -1L
    }
}
