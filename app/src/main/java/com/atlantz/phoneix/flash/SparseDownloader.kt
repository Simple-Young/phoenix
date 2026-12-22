package com.atlantz.phoneix.flash

import com.atlantz.phoneix.efex.Efex
import com.atlantz.phoneix.efex.EfexClient
import com.atlantz.phoneix.efex.EfexException
import com.atlantz.phoneix.firmware.FirmwarePacker
import com.atlantz.phoneix.firmware.SparseFormat
import java.io.IOException

/**
 * Android sparse 格式分区的下载（移植自 OpenixCLI fes_handler/partition/sparse_parser.rs）。
 *
 * - RAW 块按扇区偏移用 FLASH 类型流式下发，相邻的 RAW 块连成一段，段与段之间做一次设备回读校验；
 * - FILL 块展开成填充模式后下发（不计入校验和）；DONT_CARE 块只前移地址；CRC32 块按参考实现跳过；
 * - 所有分块长度都是 512 的倍数，因此按 64KB 流式累加 add_sum 与参考实现按段累加等价。
 */
class SparseDownloader(
    private val client: EfexClient,
    private val log: FlashReporter,
    private val isCancelled: () -> Boolean = { false },
) {
    private class LastChunk { companion object { const val UNDEFINED = 0; const val RAW = 1; const val FILL = 2; const val DONT_CARE = 3 } }

    /** 顺序读取 sparse 镜像并统计已消费的源字节数（进度按源文件字节算，展开后的字节数会超过文件大小） */
    private class Source(private val reader: FirmwarePacker.EntryReader, private val info: PartitionDownloadInfo) {
        var consumed = 0L
            private set

        fun readFully(buffer: ByteArray, offset: Int, length: Int) {
            var done = 0
            while (done < length) {
                val n = try {
                    reader.read(buffer, offset + done, length - done)
                } catch (e: IOException) {
                    throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "读取 ${info.downloadFilename} 失败: ${e.message}", e)
                }
                if (n <= 0) throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse 镜像 ${info.downloadFilename} 数据不完整")
                done += n
                consumed += n
            }
        }
    }

    fun execute(
        info: PartitionDownloadInfo,
        reader: FirmwarePacker.EntryReader,
        verify: Boolean,
        onWritten: (sourceConsumed: Long) -> Unit,
    ): PartitionDownloader.Outcome {
        val startSector = checkedSector(info, info.partitionAddress, "起始扇区")
        val source = Source(reader, info)

        val headerBytes = ByteArray(SparseFormat.HEADER_SIZE)
        source.readFully(headerBytes, 0, headerBytes.size)
        val header = SparseFormat.parseHeader(headerBytes)?.takeIf { it.isValid }
            ?: throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse 镜像头无效")
        log.info(
            "sparse 镜像：block_size=${header.blockSize} total_blocks=${header.totalBlocks} total_chunks=${header.totalChunks}",
        )

        var lastChunkType = LastChunk.UNDEFINED
        var flashSector = startSector
        var rawStartSector = startSector
        var rawSize = 0L
        var checksum = 0L
        var chunksSeen = 0L
        var logicalBlocks = 0L
        var written = 0L
        val chunkHeader = ByteArray(SparseFormat.CHUNK_HEADER_SIZE)
        val fillBuffer = ByteArray((SparseFormat.MAX_FILL_COUNT * 16).toInt())

        val totalChunks = header.totalChunks
        if (totalChunks > Int.MAX_VALUE.toLong()) throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse 块数过多")
        for (index in 0 until totalChunks.toInt()) {
            if (isCancelled()) throw com.atlantz.phoneix.efex.FlashCancelledException()
            source.readFully(chunkHeader, 0, chunkHeader.size)
            val chunkType = u16(chunkHeader, 0)
            val chunkSz = u32(chunkHeader, 4)
            val totalSz = u32(chunkHeader, 8)
            chunksSeen++
            logicalBlocks += chunkSz
            val chunkLength = chunkSz * header.blockSize

            // 一段连续的 RAW 块结束：设备回读这一段并比对
            if (verify && lastChunkType == LastChunk.RAW && chunkType != SparseFormat.CHUNK_TYPE_RAW && rawSize > 0) {
                log.info("正在校验扇区 $rawStartSector 处的上一段 RAW 数据（$rawSize 字节）")
                val verified = verifyRun(rawStartSector, rawSize, checksum)
                checksum = verified.first
                rawSize = verified.second
            }

            when (chunkType) {
                SparseFormat.CHUNK_TYPE_RAW -> {
                    if (totalSz != chunkLength + SparseFormat.CHUNK_HEADER_SIZE) {
                        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse RAW 块长度字段不一致")
                    }
                    if (lastChunkType != LastChunk.RAW) {
                        checksum = 0
                        rawStartSector = flashSector
                        rawSize = 0
                    }
                    var remaining = chunkLength
                    while (remaining > 0) {
                        val piece = minOf(remaining, RAW_PIECE_SIZE)
                        val sector = flashSector
                        val base = source.consumed
                        val pieceLength = piece
                        client.fesDownStream(
                            addr = sector,
                            dataType = Efex.DataType.FLASH,
                            totalLength = pieceLength,
                            onProgress = { onWritten(base + it) },
                            isCancelled = isCancelled,
                        ) { buffer, count ->
                            source.readFully(buffer, 0, count)
                            checksum = SparseFormat.addSum(buffer, 0, count, checksum)
                        }
                        rawSize += pieceLength
                        written += pieceLength
                        flashSector = checkedSector(info, sector.toLong() + pieceLength / SECTOR_SIZE, "结束扇区").toInt()
                        remaining -= pieceLength
                    }
                    lastChunkType = LastChunk.RAW
                }

                SparseFormat.CHUNK_TYPE_FILL -> {
                    if (totalSz != SparseFormat.CHUNK_HEADER_SIZE + 4L) {
                        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse FILL 块长度字段不一致")
                    }
                    val valueBytes = ByteArray(4)
                    source.readFully(valueBytes, 0, 4)
                    val fillValue = u32(valueBytes, 0)
                    if (chunkLength == 0L) {
                        lastChunkType = LastChunk.FILL
                        continue
                    }
                    if (chunkLength % SECTOR_SIZE != 0L) {
                        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse FILL 块长度不是扇区对齐的")
                    }
                    for (i in fillBuffer.indices step 4) put32(fillBuffer, i, fillValue)
                    log.debug("FILL 块 @扇区 $flashSector，$chunkLength 字节，填充值 0x${fillValue.toString(16)}")
                    var remaining = chunkLength
                    val full = fillBuffer.size.toLong()
                    val base = source.consumed
                    while (remaining > 0) {
                        val n = minOf(remaining, full).toInt()
                        val sector = flashSector
                        client.fesDown(sector, Efex.DataType.FLASH, fillBuffer, 0, n, onProgress = { onWritten(base) })
                        written += n
                        flashSector = checkedSector(info, sector.toLong() + n / SECTOR_SIZE, "结束扇区").toInt()
                        remaining -= n
                    }
                    lastChunkType = LastChunk.FILL
                }

                SparseFormat.CHUNK_TYPE_DONT_CARE -> {
                    if (totalSz != SparseFormat.CHUNK_HEADER_SIZE.toLong()) {
                        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse DONT_CARE 块长度字段不一致")
                    }
                    log.debug("DONT_CARE 块 @扇区 $flashSector，$chunkLength 字节")
                    flashSector = checkedSector(info, flashSector.toLong() + chunkLength / SECTOR_SIZE, "结束扇区").toInt()
                    lastChunkType = LastChunk.DONT_CARE
                }

                SparseFormat.CHUNK_TYPE_CRC32 -> {
                    if (totalSz != SparseFormat.CHUNK_HEADER_SIZE + 4L || chunkSz != 0L) {
                        throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse CRC32 块长度字段不一致")
                    }
                    // 参考实现不比对 CRC32 块，只跳过它的 4 字节
                    source.readFully(ByteArray(4), 0, 4)
                    lastChunkType = LastChunk.DONT_CARE
                }

                else -> throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "未知的 sparse 块类型: 0x${chunkType.toString(16)}")
            }
        }

        if (chunksSeen != totalChunks) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse 块数不符：头里写 $totalChunks，实际 $chunksSeen")
        }
        if (logicalBlocks != header.totalBlocks) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "sparse 逻辑块数不符：头里写 ${header.totalBlocks}，实际 $logicalBlocks")
        }

        var failures = 0
        if (verify && lastChunkType == LastChunk.RAW && rawSize > 0) {
            log.info("正在校验分区 ${info.partitionName} 的最后一段数据")
            val resp = try {
                client.fesVerifyValue(rawStartSector.toLong(), rawSize)
            } catch (e: EfexException) {
                log.warn("分区 ${info.partitionName} 校验查询失败: ${e.message}")
                null
            }
            when {
                resp == null -> Unit
                !resp.isCrcValid -> {
                    log.warn("分区 ${info.partitionName} 设备校验未通过")
                    failures++
                }
                resp.mediaCrc != checksum -> {
                    log.error(
                        "分区 ${info.partitionName} 校验和不匹配: 本地=0x${checksum.toString(16)} 设备=0x${resp.mediaCrc.toString(16)}",
                    )
                    failures++
                }
                else -> log.success("分区 ${info.partitionName} 校验通过")
            }
        } else if (!verify) {
            log.success("分区 ${info.partitionName} 已烧写（sparse）")
        }
        log.debug("sparse 分区 ${info.partitionName} 下载完成，展开后写入 $written 字节")
        return PartitionDownloader.Outcome(written, failures)
    }

    /** 段间校验：设备没给出有效校验值或与本地不符都视为失败并中止（与参考实现一致） */
    private fun verifyRun(sector: Int, size: Long, localChecksum: Long): Pair<Long, Long> {
        val resp = client.fesVerifyValue(sector.toLong(), size)
        if (!resp.isCrcValid) {
            throw FlashError(FlashErrorKind.VERIFY_FAILED, "设备未返回有效的校验值（扇区 $sector）")
        }
        if (localChecksum != resp.mediaCrc) {
            throw FlashError(
                FlashErrorKind.VERIFY_FAILED,
                "校验和不匹配: 本地=0x${localChecksum.toString(16)} 设备=0x${resp.mediaCrc.toString(16)}（扇区 $sector，$size 字节）",
            )
        }
        log.debug("段校验通过")
        return 0L to 0L
    }

    private fun checkedSector(info: PartitionDownloadInfo, sector: Long, what: String): Int {
        if (sector < 0 || sector > 0xffff_ffffL) {
            throw FlashError(FlashErrorKind.FIRMWARE_FORMAT, "分区 ${info.partitionName} 的${what}超出 FES 扇区范围: $sector")
        }
        return sector.toInt()
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)

    private fun u32(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xff) or
            ((data[offset + 1].toLong() and 0xff) shl 8) or
            ((data[offset + 2].toLong() and 0xff) shl 16) or
            ((data[offset + 3].toLong() and 0xff) shl 24)

    private fun put32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = value.toByte()
        data[offset + 1] = (value shr 8).toByte()
        data[offset + 2] = (value shr 16).toByte()
        data[offset + 3] = (value shr 24).toByte()
    }

    private companion object {
        /** RAW 数据每次 FES 下载的上限 */
        const val RAW_PIECE_SIZE = 256L * 1024
        const val SECTOR_SIZE = SparseFormat.SECTOR_SIZE
    }
}
