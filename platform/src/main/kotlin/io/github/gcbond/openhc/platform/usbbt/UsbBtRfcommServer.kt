package io.github.gcbond.openhc.platform.usbbt

import android.os.SystemClock
import io.github.gcbond.openhc.platform.bluetooth.RfcommEndpoint
import io.github.gcbond.openhc.platform.bluetooth.RfcommEvents
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

/**
 * 基于外置 USB 蓝牙的 RFCOMM 服务端，接口与线程语义对齐 [io.github.gcbond.openhc.platform.bluetooth.RfcommServer]：
 * - [start] 在后台线程初始化外置蓝牙并登记 SDP/RFCOMM 监听，成功后回调 [RfcommEvents.onListening]；
 * - 手机连入对应通道后回调 [RfcommEvents.onAccepted]，写操作经排队线程异步发送，读数据直接由 RFCOMM 层投递到 [RfcommEvents.onData]；
 * - [closeListener] 只撤回监听与 SDP 记录，不影响已接受的连接；
 * - [closeConnection] 等待排队中的写发完（最多 [FLUSH_LIMIT_MS]）后再关闭该条 DLC。
 */
class UsbBtRfcommServer(
    private val manager: UsbBtManager,
    private val serviceName: String,
    private val uuid: UUID,
    private val events: RfcommEvents,
    private val threadName: String = "OpenHC-UsbBtRfcomm",
) : RfcommEndpoint {

    private val lock = Any()
    private var started = false
    private var registeredChannel: Int? = null
    private var activeDlc: UsbBtManager.OpenDlc? = null
    private var listenerClosed = false
    private var connectionClosed = false

    private val writes = LinkedBlockingQueue<Any>()

    @Volatile
    private var lastWriteAt = 0L

    override fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        daemon(threadName) { runStart() }
    }

    override fun write(bytes: ByteArray) {
        if (isConnectionClosed()) return
        writes.add(bytes)
    }

    override fun closeListener() {
        val ch = synchronized(lock) {
            if (listenerClosed) return
            listenerClosed = true
            registeredChannel.also { registeredChannel = null }
        }
        ch?.let { manager.unregisterServer(it) }
    }

    override fun closeConnection() {
        val dlc = synchronized(lock) {
            if (connectionClosed) return
            connectionClosed = true
            activeDlc
        } ?: return
        writes.add(CLOSE)
        daemon("$threadName-close") {
            sleepQuietly(FLUSH_LIMIT_MS)
            runCatching { dlc.onClose() }
        }
    }

    private fun runStart() {
        if (!manager.ensureEnabled()) {
            val reason = manager.getStatus().lastError ?: "外置 USB 蓝牙未就绪"
            failListen(reason)
            return
        }
        if (isListenerClosed()) return

        val ch = try {
            manager.registerServer(serviceName, uuid) { openDlc ->
                onDlcAccepted(openDlc)
            }
        } catch (e: IOException) {
            failListen("外置蓝牙开监听失败：${e.message ?: e.javaClass.simpleName}")
            return
        } catch (e: RuntimeException) {
            failListen("外置蓝牙开监听失败：${e.message ?: e.javaClass.simpleName}")
            return
        }

        val keep = synchronized(lock) {
            if (!listenerClosed) registeredChannel = ch
            !listenerClosed
        }
        if (!keep) {
            manager.unregisterServer(ch)
            return
        }
        events.onListening(ch)
    }

    private fun onDlcAccepted(openDlc: UsbBtManager.OpenDlc) {
        val accepted = synchronized(lock) {
            if (connectionClosed || activeDlc != null) {
                false
            } else {
                activeDlc = openDlc
                true
            }
        }
        if (!accepted) {
            runCatching { openDlc.onClose() }
            return
        }
        openDlc.rfcomm.onData(openDlc.dlc) { data ->
            if (!isConnectionClosed()) {
                events.onData(data)
            }
        }
        manager.registerDlcCloseListener(openDlc.aclHandle, openDlc.serverChannel) {
            if (!isConnectionClosed()) {
                events.onClosed()
            }
        }
        daemon("$threadName-write") { writeLoop(openDlc) }
        if (!isConnectionClosed()) {
            events.onAccepted(openDlc.remoteAddress)
        }
    }

    private fun writeLoop(openDlc: UsbBtManager.OpenDlc) {
        try {
            while (true) {
                val item = writes.take()
                if (item === CLOSE) break
                val ok = openDlc.rfcomm.send(openDlc.dlc, item as ByteArray)
                if (!ok) {
                    if (!isConnectionClosed()) {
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
            if (!isConnectionClosed()) {
                events.onConnectionError("外置 USB 蓝牙写异常：${e.message ?: e.javaClass.simpleName}")
            }
        }
        runCatching { openDlc.onClose() }
    }

    private fun failListen(message: String) {
        if (!isListenerClosed()) events.onListenFailed(message)
    }

    private fun isListenerClosed() = synchronized(lock) { listenerClosed }

    private fun isConnectionClosed() = synchronized(lock) { connectionClosed }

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
