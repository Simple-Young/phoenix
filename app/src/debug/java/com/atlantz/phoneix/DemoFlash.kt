package com.atlantz.phoneix

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.atlantz.phoneix.flash.FlashController
import com.atlantz.phoneix.flash.FlashError
import com.atlantz.phoneix.flash.FlashErrorKind
import com.atlantz.phoneix.flash.FlashEvent
import com.atlantz.phoneix.flash.FlashMode
import com.atlantz.phoneix.flash.FlashRequest
import com.atlantz.phoneix.flash.LogLevel
import com.atlantz.phoneix.flash.PostAction
import com.atlantz.phoneix.flash.Stage
import com.atlantz.phoneix.service.FlashService
import java.io.File
import kotlin.concurrent.thread

/**
 * 仅 debug 构建的演示入口，用来在没有全志设备的机器上检查烧录页 / 结果页 / 前台服务：
 *
 *   adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo flash      # 脚本化：烧录成功
 *   adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo warn       # 脚本化：完成但回读校验告警
 *   adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo fail       # 脚本化：烧到一半设备失联
 *   adb shell am start -n com.atlantz.phoneix/.MainActivity --es phoneix.demo service \
 *       --es phoneix.file /sdcard/Download/fw.img                                      # 真实前台服务（没有设备时会以"未检测到设备"结束）
 */
object DemoFlash {
    fun handle(activity: MainActivity, intent: Intent): Boolean {
        val demo = intent.getStringExtra("phoneix.demo") ?: return false
        when (demo) {
            "flash" -> scripted(outcome = Outcome.SUCCESS)
            "warn" -> scripted(outcome = Outcome.WARNINGS)
            "fail" -> scripted(outcome = Outcome.FAILED)
            "service" -> {
                val path = intent.getStringExtra("phoneix.file")
                if (path == null || !File(path).exists()) {
                    Toast.makeText(activity, "demo: file not found: $path", Toast.LENGTH_LONG).show()
                } else {
                    FlashService.start(activity, Uri.fromFile(File(path)), FlashRequest(FlashMode.KEEP_DATA, null, true, PostAction.REBOOT))
                }
            }

            else -> return false
        }
        return true
    }

    private enum class Outcome { SUCCESS, WARNINGS, FAILED }

    private fun scripted(outcome: Outcome) = thread(name = "phoneix-demo") {
        FlashController.starting()
        fun log(level: LogLevel, message: String) = FlashController.onEvent(FlashEvent.Log(level, message))
        fun emit(event: FlashEvent) = FlashController.onEvent(event)
        fun sleep(ms: Long) = Thread.sleep(ms)
        fun stage(stage: Stage, lines: List<Pair<LogLevel, String>>, durationMs: Long) {
            emit(FlashEvent.StageStarted(stage))
            for ((level, line) in lines) {
                log(level, line)
                sleep(durationMs / lines.size)
            }
            emit(FlashEvent.StageCompleted(stage))
        }

        try {
            log(LogLevel.INFO, "正在准备固件…")
            sleep(500)
            log(LogLevel.INFO, "MBR 中有 9 个分区")
            log(LogLevel.INFO, "将烧写 8 个分区")
            log(LogLevel.SUCCESS, "固件完整性检查通过（7 个分区带校验文件）")
            emit(FlashEvent.StagesDefined(Stage.FOR_FEL))
            stage(Stage.INIT, listOf(LogLevel.INFO to "固件已就绪：8 个分区，共 8001729 字节"), 400)
            stage(
                Stage.FEL_DRAM,
                listOf(
                    LogLevel.INFO to "正在初始化 DRAM…",
                    LogLevel.DEBUG to "FES run_addr=0x20000 ret_addr=0x47000",
                    LogLevel.DEBUG to "下载 fes1（23008 字节）到 0x20000",
                    LogLevel.INFO to "等待 DRAM 初始化（最多 60 秒）…",
                    LogLevel.INFO to "DRAM 初始化成功",
                ),
                3500,
            )
            stage(
                Stage.FEL_UBOOT,
                listOf(
                    LogLevel.DEBUG to "U-Boot run_addr=0x42a00000",
                    LogLevel.DEBUG to "DTB 已写入 0x42c00000（66 字节）",
                    LogLevel.INFO to "正在下载 U-Boot（278528 字节）…",
                    LogLevel.INFO to "U-Boot 已传输（278528 字节）",
                ),
                2500,
            )
            stage(
                Stage.FEL_RECONNECT,
                listOf(LogLevel.INFO to "等待 U-Boot 启动并以 FES 模式重新出现…", LogLevel.DEBUG to "设备已以 FES 模式出现（第 3 次尝试）"),
                2500,
            )
            stage(Stage.FES_QUERY, listOf(LogLevel.INFO to "启动模式: 普通启动文件", LogLevel.INFO to "存储类型: SPINOR", LogLevel.INFO to "存储容量: 16 MB"), 900)
            stage(Stage.FES_ERASE, listOf(LogLevel.INFO to "正在发送擦除标志…", LogLevel.INFO to "擦除标志校验成功"), 1200)
            stage(Stage.FES_MBR, listOf(LogLevel.INFO to "正在下载 MBR（16384 字节）…", LogLevel.SUCCESS to "MBR 校验成功"), 1200)

            val partitions = listOf(
                Triple("env", 4096L, 0L),
                Triple("env-redund", 4096L, 4096L),
                Triple("arm-lpsram", 757429L, 8192L),
                Triple("rv-lpsram", 942074L, 765957L),
                Triple("dsp-hpsram", 1300759L, 1708031L),
                Triple("rtos-xip", 3926816L, 3008790L),
                Triple("recovery", 1058484L, 6935606L),
            )
            emit(FlashEvent.StageStarted(Stage.FES_PARTITIONS))
            log(LogLevel.INFO, "正在烧写 8 个分区…")
            log(LogLevel.INFO, "打开 flash 访问…")
            val total = 8001729L
            val weightBefore = 60f
            var verificationFailures = 0
            for ((name, size, offset) in partitions) {
                emit(FlashEvent.PartitionStarted(name, partitions.indexOfFirst { it.first == name } + 1, 8, size))
                log(LogLevel.INFO, "烧写分区 $name（$size 字节 @ 扇区 ${(offset / 512).toInt()}）")
                var written = 0L
                while (written < size) {
                    sleep(120)
                    written = minOf(size, written + 140_000)
                    val percent = weightBefore + 30f * (offset + written) / total
                    emit(FlashEvent.Progress(written, size, percent, 1_165_000L))
                }
                when {
                    outcome == Outcome.FAILED && name == "rtos-xip" -> {
                        log(LogLevel.WARN, "分区 rtos-xip 设备校验未通过")
                        log(LogLevel.ERROR, "分区 rtos-xip 校验和不匹配: 设备=0x2ce361df 期望=0xade522d9")
                        emit(FlashEvent.Failed(FlashError(FlashErrorKind.USB_TIMEOUT, "设备无响应（超时）: USB 读取失败（bulkTransfer 返回 -1）")))
                        return@thread
                    }

                    outcome == Outcome.WARNINGS && (name == "rv-lpsram" || name == "rtos-xip") -> {
                        log(LogLevel.WARN, "分区 $name 设备校验未通过")
                        log(LogLevel.ERROR, "分区 $name 校验和不匹配: 设备=0x2ce361df 期望=0xade522d9")
                        verificationFailures++
                    }

                    else -> {
                        log(LogLevel.INFO, "正在校验分区 $name…")
                        log(LogLevel.SUCCESS, "分区 $name 校验通过")
                    }
                }
            }
            emit(FlashEvent.StageCompleted(Stage.FES_PARTITIONS))
            stage(Stage.FES_BOOT, listOf(LogLevel.INFO to "正在下载 Boot1: 12345678/UBOOT_0000000000", LogLevel.SUCCESS to "Boot1 校验成功", LogLevel.INFO to "正在下载 Boot0: 12345678/1234567890BNOR_0", LogLevel.SUCCESS to "Boot0 校验成功"), 1800)
            if (verificationFailures > 0) log(LogLevel.ERROR, "$verificationFailures 个分区烧写后的回读校验没有通过")
            stage(Stage.FES_MODE, listOf(LogLevel.INFO to "已通知设备重启", LogLevel.SUCCESS to "烧录完成，设备将重启"), 900)
            emit(FlashEvent.Finished(PostAction.REBOOT, verificationFailures))
        } catch (_: InterruptedException) {
            emit(FlashEvent.Failed(FlashError(FlashErrorKind.CANCELLED, "已取消")))
        }
    }
}
