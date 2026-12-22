package com.atlantz.phoneix.efex

import java.io.ByteArrayOutputStream
import java.util.TreeMap
import kotlin.math.min

/**
 * 测试用的假全志设备：在 USB 帧层面模拟 FEL / FES 设备的行为，并记录收到的每条命令。
 *
 * - FEL：写内存 / 读内存 / 执行。执行 fes1 后，DRAM 邮箱里的初始化标志在若干次读取后变为完成；
 *   执行 U-Boot 后设备断开（模拟重枚举）。
 * - FES：FLASH 类型的下载按扇区存入 [flash]，VERIFY_VALUE 用设备真实的算法（add_sum）算 media_crc，
 *   所以客户端的回读校验是真的在比对设备收到的东西。
 */
class FakeEfexDevice(@Volatile var mode: Int = Efex.DeviceMode.FEL) : BulkTransport {
    class FelCommand(val cmd: Int, val addr: Long, val length: Int, val data: ByteArray) {
        companion object {
            fun write(addr: Long, data: ByteArray) = FelCommand(Efex.CMD_FEL_WRITE, addr, data.size, data)
            fun exec(addr: Long) = FelCommand(Efex.CMD_FEL_EXEC, addr, 0, ByteArray(0))
            fun read(addr: Long, length: Int) = FelCommand(Efex.CMD_FEL_READ, addr, length, ByteArray(0))
        }
    }

    class FesCommand(val cmd: Int, val param: ByteArray, val data: ByteArray) {
        val addr: Long get() = u32(param, 0)
        val length: Int get() = u32(param, 4).toInt()

        /** 不含 FINISH 等标志位的数据类型标签；FLASH(0x8000) 的低 15 位为 0 */
        val dataType: Int get() = (u32(param, 8) and 0xffffL).toInt()
        val isFinish: Boolean get() = u32(param, 8) and Efex.DataType.TRANS_FINISH_TAG.toLong() != 0L
        val isFlash: Boolean get() = dataType and Efex.DataType.DATA_TYPE_MASK == 0
    }

    val fel = mutableListOf<FelCommand>()
    val fes = mutableListOf<FesCommand>()

    /** FEL 写入的内存块：地址 → 数据 */
    val memory = TreeMap<Long, ByteArray>()

    /** FLASH 类型下载的内容：起始扇区 → 数据 */
    val flash = TreeMap<Long, ByteArray>()

    /** 每次 bulkWrite 的内容副本（请求头、命令、负载都算），供逐字节比对 */
    val writes = mutableListOf<ByteArray>()

    /** 每次 bulkRead 请求的长度 */
    val reads = mutableListOf<Int>()

    /** 每次 bulkRead 实际返回的字节数 */
    val returned = mutableListOf<Int>()

    /** 每次传输（写和读，按发生顺序）使用的超时毫秒数 */
    val timeouts = mutableListOf<Int>()

    @Volatile
    override var isOpen: Boolean = true
        private set

    /** AWUS 应答里的 status；非 0 时客户端会抛 PROTOCOL */
    var usbStatus = 0

    var verifyStatusFlag = Efex.CRC32_VALID_FLAG
    var verifyStatusMediaCrc = 0L
    var storageType = 3
    var storageListMask = 0
    var secureMode = 0
    var flashSizeSectors = 32768L

    /** 模拟 bulk 短读：一次 bulkRead 最多返回这么多字节 */
    var maxReadPiece = Int.MAX_VALUE

    /** DRAM 初始化：读 mailbox 多少次之后标志仍为 0（之后变为完成/失败） */
    var dramInitPendingReads = 2
    var dramInitFail = false
    var fesRunAddr = -1L
    var fesRetAddr = -1L
    var ubootRunAddr = -1L
    var disconnectOnUbootExec = true

    /** 收到写入后把数据弄坏一个字节，模拟设备回读校验失败 */
    var corruptWrites = false

    var onDisconnect: (() -> Unit)? = null

    /** 收到这条 FES 命令并应答后设备掉线（模拟烧录途中断开） */
    var dropAfterCmd: Int? = null

    private val replies = ArrayDeque<ByteArray>()
    private var replyPos = 0
    private val pendingReads = ArrayDeque<ByteArray>()
    private var writeRemaining = 0
    private val writeBuffer = ByteArrayOutputStream()
    private var fesDown: FesCommand? = null
    private var fesDownPos = 0
    private var felWriteStart = 0L
    private var felWriteAddr = 0L
    private var felWriteRemaining = 0
    private val felWriteData = ByteArrayOutputStream()
    private var dramStarted = false
    private var dramReads = 0
    /** 还要被读走几个完整应答；读够后掉线。-1 表示不会掉线 */
    private var closeAfterReplies = -1
    private var dropPending = false

    // ---------------------------------------------------------------- BulkTransport

    override fun bulkWrite(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
        ensureOpen()
        timeouts.add(timeoutMs)
        writes.add(data.copyOfRange(offset, offset + length))
        when {
            length == Efex.USB_REQUEST_SIZE && u32(data, offset) == Efex.USB_REQ_MAGIC -> onUsbRequest(data, offset)
            length == Efex.FES_XFER_SIZE && u32(data, offset + 16) == Efex.USB_REQ_MAGIC -> onFesHeader(data, offset)
            fesDown != null -> onFesPayload(data, offset, length)
            writeRemaining > 0 -> onUsbPayload(data, offset, length)
            else -> throw IllegalStateException("unexpected bulk write of $length bytes")
        }
    }

    override fun bulkRead(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        ensureOpen()
        timeouts.add(timeoutMs)
        reads.add(length)
        val piece = replies.firstOrNull() ?: return 0
        var n = min(length, piece.size - replyPos)
        if (maxReadPiece < n) n = maxReadPiece
        System.arraycopy(piece, replyPos, buffer, offset, n)
        replyPos += n
        if (replyPos == piece.size) {
            replies.removeFirst()
            replyPos = 0
            if (closeAfterReplies >= 0 && replies.isEmpty() && --closeAfterReplies == 0) disconnect()
        }
        returned.add(n)
        return n
    }

    override fun close() {
        isOpen = false
    }

    /** 读出设备 flash 上 [sector, sector + sectors) 扇区的内容，用于与镜像比对 */
    fun readFlash(sector: Long, sectors: Int): ByteArray {
        val out = ByteArray(sectors * 512)
        for (i in out.indices) out[i] = flashByte(sector + i / 512, i % 512)
        return out
    }

    fun fesCommands(cmd: Int) = fes.filter { it.cmd == cmd }

    // ---------------------------------------------------------------- AWUC 帧（FEL 命令走这一层）

    private fun onUsbRequest(data: ByteArray, offset: Int) {
        val length = u32(data, offset + 8).toInt()
        val type = data[offset + 16].toInt() and 0xff
        if (type == Efex.AW_USB_WRITE) {
            writeRemaining = length
            writeBuffer.reset()
            return
        }
        val payload = pendingReads.removeFirstOrNull() ?: throw IllegalStateException("read of $length bytes nobody asked for")
        check(payload.size == length) { "read of $length bytes but $payload.size bytes are ready" }
        replies.addLast(payload)
        replies.addLast(awus())
    }

    private fun onUsbPayload(data: ByteArray, offset: Int, length: Int) {
        writeRemaining -= length
        writeBuffer.write(data, offset, length)
        if (writeRemaining == 0) completeUsbWrite(writeBuffer.toByteArray())
    }

    private fun completeUsbWrite(bytes: ByteArray) {
        if (felWriteRemaining > 0) {
            // FEL 写命令的数据块（一块 64KB 以内）
            memory[felWriteAddr] = bytes
            felWriteAddr += bytes.size
            felWriteRemaining -= bytes.size
            felWriteData.write(bytes)
            if (felWriteRemaining == 0) {
                fel += FelCommand(Efex.CMD_FEL_WRITE, felWriteStart, felWriteData.size(), felWriteData.toByteArray())
                pendingReads.addLast(felStatus())
            }
        } else if (bytes.size == Efex.EFEX_REQUEST_SIZE) {
            onEfexCommand(bytes)
        } else {
            throw IllegalStateException("unexpected ${bytes.size}-byte USB write")
        }
        replies.addLast(awus())
    }

    private fun onEfexCommand(cmd: ByteArray) {
        val id = u16(cmd, 0)
        val addr = u32(cmd, 4)
        val len = u32(cmd, 8).toInt()
        when (id) {
            Efex.CMD_VERIFY_DEVICE -> {
                fel += FelCommand(id, addr, len, ByteArray(0))
                pendingReads.addLast(deviceInfo())
                pendingReads.addLast(felStatus())
            }

            Efex.CMD_FEL_WRITE -> {
                felWriteData.reset()
                felWriteStart = addr
                felWriteAddr = addr
                felWriteRemaining = len
            }

            Efex.CMD_FEL_EXEC -> {
                fel += FelCommand.exec(addr)
                onExec(addr)
                pendingReads.addLast(felStatus())
            }

            Efex.CMD_FEL_READ -> {
                fel += FelCommand.read(addr, len)
                pendingReads.addLast(readMemory(addr, len))
                pendingReads.addLast(felStatus())
            }

            else -> throw IllegalStateException("unknown EFEX command 0x${id.toString(16)}")
        }
    }

    private fun onExec(addr: Long) {
        if (addr == fesRunAddr) dramStarted = true
        // BROM 先应答跳转命令（AWUS）和随后的状态读取（8 字节 + AWUS），再跳到 U-Boot；U-Boot 起来后重新枚举 USB
        if (addr == ubootRunAddr && disconnectOnUbootExec) closeAfterReplies = 2
    }

    private fun disconnect() {
        isOpen = false
        onDisconnect?.invoke()
    }

    private fun readMemory(addr: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        var pos = 0
        while (pos < length) {
            val at = addr + pos
            val block = memory.floorEntry(at) ?: break
            val off = (at - block.key).toInt()
            if (off >= block.value.size) break
            val n = min(length - pos, block.value.size - off)
            System.arraycopy(block.value, off, out, pos, n)
            pos += n
        }
        if (dramStarted && addr == fesRetAddr && length >= 4) {
            dramReads++
            val flag = when {
                dramReads <= dramInitPendingReads -> 0L
                dramInitFail -> 1L
                else -> 2L
            }
            le32(out, 0, flag)
        }
        return out
    }

    // ---------------------------------------------------------------- FES 命令（20 字节命令头直接写）

    private fun onFesHeader(data: ByteArray, offset: Int) {
        val cmd = u16(data, offset)
        val param = data.copyOfRange(offset + 4, offset + 16)
        val drop = dropAfterCmd == cmd
        when (cmd) {
            Efex.CMD_FES_DOWN -> {
                fesDown = FesCommand(cmd, param, ByteArray(u32(param, 4).toInt()))
                fesDownPos = 0
                dropPending = drop
            }

            Efex.CMD_FES_UP -> {
                fes += FesCommand(cmd, param, ByteArray(0))
                replies.addLast(ByteArray(u32(param, 4).toInt()))
                replies.addLast(awus())
                if (drop) closeAfterReplies = 1
            }

            Efex.CMD_FES_QUERY_STORAGE -> query(cmd, param, storageType.toLong())

            Efex.CMD_FES_QUERY_STORAGE_LIST -> {
                fes += FesCommand(cmd, param, ByteArray(0))
                replies.addLast(ByteArray(1).also { it[0] = storageListMask.toByte() })
                replies.addLast(awus())
            }

            Efex.CMD_FES_QUERY_SECURE -> query(cmd, param, secureMode.toLong())

            Efex.CMD_FES_FLASH_SIZE_PROBE -> query(cmd, param, flashSizeSectors)

            Efex.CMD_FES_VERIFY_VALUE -> {
                val command = FesCommand(cmd, param, ByteArray(0))
                fes += command
                val size = u32(param, 4) or (u32(param, 8) shl 32)
                replies.addLast(verifyResponse(Efex.CRC32_VALID_FLAG, 0L, flashChecksum(command.addr, size)))
                replies.addLast(awus())
                if (drop) closeAfterReplies = 1
            }

            Efex.CMD_FES_VERIFY_STATUS -> {
                fes += FesCommand(cmd, param, ByteArray(0))
                replies.addLast(verifyResponse(verifyStatusFlag, 0L, verifyStatusMediaCrc))
                replies.addLast(awus())
                if (drop) closeAfterReplies = 1
            }

            else -> {
                // FLASH_SET_ON / OFF、FLASH_SWITCH、TOOL_MODE：没有负载
                fes += FesCommand(cmd, param, ByteArray(0))
                replies.addLast(awus())
                if (drop) closeAfterReplies = 1
            }
        }
    }

    private fun query(cmd: Int, param: ByteArray, value: Long) {
        fes += FesCommand(cmd, param, ByteArray(0))
        replies.addLast(ByteArray(4).also { le32(it, 0, value) })
        replies.addLast(awus())
        if (dropAfterCmd == cmd) closeAfterReplies = 1
    }

    private fun onFesPayload(data: ByteArray, offset: Int, length: Int) {
        val command = fesDown ?: throw IllegalStateException("FES payload without header")
        System.arraycopy(data, offset, command.data, fesDownPos, length)
        fesDownPos += length
        if (fesDownPos < command.data.size) return
        fesDown = null
        if (command.isFlash && command.length > 0 && corruptWrites) {
            val at = command.data.size / 2
            command.data[at] = (command.data[at].toInt() xor 0x5a).toByte()
        }
        fes += command
        if (command.isFlash && command.length > 0) flash[command.addr] = command.data
        replies.addLast(awus())
        if (dropPending) {
            dropPending = false
            closeAfterReplies = 1
        }
    }

    private fun flashByte(sector: Long, index: Int): Byte {
        val block = flash.floorEntry(sector) ?: return 0
        val pos = ((sector - block.key) * 512 + index).toInt()
        return if (pos < block.value.size) block.value[pos] else 0
    }

    private fun flashChecksum(addr: Long, size: Long): Long {
        var sum = 0L
        val word = ByteArray(4)
        var offset = 0L
        while (offset < size) {
            val sector = addr + offset / 512
            val inSector = (offset % 512).toInt()
            for (k in 0 until 4) word[k] = if (offset + k < size) flashByte(sector, inSector + k) else 0
            sum += u32(word, 0)
            offset += 4
        }
        return sum and 0xffffffffL
    }

    // ---------------------------------------------------------------- 应答内容

    private fun deviceInfo(): ByteArray {
        val info = ByteArray(Efex.DEVICE_RESP_SIZE)
        "AWUSBEFE".toByteArray(Charsets.ISO_8859_1).copyInto(info, 0)
        le32(info, 8, 0x00168800L)
        le32(info, 12, 0x0100L)
        info[16] = (mode and 0xff).toByte()
        info[17] = ((mode shr 8) and 0xff).toByte()
        return info
    }

    /** 8 字节 FEL 状态：前 4 字节保留，第 5 字节是 status */
    private fun felStatus(): ByteArray = ByteArray(Efex.EFEX_STATUS_SIZE)

    /** 13 字节 AWUS 应答：magic + tag + residue + status */
    private fun awus(): ByteArray = ByteArray(Efex.USB_RESPONSE_SIZE).also {
        le32(it, 0, Efex.USB_RSP_MAGIC)
        it[12] = usbStatus.toByte()
    }

    private fun verifyResponse(flag: Long, fesCrc: Long, mediaCrc: Long): ByteArray = ByteArray(Efex.VERIFY_RESP_SIZE).also {
        le32(it, 0, flag)
        le32(it, 4, fesCrc)
        le32(it, 8, mediaCrc)
    }

    /** 与 Android 传输层一致：设备不在了就报 USB_DEVICE_NOT_FOUND */
    private fun ensureOpen() {
        if (!isOpen) throw EfexException(EfexError.USB_DEVICE_NOT_FOUND, "device disconnected")
    }

    companion object {
        fun u16(data: ByteArray, offset: Int): Int = (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)

        fun u32(data: ByteArray, offset: Int): Long =
            (data[offset].toLong() and 0xff) or
                ((data[offset + 1].toLong() and 0xff) shl 8) or
                ((data[offset + 2].toLong() and 0xff) shl 16) or
                ((data[offset + 3].toLong() and 0xff) shl 24)

        fun le32(data: ByteArray, offset: Int, value: Long) {
            data[offset] = value.toByte()
            data[offset + 1] = (value shr 8).toByte()
            data[offset + 2] = (value shr 16).toByte()
            data[offset + 3] = (value shr 24).toByte()
        }
    }
}
