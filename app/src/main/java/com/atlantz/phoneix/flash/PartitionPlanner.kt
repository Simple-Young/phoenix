package com.atlantz.phoneix.flash

import com.atlantz.phoneix.firmware.DownloadInfo
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.SunxiMbr
import com.atlantz.phoneix.firmware.SysPartitionConfig
import java.io.IOException

/**
 * 决定哪些分区需要下载、数据取自镜像里的哪个条目。
 *
 * 两条路径：
 * 1. 镜像自带 dlinfo.fex（打包工具生成的下载清单）时以它为准——按分区名给出下载条目和校验文件；
 *    新一些的 RTOS 固件里 sys_partition.fex 只是过期模板，只有 dlinfo 与 MBR 对得上。
 * 2. 没有 dlinfo 时退回 OpenixCLI partition_planner.rs 的做法：用 sys_partition.fex 的 downloadfile 找条目。
 *
 * 分区起始扇区一律以 MBR 分区表为准（真正写到设备上的就是它）。
 */
class PartitionPlanner(private val log: FlashReporter) {
    enum class Source { DLINFO, SYS_PARTITION }

    class Plan(val source: Source, val partitions: List<PartitionDownloadInfo>)

    fun prepare(firmware: FirmwarePacker, mbr: SunxiMbr, request: FlashRequest): Plan {
        val dlinfoFile = firmware.find(DownloadInfo.MAINTYPE, DownloadInfo.SUBTYPE)
        val dlinfo = dlinfoFile?.let { DownloadInfo.parse(readFully(firmware, it)) }
        return if (dlinfo != null) {
            log.info("使用固件内置的下载清单 dlinfo.fex（${dlinfo.entries.size} 项）")
            Plan(Source.DLINFO, planFromDlinfo(firmware, mbr, dlinfo, request))
        } else {
            val sysPartition = firmware.findByName("sys_partition")
                ?.let { SysPartitionConfig.parse(readFully(firmware, it)) }
            Plan(Source.SYS_PARTITION, planFromSysPartition(firmware, mbr, sysPartition, request))
        }
    }

    private fun planFromDlinfo(
        firmware: FirmwarePacker,
        mbr: SunxiMbr,
        dlinfo: DownloadInfo,
        request: FlashRequest,
    ): List<PartitionDownloadInfo> {
        val downloadList = mutableListOf<PartitionDownloadInfo>()
        // 同一个 subtype 可能对应多个条目（env / env-redund 各带一份 env.fex），按出现次序依次配对
        val occurrences = mutableMapOf<String, Int>()

        for (entry in dlinfo.entries) {
            val name = entry.partitionName
            if (!shouldInclude(request.mode, request.selectedPartitions, name)) {
                logSkipReason(request.mode, name)
                continue
            }
            if (entry.packetSubtype.isEmpty()) {
                log.debug("分区 $name 没有下载条目，跳过")
                continue
            }

            val occurrence = (occurrences[entry.packetSubtype] ?: 0)
            occurrences[entry.packetSubtype] = occurrence + 1
            val dataFile = nthBySubtype(firmware, entry.packetSubtype, occurrence)
            if (dataFile == null) {
                log.warn("固件里找不到分区 $name 的镜像 (${entry.packetSubtype})")
                continue
            }

            val mbrPartition = mbr.partitions.firstOrNull { it.name == name }
            val address = if (mbrPartition != null) {
                if (mbrPartition.address != entry.address) {
                    log.warn("分区 $name 的位置在 MBR 与 dlinfo 中不一致（${mbrPartition.address} / ${entry.address}），以 MBR 为准")
                }
                mbrPartition.address
            } else {
                log.warn("分区 $name 不在 MBR 分区表里，按下载清单给出的扇区 ${entry.address} 写入")
                entry.address
            }

            val expectedChecksum = if (entry.verifySubtype.isNotEmpty()) {
                firmware.findBySubtype(entry.verifySubtype)?.let { readFully(firmware, it) }
                    ?.let { DownloadInfo.parseChecksum(it) }
            } else {
                null
            }

            downloadList += PartitionDownloadInfo(
                partitionName = name,
                partitionAddress = address,
                downloadFilename = dataFile.filename,
                downloadSubtype = entry.packetSubtype,
                dataFile = dataFile,
                expectedChecksum = expectedChecksum,
            )
        }
        return downloadList
    }

    /** 移植自 OpenixCLI partition_planner.rs */
    private fun planFromSysPartition(
        firmware: FirmwarePacker,
        mbr: SunxiMbr,
        sysPartition: SysPartitionConfig?,
        request: FlashRequest,
    ): List<PartitionDownloadInfo> {
        val downloadList = mutableListOf<PartitionDownloadInfo>()

        for (mbrPartition in mbr.partitions) {
            val name = mbrPartition.name
            if (!shouldInclude(request.mode, request.selectedPartitions, name)) {
                logSkipReason(request.mode, name)
                continue
            }

            val downloadFilename = sysPartition
                ?.find(name)
                ?.downloadfile
                ?.takeIf { it.isNotEmpty() }
            if (downloadFilename == null) {
                log.debug("分区 $name 没有下载文件，跳过")
                continue
            }

            val subtype = firmware.buildSubtypeByFilename(downloadFilename)
            val dataFile = firmware.find(ITEM_ROOTFSFAT16, subtype)
                ?: firmware.find(MAINTYPE_BOOT, subtype)
                ?: firmware.findByFilename(downloadFilename)

            if (dataFile != null) {
                downloadList += PartitionDownloadInfo(
                    partitionName = name,
                    partitionAddress = mbrPartition.address,
                    downloadFilename = downloadFilename,
                    downloadSubtype = subtype,
                    dataFile = dataFile,
                )
            } else {
                log.warn("固件里找不到分区镜像: $name ($downloadFilename)")
            }
        }
        return downloadList
    }

    private fun logSkipReason(mode: FlashMode, name: String) {
        when (mode) {
            FlashMode.KEEP_DATA -> log.info("保留数据升级，跳过用户数据分区: $name")
            FlashMode.PARTITION -> log.info("未勾选，跳过分区: $name")
            else -> Unit
        }
    }

    private fun readFully(firmware: FirmwarePacker, file: com.atlantz.phoneix.firmware.ImageFileInfo): ByteArray =
        try {
            firmware.readFully(file)
        } catch (e: IOException) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "读取 ${file.filename} 失败: ${e.message}", e)
        }

    companion object {
        /** 分区镜像所在的 maintype */
        const val ITEM_ROOTFSFAT16 = "RFSFAT16"

        /** 兼容旧固件：分区镜像有时放在 12345678 下 */
        const val MAINTYPE_BOOT = "12345678"

        fun shouldInclude(mode: FlashMode, selected: List<String>?, name: String): Boolean {
            if (mode == FlashMode.KEEP_DATA && isUserDataPartition(name)) return false
            if (mode == FlashMode.PARTITION && selected != null) return name in selected
            return true
        }

        fun isUserDataPartition(name: String): Boolean =
            name.lowercase() in USER_DATA_PARTITIONS

        /** 第 [occurrence] 个（从 0 数）具有该 subtype 的条目；越界返回 null */
        fun nthBySubtype(firmware: FirmwarePacker, subtype: String, occurrence: Int): com.atlantz.phoneix.firmware.ImageFileInfo? =
            firmware.files.asSequence()
                .filter { it.subtype == subtype }
                .drop(occurrence)
                .firstOrNull()

        private val USER_DATA_PARTITIONS = setOf("udisk", "private", "reserve")
    }
}
