package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexError
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.efex.FlashCancelledException
import com.atlantz.phoneix.firmware.FirmwareFormatException
import java.io.Closeable
import java.io.IOException

/** 烧录模式（对应 PhoenixSuit / OpenixSuit 的四种），eraseFlag 是发给设备的擦除标志 */
enum class FlashMode(val id: String, val eraseFlag: Int) {
    /** 只烧勾选的分区 */
    PARTITION("partition", 0x0),
    /** 保留数据升级：跳过 udisk / private / reserve */
    KEEP_DATA("keep_data", 0x0),
    /** 分区擦除升级 */
    PARTITION_ERASE("partition_erase", 0x1),
    /** 全盘擦除升级 */
    FULL_ERASE("full_erase", 0x12);

    companion object {
        fun fromId(id: String?): FlashMode = entries.firstOrNull { it.id == id } ?: KEEP_DATA
    }
}

/** 烧录完成后让设备做什么 */
enum class PostAction {
    /** 保持当前状态（不发送 tool_mode） */
    NONE,
    REBOOT,
    POWEROFF,
}

/** 烧录阶段，顺序与 OpenixSuit 界面一致 */
enum class Stage {
    INIT,
    /** 等设备接入并握手：可以先点"开始烧录"，再让设备进入烧录模式 */
    CONNECT_DEVICE,
    FEL_DRAM,
    FEL_UBOOT,
    FEL_RECONNECT,
    FES_QUERY,
    FES_ERASE,
    FES_MBR,
    FES_PARTITIONS,
    FES_BOOT,
    FES_MODE,
    ;

    companion object {
        /** 设备处于什么模式要连上才知道；连上之前先只显示这两个阶段 */
        val UNTIL_DEVICE: List<Stage> = listOf(INIT, CONNECT_DEVICE)

        /** 设备处于 FEL（BROM）时要走的完整阶段 */
        val FOR_FEL: List<Stage> = listOf(
            INIT, CONNECT_DEVICE, FEL_DRAM, FEL_UBOOT, FEL_RECONNECT, FES_QUERY, FES_ERASE, FES_MBR, FES_PARTITIONS, FES_BOOT, FES_MODE,
        )

        /** 设备已经在 FES（U-Boot）里时跳过 FEL 阶段 */
        val FOR_FES: List<Stage> = listOf(
            INIT, CONNECT_DEVICE, FES_QUERY, FES_ERASE, FES_MBR, FES_PARTITIONS, FES_BOOT, FES_MODE,
        )
    }
}

enum class LogLevel { DEBUG, INFO, SUCCESS, WARN, ERROR }

/** 烧录过程产生的事件，UI 和前台服务都从这里取状态 */
sealed interface FlashEvent {
    data class Log(val level: LogLevel, val message: String) : FlashEvent

    data class StagesDefined(val stages: List<Stage>) : FlashEvent
    data class StageStarted(val stage: Stage) : FlashEvent
    data class StageCompleted(val stage: Stage) : FlashEvent

    data class PartitionStarted(val name: String, val index: Int, val total: Int, val bytes: Long) : FlashEvent

    /** overallPercent 为 0..100；stageProgress/stageTotal 为当前阶段进度；bytesPerSecond 为 0 表示暂无速度 */
    data class Progress(
        val stageProgress: Long,
        val stageTotal: Long,
        val overallPercent: Float,
        val bytesPerSecond: Long,
    ) : FlashEvent

    /** verificationFailures：烧完后设备回读校验没通过的分区数（>0 时界面要醒目提示） */
    data class Finished(val postAction: PostAction, val verificationFailures: Int = 0) : FlashEvent
    data class Failed(val error: FlashError) : FlashEvent
}

enum class FlashErrorKind {
    /** 镜像不是 IMAGEWTY 或已加密 */
    FIRMWARE_FORMAT,
    /** 镜像里缺少必需文件（fes1 / u-boot / MBR / sys_config 等） */
    FIRMWARE_ENTRY_MISSING,
    NO_DEVICE,
    DEVICE_OPEN_FAILED,
    /** 用户没有授予 USB 设备访问权限 */
    PERMISSION_DENIED,
    USB_TRANSFER,
    USB_TIMEOUT,
    DEVICE_DISCONNECTED,
    PROTOCOL,
    INVALID_DEVICE_MODE,
    /** fes1 报告 DRAM 初始化失败 */
    DRAM_INIT_FAILED,
    /** U-Boot 执行后设备没有以 FES 模式重新出现，或用户没在时限内授权 */
    UBOOT_STARTUP_TIMEOUT,
    VERIFY_FAILED,
    BOOT_COMPONENT_MISSING,
    CANCELLED,
    INTERNAL,
}

/** 烧录失败；[kind] 供界面归类提示，message 为可直接展示的说明 */
class FlashError(
    val kind: FlashErrorKind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    companion object {
        /** 把烧录过程中任何一处抛出的异常归到 [FlashErrorKind]；[FlashError] 原样返回 */
        fun from(t: Throwable): FlashError = when (t) {
            is FlashError -> t
            is FlashCancelledException -> FlashError(FlashErrorKind.CANCELLED, "已取消", t)
            is InterruptedException -> FlashError(FlashErrorKind.CANCELLED, "已取消", t)
            is FirmwareFormatException -> FlashError(FlashErrorKind.FIRMWARE_FORMAT, "固件无效: ${t.message}", t)
            is EfexException -> when (t.error) {
                EfexError.USB_DEVICE_NOT_FOUND -> FlashError(FlashErrorKind.DEVICE_DISCONNECTED, "设备已断开", t)
                EfexError.USB_OPEN -> FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "无法打开设备: ${t.message}", t)
                EfexError.USB_TIMEOUT -> FlashError(FlashErrorKind.USB_TIMEOUT, "设备无响应（超时）: ${t.message}", t)
                EfexError.INVALID_DEVICE_MODE, EfexError.INVALID_STATE ->
                    FlashError(FlashErrorKind.INVALID_DEVICE_MODE, t.message ?: "设备模式不正确", t)

                EfexError.PROTOCOL -> FlashError(FlashErrorKind.PROTOCOL, t.message ?: "设备拒绝了命令", t)
                else -> FlashError(FlashErrorKind.USB_TRANSFER, t.message ?: "USB 传输失败", t)
            }

            is IOException -> FlashError(FlashErrorKind.USB_TRANSFER, t.message ?: "USB 传输失败", t)
            else -> FlashError(FlashErrorKind.INTERNAL, t.toString(), t)
        }
    }
}

data class FlashRequest(
    val mode: FlashMode,
    /** PARTITION 模式下勾选的分区名；其它模式忽略 */
    val selectedPartitions: List<String>?,
    val verify: Boolean,
    val postAction: PostAction,
)

/** 设备存储类型（FES QUERY_STORAGE 的返回值） */
enum class StorageType(val value: Int) {
    NAND(0),
    SDCARD(1),
    EMMC(2),
    SPINOR(3),
    EMMC3(4),
    SPINAND(5),
    SD1(6),
    EMMC0(7),
    UFS(8),
    AUTO(-1);

    companion object {
        fun fromValue(value: Int): StorageType = entries.firstOrNull { it.value == value } ?: AUTO
    }
}

/** 一台可见的全志设备；id 由平台层定义（Android 为 UsbDevice.deviceId） */
data class DeviceLocation(val id: Int, val name: String)

/** 已打开并完成握手的设备会话 */
class EfexSession(
    val location: DeviceLocation,
    val client: EfexClient,
) : Closeable {
    val mode: Int get() = client.deviceMode

    override fun close() {
        client.close()
    }
}

/** 让正在运行的设备重启进入烧录模式（`adb reboot efex`）的结果 */
enum class EfexTrigger {
    /** 设备应答了 reboot efex */
    ACKNOWLEDGED,

    /** 命令已发出，设备没有应答就断开了（多半已经在重启） */
    SENT,
}

/**
 * 平台相关的设备访问层：扫描、申请权限、打开。
 *
 * 所有方法都是阻塞的，在烧录线程上调用；[openDevice] 在没有 USB 权限时应负责向用户申请并等待结果。
 */
interface DeviceBackend {
    /** 当前能看到的全志设备（不论是否已有权限） */
    fun scanDevices(): List<DeviceLocation>

    /** 打开并握手；失败抛 [FlashError] */
    @Throws(FlashError::class)
    fun openDevice(location: DeviceLocation): EfexSession

    /** 正在正常运行、可以通过 ADB 让它重启进烧录模式的全志设备；平台不支持 ADB 时为空 */
    fun scanAdbDevices(): List<DeviceLocation> = emptyList()

    /** 相当于 `adb reboot efex`；失败抛 [FlashError] */
    @Throws(FlashError::class)
    fun rebootToEfex(location: DeviceLocation): EfexTrigger =
        throw FlashError(FlashErrorKind.DEVICE_OPEN_FAILED, "此平台不支持通过 ADB 让设备进入烧录模式")
}
