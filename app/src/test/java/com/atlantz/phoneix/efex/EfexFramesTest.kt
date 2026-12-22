package com.atlantz.phoneix.efex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 线上帧的逐字节校验（对照 libefex 的 struct 定义） */
class EfexFramesTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun usbRequestFollowsSunxiUsbRequestT() {
        val write = Efex.usbRequest(Efex.AW_USB_WRITE, 0x100)
        assertEquals(Efex.USB_REQUEST_SIZE, write.size)
        // "AWUC" 小端、tag=0、data_length、3 字节保留、cmd_length=data_length 低字节、cmd_package[0]=方向
        assertEquals("41575543" + "00000000" + "00010000" + "000000" + "00" + "12" + "0".repeat(30), hex(write))

        val read = Efex.usbRequest(Efex.AW_USB_READ, 70000)
        assertEquals("41575543" + "00000000" + "70110100" + "000000" + "70" + "11" + "0".repeat(30), hex(read))
    }

    @Test
    fun usbResponseStatusSitsInTheLastByte() {
        val response = ByteArray(Efex.USB_RESPONSE_SIZE)
        FakeEfexDevice.le32(response, 0, Efex.USB_RSP_MAGIC)
        response[12] = 3
        assertEquals(3, Efex.usbResponseStatus(response))
        response[12] = 0
        assertEquals(0, Efex.usbResponseStatus(response))

        response[0] = 0
        try {
            Efex.usbResponseStatus(response)
            fail("expected rejection")
        } catch (e: EfexException) {
            assertEquals(EfexError.INVALID_RESPONSE, e.error)
        }
        try {
            Efex.usbResponseStatus(response.copyOf(12))
            fail("expected rejection")
        } catch (e: EfexException) {
            assertEquals(EfexError.INVALID_RESPONSE, e.error)
        }
    }

    @Test
    fun efexRequestIsCmdTagAddressLengthFlags() {
        val request = Efex.efexRequest(Efex.CMD_FEL_WRITE, 0x2000_0000L, 4096)
        assertEquals(Efex.EFEX_REQUEST_SIZE, request.size)
        assertEquals("0101" + "0000" + "00000020" + "00100000" + "00000000", hex(request))
        // 0x0103 → 03 01，0x47000 → 00 70 04 00，0x80000 → 00 00 08 00
        assertEquals("0301" + "0000" + "00700400" + "00000800" + "00000000", hex(Efex.efexRequest(Efex.CMD_FEL_READ, 0x47000, 0x80000)))
    }

    @Test
    fun efexStatusIsByteFourOfEight() {
        val status = ByteArray(Efex.EFEX_STATUS_SIZE)
        status[4] = 2
        assertEquals(2, Efex.efexStatus(status))
        try {
            Efex.efexStatus(ByteArray(7))
            fail("expected rejection")
        } catch (e: EfexException) {
            assertEquals(EfexError.INVALID_RESPONSE, e.error)
        }
    }

    @Test
    fun fesFramesCarryACommandHeaderAndEndWithAwuc() {
        val trans = Efex.fesTrans(0x20, 0x10000, Efex.DataType.FLASH or Efex.DataType.TRANS_FINISH_TAG)
        // flags = FLASH(0x8000) | FINISH(0x10000) = 0x18000 → 00 80 01 00
        assertEquals("20000000" + "00000100" + "00800100", hex(trans))
        val header = Efex.fesXfer(Efex.CMD_FES_DOWN, trans)
        assertEquals(Efex.FES_XFER_SIZE, header.size)
        assertEquals("0602" + "0000" + hex(trans) + "41575543", hex(header))

        assertEquals("0f02" + "0000" + "01000000" + "02000000" + "00000000" + "41575543", hex(Efex.fesXfer(Efex.CMD_FES_TOOL_MODE, Efex.fesToolMode(1, 2))))
        assertEquals("3002" + "0000" + "0".repeat(24) + "41575543", hex(Efex.fesXfer(Efex.CMD_FES_QUERY_SECURE)))
        try {
            Efex.fesXfer(Efex.CMD_FES_DOWN, ByteArray(13))
            fail("expected rejection")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun fesPayloadsMatchTheirCStructs() {
        // addr(4) + size(8)
        assertEquals("20000000" + "9a78563412000000", hex(Efex.fesVerifyValue(0x20, 0x12_3456_789aL)))
        // addr=0 / size=0 / tag
        assertEquals("00000000" + "00000000" + "017f0000", hex(Efex.fesVerifyStatus(Efex.DataType.MBR)))
        assertEquals("03000000" + "0000000000000000", hex(Efex.fesFlashType(3)))
    }

    @Test
    fun deviceResponseIsParsedFieldByField() {
        val info = ByteArray(Efex.DEVICE_RESP_SIZE)
        "AWUSBEFE".toByteArray(Charsets.ISO_8859_1).copyInto(info, 0)
        FakeEfexDevice.le32(info, 8, 0x00168800L)
        FakeEfexDevice.le32(info, 12, 0x0100L)
        info[16] = Efex.DeviceMode.FEL.toByte()
        info[18] = 1
        info[19] = 32
        FakeEfexDevice.le32(info, 20, 0x4000_0000L)
        val parsed = Efex.parseDeviceResponse(info)
        assertEquals("AWUSBEFE", parsed.magic)
        assertEquals(0x00168800L, parsed.id)
        assertEquals(0x0100L, parsed.firmware)
        assertEquals(Efex.DeviceMode.FEL, parsed.mode)
        assertEquals(1, parsed.dataFlag)
        assertEquals(32, parsed.dataLength)
        assertEquals(0x4000_0000L, parsed.dataStartAddress)
        try {
            Efex.parseDeviceResponse(info.copyOf(31))
            fail("expected rejection")
        } catch (e: EfexException) {
            assertEquals(EfexError.INVALID_RESPONSE, e.error)
        }
    }

    @Test
    fun verifyResponseFlagMarksValidity() {
        val ok = ByteArray(Efex.VERIFY_RESP_SIZE)
        FakeEfexDevice.le32(ok, 0, Efex.CRC32_VALID_FLAG)
        FakeEfexDevice.le32(ok, 4, 0x1111L)
        FakeEfexDevice.le32(ok, 8, 0x2222L)
        val parsed = Efex.parseVerifyResponse(ok)
        assertTrue(parsed.isCrcValid)
        assertEquals(0x1111L, parsed.fesCrc)
        assertEquals(0x2222L, parsed.mediaCrc)
        assertFalse(Efex.parseVerifyResponse(ByteArray(Efex.VERIFY_RESP_SIZE)).isCrcValid)
        try {
            Efex.parseVerifyResponse(ByteArray(11))
            fail("expected rejection")
        } catch (e: EfexException) {
            assertEquals(EfexError.INVALID_RESPONSE, e.error)
        }
    }

    @Test
    fun errorCodesRoundTrip() {
        assertEquals(EfexError.USB_TIMEOUT, EfexError.fromCode(-14))
        assertEquals(EfexError.OPERATION_FAILED, EfexError.fromCode(-999))
    }
}
