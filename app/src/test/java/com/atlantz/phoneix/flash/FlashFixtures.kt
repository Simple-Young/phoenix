package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.FakeEfexDevice
import com.atlantz.phoneix.firmware.TestImageBuilder
import com.atlantz.phoneix.firmware.TestImageBuilder.DlEntry
import com.atlantz.phoneix.firmware.TestImageBuilder.Entry

/**
 * 烧录层测试共用的一套固件：FEL 阶段需要的条目 + MBR + dlinfo + 三个分区（boot / private / UDISK）。
 * 分区地址与 FakeEfexDevice 的约定：fes1 运行于 [FES_RUN]，DRAM 邮箱在 [FES_RET]，U-Boot 运行于 [UBOOT_RUN]。
 */
object FlashFixtures {
    const val FES_RUN = 0x20000L
    const val FES_RET = 0x47000L
    const val UBOOT_RUN = 0x4200_0000L

    const val BOOT_SECTOR = 0x1000L
    const val PRIVATE_SECTOR = 0x2000L
    const val UDISK_SECTOR = 0x100_000L

    class Built(val image: ByteArray, val boot: ByteArray, val udisk: ByteArray, val private: ByteArray)

    private fun entry(maintype: String, filename: String, data: ByteArray) =
        Entry(maintype, TestImageBuilder.subtypeOf(filename), filename, data)

    val SYS_PARTITION = """
        ; edited by quanzhou
        [partition_start]
        [partition]
            name = boot
            size = 1048576
            downloadfile = "boot.img"
            user_type = 0x8000
        [partition]
            name = private
            size = 131072
            downloadfile = "private.img"
            user_type = 0x8000
        [partition]
            name = UDISK
            size = 0
            downloadfile = "data_udisk.fex"
            user_type = 0x8100
        [partition]
            name = hidden
            size = 4096
            downloadfile = ""
    """.trimIndent().toByteArray()

    fun build(
        boot: ByteArray = TestImageBuilder.random(150_000, 21),
        udisk: ByteArray = TestImageBuilder.random(70_000, 22),
        private: ByteArray = TestImageBuilder.random(3_000, 23),
        withDlinfo: Boolean = true,
        withSysPartition: Boolean = true,
        bootVerifySum: Long = TestImageBuilder.addSum(boot),
        dlinfoEntries: List<DlEntry> = listOf(
            DlEntry("boot", BOOT_SECTOR, 2048, "BOOT_IMG00000000", "VBOOT_IMG00000000"),
            DlEntry("private", PRIVATE_SECTOR, 256, "PRIVATE_IMG000000", "VPRIVATE_IMG0000"),
            DlEntry("UDISK", UDISK_SECTOR, 0, "DATA_UDISK_FEX00", "VDATA_UDISK_FEX0"),
        ),
        mbr: ByteArray = TestImageBuilder.mbr(
            Triple("boot", BOOT_SECTOR, 2048),
            Triple("private", PRIVATE_SECTOR, 256),
            Triple("UDISK", UDISK_SECTOR, 0),
        ),
        extraEntries: List<Entry> = emptyList(),
    ): Built {
        // 引导链路上的条目用全志固定的 subtype；分区镜像的 subtype 由文件名推导
        val entries = mutableListOf(
            Entry("COMMON  ", "SYS_CONFIG_BIN00", "config.fex", TestImageBuilder.random(0x3000, 1)),
            Entry("COMMON  ", "DTB_CONFIG000000", "sunxi.fex", TestImageBuilder.random(0x100, 2)),
            Entry("12345678", "UBOOT_0000000000", "u-boot.fex", TestImageBuilder.uboot(UBOOT_RUN)),
            Entry("FES     ", "FES_1-0000000000", "fes1.fex", TestImageBuilder.fes1(FES_RUN, FES_RET)),
            Entry("12345678", "1234567890BNOR_0", "boot0_spinor.fex", TestImageBuilder.random(0x1000, 4)),
            Entry("12345678", "1234567890___MBR", "sunxi_mbr_nor.fex", mbr),
        )
        if (withDlinfo) entries += Entry("12345678", "1234567890DLINFO", "dlinfo.fex", TestImageBuilder.dlinfo(dlinfoEntries))
        if (withSysPartition) entries += Entry("COMMON  ", "SYS_CONFIG000000", "sys_partition.fex", SYS_PARTITION)
        entries += listOf(
            entry("RFSFAT16", "boot.img", boot),
            entry("RFSFAT16", "Vboot.img", TestImageBuilder.verifyFile(bootVerifySum)),
            entry("RFSFAT16", "data_udisk.fex", udisk),
            entry("RFSFAT16", "Vdata_udisk.fex", TestImageBuilder.verifyFile(TestImageBuilder.addSum(udisk))),
            entry("RFSFAT16", "private.img", private),
            entry("RFSFAT16", "Vprivate.img", TestImageBuilder.verifyFile(TestImageBuilder.addSum(private))),
        )
        entries += extraEntries
        return Built(TestImageBuilder.image(entries = entries), boot, udisk, private)
    }

    /** 按 FakeEfexDevice 的约定配置一台 FEL 设备 */
    fun felDevice(): FakeEfexDevice = FakeEfexDevice(Efex.DeviceMode.FEL).also {
        it.fesRunAddr = FES_RUN
        it.fesRetAddr = FES_RET
        it.ubootRunAddr = UBOOT_RUN
    }
}
