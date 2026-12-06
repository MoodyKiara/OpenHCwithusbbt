package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_DISC
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_DLCI_CONTROL
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_DM
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_MCC_MSC
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_MCC_PN
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_SABM
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_UA
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.RFCOMM_UIH
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.rfcommDlci
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * RFCOMM layer over L2CAP (Bluetooth Core Spec, RFCOMM with TS 07.10).
 *
 * Supports multiple concurrent DLCs over a single L2CAP PSM 3 channel (needed for
 * HiCar's Bluetooth control channel + auth sub-channel), per-DLC close without
 * tearing down sibling DLCs, credit-based flow control, and optional inbound DLC
 * admission filtering.
 *
 * Ported from DiPlay Legacy (GPL-3.0) with multi-DLC and credit fixes.
 */
class RfcommLayer(
    private val l2cap: L2capLayer,
    private val channel: L2capLayer.Channel,
    private val initiator: Boolean = true,
) {

    /** An open RFCOMM data link connection to a server channel. */
    data class Dlc(val serverChannel: Int, val dlci: Int)

    sealed class RfcommResult<out T> {
        data class Ok<T>(val value: T) : RfcommResult<T>()
        data class Failed(val reason: String) : RfcommResult<Nothing>()
    }

    companion object {
        private const val TAG = "OpenHC-UsbBtRfcomm"
        private const val HANDSHAKE_TIMEOUT_MS = 5_000L
        private const val MAX_UIH_PAYLOAD = 256
        private const val INITIAL_CREDITS = 7
        private const val CREDIT_REPLENISH_THRESHOLD = 3
    }

    /** dlci -> pending UA latch (for SABM we sent). */
    private val pendingUa = ConcurrentHashMap<Int, CountDownLatch>()
    private val refusedDlcs = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())

    /** dlci -> pending PN response latch. */
    private val pendingPn = ConcurrentHashMap<Int, CountDownLatch>()

    /** dlci -> data handler. */
    private val dataHandlers = ConcurrentHashMap<Int, (ByteArray) -> Unit>()

    /** dlci -> credit-based flow control state. */
    private val dlcFlows = ConcurrentHashMap<Int, DlcFlowControl>()

    /** serverChannel -> active Dlc. */
    val activeDlcs = ConcurrentHashMap<Int, Dlc>()

    /** Optional admission check for inbound SABM on a server channel. Returning false replies DM. */
    @Volatile var acceptInboundDlc: ((serverChannel: Int) -> Boolean)? = null

    /** Callback invoked when an inbound DLC is opened by peer. */
    @Volatile var onDlcOpened: ((Dlc) -> Unit)? = null

    /** Callback invoked when a DLC (or the entire RFCOMM session) closes. */
    @Volatile var onDlcClosed: ((Int) -> Unit)? = null

    @Volatile private var sessionOpen = false
    @Volatile private var closed = false

    init {
        l2cap.onData(channel) { payload -> onRfcommFrame(payload) }
    }

    // ------------------------------------------------------------------
    // Flow control helper.
    // ------------------------------------------------------------------

    private class DlcFlowControl(val dlci: Int, private val sendTopUp: (Int) -> Unit) {
        @Volatile var creditBased = true
        private var rxCredits = INITIAL_CREDITS
        private var txCredits = INITIAL_CREDITS
        private val lock = java.lang.Object()

        fun setTxCredits(c: Int) {
            synchronized(lock) {
                txCredits = c
                lock.notifyAll()
            }
        }

        fun addTxCredits(c: Int) {
            if (c <= 0) return
            synchronized(lock) {
                txCredits += c
                lock.notifyAll()
            }
        }

        fun consumeRxCredit() {
            var topUp = 0
            synchronized(lock) {
                if (creditBased) {
                    rxCredits = maxOf(0, rxCredits - 1)
                    if (rxCredits <= CREDIT_REPLENISH_THRESHOLD) {
                        topUp = INITIAL_CREDITS - rxCredits
                        rxCredits += topUp
                    }
                }
            }
            if (topUp > 0) {
                sendTopUp(topUp)
            }
        }

        fun takeTxCredit(timeoutMs: Long = 1000L): Boolean {
            if (!creditBased) return true
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (txCredits <= 0) {
                    val wait = deadline - System.currentTimeMillis()
                    if (wait <= 0) return false
                    try {
                        lock.wait(wait)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
                txCredits--
                return true
            }
        }

        fun release() {
            synchronized(lock) {
                lock.notifyAll()
            }
        }
    }

    private fun flowFor(dlci: Int): DlcFlowControl = dlcFlows.getOrPut(dlci) {
        DlcFlowControl(dlci) { topUp ->
            sendFrame(dlci, RFCOMM_UIH, data = byteArrayOf(), credits = topUp)
        }
    }

    // ------------------------------------------------------------------
    // Frame encoding.
    // ------------------------------------------------------------------

    /** Address field: EA=1, C/R bit, DLCI (6 bits). */
    private fun addressField(dlci: Int, command: Boolean): Byte =
        (0x01 or (if (command == initiator) 0x02 else 0x00) or (dlci shl 2)).toByte()

    /** Length field: 1 byte (EA=1, <=127) or 2 bytes (EA=0, <=32767). */
    private fun lengthField(len: Int): ByteArray = if (len <= 127) {
        byteArrayOf(((len shl 1) or 0x01).toByte())
    } else {
        byteArrayOf(((len and 0x7F) shl 1).toByte(), (len ushr 7).toByte())
    }

    /**
     * FCS CRC-8 from TS 07.10 section 5.2.3:
     * - For UIH frames, calculated only over Address and Control fields (2 bytes).
     * - For other frames (SABM, UA, DM, DISC), calculated over Address, Control, and Length fields.
     */
    private fun fcs(bytes: ByteArray, len: Int = bytes.size): Byte {
        var crc = 0xFF
        val end = minOf(len, bytes.size)
        for (i in 0 until end) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x01 != 0) (crc ushr 1) xor 0xE0 else crc ushr 1
            }
        }
        return (0xFF - crc).toByte()
    }

    /**
     * Build a complete RFCOMM frame:
     * address | control | length | [credits if UIH with P/F=1] | [data] | fcs
     */
    private fun buildFrame(
        dlci: Int,
        control: Int,
        data: ByteArray = byteArrayOf(),
        credits: Int? = null,
        command: Boolean = true,
        pf: Boolean = false,
    ): ByteArray {
        val addr = addressField(dlci, command = command)
        val hasPf = pf || (credits != null)
        val ctrl = (((if (hasPf) 0x10 else 0x00) or (control and 0xEF)) and 0xFF).toByte()
        val len = lengthField(data.size)
        val header = byteArrayOf(addr, ctrl) + len
        val fcsByte = fcs(header, if ((control and 0xEF) == RFCOMM_UIH) 2 else header.size)
        val creditBytes = if (credits != null) byteArrayOf((credits and 0xFF).toByte()) else byteArrayOf()
        return header + creditBytes + data + fcsByte
    }

    private fun sendFrame(
        dlci: Int,
        control: Int,
        data: ByteArray = byteArrayOf(),
        credits: Int? = null,
        command: Boolean = true,
        pf: Boolean = false,
    ): Boolean {
        if (closed) return false
        return l2cap.send(channel, buildFrame(dlci, control, data, credits = credits, command = command, pf = pf))
    }

    // ------------------------------------------------------------------
    // Session and DLC establishment.
    // ------------------------------------------------------------------

    /**
     * Open the RFCOMM session (SABM/UA on DLCI 0). Idempotent.
     */
    fun openSession(): RfcommResult<Unit> {
        if (sessionOpen) return RfcommResult.Ok(Unit)
        if (closed) return RfcommResult.Failed("RFCOMM closed")
        val latch = CountDownLatch(1)
        refusedDlcs.remove(RFCOMM_DLCI_CONTROL)
        pendingUa[RFCOMM_DLCI_CONTROL] = latch
        try {
            if (!sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_SABM, command = true, pf = true)) {
                return RfcommResult.Failed("failed to send SABM (session)")
            }
            if (!latch.await(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return RfcommResult.Failed("SABM/UA timeout (session)")
            }
            if (closed || RFCOMM_DLCI_CONTROL in refusedDlcs) return RfcommResult.Failed("RFCOMM session refused or closed")
            sessionOpen = true
            UsbBtLog.i(TAG, "RFCOMM session open")
            return RfcommResult.Ok(Unit)
        } finally {
            pendingUa.remove(RFCOMM_DLCI_CONTROL)
        }
    }

    /**
     * Open a DLC to [serverChannel]: PN negotiation, SABM/UA, then MSC.
     * Returns the DLC on success.
     */
    fun openDlc(serverChannel: Int): RfcommResult<Dlc> {
        activeDlcs[serverChannel]?.let { return RfcommResult.Ok(it) }
        val session = openSession()
        if (session is RfcommResult.Failed) return session
        val dlci = rfcommDlci(serverChannel, initiator = initiator)

        // 1) Parameter Negotiation (MCC PN).
        val pnLatch = CountDownLatch(1)
        pendingPn[dlci] = pnLatch
        try {
            val maxFrame = 504
            val pnReq = mccFrame(
                RFCOMM_MCC_PN,
                byteArrayOf(
                    (dlci and 0x3F).toByte(),
                    0xF0.toByte(), // convergence layer = 15 (credit flow control)
                    0x00, 0x00,
                    (maxFrame and 0xFF).toByte(),
                    ((maxFrame ushr 8) and 0xFF).toByte(),
                    0x00,
                    INITIAL_CREDITS.toByte(),
                ),
                command = true,
            )
            if (!sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_UIH, pnReq)) {
                return RfcommResult.Failed("failed to send PN (ch=$serverChannel)")
            }
            if (!pnLatch.await(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                UsbBtLog.w(TAG, "PN timeout (ch=$serverChannel); continuing without negotiation")
            }
        } finally {
            pendingPn.remove(dlci)
        }

        // 2) SABM/UA on the DLC.
        val uaLatch = CountDownLatch(1)
        refusedDlcs.remove(dlci)
        pendingUa[dlci] = uaLatch
        try {
            if (!sendFrame(dlci, RFCOMM_SABM, command = true, pf = true)) {
                return RfcommResult.Failed("failed to send SABM (ch=$serverChannel)")
            }
            if (!uaLatch.await(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return RfcommResult.Failed("SABM/UA timeout (ch=$serverChannel)")
            }
            if (closed || dlci in refusedDlcs) return RfcommResult.Failed("RFCOMM DLC refused or closed (ch=$serverChannel)")
        } finally {
            pendingUa.remove(dlci)
        }

        // 3) Modem Status Command (MSC): signal DTR/RTC ready.
        val msc = mccFrame(
            RFCOMM_MCC_MSC,
            byteArrayOf(
                ((dlci shl 2) or 0x03).toByte(),
                0x8D.toByte(),
            ),
            command = true,
        )
        sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_UIH, msc)

        val dlc = Dlc(serverChannel = serverChannel, dlci = dlci)
        activeDlcs[serverChannel] = dlc
        UsbBtLog.i(TAG, "RFCOMM DLC open: ch=$serverChannel dlci=$dlci")
        return RfcommResult.Ok(dlc)
    }

    private fun mccFrame(type: Int, value: ByteArray, command: Boolean = true): ByteArray {
        val typeByte = (((type and 0x3F) shl 2) or (if (command) 0x02 else 0x00) or 0x01).toByte()
        val lenByte = (((value.size shl 1) or 0x01) and 0xFF).toByte()
        return byteArrayOf(typeByte, lenByte) + value
    }

    /** Send [data] on [dlc], fragmenting into UIH frames with credit-based flow control. */
    fun send(dlc: Dlc, data: ByteArray): Boolean {
        if (closed || !activeDlcs.containsKey(dlc.serverChannel)) return false
        val flow = flowFor(dlc.dlci)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + MAX_UIH_PAYLOAD, data.size)
            flow.takeTxCredit()
            if (!sendFrame(dlc.dlci, RFCOMM_UIH, data.copyOfRange(offset, end))) return false
            offset = end
        }
        return true
    }

    /** Register a handler for inbound data on [dlc]. */
    fun onData(dlc: Dlc, handler: (ByteArray) -> Unit) {
        dataHandlers[dlc.dlci] = handler
    }

    /** Close a single [dlc] without tearing down DLCI 0 or sibling DLCs. */
    fun closeDlc(dlc: Dlc) {
        val removed = activeDlcs.remove(dlc.serverChannel, dlc)
        dataHandlers.remove(dlc.dlci)
        dlcFlows.remove(dlc.dlci)?.release()
        if (removed && !closed) {
            runCatching {
                sendFrame(dlc.dlci, RFCOMM_DISC, command = true, pf = true)
            }
        }
    }

    fun close() {
        val closingChannels = activeDlcs.keys.toList()
        if (!closed) {
            runCatching {
                activeDlcs.values.map { it.dlci }.forEach { dlci ->
                    sendFrame(dlci, RFCOMM_DISC, command = true, pf = true)
                }
                sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_DISC, command = true, pf = true)
            }
        }
        closed = true
        sessionOpen = false
        pendingUa.values.forEach { it.countDown() }
        pendingPn.values.forEach { it.countDown() }
        pendingUa.clear()
        pendingPn.clear()
        dataHandlers.clear()
        activeDlcs.clear()
        dlcFlows.values.forEach { it.release() }
        dlcFlows.clear()
        for (ch in closingChannels) {
            onDlcClosed?.invoke(ch)
        }
    }

    // ------------------------------------------------------------------
    // Inbound frame handling.
    // ------------------------------------------------------------------

    fun onRfcommFrame(payload: ByteArray) {
        if (payload.size < 4) return
        val addr = payload[0].toInt() and 0xFF
        if ((addr and 0x01) == 0) return
        val dlci = (addr ushr 2) and 0x3F

        val ctrl = payload[1].toInt() and 0xFF
        val frameType = ctrl and 0xEF
        val pf = (ctrl and 0x10) != 0

        var at = 2
        val len0 = payload[at].toInt() and 0xFF
        at += 1
        var length = len0 ushr 1
        if ((len0 and 0x01) == 0) {
            if (at >= payload.size) return
            length = length or ((payload[at].toInt() and 0xFF) shl 7)
            at += 1
        }

        val headerLen = at
        val remaining = payload.size - headerLen - 1
        if (remaining < length) {
            UsbBtLog.w(TAG, "truncated RFCOMM frame (dlci=$dlci expected=$length remaining=$remaining)")
            return
        }

        val expectedFcs = fcs(payload, if (frameType == RFCOMM_UIH) 2 else headerLen)
        val actualFcs = payload[payload.size - 1]
        if (expectedFcs != actualFcs) {
            UsbBtLog.w(TAG, "RFCOMM FCS mismatch (dlci=$dlci expected=0x%02X actual=0x%02X)".format(expectedFcs, actualFcs))
            return
        }

        var credits: Int? = null
        if (remaining == length + 1 && frameType == RFCOMM_UIH && pf && dlci != 0) {
            credits = payload[at].toInt() and 0xFF
            at += 1
        }

        val data = payload.copyOfRange(at, at + length)
        when (frameType) {
            RFCOMM_UA -> {
                pendingUa[dlci]?.countDown()
                if (dlci != RFCOMM_DLCI_CONTROL) UsbBtLog.i(TAG, "UA received (dlci=$dlci)")
            }
            RFCOMM_DM -> {
                UsbBtLog.w(TAG, "DM received (dlci=$dlci); peer refused")
                refusedDlcs.add(dlci)
                pendingUa[dlci]?.countDown()
            }
            RFCOMM_DISC -> {
                UsbBtLog.i(TAG, "DISC received (dlci=$dlci); answering UA")
                sendFrame(dlci, RFCOMM_UA, command = false, pf = true)
                if (dlci == RFCOMM_DLCI_CONTROL) {
                    sessionOpen = false
                    close()
                } else {
                    val serverChannel = dlci ushr 1
                    activeDlcs.remove(serverChannel)
                    dataHandlers.remove(dlci)
                    dlcFlows.remove(dlci)?.release()
                    onDlcClosed?.invoke(serverChannel)
                }
            }
            RFCOMM_SABM -> {
                if (dlci == RFCOMM_DLCI_CONTROL) {
                    sendFrame(dlci, RFCOMM_UA, command = false, pf = true)
                    sessionOpen = true
                } else {
                    val serverChannel = dlci ushr 1
                    if (acceptInboundDlc?.invoke(serverChannel) == false) {
                        UsbBtLog.w(TAG, "Rejecting inbound RFCOMM DLC on unregistered ch=$serverChannel")
                        sendFrame(dlci, RFCOMM_DM, command = false, pf = true)
                        return
                    }
                    sendFrame(dlci, RFCOMM_UA, command = false, pf = true)
                    val dlc = Dlc(serverChannel, dlci)
                    activeDlcs[serverChannel] = dlc
                    UsbBtLog.i(TAG, "Inbound RFCOMM DLC opened: ch=$serverChannel dlci=$dlci")
                    onDlcOpened?.invoke(dlc)
                }
            }
            RFCOMM_UIH -> {
                if (dlci == RFCOMM_DLCI_CONTROL) {
                    onMcc(data)
                } else {
                    val flow = flowFor(dlci)
                    if (credits != null && credits > 0) {
                        flow.addTxCredits(credits)
                    }
                    if (data.isNotEmpty()) {
                        dataHandlers[dlci]?.let { handler ->
                            runCatching { handler(data) }
                                .onFailure { UsbBtLog.w(TAG, "RFCOMM data handler failed", it) }
                        }
                        flow.consumeRxCredit()
                    }
                }
            }
            else -> UsbBtLog.w(TAG, "unhandled RFCOMM frameType 0x${frameType.toString(16)}")
        }
    }

    private fun onMcc(data: ByteArray) {
        if (data.size < 2) return
        val typeByte = data[0].toInt() and 0xFF
        val type = (typeByte ushr 2) and 0x3F
        val command = (typeByte and 0x02) != 0
        val len = (data[1].toInt() and 0xFF) ushr 1
        if (2 + len > data.size) return
        val value = data.copyOfRange(2, 2 + len)
        when (type) {
            RFCOMM_MCC_PN -> {
                if (value.isNotEmpty()) {
                    val dlci = value[0].toInt() and 0x3F
                    val peerConvergence = if (value.size >= 2) (value[1].toInt() and 0xF0) ushr 4 else 0
                    val peerCredits = if (value.size >= 8) value[7].toInt() and 0xFF else INITIAL_CREDITS
                    if (command) {
                        val peerFrameSize = if (value.size >= 6) {
                            (value[4].toInt() and 0xFF) or ((value[5].toInt() and 0xFF) shl 8)
                        } else 504
                        val frameSize = minOf(peerFrameSize, 504)
                        val creditBased = peerConvergence == 15
                        val flow = flowFor(dlci)
                        flow.creditBased = creditBased
                        if (creditBased) flow.setTxCredits(peerCredits)
                        val convergenceResp = if (creditBased) 0xE0.toByte() else 0x00.toByte()
                        val creditsResp = if (creditBased) INITIAL_CREDITS.toByte() else 0x00.toByte()
                        val priority = if (value.size >= 3) (value[2].toInt() and 0x3F).toByte() else 0.toByte()
                        val rspValue = byteArrayOf(
                            (dlci and 0x3F).toByte(),
                            convergenceResp,
                            priority,
                            0x00,
                            (frameSize and 0xFF).toByte(),
                            ((frameSize ushr 8) and 0xFF).toByte(),
                            0x00,
                            creditsResp,
                        )
                        val rsp = mccFrame(RFCOMM_MCC_PN, rspValue, command = false)
                        sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_UIH, rsp)
                    } else {
                        val creditBased = peerConvergence == 14 || peerConvergence == 15
                        val flow = flowFor(dlci)
                        flow.creditBased = creditBased
                        if (creditBased) flow.setTxCredits(peerCredits)
                        pendingPn[dlci]?.countDown()
                    }
                }
            }
            RFCOMM_MCC_MSC -> {
                if (command) {
                    val rsp = mccFrame(RFCOMM_MCC_MSC, value, command = false)
                    sendFrame(RFCOMM_DLCI_CONTROL, RFCOMM_UIH, rsp)
                }
            }
            else -> UsbBtLog.w(TAG, "unhandled RFCOMM MCC type 0x${type.toString(16)} (command=$command)")
        }
    }
}
