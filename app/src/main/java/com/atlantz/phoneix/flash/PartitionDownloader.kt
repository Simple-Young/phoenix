package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.efex.FlashCancelledException
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.SparseFormat
import java.io.IOException

/**
 * ⑨ 逐个下载分区（移植自 OpenixCLI fes_handler/partition）。
 *
 * 分区数据以 FLASH 类型、按起始扇区寻址写入；自动识别 raw 与 Android sparse 两种镜像格式。
 */
class PartitionDownloader(
    private val client: EfexClient,
    private val firmware: FirmwarePacker,
    private val log: FlashReporter,
    private val isCancelled: () -> Boolean = { false },
) {
    class Outcome(val writtenBytes: Long, val verificationFailures: Int) {
        operator fun plus(other: Outcome) = Outcome(writtenBytes + other.writtenBytes, verificationFailures + other.verificationFailures)

        companion object {
            val EMPTY = Outcome(0L, 0)
        }
    }

    /**
     * @param onWritten 每写一段就回调一次"本次调用累计已消费的源字节数"，用于进度与速度
     */
    fun execute(downloadList: List<PartitionDownloadInfo>, verify: Boolean, onWritten: (total: Long) -> Unit): Outcome {
        if (downloadList.isEmpty()) {
            log.warn("没有需要下载的分区")
            log.success("所有分区已完成（写入 0 字节）")
            return Outcome.EMPTY
        }

        log.info("正在烧写 ${downloadList.size} 个分区…")
        log.info("打开 flash 访问…")
        client.fesFlashSetOnOff(0, true)

        var outcome = Outcome.EMPTY
        var failure: Throwable? = null
        try {
            for ((index, info) in downloadList.withIndex()) {
                if (isCancelled()) throw FlashCancelledException()
                log.info("烧写分区 ${info.partitionName}（${info.dataLength} 字节 @ 扇区 ${info.partitionAddress}）")
                outcome += downloadSingle(index, downloadList.size, info, verify, outcome.writtenBytes, onWritten)
            }
        } catch (t: Throwable) {
            failure = t
        } finally {
            log.info("关闭 flash 访问…")
            try {
                client.fesFlashSetOnOff(0, false)
            } catch (e: EfexException) {
                log.warn("关闭 flash 访问失败: ${e.message}")
            }
        }
        failure?.let { throw it }

        if (outcome.verificationFailures > 0) {
            log.error("${outcome.verificationFailures} 个分区烧写后的回读校验没有通过")
        }
        log.success("所有分区已完成（写入 ${outcome.writtenBytes} 字节）")
        return outcome
    }

    private fun downloadSingle(
        index: Int,
        total: Int,
        info: PartitionDownloadInfo,
        verify: Boolean,
        writtenBefore: Long,
        onWritten: (Long) -> Unit,
    ): Outcome {
        log.partitionStarted(info.partitionName, index + 1, total, info.dataLength)

        val probeLength = minOf(SparseFormat.HEADER_SIZE.toLong(), info.dataLength).toInt()
        val probe = firmware.readRange(info.dataFile, 0, probeLength)
        val isSparse = probe.size >= SparseFormat.HEADER_SIZE && SparseFormat.isSparseFormat(probe)
        val reader = firmware.openReader(info.dataFile)

        return if (isSparse) {
            log.info("分区 ${info.partitionName} 是 sparse 格式")
            SparseDownloader(client, log, isCancelled).execute(info, reader, verify) { partitionWritten ->
                onWritten(writtenBefore + partitionWritten)
            }
        } else {
            downloadRaw(info, reader, verify, writtenBefore, onWritten)
        }
    }

    private fun downloadRaw(
        info: PartitionDownloadInfo,
        reader: FirmwarePacker.EntryReader,
        verify: Boolean,
        writtenBefore: Long,
        onWritten: (Long) -> Unit,
    ): Outcome {
        val startSector = checkedSector(info, info.partitionAddress, "起始扇区")
        if (info.dataLength == 0L) {
            log.success("分区 ${info.partitionName} 为空")
            return Outcome.EMPTY
        }

        // 本地累加和始终计算：既用来和设备回读值比较，也用来核对固件自带的校验文件
        val checksum = IncrementalChecksum()
        var offset = 0L
        while (offset < info.dataLength) {
            // 与 OpenixCLI 的 CHUNK_SIZE 一致：超过 256MiB 的分区拆成多次 FES 下载
            val chunk = minOf(info.dataLength - offset, RAW_CHUNK_SIZE)
            val sector = checkedSector(info, startSector + offset / SECTOR_SIZE, "结束扇区")
            client.fesDownStream(
                addr = sector,
                dataType = Efex.DataType.FLASH,
                totalLength = chunk,
                onProgress = { onWritten(writtenBefore + offset + it) },
                isCancelled = isCancelled,
            ) { buffer, count ->
                readFully(reader, buffer, count, info)
                checksum.update(buffer, 0, count)
            }
            offset += chunk
        }

        return Outcome(info.dataLength, verifyPartition(info, checksum.finalize(), verify))
    }

    /** 设备回读介质算出 media_crc，与期望值比较；期望值优先取固件自带校验文件，其次取本地累加和 */
    private fun verifyPartition(info: PartitionDownloadInfo, localSum: Long, verify: Boolean): Int {
        val expected = info.expectedChecksum
        if (expected != null && expected != localSum) {
            // 预检阶段已经拦过一次；到这里说明镜像文件在烧录途中变了
            log.error(
                "分区 ${info.partitionName} 镜像校验和与固件自带的不一致: 本地=0x${localSum.toString(16)} 期望=0x${expected.toString(16)}",
            )
            return 1
        }
        if (!verify) {
            log.success(
                if (expected != null) "分区 ${info.partitionName} 已烧写（镜像校验和与固件一致）" else "分区 ${info.partitionName} 已烧写",
            )
            return 0
        }

        log.info("正在校验分区 ${info.partitionName}…")
        val resp = try {
            client.fesVerifyValue(info.partitionAddress, info.dataLength)
        } catch (e: EfexException) {
            log.warn("分区 ${info.partitionName} 校验查询失败: ${e.message}")
            return 0
        }
        return when {
            !resp.isCrcValid -> {
                log.warn("分区 ${info.partitionName} 设备校验未通过")
                1
            }
            resp.mediaCrc != localSum -> {
                log.error(
                    "分区 ${info.partitionName} 校验和不匹配: 设备=0x${resp.mediaCrc.toString(16)} 期望=0x${localSum.toString(16)}",
                )
                1
            }
            else -> {
                log.success("分区 ${info.partitionName} 校验通过")
                0
            }
        }
    }

    private fun checkedSector(info: PartitionDownloadInfo, sector: Long, what: String): Int {
        val limit = if (info.wrapAddress) 0x1_0000_0000L else 0xffff_ffffL
        if (sector < 0 || sector > limit) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "分区 ${info.partitionName} 的${what}超出 FES 扇区范围: $sector")
        }
        return sector.toInt()
    }

    private fun readFully(reader: FirmwarePacker.EntryReader, buffer: ByteArray, count: Int, info: PartitionDownloadInfo) {
        var done = 0
        while (done < count) {
            val n = try {
                reader.read(buffer, done, count - done)
            } catch (e: IOException) {
                throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "读取分区镜像 ${info.downloadFilename} 失败: ${e.message}", e)
            }
            if (n <= 0) {
                throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "分区镜像 ${info.downloadFilename} 数据不完整")
            }
            done += n
        }
    }

    companion object {
        /** 单次 FES 下载的上限（内部再按 64KB 分块） */
        const val RAW_CHUNK_SIZE = 256L * 1024 * 1024
        const val SECTOR_SIZE = 512L
    }
}
