package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class UsbBtIdentityTest {

    @Test
    fun `default EIR advertises OpenHC name and HiCar plus Handsfree 16-bit UUIDs`() {
        val identity = UsbBtIdentity()
        val eir = identity.extendedInquiryResponse(txPowerLevel = 4)

        assertTrue(eir.size <= 240)
        val parsed = parseEirFields(eir)
        val nameBytes = parsed[UsbBtIdentity.EIR_COMPLETE_LOCAL_NAME]
        assertEquals("OpenHC", nameBytes?.toString(Charsets.UTF_8))

        val uuids16 = parsed[UsbBtIdentity.EIR_INCOMPLETE_16_BIT_UUIDS]
        assertArrayEquals(
            byteArrayOf(0x35.toByte(), 0xFE.toByte(), 0x1E.toByte(), 0x11.toByte()),
            uuids16,
        )

        val txPower = parsed[UsbBtIdentity.EIR_TX_POWER_LEVEL]
        assertArrayEquals(byteArrayOf(0x04), txPower)
    }

    @Test
    fun `overlong UTF-8 name is truncated to shortened local name within EIR limit`() {
        val longName = "车载投屏".repeat(80)
        val identity = UsbBtIdentity(
            name = longName,
            deviceId = UsbBtIdentity.DeviceId(vendorIdSource = 1, vendorId = 0x1234, productId = 0x5678, version = 1),
        )
        val eir = identity.extendedInquiryResponse(txPowerLevel = 0)
        assertTrue(eir.size <= 240)

        val parsed = parseEirFields(eir)
        assertTrue(parsed.containsKey(UsbBtIdentity.EIR_SHORTENED_LOCAL_NAME))
        assertTrue(parsed.containsKey(UsbBtIdentity.EIR_DEVICE_ID))
    }

    @Test
    fun `uuid byte order helpers match big and little endian`() {
        val identity = UsbBtIdentity()
        val uuid = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        val big = identity.uuidBigEndian(uuid)
        val little = identity.uuidLittleEndian(uuid)

        assertEquals(16, big.size)
        assertEquals(16, little.size)
        assertArrayEquals(big.reversedArray(), little)
    }

    private fun parseEirFields(eir: ByteArray): Map<Int, ByteArray> {
        val result = linkedMapOf<Int, ByteArray>()
        var offset = 0
        while (offset < eir.size) {
            val len = eir[offset].toInt() and 0xFF
            if (len == 0) break
            val type = eir[offset + 1].toInt() and 0xFF
            val dataLen = len - 1
            result[type] = eir.copyOfRange(offset + 2, offset + 2 + dataLen)
            offset += 1 + len
        }
        return result
    }
}
