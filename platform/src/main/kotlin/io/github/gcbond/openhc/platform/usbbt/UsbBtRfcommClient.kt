package io.github.gcbond.openhc.platform.usbbt

import android.os.SystemClock
import io.github.gcbond.openhc.platform.bluetooth.RfcommClient
import io.github.gcbond.openhc.platform.bluetooth.RfcommEndpoint
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

/**
 * 基于外置 USB 蓝牙的 RFCOMM 客户端，用于车机主动回连手机（控制通道 + 认证子通道）。
 * 生命周期、异步排队写和回调顺序与 [RfcommClient] 保持一致。
 */
class UsbBtRfcommClient(
    private val manager: UsbBtManager,
    private val remoteAddress: String,
    private val uuid: UUID,
    private val events: RfcommClient.Events,
    private val threadName: String = "OpenHC-UsbBtClient",
    private val channel: Int? = null,
    private val secure: Boolean = false,
) : RfcommEndpoint {

    private val lock = Any()
    private var started = false
    private var activeDlc: UsbBtManager.OpenDlc? = null
    private var closed = false

    private val writes = LinkedBlockingQueue<Any>()

    @Volatile
    private var lastWriteAt = 0L

    override fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        daemon(threadName) { runConnect() }
    }

    override fun write(bytes: ByteArray) {
        if (isClosed()) return
        writes.add(bytes)
    }

    override fun closeListener() = Unit

    override fun closeConnection() {
        val dlc = synchronized(lock) {
            if (closed) return
            closed = true
            activeDlc
        } ?: return
        writes.add(CLOSE)
        daemon("$threadName-close") {
            sleepQuietly(FLUSH_LIMIT_MS)
            runCatching { dlc.onClose() }
        }
    }

    private fun runConnect() {
        val openDlc = try {
            manager.connectRfcomm(
                remoteAddress = remoteAddress,
                uuid = uuid,
                channel = channel,
                secure = secure,
                onNote = { msg -> if (!isClosed()) events.onNote(msg) },
            )
        } catch (e: IOException) {
            failConnect(e.message ?: "外置 USB 蓝牙连接失败")
            return
        } catch (e: Throwable) {
            failConnect(e.message ?: e.javaClass.simpleName)
            return
        }

        val keep = synchronized(lock) {
            if (!closed) activeDlc = openDlc
            !closed
        }
        if (!keep) {
            runCatching { openDlc.onClose() }
            return
        }

        openDlc.rfcomm.onData(openDlc.dlc) { data ->
            if (!isClosed()) {
                events.onData(data)
            }
        }
        manager.registerDlcCloseListener(openDlc.aclHandle, openDlc.serverChannel) {
            if (!isClosed()) {
                events.onClosed()
            }
        }

        daemon("$threadName-write") { writeLoop(openDlc) }
        if (!isClosed()) {
            events.onNote("外置 USB 蓝牙已连上通道 ${openDlc.serverChannel}")
            events.onConnected()
        }
    }

    private fun writeLoop(openDlc: UsbBtManager.OpenDlc) {
        try {
            while (true) {
                val item = writes.take()
                if (item === CLOSE) break
                val ok = openDlc.rfcomm.send(openDlc.dlc, item as ByteArray)
                if (!ok) {
                    if (!isClosed()) {
                        events.onConnectionError("外置 USB 蓝牙写失败：RFCOMM 发送返回 false")
                    }
                    break
                }
                lastWriteAt = SystemClock.elapsedRealtime()
            }
            val sinceWrite = SystemClock.elapsedRealtime() - lastWriteAt
            if (lastWriteAt != 0L && sinceWrite < LINGER_MS) {
                sleepQuietly(LINGER_MS - sinceWrite)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: RuntimeException) {
            if (!isClosed()) {
                events.onConnectionError("外置 USB 蓝牙写异常：${e.message ?: e.javaClass.simpleName}")
            }
        }
        runCatching { openDlc.onClose() }
    }

    private fun failConnect(message: String) {
        if (!isClosed()) events.onConnectFailed(message)
    }

    private fun isClosed() = synchronized(lock) { closed }

    private companion object {
        val CLOSE = Any()
        const val FLUSH_LIMIT_MS = 1_500L
        const val LINGER_MS = 200L

        fun daemon(name: String, body: () -> Unit) {
            Thread(body, name).apply {
                isDaemon = true
                start()
            }
        }

        fun sleepQuietly(millis: Long) {
            try {
                Thread.sleep(millis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
