package com.atlantz.phoneix.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.atlantz.phoneix.adb.AdbClient
import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexError
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.flash.DeviceBackend
import com.atlantz.phoneix.flash.DeviceLocation
import com.atlantz.phoneix.flash.EfexSession
import com.atlantz.phoneix.flash.EfexTrigger
import com.atlantz.phoneix.flash.FlashError
import com.atlantz.phoneix.flash.FlashErrorKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit

/**
 * 安卓上的全志设备访问：按 VID/PID 枚举、申请 USB 权限、打开并握手。
 *
 * USB 权限随设备断开失效：FEL → FES 重枚举后 [openDevice] 会再次向用户申请（阻塞等待系统弹窗的结果）。
 */
class AndroidDeviceBackend(
    private val context: Context,
    /** 交给 EfexClient 的帧跟踪回调（见 FlashController.onTrace） */
    private val trace: ((EfexClient.Direction, ByteArray, Int, Int) -> Unit)? = null,
) : DeviceBackend {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 当前连接的全志设备（FEL / FES） */
    fun devices(): List<UsbDevice> =
        usbManager.deviceList.values.filter { isSunxiDevice(it) }.sortedBy { it.deviceId }

    /** 正在正常运行的全志设备：USB 上只露出一个 ADB 接口 */
    fun adbDevices(): List<UsbDevice> =
        usbManager.deviceList.values.filter { isAllwinnerAdbDevice(it) }.sortedBy { it.deviceId }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    override fun scanDevices(): List<DeviceLocation> = devices().map { DeviceLocation(it.deviceId, describe(it)) }

    override fun scanAdbDevices(): List<DeviceLocation> = adbDevices().map { DeviceLocation(it.deviceId, describe(it)) }

    /** `adb reboot efex`：和 ADB 设备握手后打开 reboot:efex 服务 */
    @Throws(FlashError::class)
    override fun rebootToEfex(location: DeviceLocation): EfexTrigger {
        val device = adbDevices().firstOrNull { it.deviceId == location.id }
            ?: throw FlashError(FlashErrorKind.DEVICE_DISCONNECTED, "设备已断开")
        if (!usbManager.hasPermission(device) && !requestPermission(device)) {
            throw FlashError(FlashErrorKind.PERMISSION_DENIED, "未获得 USB 设备访问权限")
        }

        val connection = usbManager.openDevice(device)
            ?: throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "无法打开 USB 设备")
        val endpoints = AdbEndpoints.find(device)
        if (endpoints == null) {
            connection.close()
            throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "设备的 ADB 接口上没有 bulk 端点")
        }
        if (!connection.claimInterface(endpoints.iface, true)) {
            connection.close()
            throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "无法占用 USB 接口（可能被其它程序占用）")
        }

        val present = { adbDevices().any { it.deviceId == device.deviceId } }
        try {
            val started = SystemClock.elapsedRealtime()
            AdbClient(AndroidUsbTransport(connection, endpoints, present)).use { adb ->
                adb.connect()
                Log.d(TAG, "adb connected in ${SystemClock.elapsedRealtime() - started} ms: ${adb.deviceInfo}")
                val result = adb.open(AdbClient.REBOOT_EFEX)
                Log.d(TAG, "adb open reboot:efex -> $result after ${SystemClock.elapsedRealtime() - started} ms")
                return when (result) {
                    AdbClient.OpenResult.ACKNOWLEDGED -> EfexTrigger.ACKNOWLEDGED
                    AdbClient.OpenResult.SENT -> EfexTrigger.SENT
                    AdbClient.OpenResult.REFUSED ->
                        throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "设备不支持 reboot efex（ADB 服务拒绝了命令）")
                }
            }
        } catch (e: FlashError) {
            throw e
        } catch (e: Exception) {
            throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, adbFailureMessage(e), e)
        }
    }

    /** 把 ADB 这一路的失败翻译成能照着做的提示 */
    private fun adbFailureMessage(e: Exception): String = when {
        e is AdbClient.AuthRequiredException || e is AdbClient.TimeoutException -> e.message ?: e.toString()
        e is EfexException && e.error == EfexError.USB_TIMEOUT ->
            "设备没有响应 ADB（超时）：它的 adbd 可能卡住了，请把板子拔掉重新插一次"
        e is EfexException && e.error == EfexError.USB_DEVICE_NOT_FOUND -> "设备在通信时断开"
        else -> "ADB 通信失败: ${e.message ?: e.toString()}"
    }

    override fun openDevice(location: DeviceLocation): EfexSession {
        val device = devices().firstOrNull { it.deviceId == location.id }
            ?: throw FlashError(FlashErrorKind.DEVICE_DISCONNECTED, "设备已断开")
        if (!usbManager.hasPermission(device) && !requestPermission(device)) {
            throw FlashError(FlashErrorKind.PERMISSION_DENIED, "未获得 USB 设备访问权限")
        }

        val connection = usbManager.openDevice(device)
            ?: throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "无法打开 USB 设备")
        val endpoints = BulkEndpoints.find(device)
        if (endpoints == null) {
            connection.close()
            throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "设备描述符里没有 bulk 端点")
        }
        if (!connection.claimInterface(endpoints.iface, true)) {
            connection.close()
            throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "无法占用 USB 接口（可能被其它程序占用）")
        }

        val transport = AndroidUsbTransport(connection, endpoints) { devices().any { it.deviceId == device.deviceId } }
        try {
            val client = EfexClient(transport, trace = trace ?: { _, _, _, _ -> })
            client.verifyDevice()
            return EfexSession(location, client)
        } catch (e: Exception) {
            transport.close()
            throw if (e is FlashError) e else FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "与设备握手失败: ${e.message}", e)
        }
    }

    /**
     * 向用户申请 [device] 的 USB 权限并等待结果。阻塞当前线程（不能在主线程调用），弹窗由系统显示。
     * 已有权限时立即返回 true。
     */
    fun requestPermission(device: UsbDevice, timeoutMs: Long = PERMISSION_TIMEOUT_MS): Boolean {
        if (usbManager.hasPermission(device)) return true
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw IllegalStateException("requestPermission blocks; call it from a worker thread")
        }

        val latch = CountDownLatch(1)
        val granted = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val target = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (intent.action != ACTION_USB_PERMISSION || target?.deviceId != device.deviceId) return
                granted.set(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                latch.countDown()
            }
        }
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            // 发给本应用的隐式广播：系统通过这个 PendingIntent 把结果送回来
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pending = PendingIntent.getBroadcast(context, device.deviceId, intent, flags)
            usbManager.requestPermission(device, pending)
            // 等广播的同时轮询权限状态：有的 ROM 在用户勾选"默认打开"后不再回这条广播
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!latch.await(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                if (usbManager.hasPermission(device)) return true
                if (SystemClock.elapsedRealtime() >= deadline) return false
            }
            return granted.get() || usbManager.hasPermission(device)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /** 在主线程上发起授权弹窗（不等待结果），给准备页的"授权"按钮用 */
    fun requestPermissionAsync(device: UsbDevice, onResult: ((Boolean) -> Unit)? = null) {
        if (usbManager.hasPermission(device)) {
            onResult?.invoke(true)
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val target = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (intent.action != ACTION_USB_PERMISSION || target?.deviceId != device.deviceId) return
                runCatching { context.unregisterReceiver(this) }
                onResult?.invoke(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION_USB_PERMISSION),
            null,
            mainHandler,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        usbManager.requestPermission(device, PendingIntent.getBroadcast(context, device.deviceId, intent, PENDING_INTENT_FLAGS))
    }

    companion object {
        private const val TAG = "PhoneixUsb"

        /** 系统回传 USB 授权结果的广播（UsbManager 里的同名常量不对应用开放） */
        const val ACTION_USB_PERMISSION = "android.hardware.usb.action.USB_PERMISSION"

        /** 全志 FEL / FES 设备：VID 0x1f3a，PID 0xefe8（旧平台 FES 为 0x1010） */
        fun isSunxiDevice(device: UsbDevice): Boolean =
            device.vendorId == Efex.VENDOR_ID && (device.productId == Efex.PRODUCT_ID || device.productId == LEGACY_FES_PRODUCT_ID)

        /**
         * 正在正常运行的全志设备：带 ADB 接口（class 255 / 66 / 1），且是全志 RTOS / Tina 的 adbd 默认 VID/PID
         * （0x18d1:0xd002），或者描述符里写着 Allwinner / Tina / sunxi。
         * 安卓手机、平板接上来一般也带 ADB 接口，所以不能只看接口类型。
         */
        fun isAllwinnerAdbDevice(device: UsbDevice): Boolean {
            if (AdbEndpoints.find(device) == null) return false
            if (device.vendorId == ADB_VENDOR_ID && device.productId == ADB_PRODUCT_ID) return true
            val hints = listOf(device.manufacturerName, device.productName).mapNotNull { it?.lowercase() }
            return hints.any { "allwinner" in it || "tina" in it || "sunxi" in it }
        }

        /** 全志 RTOS / Tina 的 adbd 用的 VID/PID（借的是 Google 的 ADB 调试 ID） */
        const val ADB_VENDOR_ID = 0x18d1
        const val ADB_PRODUCT_ID = 0xd002

        fun describe(device: UsbDevice): String {
            val product = device.productName
            return if (product.isNullOrBlank()) "全志设备 #${device.deviceId}" else product
        }

        /** 等用户在授权弹窗上做决定的时间；取消烧录会中断等待 */
        const val PERMISSION_TIMEOUT_MS = 10 * 60 * 1000L
        const val LEGACY_FES_PRODUCT_ID = 0x1010

        private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        private const val POLL_INTERVAL_MS = 500L
    }
}
