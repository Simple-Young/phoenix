package com.atlantz.phoneix.flash

/**
 * 操作超时的估算（移植自 OpenixCLI flash/timeout.rs）。
 *
 * 每个逻辑操作（整次 FEL 写、一次 exec）的总期限 = max(操作下限, 3 秒, 字节数 / 64KiB 每秒)。
 * 吞吐估计取得很保守；设备挂死（例如 DRAM 初始化失败后）时能及时报错。
 */
object Timeouts {
    /** 估算吞吐的下限：64KiB/s */
    const val ESTIMATED_BYTES_PER_SECOND = 64L * 1024

    /** 小传输的超时下限，覆盖 USB 打开与协议握手的开销 */
    const val MIN_TRANSFER_MS = 3_000L

    /** FEL 跳转/执行命令的超时 */
    const val FEL_EXEC_MS = MIN_TRANSFER_MS

    /** U-Boot 及其配置（DTB / sys_config / board_config）传输的下限 */
    const val MIN_UBOOT_TRANSFER_MS = 10_000L

    fun transfer(byteCount: Long, minimumMs: Long = MIN_TRANSFER_MS): Long {
        if (byteCount == 0L) return maxOf(minimumMs, MIN_TRANSFER_MS)
        val estimated = (byteCount + ESTIMATED_BYTES_PER_SECOND - 1) / ESTIMATED_BYTES_PER_SECOND * 1000
        return maxOf(minimumMs, MIN_TRANSFER_MS, estimated)
    }
}
