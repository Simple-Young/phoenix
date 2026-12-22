package com.atlantz.phoneix.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.atlantz.phoneix.MainActivity
import com.atlantz.phoneix.R
import com.atlantz.phoneix.flash.FlashController
import com.atlantz.phoneix.flash.FlashError
import com.atlantz.phoneix.flash.FlashEvent
import com.atlantz.phoneix.flash.FlashMode
import com.atlantz.phoneix.flash.FlashRequest
import com.atlantz.phoneix.flash.FlashSession
import com.atlantz.phoneix.flash.PostAction
import com.atlantz.phoneix.flash.Stage
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.usb.AndroidDeviceBackend
import com.atlantz.phoneix.usb.openImageSource
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/**
 * 执行一次烧录的前台服务（类型 connectedDevice）：持有唤醒锁，通知栏显示进度，烧录在独立线程上进行。
 * 状态全部写在 [FlashController]，界面从那里读。
 */
class FlashService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var worker: Thread? = null
    private val finished = AtomicBoolean(false)

    /** startForeground 是否已成功；没成功时等设备接入后再试 */
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManager.IMPORTANCE_LOW)
            .setName(getString(R.string.notif_channel_name))
            .setShowBadge(false)
            .build()
            .let { NotificationManagerCompat.from(this).createNotificationChannel(it) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> FlashController.cancel()

            ACTION_START -> {
                val uri = IntentCompat.getParcelableExtra(intent, EXTRA_URI, android.net.Uri::class.java)
                val request = readRequest(intent)
                if (uri == null || request == null || FlashController.state.value.running) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                goForeground()
                startFlash(uri, request)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        // 回退到普通后台服务时进度通知不是前台通知，服务退出不会自动撤掉它
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        releaseWakeLock()
        super.onDestroy()
    }

    private fun readRequest(intent: Intent): FlashRequest? {
        val mode = FlashMode.fromId(intent.getStringExtra(EXTRA_MODE))
        val postAction = intent.getStringExtra(EXTRA_POST_ACTION)?.let { name -> PostAction.entries.firstOrNull { it.name == name } }
            ?: return null
        val selected = intent.getStringArrayListExtra(EXTRA_SELECTED)?.toList()
        return FlashRequest(mode, selected, intent.getBooleanExtra(EXTRA_VERIFY, true), postAction)
    }

    private fun startFlash(uri: android.net.Uri, request: FlashRequest) {
        finished.set(false)
        FlashController.starting()
        acquireWakeLock()
        observeProgress()

        val backend = AndroidDeviceBackend(applicationContext, trace = FlashController::onTrace)
        worker = thread(name = "phoneix-flash") {
            var firmware: FirmwarePacker? = null
            try {
                val packer = FirmwarePacker.open(contentResolver.openImageSource(uri))
                firmware = packer
                val session = FlashSession(packer, request, backend, FlashController::onEvent)
                FlashController.begin(session, Thread.currentThread())
                session.run()
            } catch (t: Throwable) {
                Log.e(TAG, "flash failed", t)
                FlashController.onEvent(FlashEvent.Failed(FlashError.from(t)))
            } finally {
                runCatching { firmware?.close() }
                FlashController.end()
                if (finished.compareAndSet(false, true)) {
                    showResultNotification()
                    stopSelf()
                }
            }
        }
    }

    private fun goForeground() {
        tryGoForeground(buildNotification(getString(R.string.notif_preparing), "", indeterminate = true))
    }

    /**
     * 转成前台服务。Android 14 起需要已连接（或已申请过权限的）USB 设备等前提条件：
     * 点了"开始烧录"时设备还没接就不满足，此时退回普通后台线程 + 普通通知，烧录照常进行，
     * 设备接入后再试一次；服务退出时自己清掉这条通知。
     */
    private fun tryGoForeground(notification: Notification) {
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            foreground = true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed; continuing without foreground service", e)
        }
    }

    /** 通知栏进度跟着烧录状态走（按 5% 步进、阶段切换、分区分界刷新） */
    private fun observeProgress() {
        var lastPercent = -1
        var lastStage: Stage? = null
        var lastPartition: String? = null
        // 每个阶段只为补前台服务试一次，免得刷日志
        var foregroundRetriedFor: Stage? = null
        scope.launch {
            FlashController.state
                .map { Triple((it.overallPercent / 5f).toInt(), it.current, it.partitionName) }
                .collect { (percentStep, stage, partition) ->
                    if (percentStep == lastPercent && stage == lastStage && partition == lastPartition) return@collect
                    lastPercent = percentStep
                    lastStage = stage
                    lastPartition = partition
                    val state = FlashController.state.value
                    val waiting = stage == Stage.CONNECT_DEVICE
                    val title = getString(if (waiting) R.string.notif_waiting else R.string.notif_flashing)
                    val text = listOfNotNull(
                        stage?.let { stageName(it) },
                        state.partitionName?.let { getString(R.string.notif_partition, it, state.partitionIndex, state.partitionTotal) },
                    ).joinToString(" · ")
                    val notification = buildNotification(title, text, percent = state.overallPercent.toInt(), indeterminate = waiting)
                    if (!foreground && !waiting && stage != foregroundRetriedFor) {
                        foregroundRetriedFor = stage
                        tryGoForeground(notification)
                    }
                    updateNotification(notification)
                }
        }
    }

    private fun showResultNotification() {
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        val state = FlashController.state.value
        val failed = state.failed?.error
        val verificationFailures = state.finished?.verificationFailures ?: 0
        val (title, text) = when {
            failed != null -> getString(R.string.notif_failed) to (failed.message ?: "")
            verificationFailures > 0 -> getString(R.string.notif_done_with_warnings) to getString(R.string.result_warnings, verificationFailures)
            else -> getString(R.string.notif_done) to getString(R.string.notif_done_text)
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .build()
        try {
            NotificationManagerCompat.from(this).notify(RESULT_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "no notification permission", e)
        }
    }

    private fun buildNotification(title: String, text: String, percent: Int = 0, indeterminate: Boolean = false): Notification {
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, FlashService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, percent, indeterminate)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(R.string.action_cancel), cancel)
            .build()
    }

    private fun updateNotification(notification: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "no notification permission", e)
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun stageName(stage: Stage): String = getString(
        when (stage) {
            Stage.INIT -> R.string.stage_init
            Stage.CONNECT_DEVICE -> R.string.stage_connect_device
            Stage.FEL_DRAM -> R.string.stage_fel_dram
            Stage.FEL_UBOOT -> R.string.stage_fel_uboot
            Stage.FEL_RECONNECT -> R.string.stage_fel_reconnect
            Stage.FES_QUERY -> R.string.stage_fes_query
            Stage.FES_ERASE -> R.string.stage_fes_erase
            Stage.FES_MBR -> R.string.stage_fes_mbr
            Stage.FES_PARTITIONS -> R.string.stage_fes_partitions
            Stage.FES_BOOT -> R.string.stage_fes_boot
            Stage.FES_MODE -> R.string.stage_fes_mode
        },
    )

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneix:flash").also {
            it.setReferenceCounted(false)
            it.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "PhoneixFlash"
        const val ACTION_START = "com.atlantz.phoneix.action.START_FLASH"
        const val ACTION_CANCEL = "com.atlantz.phoneix.action.CANCEL_FLASH"
        const val EXTRA_URI = "uri"
        const val EXTRA_MODE = "mode"
        const val EXTRA_SELECTED = "selected"
        const val EXTRA_VERIFY = "verify"
        const val EXTRA_POST_ACTION = "postAction"
        const val CHANNEL_ID = "flash"
        const val NOTIFICATION_ID = 1
        const val RESULT_NOTIFICATION_ID = 2

        /** 最长 12 小时；正常结束时会提前释放 */
        private const val WAKE_LOCK_TIMEOUT_MS = 12 * 60 * 60 * 1000L

        /** 从界面发起烧录。界面在前台，用 startForegroundService 之外的方式启动，避免 5 秒内必须 startForeground 的约束 */
        fun start(context: android.content.Context, uri: android.net.Uri, request: FlashRequest) {
            val intent = Intent(context, FlashService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URI, uri)
                .putExtra(EXTRA_MODE, request.mode.id)
                .putExtra(EXTRA_SELECTED, request.selectedPartitions?.let { ArrayList(it) })
                .putExtra(EXTRA_VERIFY, request.verify)
                .putExtra(EXTRA_POST_ACTION, request.postAction.name)
            context.startService(intent)
        }

        fun cancel(context: android.content.Context) {
            context.startService(Intent(context, FlashService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
