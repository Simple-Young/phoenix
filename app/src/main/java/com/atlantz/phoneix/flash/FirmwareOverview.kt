package com.atlantz.phoneix.flash

import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.ImageInfo
import com.atlantz.phoneix.firmware.SunxiMbr
import java.io.IOException

/** 准备页展示用的固件概览：镜像头 + MBR 分区表 + 每个分区在固件里有没有镜像 */
class FirmwareOverview(
    val info: ImageInfo,
    /** 分区镜像的来源：固件内置下载清单（dlinfo）或 sys_partition.fex */
    val planSource: PartitionPlanner.Source,
    val partitions: List<Partition>,
) {
    class Partition(
        val name: String,
        /** 起始扇区（512 字节） */
        val address: Long,
        /** 长度（扇区）；0 表示"一直到存储末尾" */
        val length: Long,
        /** 固件里有这个分区的镜像，可以烧写 */
        val hasImage: Boolean,
        /** 镜像字节数；[hasImage] 为 false 时是 0 */
        val imageBytes: Long,
        /** 用户数据分区：保留数据升级时会跳过 */
        val isUserData: Boolean,
    ) {
        /** 分区容量（字节）；[length] 为 0 时未知，返回 0 */
        val capacityBytes: Long get() = length * 512
    }

    /** 有镜像可烧写的分区 */
    val flashable: List<Partition> get() = partitions.filter { it.hasImage }

    companion object {
        @Throws(FlashError::class)
        fun load(firmware: FirmwarePacker): FirmwareOverview {
            val mbrFile = firmware.findByName("mbr")
                ?: throw FlashError(FlashErrorKind.FIRMWARE_ENTRY_MISSING, "固件里找不到分区表 sunxi_mbr（12345678/1234567890___MBR）")
            val mbr = try {
                SunxiMbr.parse(firmware.readFully(mbrFile))
            } catch (e: IOException) {
                throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "读取 sunxi_mbr 失败: ${e.message}", e)
            } ?: throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "MBR 分区表无法解析")

            // 用"全盘擦除"的请求问规划器：哪些分区有镜像、镜像多大
            val plan = try {
                FirmwarePreflight.planPartitions(
                    firmware,
                    mbr,
                    FlashRequest(FlashMode.FULL_ERASE, selectedPartitions = null, verify = false, postAction = PostAction.NONE),
                    FlashReporter { },
                )
            } catch (e: FlashError) {
                // 一个分区镜像都没有：概览仍然展示分区表
                if (e.kind == FlashErrorKind.FIRMWARE_ENTRY_MISSING) null else throw e
            }
            val planned = plan?.partitions?.associateBy { it.partitionName } ?: emptyMap()
            val partitions = mbr.partitions.map { p ->
                val image = planned[p.name]
                Partition(
                    name = p.name,
                    address = p.address,
                    length = p.length,
                    hasImage = image != null,
                    imageBytes = image?.dataLength ?: 0L,
                    isUserData = PartitionPlanner.isUserDataPartition(p.name),
                )
            }
            return FirmwareOverview(firmware.info, plan?.source ?: PartitionPlanner.Source.SYS_PARTITION, partitions)
        }
    }
}
