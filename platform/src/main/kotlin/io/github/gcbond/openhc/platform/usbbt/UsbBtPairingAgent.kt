package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_AUTHENTICATION_COMPLETE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_IO_CAPABILITY_REQUEST
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_IO_CAPABILITY_RESPONSE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_LINK_KEY_NOTIFICATION
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_LINK_KEY_REQUEST
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_PIN_CODE_REQUEST
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_SIMPLE_PAIRING_COMPLETE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_USER_CONFIRMATION_REQUEST
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.IO_CAP_DISPLAY_YES_NO
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.IO_CAP_NO_INPUT_NO_OUTPUT
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_IO_CAPABILITY_REQUEST_REPLY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_LINK_KEY_REQUEST_NEGATIVE_REPLY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_LINK_KEY_REQUEST_REPLY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_PIN_CODE_REQUEST_NEGATIVE_REPLY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_USER_CONFIRMATION_REQUEST_REPLY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeLinkKeyNegativeReply
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeLinkKeyReply
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodePinCodeNegativeReply
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Secure Simple Pairing agent for the USB Bluetooth dongle.
 *
 * Two modes, selected by [uiCallback]:
 * - null (default): "Just Works" — IO capability NoInputNoOutput (0x03), authReq 0x04
 *   (General Bonding, no MITM), auto-confirmed so Huawei phones pair cleanly.
 * - non-null: Numeric Comparison — IO capability DisplayYesNo (0x01), authReq 0x05;
 *   the 6-digit number from User_Confirmation_Request is delivered to [PairingUiCallback].
 *
 * Ported from DiPlay Legacy (GPL-3.0) with decoupled storage/command lambdas for JVM tests.
 */
class UsbBtPairingAgent internal constructor(
    private val sendCommand: (opcode: Int, params: ByteArray) -> UsbBtHci.HciResult<ByteArray>,
    private val storeLinkKey: (bdAddr: String, key: ByteArray) -> Unit,
    private val loadLinkKey: (bdAddr: String) -> ByteArray?,
    @Volatile var uiCallback: PairingUiCallback? = null,
) {
    constructor(
        hci: UsbBtHci,
        linkKeys: LinkKeyStore,
        uiCallback: PairingUiCallback? = null,
    ) : this(
        sendCommand = { opcode, params -> hci.sendCommand(opcode, params) },
        storeLinkKey = { addr, key -> linkKeys.store(addr, key) },
        loadLinkKey = { addr -> linkKeys.load(addr) },
        uiCallback = uiCallback,
    )

    companion object {
        private const val TAG = "OpenHC-UsbBtPairing"
        private const val UI_DECISION_TIMEOUT_MS = 30_000L

        /**
         * Extract the 6-digit Numeric Comparison value from a
         * User_Confirmation_Request event: params = BD_ADDR(6) | numeric_value(4 LE).
         */
        fun extractSixDigitNumber(params: ByteArray): Int? {
            if (params.size < 10) return null
            val raw = (params[6].toInt() and 0xFF) or
                ((params[7].toInt() and 0xFF) shl 8) or
                ((params[8].toInt() and 0xFF) shl 16) or
                ((params[9].toInt() and 0xFF) shl 24)
            return ((raw.toLong() and 0xFFFFFFFFL) % 1_000_000).toInt()
        }

        /**
         * Parse Simple_Pairing_Complete (0x36) params: status(1) | BD_ADDR(6 LE).
         */
        internal fun parseSimplePairingComplete(params: ByteArray): Pair<Int, String>? {
            if (params.size < 7) return null
            val status = params[0].toInt() and 0xFF
            val bdAddr = HciProtocol.parseBdAddrBytes(params, 1) ?: return null
            return status to bdAddr
        }
    }

    interface PairingUiCallback {
        fun onNumericComparison(bdAddr: String, sixDigitNumber: Int, confirm: (accepted: Boolean) -> Unit)
    }

    private val running = AtomicBoolean(false)
    private var executor: ExecutorService? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "OpenHC-UsbBtPairing").apply { isDaemon = true }
        }
        UsbBtLog.i(TAG, "pairing agent started")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val stoppingExecutor = executor
        executor = null
        stoppingExecutor?.shutdownNow()
        val stopped = try {
            stoppingExecutor?.awaitTermination(500, TimeUnit.MILLISECONDS) ?: true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        UsbBtLog.i(TAG, "pairing agent stopped workerTerminated=$stopped")
    }

    fun onEvent(event: HciProtocol.HciEvent) {
        if (!running.get()) return
        when (event.code) {
            EVT_IO_CAPABILITY_REQUEST,
            EVT_IO_CAPABILITY_RESPONSE,
            EVT_USER_CONFIRMATION_REQUEST,
            EVT_LINK_KEY_NOTIFICATION,
            EVT_LINK_KEY_REQUEST,
            EVT_PIN_CODE_REQUEST,
            EVT_SIMPLE_PAIRING_COMPLETE,
            EVT_AUTHENTICATION_COMPLETE -> {
                val worker = executor ?: return
                runCatching {
                    worker.execute {
                        runCatching { handleEvent(event) }
                            .onFailure { UsbBtLog.w(TAG, "pairing event handler failed", it) }
                    }
                }.onFailure {
                    if (running.get()) UsbBtLog.w(TAG, "pairing event enqueue failed", it)
                }
            }
        }
    }

    /** Synchronous event handler (exposed internally for deterministic unit tests). */
    internal fun handleEvent(event: HciProtocol.HciEvent) {
        when (event.code) {
            EVT_IO_CAPABILITY_REQUEST -> onIoCapabilityRequest(event)
            EVT_IO_CAPABILITY_RESPONSE -> onIoCapabilityResponse(event)
            EVT_USER_CONFIRMATION_REQUEST -> onUserConfirmationRequest(event)
            EVT_LINK_KEY_NOTIFICATION -> onLinkKeyNotification(event)
            EVT_LINK_KEY_REQUEST -> onLinkKeyRequest(event)
            EVT_PIN_CODE_REQUEST -> onPinCodeRequest(event)
            EVT_SIMPLE_PAIRING_COMPLETE -> onSimplePairingComplete(event)
            EVT_AUTHENTICATION_COMPLETE -> onAuthenticationComplete(event)
            else -> Unit
        }
    }

    private fun bdAddrFrom(event: HciProtocol.HciEvent): String? {
        if (event.params.size < 6) return null
        return (5 downTo 0).joinToString(":") { i ->
            "%02X".format(event.params[i])
        }
    }

    private fun onIoCapabilityRequest(event: HciProtocol.HciEvent) {
        if (event.params.size < 6) return
        val bdAddr = bdAddrFrom(event) ?: return
        val hasUi = uiCallback != null
        val ioCap = if (hasUi) IO_CAP_DISPLAY_YES_NO else IO_CAP_NO_INPUT_NO_OUTPUT
        val authReq = if (hasUi) 0x05 else 0x04 // General Bonding; MITM only when UI confirms
        val reply = event.params.copyOfRange(0, 6) +
            byteArrayOf(ioCap.toByte(), 0x00, authReq.toByte())
        when (val r = sendCommand(OP_IO_CAPABILITY_REQUEST_REPLY, reply)) {
            is UsbBtHci.HciResult.Ok ->
                UsbBtLog.i(TAG, "IO capability replied ($ioCap, authReq=0x%02X) for ${mask(bdAddr)}".format(authReq))
            is UsbBtHci.HciResult.Failed ->
                UsbBtLog.w(TAG, "IO capability reply failed for ${mask(bdAddr)}: ${r.reason}")
        }
    }

    private fun onIoCapabilityResponse(event: HciProtocol.HciEvent) {
        val bdAddr = bdAddrFrom(event) ?: return
        val ioCap = if (event.params.size >= 7) event.params[6].toInt() and 0xFF else -1
        val authReq = if (event.params.size >= 9) event.params[8].toInt() and 0xFF else -1
        UsbBtLog.i(TAG, "Peer IO capability received from ${mask(bdAddr)}: ioCap=$ioCap authReq=$authReq")
    }

    private fun onUserConfirmationRequest(event: HciProtocol.HciEvent) {
        if (event.params.size < 6) return
        val bdAddr = bdAddrFrom(event) ?: return
        val callback = uiCallback
        if (callback == null || event.params.size < 10) {
            autoConfirm(bdAddr, event)
            return
        }
        val sixDigits = extractSixDigitNumber(event.params) ?: run {
            autoConfirm(bdAddr, event)
            return
        }
        val latch = CountDownLatch(1)
        var accepted = true
        var decided = false
        UsbBtLog.i(TAG, "Numeric Comparison for ${mask(bdAddr)}: %06d".format(sixDigits))
        runCatching {
            callback.onNumericComparison(bdAddr, sixDigits) { ok ->
                synchronized(latch) {
                    if (!decided) {
                        decided = true
                        accepted = ok
                        latch.countDown()
                    }
                }
            }
        }.onFailure { UsbBtLog.w(TAG, "pairing UI callback failed; auto-confirming", it) }
        latch.await(UI_DECISION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val addrBytes = event.params.copyOfRange(0, 6)
        val opcode = if (accepted) {
            OP_USER_CONFIRMATION_REQUEST_REPLY
        } else {
            OP_USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY
        }
        when (val r = sendCommand(opcode, addrBytes)) {
            is UsbBtHci.HciResult.Ok ->
                UsbBtLog.i(TAG, "pairing ${if (accepted) "confirmed" else "rejected"} for ${mask(bdAddr)}")
            is UsbBtHci.HciResult.Failed ->
                UsbBtLog.w(TAG, "confirmation reply failed for ${mask(bdAddr)}: ${r.reason}")
        }
    }

    private fun autoConfirm(bdAddr: String, event: HciProtocol.HciEvent) {
        val reply = event.params.copyOfRange(0, 6)
        when (val r = sendCommand(OP_USER_CONFIRMATION_REQUEST_REPLY, reply)) {
            is UsbBtHci.HciResult.Ok ->
                UsbBtLog.i(TAG, "auto-confirmed pairing for ${mask(bdAddr)} (Just Works)")
            is UsbBtHci.HciResult.Failed ->
                UsbBtLog.w(TAG, "auto-confirm failed for ${mask(bdAddr)}: ${r.reason}")
        }
    }

    private fun onLinkKeyNotification(event: HciProtocol.HciEvent) {
        if (event.params.size < 23) {
            UsbBtLog.w(TAG, "malformed Link_Key_Notification (${event.params.size} bytes)")
            return
        }
        val bdAddr = bdAddrFrom(event) ?: return
        val key = event.params.copyOfRange(6, 22)
        storeLinkKey(bdAddr, key)
        UsbBtLog.i(TAG, "Link key stored for ${mask(bdAddr)} (size=${key.size})")
    }

    private fun onLinkKeyRequest(event: HciProtocol.HciEvent) {
        if (event.params.size < 6) return
        val bdAddr = bdAddrFrom(event) ?: return
        val rawAddr = event.params.copyOfRange(0, 6)
        val key = loadLinkKey(bdAddr)
        if (key != null && key.size == 16) {
            val reply = encodeLinkKeyReply(rawAddr, key)
            when (val r = sendCommand(OP_LINK_KEY_REQUEST_REPLY, reply)) {
                is UsbBtHci.HciResult.Ok ->
                    UsbBtLog.i(TAG, "replied stored link key for ${mask(bdAddr)}")
                is UsbBtHci.HciResult.Failed ->
                    UsbBtLog.w(TAG, "link key reply failed for ${mask(bdAddr)}: ${r.reason}")
            }
        } else {
            val reply = encodeLinkKeyNegativeReply(rawAddr)
            when (val r = sendCommand(OP_LINK_KEY_REQUEST_NEGATIVE_REPLY, reply)) {
                is UsbBtHci.HciResult.Ok ->
                    UsbBtLog.i(TAG, "replied negative link key for ${mask(bdAddr)} (initiating pairing)")
                is UsbBtHci.HciResult.Failed ->
                    UsbBtLog.w(TAG, "negative link key reply failed for ${mask(bdAddr)}: ${r.reason}")
            }
        }
    }

    private fun onPinCodeRequest(event: HciProtocol.HciEvent) {
        if (event.params.size < 6) return
        val bdAddr = bdAddrFrom(event) ?: return
        val rawAddr = event.params.copyOfRange(0, 6)
        val reply = encodePinCodeNegativeReply(rawAddr)
        when (val r = sendCommand(OP_PIN_CODE_REQUEST_NEGATIVE_REPLY, reply)) {
            is UsbBtHci.HciResult.Ok ->
                UsbBtLog.i(TAG, "replied negative pin code for ${mask(bdAddr)}")
            is UsbBtHci.HciResult.Failed ->
                UsbBtLog.w(TAG, "negative pin code reply failed for ${mask(bdAddr)}: ${r.reason}")
        }
    }

    private fun onSimplePairingComplete(event: HciProtocol.HciEvent) {
        val (status, bdAddr) = parseSimplePairingComplete(event.params) ?: return
        val msg = if (status == 0) "pairing complete with ${mask(bdAddr)}"
        else "pairing FAILED with ${mask(bdAddr)} status=0x${status.toString(16)}"
        UsbBtLog.i(TAG, msg)
    }

    private fun onAuthenticationComplete(event: HciProtocol.HciEvent) {
        if (event.params.size < 3) return
        val status = event.params[0].toInt() and 0xFF
        val handle = (event.params[1].toInt() and 0xFF) or ((event.params[2].toInt() and 0xFF) shl 8)
        val msg = if (status == 0) "authentication complete for handle=0x${handle.toString(16)}"
        else "authentication FAILED for handle=0x${handle.toString(16)} status=0x${status.toString(16)}"
        UsbBtLog.i(TAG, msg)
    }

    private fun mask(addr: String): String =
        if (addr.length == 17) "${addr.substring(0, 2)}:**:**:**:${addr.substring(12)}" else addr
}
