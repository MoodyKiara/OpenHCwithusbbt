package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.platform.log.Log

/**
 * 外置 USB 蓝牙日志封装：统一走 [Log] 写进系统日志与 OpenHC 诊断日志文件，
 * 并在无 Android 运行时的 JVM 单元测试里静默兜底。
 */
internal object UsbBtLog {

    fun d(tag: String, message: String) {
        safe { Log.d(normalizeTag(tag), message) }
    }

    fun i(tag: String, message: String) {
        safe { Log.i(normalizeTag(tag), message) }
    }

    fun w(tag: String, message: String, error: Throwable? = null) {
        safe { Log.w(normalizeTag(tag), message, error) }
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        safe { Log.e(normalizeTag(tag), message, error) }
    }

    private fun normalizeTag(tag: String): String =
        if (tag == "OpenHC" || tag.startsWith("OpenHC-")) tag else "OpenHC-$tag"

    private inline fun safe(block: () -> Unit) {
        try {
            block()
        } catch (_: RuntimeException) {
            // 单元测试里未桩化 android.util.Log 时跳过。
        } catch (_: LinkageError) {
            // 同上。
        }
    }
}
