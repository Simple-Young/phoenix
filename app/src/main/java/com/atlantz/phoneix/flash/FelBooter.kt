package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.firmware.Boot0Header
import com.atlantz.phoneix.firmware.DramParamInfo
import com.atlantz.phoneix.firmware.UBootHeader

/**
 * FEL 阶段：用 fes1 初始化 DRAM，再把 U-Boot 和它的配置送进内存并执行
 * （移植自 OpenixCLI flash/fel_handler 的 dram_init.rs 与 uboot_download.rs）。
 */
class FelBooter(
    private val client: EfexClient,
    private val log: FlashReporter,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /** ① 下载 fes1 并执行，然后轮询它回报的 DRAM 初始化结果 */
    fun initDram(fesData: ByteArray) {
        log.info("正在初始化 DRAM…")

        val head = Boot0Header.parse(fesData)
            ?: throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "fes1 太短，无法解析 eGON 头")
        if (head.magic != Boot0Header.MAGIC) {
            log.warn("fes1 的 magic 是 \"${head.magic}\"，预期 ${Boot0Header.MAGIC}")
        }
        log.debug("FES run_addr=0x${head.runAddr.toString(16)} ret_addr=0x${head.retAddr.toString(16)}")

        // 先清掉参数邮箱，fes1 会在 ret_addr 处写回 dram_init_flag
        client.felWrite(head.retAddr, DramParamInfo.createEmpty(), timeoutMs = Timeouts.transfer(DramParamInfo.SIZE.toLong()))
        log.debug("下载 fes1（${fesData.size} 字节）到 0x${head.runAddr.toString(16)}")
        client.felWrite(head.runAddr, fesData, timeoutMs = Timeouts.transfer(fesData.size.toLong()))
        client.felExec(head.runAddr, timeoutMs = Timeouts.FEL_EXEC_MS)

        waitForDramInit(head.retAddr)
        log.info("DRAM 初始化成功")
    }

    private fun waitForDramInit(retAddr: Long) {
        log.info("等待 DRAM 初始化（最多 ${DRAM_INIT_TIMEOUT_MS / 1000} 秒）…")
        val deadline = clock() + DRAM_INIT_TIMEOUT_MS
        var attempt = 0
        while (true) {
            var remaining = deadline - clock()
            if (remaining <= 0) throw dramInitTimeout()
            sleeper(minOf(DRAM_INIT_CHECK_INTERVAL_MS, remaining))
            remaining = deadline - clock()
            if (remaining <= 0) throw dramInitTimeout()

            attempt++
            try {
                // 训练 DRAM 时设备可能暂时不响应，读失败只记录，直到总超时
                val raw = client.felRead(
                    retAddr,
                    DramParamInfo.SIZE,
                    timeoutMs = remaining.coerceAtLeast(1000L).coerceAtMost(Int.MAX_VALUE.toLong()),
                )
                val info = DramParamInfo.parse(raw)
                    ?: throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "DRAM 参数邮箱长度不足")
                when (info.dramInitFlag) {
                    0L -> Unit
                    1L -> throw FlashError(FlashErrorKind.DRAM_INIT_FAILED, "fes1 报告 DRAM 初始化失败 (dram_init_flag=1)")
                    else -> {
                        log.debug("DRAM 初始化完成，共检查 $attempt 次，update_flag=${info.dramUpdateFlag}")
                        return
                    }
                }
            } catch (e: EfexException) {
                log.debug("DRAM 初始化检查 #$attempt 未成功: ${e.message}")
            }
        }
    }

    private fun dramInitTimeout() = FlashError(
        FlashErrorKind.DRAM_INIT_FAILED,
        "等待 DRAM 初始化超时（${DRAM_INIT_TIMEOUT_MS / 1000} 秒）",
    )

    /**
     * ② 先写 DTB / sys_config / board_config 到 U-Boot 之后的固定槽位，最后写 U-Boot 本体并执行。
     * U-Boot 放在最后，是因为新镜像可能超过预留的 2MiB 槽位并覆盖后面的配置槽位。
     */
    fun downloadUboot(ubootData: ByteArray, dtbData: ByteArray?, sysConfigData: ByteArray, boardConfigData: ByteArray?) {
        if (ubootData.size > UBOOT_SLOT_LEN) {
            log.info("U-Boot 超过 2MiB 内存槽位（${ubootData.size} 字节），继续")
        }
        if (dtbData != null && dtbData.size > DTB_MAX_LEN) throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "DTB 超过 $DTB_MAX_LEN 字节槽位")
        if (sysConfigData.size > SYS_CONFIG_BIN00_MAX_LEN) throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sys_config.bin 超过 $SYS_CONFIG_BIN00_MAX_LEN 字节槽位")
        if (boardConfigData != null && boardConfigData.size > BOARD_CONFIG_BIN_MAX_LEN) throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "board_config 超过 $BOARD_CONFIG_BIN_MAX_LEN 字节槽位")

        val buffer = ubootData.copyOf()
        UBootHeader.setWorkMode(buffer, UBootHeader.WORK_MODE_USB_PRODUCT)
        val head = UBootHeader.parse(buffer)
            ?: throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "U-Boot 头无法解析（数据太短）")
        if (head.magic != UBootHeader.MAGIC) log.warn("U-Boot magic 是 \"${head.magic}\"，预期 ${UBootHeader.MAGIC}")
        val runAddr = head.runAddr
        log.debug("U-Boot run_addr=0x${runAddr.toString(16)}")

        dtbData?.let {
            client.felWrite(slot(runAddr, UBOOT_SLOT_LEN), it, timeoutMs = ubootTimeout(it.size.toLong()))
            log.debug("DTB 已写入 0x${(runAddr + UBOOT_SLOT_LEN).toString(16)}（${it.size} 字节）")
        }
        if (sysConfigData.isNotEmpty()) {
            client.felWrite(slot(runAddr, UBOOT_SLOT_LEN + DTB_MAX_LEN), sysConfigData, timeoutMs = ubootTimeout(sysConfigData.size.toLong()))
            log.debug("sys_config 已写入 0x${slot(runAddr, UBOOT_SLOT_LEN + DTB_MAX_LEN).toString(16)}（${sysConfigData.size} 字节）")
        }
        boardConfigData?.let {
            client.felWrite(
                slot(runAddr, UBOOT_SLOT_LEN + DTB_MAX_LEN + SYS_CONFIG_BIN00_MAX_LEN),
                it,
                timeoutMs = ubootTimeout(it.size.toLong()),
            )
            log.debug("board_config 已写入 0x${slot(runAddr, UBOOT_SLOT_LEN + DTB_MAX_LEN + SYS_CONFIG_BIN00_MAX_LEN).toString(16)}（${it.size} 字节）")
        }

        log.info("正在下载 U-Boot（${ubootData.size} 字节）…")
        client.felWrite(runAddr, buffer, timeoutMs = ubootTimeout(ubootData.size.toLong()))

        log.info("在 0x${runAddr.toString(16)} 执行 U-Boot")
        // FEL 只应答跳转命令；U-Boot 是否真的起来，靠后面等待设备以 FES 模式重新出现来确认
        client.felExec(runAddr, timeoutMs = Timeouts.FEL_EXEC_MS)
    }

    private fun ubootTimeout(bytes: Long) = Timeouts.transfer(bytes, Timeouts.MIN_UBOOT_TRANSFER_MS)

    private fun slot(runAddr: Long, offset: Int): Long {
        val address = runAddr + offset
        if (address > 0xffffffffL) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "U-Boot 配置槽位地址溢出: 0x${runAddr.toString(16)} + 0x${offset.toString(16)}")
        }
        return address
    }

    private companion object {
        /** 预留的 U-Boot 槽位；也是后面几个配置槽位的基址 */
        const val UBOOT_SLOT_LEN = 2 * 1024 * 1024
        const val DTB_MAX_LEN = 1024 * 1024
        const val SYS_CONFIG_BIN00_MAX_LEN = 512 * 1024
        const val BOARD_CONFIG_BIN_MAX_LEN = 512 * 1024

        const val DRAM_INIT_CHECK_INTERVAL_MS = 1_000L
        const val DRAM_INIT_TIMEOUT_MS = 60_000L
    }
}
