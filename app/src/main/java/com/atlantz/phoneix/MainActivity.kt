package com.atlantz.phoneix

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.atlantz.phoneix.flash.FlashController
import com.atlantz.phoneix.service.FlashService
import com.atlantz.phoneix.ui.MainViewModel
import com.atlantz.phoneix.ui.PhoneixApp
import com.atlantz.phoneix.usb.AndroidDeviceBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val backend by lazy { AndroidDeviceBackend(applicationContext) }

    /** 全志设备插拔时刷新设备列表 */
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            viewModel.refreshDevices()
        }
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) exportLog(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        viewModel.attach(applicationContext, backend)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                FlashController.state.collectLatest { state ->
                    // 烧录期间屏幕常亮
                    if (state.running) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }

        setContent {
            val scheme = if (isSystemInDarkTheme()) {
                darkColorScheme(primary = Color(0xFF8FB8FF), secondary = Color(0xFFB7C4E7))
            } else {
                lightColorScheme(primary = Color(0xFF1F5FBF), secondary = Color(0xFF4A607C))
            }
            MaterialTheme(colorScheme = scheme) {
                PhoneixApp(
                    viewModel = viewModel,
                    onStart = ::startFlash,
                    onExportLog = { exportLauncher.launch("phoneix-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt") },
                )
            }
        }

        // 仅 debug 构建有动作：没有全志设备时用来演示烧录页 / 结果页 / 前台服务
        DemoFlash.handle(this, intent)
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            usbReceiver,
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        viewModel.refreshDevices()
    }

    override fun onStop() {
        runCatching { unregisterReceiver(usbReceiver) }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 插入设备时系统带着 USB_DEVICE_ATTACHED 把界面拉到前台
        setIntent(intent)
        if (DemoFlash.handle(this, intent)) return
        viewModel.refreshDevices()
    }

    private fun startFlash() {
        val firmware = viewModel.firmware.value ?: return
        if (viewModel.check.value !is MainViewModel.Check.Ok) return
        // 设备还没接也可以开始：烧录页会等它接入（和 PhoenixSuit 一样先点烧录、再接设备）
        FlashService.start(this, firmware.uri, viewModel.buildRequest())
    }

    private fun exportLog(uri: Uri) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(FlashController.exportText().toByteArray(Charsets.UTF_8)) } != null
                }.getOrDefault(false)
            }
            Toast.makeText(this@MainActivity, if (ok) R.string.export_done else R.string.export_failed, Toast.LENGTH_SHORT).show()
        }
    }
}
