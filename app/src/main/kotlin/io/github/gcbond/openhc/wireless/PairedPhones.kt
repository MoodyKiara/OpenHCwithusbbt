package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus

/** 车机蓝牙里已经配对过的一台手机。 */
internal data class PairedPhone(val address: String, val name: String)

/**
 * 车机蓝牙里已经配对的手机清单：设置页「车机主动连接」列出来让车主点。
 *
 * 为什么按「已配对」列：车机主动去连手机走的是手机的蓝牙控制服务（RFCOMM 客户端方向），手机那边一般要求先配对。
 * 车主在车机的蓝牙设置里配过一次，这里就能列出来；没配对过也能在同一个对话框里手填地址。
 */
internal object PairedPhones {

    /**
     * 车机蓝牙里这台手机的名字（按蓝牙地址查已配对设备）。没配对、读不到名字、没权限时返回 null。
     *
     * 给界面显示用：记录里存的是蓝牙地址，直接摆到界面上车主认不出是哪台手机，要用名字。
     */
    @SuppressLint("MissingPermission")
    fun nameOf(context: Context, address: String): String? {
        val wanted = address.trim().uppercase()
        (context.applicationContext as? OpenHcApp)?.usbBt?.peerName(wanted)?.let { return it }
        return try {
            BluetoothStatus.adapter(context)?.bondedDevices?.firstNotNullOfOrNull { device ->
                val same = try {
                    device.address?.uppercase() == wanted
                } catch (e: SecurityException) {
                    false
                }
                if (!same) return@firstNotNullOfOrNull null
                try {
                    device.name?.takeIf { it.isNotBlank() }
                } catch (e: SecurityException) {
                    null
                }
            }
        } catch (e: SecurityException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }

    /** 读已配对设备要「附近的设备」权限（安卓 12 起）；没有权限时返回空清单。 */
    @SuppressLint("MissingPermission")
    fun list(context: Context): List<PairedPhone> {
        val byAddress = LinkedHashMap<String, PairedPhone>()
        (context.applicationContext as? OpenHcApp)?.usbBt?.pairedPeers()?.forEach { (addr, name) ->
            val key = addr.trim().uppercase()
            if (key.isNotEmpty()) {
                byAddress[key] = PairedPhone(key, name?.takeIf { it.isNotBlank() } ?: "外置配对手机 ($key)")
            }
        }
        try {
            val devices: Set<BluetoothDevice> = BluetoothStatus.adapter(context)?.bondedDevices ?: emptySet()
            for (device in devices) {
                val address = try {
                    device.address
                } catch (e: SecurityException) {
                    null
                } ?: continue
                val key = address.uppercase()
                val name = try {
                    device.name
                } catch (e: SecurityException) {
                    null
                }
                if (!byAddress.containsKey(key) || !name.isNullOrBlank()) {
                    byAddress[key] = PairedPhone(key, name?.takeIf { it.isNotBlank() } ?: key)
                }
            }
        } catch (_: SecurityException) {
            // 系统蓝牙无权限时仍保留外置 USB 蓝牙的配对设备。
        } catch (_: RuntimeException) {
            // 同上。
        }
        return byAddress.values.sortedBy { it.name.lowercase() }
    }
}
