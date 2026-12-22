package com.atlantz.phoneix.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.atlantz.phoneix.flash.DeviceLocation
import com.atlantz.phoneix.flash.FlashError
import com.atlantz.phoneix.flash.FlashErrorKind
import com.atlantz.phoneix.flash.FlashMode
import com.atlantz.phoneix.flash.FlashReporter
import com.atlantz.phoneix.flash.FlashRequest
import com.atlantz.phoneix.flash.FirmwareOverview
import com.atlantz.phoneix.flash.FirmwarePreflight
import com.atlantz.phoneix.flash.PostAction
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.usb.AndroidDeviceBackend
import com.atlantz.phoneix.usb.openImageSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 准备页的状态：选中的固件、烧录选项、设备列表，以及按当前选项做的固件检查 */
class MainViewModel : ViewModel() {
    data class Firmware(val uri: Uri, val name: String, val sizeBytes: Long, val overview: FirmwareOverview)

    sealed interface Check {
        data object Idle : Check

        /** 正在按当前选项检查 */
        data object Running : Check

        /** 可以开始：[verifiedByFirmware] 个分区与固件自带的校验和一致 */
        data class Ok(val partitions: Int, val verifiedByFirmware: Int, val totalBytes: Long) : Check

        data class Problem(val message: String) : Check
    }

    /** [running] 为 true 表示设备正在正常运行（USB 上是 ADB 接口），烧录时会先让它重启进烧录模式 */
    data class Device(val location: DeviceLocation, val permission: Boolean, val running: Boolean = false)

    private val io = Dispatchers.IO
    private var appContext: Context? = null
    private var backend: AndroidDeviceBackend? = null

    val firmware = MutableStateFlow<Firmware?>(null)
    val firmwareError = MutableStateFlow<String?>(null)
    val loading = MutableStateFlow(false)

    val mode = MutableStateFlow(FlashMode.KEEP_DATA)

    /** 指定分区模式下勾选的分区 */
    val selected = MutableStateFlow<Set<String>>(emptySet())
    val verify = MutableStateFlow(true)
    val postAction = MutableStateFlow(PostAction.REBOOT)
    val check = MutableStateFlow<Check>(Check.Idle)
    val devices = MutableStateFlow<List<Device>>(emptyList())

    fun attach(context: Context, backend: AndroidDeviceBackend) {
        if (appContext != null) return
        appContext = context.applicationContext
        this.backend = backend
        // 固件或选项一变就重新检查；上一次没算完的作废
        viewModelScope.launch {
            combine(firmware, mode, selected) { fw, _, _ -> fw }.collectLatest { fw ->
                check.value = if (fw == null) Check.Idle else runCheck(fw)
            }
        }
    }

    private suspend fun runCheck(fw: Firmware): Check = try {
        val context = appContext ?: return Check.Problem("not attached")
        Check.Running.also { check.value = it }
        withContext(io) { checkFirmware(context, fw) }
    } catch (e: FlashError) {
        Check.Problem(e.message ?: e.kind.name)
    } catch (e: Exception) {
        Check.Problem(e.message ?: e.toString())
    }

    private fun checkFirmware(context: Context, fw: Firmware): Check {
        FirmwarePacker.open(context.contentResolver.openImageSource(fw.uri)).use { packer ->
            val mbrFile = packer.findByName("mbr")
                ?: throw FlashError(FlashErrorKind.FIRMWARE_ENTRY_MISSING, "固件里找不到分区表 sunxi_mbr")
            val ready = FirmwarePreflight.planAndCheck(packer, packer.readFully(mbrFile), buildRequest(), FlashReporter { })
            return Check.Ok(ready.plan.partitions.size, ready.checkedPartitions, ready.plan.partitions.sumOf { it.dataLength })
        }
    }

    fun loadFirmware(uri: Uri) {
        val context = appContext ?: return
        viewModelScope.launch(io) {
            loading.value = true
            firmwareError.value = null
            firmware.value = null
            try {
                val (name, size) = describe(context, uri)
                val overview = FirmwarePacker.open(context.contentResolver.openImageSource(uri)).use { FirmwareOverview.load(it) }
                firmware.value = Firmware(uri, name, size, overview)
                selected.value = overview.flashable.map { it.name }.toSet()
            } catch (e: Exception) {
                firmwareError.value = FlashError.from(e).message
            } finally {
                loading.value = false
            }
        }
    }

    private fun describe(context: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment ?: "firmware.img"
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        return name to size
    }

    fun refreshDevices() {
        val b = backend ?: return
        viewModelScope.launch(io) {
            devices.value = runCatching {
                val describe = { device: android.hardware.usb.UsbDevice -> DeviceLocation(device.deviceId, AndroidDeviceBackend.describe(device)) }
                b.devices().map { Device(describe(it), b.hasPermission(it)) } +
                    b.adbDevices().map { Device(describe(it), b.hasPermission(it), running = true) }
            }.getOrDefault(emptyList())
        }
    }

    fun requestPermission(device: Device, onDone: (Boolean) -> Unit = {}) {
        val b = backend ?: return
        // 运行中的设备（ADB 接口）也要能在这里授权：烧录时它会先被要求重启进烧录模式
        val target = (b.devices() + b.adbDevices()).firstOrNull { it.deviceId == device.location.id } ?: return
        b.requestPermissionAsync(target) { granted ->
            viewModelScope.launch {
                refreshDevices()
                onDone(granted)
            }
        }
    }

    fun togglePartition(name: String) {
        selected.value = if (name in selected.value) selected.value - name else selected.value + name
    }

    fun buildRequest(): FlashRequest = FlashRequest(
        mode = mode.value,
        selectedPartitions = if (mode.value == FlashMode.PARTITION) selected.value.toList() else null,
        verify = verify.value,
        postAction = postAction.value,
    )

    /**
     * 设备可以稍后再接：点了开始后烧录页会等它接入。
     * 只在界面之外用（如点击时的复核）：它不是 Compose 状态，界面里直接读的话检查完成后不会刷新。
     */
    val canStart: Boolean
        get() = firmware.value != null && check.value is Check.Ok
}
