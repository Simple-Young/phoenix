package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.FlashCancelledException
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.SparseFormat
import com.atlantz.phoneix.firmware.SunxiMbr
import java.io.IOException

/**
 * 烧录前按固件自带的校验文件核对分区镜像。
 *
 * dlinfo 给出的 Vxxx.fex 记录了打包时镜像的 add_sum。设备回读校验只能证明"写进 flash 的和文件一致"，
 * 证明不了"文件本身没坏"；后者只有这份校验和能证明。检查在打开设备之前做，坏固件不会碰到板子。
 */
object FirmwarePreflight {
    class Mismatch(val partitionName: String, val filename: String, val localSum: Long, val expected: Long)

    class Result(val checked: Int, val skipped: Int, val mismatches: List<Mismatch>) {
        val isOk: Boolean get() = mismatches.isEmpty()
    }

    /** [planAndCheck] 的结果：分区规划和通过预检的分区数 */
    class PlanCheck(val plan: PartitionPlanner.Plan, val checkedPartitions: Int)

    /** 解析 MBR → 规划分区 → 预检。准备页和烧录会话共用，保证两边得到的结论一致 */
    @Throws(FlashError::class)
    fun planAndCheck(
        firmware: FirmwarePacker,
        mbrData: ByteArray,
        request: FlashRequest,
        log: FlashReporter,
        isCancelled: () -> Boolean = { false },
    ): PlanCheck {
        val mbr = SunxiMbr.parse(mbrData)
            ?: throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "MBR 分区表无法解析")
        log.info("MBR 中有 ${mbr.partCount} 个分区")
        val plan = planPartitions(firmware, mbr, request, log)
        val preflight = verifyChecksums(firmware, plan.partitions, log, isCancelled)
        if (!preflight.isOk) {
            val detail = preflight.mismatches.take(MAX_MISMATCHES_SHOWN).joinToString("；") {
                "${it.partitionName} (${it.filename})"
            }
            val more = preflight.mismatches.size - minOf(preflight.mismatches.size, MAX_MISMATCHES_SHOWN)
            throw FlashError(
                FlashErrorKind.FIRMWARE_FORMAT,
                "固件完整性检查未通过，${preflight.mismatches.size} 个分区的镜像与固件自带的校验和不符: $detail" +
                    if (more > 0) " 等" else "",
            )
        }
        if (preflight.checked > 0) log.success("固件完整性检查通过（${preflight.checked} 个分区带校验文件）")
        return PlanCheck(plan, preflight.checked)
    }

    /** 规划要烧写的分区；一个都没有时按模式给出原因 */
    @Throws(FlashError::class)
    fun planPartitions(
        firmware: FirmwarePacker,
        mbr: SunxiMbr,
        request: FlashRequest,
        log: FlashReporter,
    ): PartitionPlanner.Plan {
        val plan = PartitionPlanner(log).prepare(firmware, mbr, request)
        if (plan.partitions.isEmpty()) {
            throw FlashError(
                FlashErrorKind.FIRMWARE_ENTRY_MISSING,
                if (request.mode == FlashMode.PARTITION) "没有勾选任何分区" else "固件里没有可烧写的分区镜像",
            )
        }
        log.info("将烧写 ${plan.partitions.size} 个分区")
        return plan
    }

    /**
     * 逐个分区流式计算 add_sum 并与 [PartitionDownloadInfo.expectedChecksum] 比较。
     * 没有校验文件的分区和 sparse 镜像不计入 [Result.checked]。
     */
    fun verifyChecksums(
        firmware: FirmwarePacker,
        partitions: List<PartitionDownloadInfo>,
        log: FlashReporter,
        isCancelled: () -> Boolean = { false },
    ): Result {
        var checked = 0
        var skipped = 0
        val mismatches = mutableListOf<Mismatch>()
        val buffer = ByteArray(BUFFER_SIZE)

        for (info in partitions) {
            val expected = info.expectedChecksum
            if (expected == null) {
                skipped++
                continue
            }
            if (isCancelled()) throw FlashCancelledException()
            if (isSparse(firmware, info)) {
                // sparse 镜像下载时按段回读校验；校验文件是不是按展开后数据算的无从确认，不在这里比
                log.debug("分区 ${info.partitionName} 是 sparse 格式，不做预检")
                skipped++
                continue
            }

            val sum = try {
                checksumOf(firmware, info, buffer)
            } catch (e: IOException) {
                throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "读取分区镜像 ${info.downloadFilename} 失败: ${e.message}", e)
            }
            checked++
            if (sum != expected) {
                mismatches += Mismatch(info.partitionName, info.downloadFilename, sum, expected)
                log.error("分区 ${info.partitionName} 镜像校验和不符: 文件=0x${sum.toString(16)} 固件记录=0x${expected.toString(16)}")
            } else {
                log.debug("分区 ${info.partitionName} 镜像校验和正确 (0x${sum.toString(16)})")
            }
        }
        return Result(checked, skipped, mismatches)
    }

    private fun isSparse(firmware: FirmwarePacker, info: PartitionDownloadInfo): Boolean {
        if (info.dataLength < SparseFormat.HEADER_SIZE) return false
        val probe = firmware.readRange(info.dataFile, 0, SparseFormat.HEADER_SIZE)
        return SparseFormat.isSparseFormat(probe)
    }

    private fun checksumOf(firmware: FirmwarePacker, info: PartitionDownloadInfo, buffer: ByteArray): Long {
        val checksum = IncrementalChecksum()
        val reader = firmware.openReader(info.dataFile)
        while (true) {
            val n = reader.read(buffer, 0, buffer.size)
            if (n < 0) break
            checksum.update(buffer, 0, n)
        }
        return checksum.finalize()
    }

    private const val BUFFER_SIZE = 256 * 1024
    private const val MAX_MISMATCHES_SHOWN = 5
}
