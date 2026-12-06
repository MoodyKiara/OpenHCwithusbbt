package io.github.gcbond.openhc.settings

/**
 * 无线投屏使用的蓝牙后端（设置页三张卡片）。默认 [AUTO]：检测到外置 USB 蓝牙适配器时优先用外置适配器，
 * 否则使用车机自带系统蓝牙。
 */
enum class BluetoothBackendMode {
    /** 自动：检测到外置 USB 蓝牙就用外置 USB 蓝牙，否则用系统自带蓝牙。 */
    AUTO,

    /** 只用系统蓝牙：忽略外置 USB 蓝牙适配器，始终走车机自带蓝牙。 */
    SYSTEM,

    /** 强制外置 USB 蓝牙：无线连接和主动回连始终走外置 USB 蓝牙适配器。 */
    USB_DONGLE,
    ;

    companion object {
        val DEFAULT = AUTO

        /** 当前是否应该走外置 USB 蓝牙。 */
        fun resolve(mode: BluetoothBackendMode, usbDonglePresent: Boolean): Boolean = when (mode) {
            AUTO -> usbDonglePresent
            SYSTEM -> false
            USB_DONGLE -> true
        }

        fun fromName(name: String?): BluetoothBackendMode =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
