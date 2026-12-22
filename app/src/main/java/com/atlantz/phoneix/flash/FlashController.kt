package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.EfexClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 烧录过程的共享状态：前台服务里的烧录线程写，界面读。进程内单例。
 *
 * 同时保留一份 USB 帧跟踪（每帧前若干字节），导出后可以和电脑上的 usbmon 抓包逐条对照。
 */
object FlashController {
    /** 日志最多保留的行数 */
    const val MAX_LOG_LINES = 2000

    /** 帧跟踪最多保留的条数 */
    const val MAX_TRACE_LINES = 100_000

    /** 每帧记录前多少字节 */
    const val TRACE_PREVIEW_BYTES = 32

    class LogLine(val millis: Long, val level: LogLevel, val message: String)

    class TraceLine(val millis: Long, val direction: EfexClient.Direction, val length: Int, val preview: String)

    data class State(
        /** 正在烧录（含准备固件阶段） */
        val running: Boolean = false,
        val startedAt: Long = 0L,
        val stages: List<Stage> = emptyList(),
        val completed: List<Stage> = emptyList(),
        val current: Stage? = null,
        val partitionName: String? = null,
        val partitionIndex: Int = 0,
        val partitionTotal: Int = 0,
        val stageProgress: Long = 0L,
        val stageTotal: Long = 0L,
        /** 当前阶段开始的时刻（System.currentTimeMillis）；没有进行中的阶段时为 0 */
        val currentSince: Long = 0L,
        val overallPercent: Float = 0f,
        val bytesPerSecond: Long = 0L,
        val log: List<LogLine> = emptyList(),
        val finished: FlashEvent.Finished? = null,
        val failed: FlashEvent.Failed? = null,
    ) {
        val isDone: Boolean get() = !running && (finished != null || failed != null)
    }

    private val lock = Any()
    private var current = State()
    private val flow = MutableStateFlow(current)
    private val trace = ArrayDeque<TraceLine>()

    /** 界面观察的状态 */
    val state: StateFlow<State> get() = flow.asStateFlow()

    @Volatile
    private var session: FlashSession? = null

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var cancelRequested = false

    /** 烧录即将开始（还在打开固件）：立刻进入"进行中"状态，让界面切换并接受取消 */
    fun starting() {
        synchronized(lock) {
            cancelRequested = false
            session = null
            thread = null
            trace.clear()
            current = State(running = true, startedAt = System.currentTimeMillis())
            publish()
        }
    }

    fun begin(session: FlashSession, thread: Thread) {
        synchronized(lock) {
            this.session = session
            this.thread = thread
        }
        if (cancelRequested) session.cancel()
    }

    fun onEvent(event: FlashEvent) {
        synchronized(lock) {
            current = when (event) {
                is FlashEvent.Log -> current.copy(log = (current.log + LogLine(System.currentTimeMillis(), event.level, event.message)).takeLast(MAX_LOG_LINES))

                is FlashEvent.StagesDefined -> current.copy(stages = event.stages)

                is FlashEvent.StageStarted -> current.copy(
                    current = event.stage,
                    stageProgress = 0L,
                    stageTotal = 0L,
                    bytesPerSecond = 0L,
                    currentSince = System.currentTimeMillis(),
                )

                is FlashEvent.StageCompleted -> current.copy(current = null, completed = current.completed + event.stage, currentSince = 0L)

                is FlashEvent.PartitionStarted -> current.copy(partitionName = event.name, partitionIndex = event.index, partitionTotal = event.total)

                is FlashEvent.Progress -> current.copy(
                    stageProgress = event.stageProgress,
                    stageTotal = event.stageTotal,
                    overallPercent = event.overallPercent,
                    bytesPerSecond = event.bytesPerSecond,
                )

                is FlashEvent.Finished -> current.copy(running = false, current = null, currentSince = 0L, finished = event, overallPercent = 100f)

                is FlashEvent.Failed -> current.copy(running = false, current = null, currentSince = 0L, failed = event)
            }
            publish()
        }
    }

    /** EfexClient 的帧跟踪回调 */
    fun onTrace(direction: EfexClient.Direction, data: ByteArray, offset: Int, length: Int) {
        val n = minOf(length, TRACE_PREVIEW_BYTES)
        val preview = buildString(n * 3) {
            for (i in 0 until n) {
                if (i > 0) append(' ')
                append("%02x".format(data[offset + i]))
            }
        }
        synchronized(lock) {
            trace.addLast(TraceLine(System.currentTimeMillis(), direction, length, preview))
            while (trace.size > MAX_TRACE_LINES) trace.removeFirst()
        }
    }

    /**
     * 请求取消：烧录线程在下一个检查点退出；正卡在等待授权或轮询时立刻中断。
     * 没有进行中的烧录时什么都不做。
     */
    fun cancel() {
        val target: FlashSession?
        synchronized(lock) {
            if (!current.running) return
            cancelRequested = true
            target = session
        }
        target?.cancel()
        thread?.interrupt()
    }

    /** 烧录线程结束 */
    fun end() {
        synchronized(lock) {
            session = null
            thread = null
        }
    }

    /** 回到准备页：清空上一次的结果 */
    fun reset() {
        synchronized(lock) {
            trace.clear()
            current = State()
            publish()
        }
    }

    /** 导出用：日志全文（不带 ANSI 颜色） */
    fun exportText(): String {
        val (state, lines) = synchronized(lock) { current to trace.toList() }
        return buildString {
            appendLine("# Phoneix flash report")
            appendLine("# result: " + when {
                state.failed != null -> "FAILED (${state.failed.error.kind}): ${state.failed.error.message}"
                state.finished != null -> "FINISHED (verificationFailures=${state.finished.verificationFailures})"
                else -> "INCOMPLETE"
            })
            appendLine()
            appendLine("## log")
            for (line in state.log) appendLine("%tT %s %s".format(line.millis, line.level.name[0], line.message))
            appendLine()
            appendLine("## usb trace (first $TRACE_PREVIEW_BYTES bytes of each logical frame)")
            for (line in lines) appendLine("%tT.%tL %s %6d  %s".format(line.millis, line.millis, line.direction, line.length, line.preview))
        }
    }

    private fun publish() {
        flow.value = current
    }
}
