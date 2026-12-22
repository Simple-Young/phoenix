package com.atlantz.phoneix.flash

import com.atlantz.phoneix.firmware.ImageFileInfo

/**
 * 把日志、阶段、分区事件转成 [FlashEvent] 发给界面和前台服务。
 * 烧录代码只跟它打交道，不直接碰 emit。
 */
class FlashReporter(private val emit: (FlashEvent) -> Unit) {
    fun debug(message: String) = emit(FlashEvent.Log(LogLevel.DEBUG, message))
    fun info(message: String) = emit(FlashEvent.Log(LogLevel.INFO, message))
    fun success(message: String) = emit(FlashEvent.Log(LogLevel.SUCCESS, message))
    fun warn(message: String) = emit(FlashEvent.Log(LogLevel.WARN, message))
    fun error(message: String) = emit(FlashEvent.Log(LogLevel.ERROR, message))

    fun beginStage(stage: Stage) = emit(FlashEvent.StageStarted(stage))
    fun completeStage(stage: Stage) = emit(FlashEvent.StageCompleted(stage))

    fun partitionStarted(name: String, index: Int, total: Int, bytes: Long) =
        emit(FlashEvent.PartitionStarted(name, index, total, bytes))

    fun progress(stageProgress: Long, stageTotal: Long, overallPercent: Float, bytesPerSecond: Long) =
        emit(FlashEvent.Progress(stageProgress, stageTotal, overallPercent, bytesPerSecond))
}

/** 各阶段在总进度里占的权重；没有字节进度的阶段按"开始一半、完成算满"折算 */
private val STAGE_WEIGHT = mapOf(
    Stage.INIT to 1f,
    Stage.CONNECT_DEVICE to 2f,
    Stage.FEL_DRAM to 6f,
    Stage.FEL_UBOOT to 8f,
    Stage.FEL_RECONNECT to 5f,
    Stage.FES_QUERY to 3f,
    Stage.FES_ERASE to 8f,
    Stage.FES_MBR to 5f,
    Stage.FES_PARTITIONS to 50f,
    Stage.FES_BOOT to 10f,
    Stage.FES_MODE to 3f,
)

/** 总进度与速度的计算；所有方法都在烧录线程上调用 */
class ProgressTracker(
    private val reporter: FlashReporter,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var stages: List<Stage> = emptyList()
    private val completed = mutableSetOf<Stage>()
    private var current: Stage? = null
    private var totalWeight = 0f

    /** 临时列表（设备连上之前）：完整列表取决于设备模式，这期间总进度按 0 报，免得先涨再退 */
    private var provisional = false

    private var lastReportAt = 0L
    private var lastReportBytes = 0L
    private var speed = 0L

    fun define(stages: List<Stage>, provisional: Boolean = false) {
        this.stages = stages
        this.provisional = provisional
        totalWeight = stages.sumOf { (STAGE_WEIGHT[it] ?: 1f).toDouble() }.toFloat()
    }

    fun begin(stage: Stage) {
        current = stage
        reporter.beginStage(stage)
        report(0, 0, force = true)
    }

    fun complete(stage: Stage) {
        completed += stage
        if (current == stage) current = null
        reporter.completeStage(stage)
        report(0, 0, force = true)
    }

    /** 阶段内的字节进度；节流为最多每 [MIN_REPORT_INTERVAL_MS] 上报一次 */
    fun bytes(stageProgress: Long, stageTotal: Long) {
        val now = clock()
        if (now - lastReportAt >= MIN_REPORT_INTERVAL_MS) {
            if (lastReportAt != 0L && stageProgress >= lastReportBytes) {
                val elapsed = (now - lastReportAt).coerceAtLeast(1)
                speed = (stageProgress - lastReportBytes) * 1000 / elapsed
            }
            lastReportAt = now
            lastReportBytes = stageProgress
            report(stageProgress, stageTotal, force = false)
        }
    }

    /** 阶段刚开始、还没有字节进度时把速度清零 */
    fun resetSpeed() {
        lastReportAt = 0L
        lastReportBytes = 0L
        speed = 0
    }

    val currentSpeed: Long get() = speed

    private fun overallPercent(stageProgress: Long, stageTotal: Long): Float {
        if (provisional || totalWeight <= 0f) return 0f
        var done = 0f
        for (stage in completed) done += STAGE_WEIGHT[stage] ?: 1f
        val stage = current
        if (stage != null) {
            val weight = STAGE_WEIGHT[stage] ?: 1f
            val fraction = if (stageTotal > 0) (stageProgress.toDouble() / stageTotal).coerceIn(0.0, 1.0).toFloat() else 0f
            done += weight * fraction
        }
        return (done / totalWeight * 100f).coerceIn(0f, 100f)
    }

    private fun report(stageProgress: Long, stageTotal: Long, force: Boolean) {
        if (!force && stageTotal <= 0) return
        reporter.progress(stageProgress, stageTotal, overallPercent(stageProgress, stageTotal), if (stageTotal > 0) speed else 0L)
    }

    private companion object {
        const val MIN_REPORT_INTERVAL_MS = 400L
    }
}

/** 待下载的一个分区（移植自 OpenixCLI PartitionDownloadInfo；首版数据来源只有固件包） */
data class PartitionDownloadInfo(
    val partitionName: String,
    /** 起始扇区号 */
    val partitionAddress: Long,
    val downloadFilename: String,
    val downloadSubtype: String,
    /** 分区数据在固件里的条目 */
    val dataFile: ImageFileInfo,
    val wrapAddress: Boolean = false,
    /** dlinfo 指定的校验文件里记录的 add_sum（Vxxx.fex）；没有校验文件时为 null */
    val expectedChecksum: Long? = null,
) {
    val dataLength: Long get() = dataFile.originalLength
}

/** OpenixCLI 的 IncrementalChecksum：小端 u32 逐字累加（设备用同样的算法算 media_crc） */
class IncrementalChecksum {
    private var sum = 0L
    private val pending = ByteArray(4)
    private var pendingSize = 0

    fun update(data: ByteArray, offset: Int, length: Int) {
        var pos = offset
        var remain = length
        if (pendingSize > 0) {
            while (pendingSize < 4 && remain > 0) {
                pending[pendingSize++] = data[pos++]
                remain--
            }
            if (pendingSize == 4) {
                sum += le32(pending, 0)
                pendingSize = 0
            }
        }
        while (remain >= 4) {
            sum += le32(data, pos)
            pos += 4
            remain -= 4
        }
        while (remain > 0) {
            pending[pendingSize++] = data[pos++]
            remain--
        }
    }

    fun finalize(): Long {
        if (pendingSize > 0) {
            while (pendingSize < 4) pending[pendingSize++] = 0
            sum += le32(pending, 0)
            pendingSize = 0
        }
        return sum and 0xffffffffL
    }

    private fun le32(data: ByteArray, offset: Int): Long {
        val v = (data[offset].toLong() and 0xff) or
            ((data[offset + 1].toLong() and 0xff) shl 8) or
            ((data[offset + 2].toLong() and 0xff) shl 16) or
            ((data[offset + 3].toLong() and 0xff) shl 24)
        return v
    }
}

/** U-Boot 头里 secure_mode 字段的取值（boot_header.rs） */
object BootFileMode {
    const val NORMAL = 0
    const val TOC = 1
    const val PKG = 4

    fun name(mode: Int): String = when (mode) {
        NORMAL -> "普通启动文件"
        TOC -> "TOC 启动文件"
        PKG -> "启动包"
        else -> "未知启动文件类型 ($mode)"
    }
}
