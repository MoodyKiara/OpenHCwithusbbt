package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbBtFirmwareTest {

    @Test
    fun parseSingleRecord() {
        val bytes = byteArrayOf(0x2E, 0xFC.toByte(), 0x00)
        val records = UsbBtFirmwareLoader.HcdParser.parse(bytes)!!
        assertEquals(1, records.size)
        assertEquals(0xFC2E, records[0].opcode)
        assertArrayEquals(byteArrayOf(), records[0].payload)
    }

    @Test
    fun parseMultipleRecords() {
        val bytes = byteArrayOf(
            0x2E, 0xFC.toByte(), 0x00,
            0x03, 0x0C, 0x01, 0x05,
            0x1A, 0x0C, 0x02, 0x03, 0x04,
        )
        val records = UsbBtFirmwareLoader.HcdParser.parse(bytes)!!
        assertEquals(3, records.size)
        assertEquals(0xFC2E, records[0].opcode)
        assertEquals(0x0C03, records[1].opcode)
        assertArrayEquals(byteArrayOf(0x05), records[1].payload)
        assertEquals(0x0C1A, records[2].opcode)
        assertArrayEquals(byteArrayOf(0x03, 0x04), records[2].payload)
    }

    @Test
    fun parseTruncatedHeaderAndPayloadReturnNull() {
        assertNull(UsbBtFirmwareLoader.HcdParser.parse(byteArrayOf(0x2E, 0xFC.toByte())))
        assertNull(UsbBtFirmwareLoader.HcdParser.parse(byteArrayOf(0x2E)))
        assertNull(UsbBtFirmwareLoader.HcdParser.parse(byteArrayOf(0x03, 0x0C, 0x04, 0x01, 0x02)))
    }

    @Test
    fun parseEmptyFileGivesEmptyList() {
        val records = UsbBtFirmwareLoader.HcdParser.parse(byteArrayOf())!!
        assertTrue(records.isEmpty())
    }

    @Test
    fun vendorFamilyHintsDoNotTreatEveryUgreenDeviceAsRealtek() {
        assertEquals(UsbBtFirmwareLoader.Companion.ChipFamily.REALTEK, UsbBtFirmwareLoader.detectChipFamily(0x2b89, 0x6275))
        assertEquals(UsbBtFirmwareLoader.Companion.ChipFamily.OTHER, UsbBtFirmwareLoader.detectChipFamily(0x2b89, 0x3599))
        assertEquals(UsbBtFirmwareLoader.Companion.ChipFamily.OTHER, UsbBtFirmwareLoader.detectChipFamily(0x10d7, 0xb012))
    }

    @Test
    fun localOverridesNeverFallBackToAnotherDevice() {
        assertEquals(listOf("usbbt_fw/2b89_6275.bin"), UsbBtFirmwareLoader.getCandidateFirmwareAssets(0x2b89, 0x6275))
        assertEquals(listOf("usbbt_fw/0b05_17cb.hcd"), UsbBtFirmwareLoader.getCandidateFirmwareAssets(0x0b05, 0x17cb))
    }
}
