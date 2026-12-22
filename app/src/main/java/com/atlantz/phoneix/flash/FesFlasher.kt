package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.SunxiMbr
import com.atlantz.phoneix.firmware.UBootHeader

/**
 * FES 阶段里除分区下载以外的步骤：查询、擦除标志、UBIFS 配置、MBR、Boot 组件
 * （移植自 OpenixCLI fes_handler 的 mod.rs / erase_flag.rs / mbr_download.rs / ubifs_config.rs / boot_download.rs）。
 */
class FesFlasher(
    private val client: EfexClient,
    private val firmware: FirmwarePacker,
    private val log: FlashReporter,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {
    class DeviceQuery(
        /** U-Boot 头里的启动文件模式，决定末尾下载哪些 Boot 组件 */
        val secure: Int,
        val storageType: Int,
        /** 单位：512 字节扇区；查询失败为 0 */
        val flashSizeSectors: Long,
    )

    /** ⑥ 向设备查询启动模式、存储类型和容量 */
    fun query(secureFallback: () -> Int?): DeviceQuery {
        val secure = try {
            client.fesQuerySecure()
        } catch (e: EfexException) {
            // 老 U-Boot 不认识 QUERY_SECURE(0x0230)，退回到固件里 U-Boot 头标记的 secure_mode
            val fallback = secureFallback() ?: 0
            log.warn("设备不支持查询启动模式（${e.message}），按固件头使用 ${BootFileMode.name(fallback)}")
            fallback
        }
        log.info("启动模式: ${BootFileMode.name(secure)}")

        val storage = StorageType.fromValue(client.fesQueryStorage())
        log.info("存储类型: $storage")

        val flashSize = try {
            client.fesProbeFlashSize()
        } catch (e: EfexException) {
            log.warn("查询存储容量失败: ${e.message}")
            0L
        }
        if (flashSize > 0) log.info("存储容量: ${flashSize * 512 / 1024 / 1024} MB")

        return DeviceQuery(secure, storage.value, flashSize)
    }

    /** ⑦ 擦除标志：16 字节，首 4 字节小端的模式标志；设备确认与否都不中断流程 */
    fun eraseFlag(mode: FlashMode) {
        log.info("正在发送擦除标志…")
        val eraseData = ByteArray(16)
        eraseData[0] = (mode.eraseFlag and 0xff).toByte()
        eraseData[1] = ((mode.eraseFlag shr 8) and 0xff).toByte()
        eraseData[2] = ((mode.eraseFlag shr 16) and 0xff).toByte()
        eraseData[3] = ((mode.eraseFlag shr 24) and 0xff).toByte()

        client.fesDown(0, Efex.DataType.ERASE, eraseData)

        var verified = false
        for (attempt in 1..MAX_VERIFY_RETRIES) {
            log.debug("校验擦除标志，第 $attempt/$MAX_VERIFY_RETRIES 次")
            val resp = client.fesVerifyStatus(Efex.DataType.ERASE)
            if (resp.isCrcValid) {
                if (resp.mediaCrc == 0L) {
                    log.info("擦除标志校验成功")
                    verified = true
                } else {
                    log.error("擦除标志校验失败: media_crc=0x${resp.mediaCrc.toString(16)}")
                }
                break
            }
            log.debug("校验状态 0x${resp.flag.toString(16)}，重试…")
        }
        if (!verified) log.warn("擦除标志未得到设备确认，继续…")
        log.success("擦除标志已发送")
    }

    /**
     * ⑧a UBIFS 配置：NAND 固件里第一个 UBIFS 分区需要先下发一个 4KB 的全零配置块；
     * SD 卡跳过。
     */
    fun configureUbifs(downloadList: List<PartitionDownloadInfo>, storageType: Int) {
        if (storageType == StorageType.SDCARD.value || storageType == StorageType.SD1.value) {
            log.info("SD 卡存储，跳过 UBIFS 配置")
            return
        }
        if (downloadList.isEmpty()) {
            log.debug("没有分区需要检查 UBIFS")
            return
        }
        for (info in downloadList) {
            if (isUbifsSkipped(info.partitionName)) continue
            log.debug("检查分区 ${info.partitionName} 是否为 UBIFS")
            if (hasUbifsMagic(info.dataFile)) {
                log.info("发现 UBIFS 分区: ${info.partitionName}")
                client.fesDown(0, Efex.DataType.EXT4_UBIFS, ByteArray(UBIFS_CHECK_BUFFER_SIZE))
                log.info("已为分区 ${info.partitionName} 设置 UBIFS 配置")
                return
            }
        }
        log.debug("没有 UBIFS 分区")
    }

    /** ⑧b 下载 MBR（全志私有分区表）并校验 */
    fun downloadMbr(mbrData: ByteArray) {
        log.info("正在下载 MBR（${mbrData.size} 字节）…")
        if (!SunxiMbr.isValid(mbrData)) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "固件里的 MBR 分区表无效")
        }
        client.fesDown(0, Efex.DataType.MBR, mbrData)

        for (attempt in 1..MAX_VERIFY_RETRIES) {
            sleeper(VERIFY_DELAY_MS)
            val resp = client.fesVerifyStatus(Efex.DataType.MBR)
            if (resp.isCrcValid && resp.mediaCrc == 0L) {
                log.success("MBR 校验成功")
                return
            }
            log.debug("MBR 校验未通过（第 $attempt 次），重试…")
        }
        log.warn("MBR 校验未得到确认，继续…")
    }

    /** ⑩ Boot 组件：Preboot → Boot1 → Boot0，条目按启动模式和存储类型选择 */
    fun downloadBoot(secure: Int, storageType: Int) {
        log.info("正在下载 Preboot / Boot0 / Boot1…")

        downloadPreboot(secure)

        val boot1 = boot1Entry(secure, storageType)
        if (boot1 != null) {
            val data = firmware.find(boot1.first, boot1.second)
                ?: throw FlashError(FlashErrorKind.BOOT_COMPONENT_MISSING, "固件里找不到 Boot1: ${boot1.first}/${boot1.second}")
            log.info("正在下载 Boot1: ${boot1.first}/${boot1.second}（${data.originalLength} 字节）")
            client.fesDown(0, Efex.DataType.BOOT1, firmware.readFully(data))
            verifyBoot(Efex.DataType.BOOT1, "Boot1")
        }

        val boot0 = boot0Entry(secure, storageType)
        if (boot0 != null) {
            var data = firmware.find(boot0.first, boot0.second)
            if (data == null) {
                val fallback = boot0FallbackEntry(secure)
                if (fallback != null && fallback != boot0) data = firmware.find(fallback.first, fallback.second)
            }
            if (data == null) {
                throw FlashError(FlashErrorKind.BOOT_COMPONENT_MISSING, "固件里找不到 Boot0: ${boot0.first}/${boot0.second}")
            }
            log.info("正在下载 Boot0: ${boot0.first}/${boot0.second}（${data.originalLength} 字节）")
            client.fesDown(0, Efex.DataType.BOOT0, firmware.readFully(data))
            verifyBoot(Efex.DataType.BOOT0, "Boot0")
        }

        log.success("Preboot / Boot0 / Boot1 下载完成")
    }

    private fun downloadPreboot(secure: Int) {
        val subtype = when (secure) {
            BootFileMode.NORMAL, BootFileMode.PKG -> "1234567890PREB_0"
            BootFileMode.TOC -> "TOC0_PREBOOT0000"
            else -> return
        }
        val entry = firmware.findBySubtype(subtype) ?: run {
            log.debug("没有 Preboot（$subtype），跳过")
            return
        }
        log.info("正在下载 Preboot: $subtype（${entry.originalLength} 字节）")
        client.fesDown(0, Efex.DataType.PREBOOT, firmware.readFully(entry))
        verifyBoot(Efex.DataType.PREBOOT, "Preboot")
    }

    private fun verifyBoot(dataType: Int, name: String) {
        val resp = client.fesVerifyStatus(dataType)
        if (resp.isCrcValid) {
            log.success("$name 校验成功")
        } else {
            log.warn("$name 校验状态异常: 0x${resp.flag.toString(16)}")
        }
    }

    private fun hasUbifsMagic(file: com.atlantz.phoneix.firmware.ImageFileInfo): Boolean {
        val prefix = try {
            firmware.readRange(file, 0, 4)
        } catch (e: java.io.IOException) {
            return false
        }
        return prefix.size >= 4 && Efex.u32(prefix, 0) == UBIFS_NODE_MAGIC
    }

    companion object {
        private const val MAX_VERIFY_RETRIES = 5
        private const val VERIFY_DELAY_MS = 100L
        private const val UBIFS_NODE_MAGIC = 0x06101831L
        private const val UBIFS_CHECK_BUFFER_SIZE = 4096
        private val UBIFS_SKIP_PREFIXES = listOf("UDISK", "SYSRECOVERY", "PRIVATE")

        fun isUbifsSkipped(partitionName: String): Boolean {
            val upper = partitionName.uppercase()
            return UBIFS_SKIP_PREFIXES.any { upper.startsWith(it) }
        }

        fun boot1Entry(secure: Int, storageType: Int): Pair<String, String>? = when (secure) {
            BootFileMode.NORMAL -> "12345678" to "UBOOT_0000000000"
            BootFileMode.TOC -> "12345678" to "TOC1_00000000000"
            BootFileMode.PKG -> {
                if (StorageType.fromValue(storageType) == StorageType.SPINOR) "12345678" to "BOOTPKG-NOR00000"
                else "12345678" to "BOOTPKG-00000000"
            }
            else -> null
        }

        fun boot0Entry(secure: Int, storageType: Int): Pair<String, String>? {
            val storage = StorageType.fromValue(storageType)
            return if (secure == BootFileMode.NORMAL || secure == BootFileMode.PKG) {
                when (storage) {
                    StorageType.NAND, StorageType.SPINAND -> "BOOT" to "BOOT0_0000000000"
                    StorageType.SPINOR -> "12345678" to "1234567890BNOR_0"
                    StorageType.UFS -> "12345678" to "1234567890BUFS_0"
                    else -> "12345678" to "1234567890BOOT_0"
                }
            } else {
                when (storage) {
                    StorageType.SDCARD, StorageType.SD1 -> "12345678" to "TOC0_SDCARD00000"
                    StorageType.NAND, StorageType.SPINAND -> "12345678" to "TOC0_NAND0000000"
                    StorageType.SPINOR -> "12345678" to "TOC0_SPINOR00000"
                    StorageType.UFS -> "12345678" to "TOC0_UFS00000000"
                    else -> "12345678" to "TOC0_00000000000"
                }
            }
        }

        private fun boot0FallbackEntry(secure: Int): Pair<String, String>? = when (secure) {
            BootFileMode.NORMAL, BootFileMode.PKG -> "12345678" to "1234567890BOOT_0"
            BootFileMode.TOC -> "12345678" to "TOC0_00000000000"
            else -> null
        }

        /** 固件自带 U-Boot 头里的 secure_mode；给不支持 QUERY_SECURE 的老 U-Boot 兜底 */
        fun secureModeFromFirmware(firmware: FirmwarePacker): Int? {
            val uboot = firmware.findByName("uboot") ?: return null
            val data = try {
                firmware.readRange(uboot, 0, minOf(uboot.originalLength, 4096L).toInt())
            } catch (e: java.io.IOException) {
                return null
            }
            return UBootHeader.secureMode(data)?.toInt()
        }
    }
}
