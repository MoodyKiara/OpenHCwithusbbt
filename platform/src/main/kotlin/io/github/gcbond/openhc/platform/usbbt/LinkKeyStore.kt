package io.github.gcbond.openhc.platform.usbbt

import android.content.Context

/**
 * Persistent store for Bluetooth link keys and optional peer names on USB BT dongles.
 *
 * Keys are indexed by peer BD_ADDR ("XX:XX:XX:XX:XX:XX"). Stored as hex in
 * SharedPreferences; never logged.
 *
 * Ported from DiPlay Legacy (GPL-3.0).
 */
class LinkKeyStore(appContext: Context) {

    companion object {
        private const val TAG = "OpenHC-UsbBtKeys"
        private const val PREFS = "openhc_usbbt_linkkeys"
        private const val KEY_PREFIX = "lk_"
        private const val NAME_PREFIX = "name_"
    }

    private val prefs = appContext.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Store the 16-byte link key for [bdAddr]. */
    fun store(bdAddr: String, linkKey: ByteArray) {
        if (linkKey.size != 16) {
            UsbBtLog.w(TAG, "refusing to store malformed link key (${linkKey.size} bytes)")
            return
        }
        val hex = linkKey.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_PREFIX + bdAddr.uppercase(), hex).apply()
        UsbBtLog.i(TAG, "link key stored for ${maskAddress(bdAddr)}")
    }

    /** Load the link key for [bdAddr], or null when absent/malformed. */
    fun load(bdAddr: String): ByteArray? {
        val hex = prefs.getString(KEY_PREFIX + bdAddr.uppercase(), null) ?: return null
        if (hex.length != 32) return null
        return runCatching {
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    /** Forget the link key (and cached name) for [bdAddr]. */
    fun forget(bdAddr: String) {
        val key = bdAddr.uppercase()
        prefs.edit()
            .remove(KEY_PREFIX + key)
            .remove(NAME_PREFIX + key)
            .apply()
    }

    /** Clear all stored link keys and cached peer names. */
    fun clearAll() {
        prefs.edit().clear().apply()
        UsbBtLog.i(TAG, "cleared all USB Bluetooth link keys")
    }

    /** Store an optional human-readable peer name for [bdAddr]. */
    fun storePeerName(bdAddr: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        prefs.edit().putString(NAME_PREFIX + bdAddr.uppercase(), trimmed).apply()
    }

    /** Load cached peer name for [bdAddr], or null if unknown. */
    fun loadPeerName(bdAddr: String): String? =
        prefs.getString(NAME_PREFIX + bdAddr.uppercase(), null)?.takeIf { it.isNotBlank() }

    /** All stored peer addresses. */
    fun peers(): Set<String> = prefs.all.keys
        .filter { it.startsWith(KEY_PREFIX) }
        .map { it.removePrefix(KEY_PREFIX) }
        .toSet()

    private fun maskAddress(addr: String): String {
        val up = addr.trim().uppercase()
        return if (up.length == 17) "${up.substring(0, 2)}:**:**:**:${up.substring(12)}" else up
    }
}
