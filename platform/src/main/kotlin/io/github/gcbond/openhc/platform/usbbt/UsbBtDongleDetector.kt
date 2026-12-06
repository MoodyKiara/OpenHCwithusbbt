package io.github.gcbond.openhc.platform.usbbt

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_CLASS_WIRELESS_CONTROLLER
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_PROTOCOL_BLUETOOTH
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_SUBCLASS_RF

/**
 * Detects USB Bluetooth dongles through the Android USB Host API.
 *
 * Explicitly excludes Huawei (0x12D1), Honor (0x339B), and Apple (0x05AC) devices
 * so wired phones are never misclassified as Bluetooth dongles.
 *
 * Ported from DiPlay Legacy (GPL-3.0) and adapted for OpenHC.
 */
class UsbBtDongleDetector(private val appContext: Context) {
    @Volatile private var lastCandidateInfo: String? = null
    @Volatile private var lastEmptyScanInfo: String? = null

    /** A USB device identified as a Bluetooth dongle. */
    data class Dongle(
        val device: UsbDevice,
        val vendorLabel: String,
        val viaClassCode: Boolean,
    )

    sealed class PermissionState {
        data object Granted : PermissionState()
        data object RequestSent : PermissionState()
    }

    companion object {
        private const val TAG = "OpenHC-UsbBtDetector"

        val KNOWN_BT_VENDORS: Map<Int, String> = mapOf(
            0x0a12 to "CSR / Qualcomm",
            0x0a5c to "Broadcom",
            0x0bda to "Realtek",
            0x8087 to "Intel",
            0x0cf3 to "Qualcomm Atheros",
            0x1286 to "Marvell",
            0x2b89 to "UGREEN / Haylou",
            0x2357 to "TP-Link",
            0x0b05 to "ASUS",
            0x7392 to "Edimax",
            0x2001 to "D-Link",
            0x050d to "Belkin",
            0x13d3 to "AzureWave",
            0x17ef to "Lenovo",
            0x413c to "Dell",
            0x03f0 to "HP",
            0x10d6 to "Actions Semiconductor",
            0x10d7 to "UGREEN / Actions Semiconductor",
            0x0489 to "Foxconn",
        )

        fun resolveVendorLabel(vendorId: Int, viaClassCode: Boolean, productId: Int? = null): String {
            val vidHex = "%04x".format(vendorId)
            val vendor = KNOWN_BT_VENDORS[vendorId]
            return if (viaClassCode) {
                vendor?.let { "$it (0x$vidHex)" } ?: "Generic Bluetooth (0x$vidHex)"
            } else {
                val pidHex = productId?.let { ":0x${"%04x".format(it)}" } ?: ""
                vendor?.let { "$it (0x$vidHex$pidHex)" } ?: "Unknown (0x$vidHex$pidHex)"
            }
        }

        fun permissionAction(packageName: String): String =
            "$packageName$PERMISSION_ACTION_SUFFIX"

        private const val PERMISSION_ACTION_SUFFIX = ".USB_BT_PERMISSION"

        const val USB_CLASS_AUDIO = 0x01
        const val USB_CLASS_COMM = 0x02
        const val USB_CLASS_HID = 0x03
        const val USB_CLASS_PHYSICAL = 0x05
        const val USB_CLASS_STILL_IMAGE = 0x06
        const val USB_CLASS_PRINTER = 0x07
        const val USB_CLASS_MASS_STORAGE = 0x08
        const val USB_CLASS_HUB = 0x09
        const val USB_CLASS_CDC_DATA = 0x0A
        const val USB_CLASS_VIDEO = 0x0E

        private const val APPLE_VENDOR_ID = 0x05AC
        private const val HUAWEI_VENDOR_ID = 0x12D1
        private const val HONOR_VENDOR_ID = 0x339B

        val EXCLUDED_PHONE_VENDORS: Set<Int> = setOf(
            APPLE_VENDOR_ID,
            HUAWEI_VENDOR_ID,
            HONOR_VENDOR_ID,
        )

        val NON_BLUETOOTH_DEVICE_CLASSES: Set<Int> = setOf(
            USB_CLASS_AUDIO,
            USB_CLASS_COMM,
            USB_CLASS_HID,
            USB_CLASS_PHYSICAL,
            USB_CLASS_STILL_IMAGE,
            USB_CLASS_PRINTER,
            USB_CLASS_MASS_STORAGE,
            USB_CLASS_HUB,
            USB_CLASS_CDC_DATA,
            USB_CLASS_VIDEO,
        )

        val NON_BLUETOOTH_INTERFACE_CLASSES: Set<Int> = setOf(
            USB_CLASS_VIDEO,
            USB_CLASS_MASS_STORAGE,
            USB_CLASS_HUB,
            USB_CLASS_PRINTER,
            USB_CLASS_STILL_IMAGE,
        )

        val KNOWN_BT_DEVICE_PIDS: Set<Pair<Int, Int>> = setOf(
            // Realtek RTL8761B / RTL8761BUV / RTL8723 / RTL8821 / RTL8822 / RTL8852
            0x2b89 to 0x8771, // UGREEN CM390 (RTL8761B)
            0x2b89 to 0x6275, // UGREEN CM390 (RTL8761BUV)
            0x2357 to 0x0604, // TP-Link UB500
            0x0b05 to 0x190e, // ASUS USB-BT500
            0x7392 to 0xc611, // Edimax BT-8500
            0x0bda to 0x8771, // Realtek generic RTL8761B
            0x0bda to 0x8772,
            0x0bda to 0xb761,
            0x0bda to 0x8761,
            0x0bda to 0xa761,
            0x0bda to 0x8763,
            0x0bda to 0x8821,
            0x0bda to 0xb822,
            0x0bda to 0xc821,
            0x0bda to 0x8852,
            0x0bda to 0x885b,
            0x0bda to 0xb85b,
            0x0bda to 0xa85b,
            // CSR8510 A10
            0x0a12 to 0x0001,
            // Broadcom BCM20702
            0x0a5c to 0x21e8,
            0x0a5c to 0x21ec,
            0x0a5c to 0x21e1,
            0x0a5c to 0x21f3,
            // Intel Wireless-AC / AX Bluetooth
            0x8087 to 0x0025,
            0x8087 to 0x0026,
            0x8087 to 0x0029,
            0x8087 to 0x0032,
            0x8087 to 0x0aaa,
            // Actions Semiconductor ATS2851 / UGREEN CM591
            0x10d7 to 0xb012,
            0x10d7 to 0xb011,
            0x10d6 to 0x1101,
            0x10d6 to 0x2851,
            0x2b89 to 0x3599,
        )
    }

    /**
     * Scan [usbManager] for Bluetooth dongles. Never throws; returns an empty
     * list when the device list is unavailable.
     */
    fun findDongles(usbManager: UsbManager): List<Dongle> {
        val devices = runCatching { usbManager.deviceList.values.toList() }
            .getOrElse {
                UsbBtLog.w(TAG, "USB device list unavailable", it)
                return emptyList()
            }
        val found = devices
            .mapNotNull { device ->
                identify(device)?.also {
                    val candidateInfo = "Bluetooth dongle candidate: vid=0x${device.vendorId.toString(16)} " +
                        "pid=0x${device.productId.toString(16)} vendor=${it.vendorLabel} " +
                        "viaClassCode=${it.viaClassCode} hasPermission=${usbManager.hasPermission(device)}"
                    if (candidateInfo != lastCandidateInfo) {
                        lastCandidateInfo = candidateInfo
                        UsbBtLog.i(TAG, candidateInfo)
                    }
                }
            }
            .sortedWith(
                compareByDescending<Dongle> { usbManager.hasPermission(it.device) }
                    .thenByDescending { it.viaClassCode },
            )
        if (found.isEmpty()) {
            val scanInfo = buildString {
                append("USB scan: ${devices.size} device(s), no Bluetooth dongle:")
                devices.take(12).forEach { device ->
                    val ifaces = (0 until device.interfaceCount).mapNotNull { index ->
                        runCatching { device.getInterface(index)?.interfaceClass }.getOrNull()
                    }.joinToString(",") { "0x${it.toString(16)}" }
                    append(" [vid=0x${device.vendorId.toString(16)} pid=0x${device.productId.toString(16)} class=0x${device.deviceClass.toString(16)} ifaces=[$ifaces]]")
                }
            }
            if (scanInfo != lastEmptyScanInfo) {
                lastEmptyScanInfo = scanInfo
                UsbBtLog.d(TAG, scanInfo)
            }
        } else {
            lastEmptyScanInfo = null
        }
        return found
    }

    /**
     * Returns null when [device] is not a Bluetooth dongle.
     */
    fun identify(device: UsbDevice): Dongle? {
        if (device.vendorId in EXCLUDED_PHONE_VENDORS) {
            return null
        }
        val hasBtClass = hasBluetoothClassCode(device)
        if (!hasBtClass && hasNonBluetoothClass(device)) {
            return null
        }
        if (hasBtClass) {
            return Dongle(
                device = device,
                vendorLabel = resolveVendorLabel(device.vendorId, viaClassCode = true),
                viaClassCode = true,
            )
        }
        val vidPid = device.vendorId to device.productId
        if (vidPid in KNOWN_BT_DEVICE_PIDS) {
            return Dongle(
                device = device,
                vendorLabel = resolveVendorLabel(device.vendorId, viaClassCode = false, productId = device.productId),
                viaClassCode = false,
            )
        }
        return null
    }

    private fun hasNonBluetoothClass(device: UsbDevice): Boolean {
        if (device.deviceClass in NON_BLUETOOTH_DEVICE_CLASSES) {
            return true
        }
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass in NON_BLUETOOTH_INTERFACE_CLASSES) {
                return true
            }
        }
        return false
    }

    private fun hasBluetoothClassCode(device: UsbDevice): Boolean {
        if (isBluetoothClass(device.deviceClass, device.deviceSubclass, device.deviceProtocol)) {
            return true
        }
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (isBluetoothClass(intf.interfaceClass, intf.interfaceSubclass, intf.interfaceProtocol)) {
                return true
            }
        }
        return false
    }

    private fun isBluetoothClass(classCode: Int, subClass: Int, protocol: Int): Boolean =
        classCode == USB_CLASS_WIRELESS_CONTROLLER &&
            subClass == USB_SUBCLASS_RF &&
            protocol == USB_PROTOCOL_BLUETOOTH

    /**
     * Ensure USB permission for [dongle]. Returns [PermissionState.Granted] when
     * the app can open the device now, [PermissionState.RequestSent] when the
     * user must confirm the system dialog first.
     */
    fun ensurePermission(usbManager: UsbManager, dongle: Dongle): PermissionState {
        if (usbManager.hasPermission(dongle.device)) {
            UsbBtLog.i(TAG, "USB permission already granted for dongle")
            return PermissionState.Granted
        }
        val intent = Intent(permissionAction(appContext.packageName))
            .setPackage(appContext.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(appContext, 0, intent, flags)
        usbManager.requestPermission(dongle.device, pi)
        UsbBtLog.i(TAG, "USB permission requested from system for ${dongle.vendorLabel}")
        return PermissionState.RequestSent
    }
}
