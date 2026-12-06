package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BluetoothBackendModeTest {

    @Test
    fun `default mode is auto`() {
        assertEquals(BluetoothBackendMode.AUTO, BluetoothBackendMode.DEFAULT)
    }

    @Test
    fun `resolve follows policy for each mode`() {
        assertFalse(BluetoothBackendMode.resolve(BluetoothBackendMode.AUTO, usbDonglePresent = false))
        assertTrue(BluetoothBackendMode.resolve(BluetoothBackendMode.AUTO, usbDonglePresent = true))

        assertFalse(BluetoothBackendMode.resolve(BluetoothBackendMode.SYSTEM, usbDonglePresent = false))
        assertFalse(BluetoothBackendMode.resolve(BluetoothBackendMode.SYSTEM, usbDonglePresent = true))

        assertTrue(BluetoothBackendMode.resolve(BluetoothBackendMode.USB_DONGLE, usbDonglePresent = false))
        assertTrue(BluetoothBackendMode.resolve(BluetoothBackendMode.USB_DONGLE, usbDonglePresent = true))
    }

    @Test
    fun `fromName parses valid entries and falls back to default`() {
        assertEquals(BluetoothBackendMode.SYSTEM, BluetoothBackendMode.fromName("SYSTEM"))
        assertEquals(BluetoothBackendMode.USB_DONGLE, BluetoothBackendMode.fromName("USB_DONGLE"))
        assertEquals(BluetoothBackendMode.DEFAULT, BluetoothBackendMode.fromName("UNKNOWN"))
        assertEquals(BluetoothBackendMode.DEFAULT, BluetoothBackendMode.fromName(null))
    }
}
