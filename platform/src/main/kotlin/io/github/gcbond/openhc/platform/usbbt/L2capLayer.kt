package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.platform.usbbt.HciProtocol.ACL_PB_CONTINUING
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.ACL_PB_FIRST_FLUSHABLE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.ACL_PB_FIRST_NON_FLUSHABLE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CID_SIGNALING
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_CONFIG_REQ
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_CONFIG_RSP
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_CONNECTION_REQ
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_CONNECTION_RSP
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_DISCONNECTION_REQ
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_DISCONNECTION_RSP
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_ECHO_REQ
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_ECHO_RSP
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_INFO_REQ
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CMD_INFO_RSP
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CONN_PENDING
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.L2CAP_CONN_SUCCESS
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeL2cap
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.parseL2cap
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * L2CAP layer over an HCI ACL connection (Bluetooth Core Spec Vol 3, Part A).
 *
 * Supports:
 * - signaling (CID 0x0001): Connection Request/Response, Configuration Request/Response, Disconnection
 * - dynamic CID allocation (0x0040..0xFFFF)
 * - inbound HCI ACL fragment reassembly across PB=0x02/0x00 and PB=0x01 packets
 * - outbound single-L2CAP-PDU emission (with HCI-level ACL fragmentation handled underneath)
 *
 * Ported from DiPlay Legacy (GPL-3.0) with ACL RX reassembly & dynamic SDP server support.
 */
class L2capLayer internal constructor(
    private val aclHandle: Int,
    private val sendAclFrame: (Int, ByteArray) -> Boolean,
    private val aclMtu: Int = 512,
) {
    constructor(
        aclHandle: Int,
        hci: UsbBtHci,
        aclMtu: Int = 512,
    ) : this(
        aclHandle = aclHandle,
        sendAclFrame = { handle, frame -> hci.sendAcl(handle, frame) },
        aclMtu = aclMtu,
    )

    /** An established L2CAP channel. */
    data class Channel(
        /** Our local CID (source). */
        val localCid: Int,
        /** Peer's CID (destination). */
        val remoteCid: Int,
        val psm: Int,
    )

    sealed class L2capResult<out T> {
        data class Ok<T>(val value: T) : L2capResult<T>()
        data class Failed(val reason: String) : L2capResult<Nothing>()
    }

    companion object {
        private const val TAG = "OpenHC-UsbBtL2cap"
        private const val SIGNAL_ID_START = 1
        private const val MIN_DYNAMIC_CID = 0x0040
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val CONFIG_TIMEOUT_MS = 5_000
    }

    private val nextSignalId = AtomicInteger(SIGNAL_ID_START)
    private val nextCid = AtomicInteger(MIN_DYNAMIC_CID)

    /** local CID -> Channel, for established channels. */
    private val channels = ConcurrentHashMap<Int, Channel>()

    /** signal id -> pending connection (for matching responses). */
    private val pendingConnects = ConcurrentHashMap<Int, PendingConnect>()

    private class Configuration {
        @Volatile var localAccepted = false
        @Volatile var peerAccepted = false
        @Volatile var rejected = false
        val done = CountDownLatch(1)
        fun signal() {
            if (rejected || (localAccepted && peerAccepted)) done.countDown()
        }
    }

    private val configurations = ConcurrentHashMap<Int, Configuration>()
    private val configRequests = ConcurrentHashMap<Int, Int>()

    /** Incoming data callbacks per local CID. */
    private val dataHandlers = ConcurrentHashMap<Int, (ByteArray) -> Unit>()

    /** PSM -> Inbound connection factory: (Channel) -> ((ByteArray) -> Unit). */
    private val services = ConcurrentHashMap<Int, (Channel) -> ((ByteArray) -> Unit)>()

    /** Optional callback invoked when an L2CAP channel disconnects or the layer closes. */
    @Volatile
    var onChannelClosed: ((Channel) -> Unit)? = null

    private val rxLock = Any()
    private val rxReassembly = ByteArrayOutputStream()
    private var rxExpectedLength = -1

    fun registerService(psm: Int, serviceFactory: (Channel) -> ((ByteArray) -> Unit)) {
        services[psm] = serviceFactory
    }

    /**
     * Binds an SDP Server to PSM 1 (SDP) using a live [recordsProvider].
     * Each inbound SDP L2CAP channel receives its own [SdpServer] instance so
     * multi-page continuation state is never shared across channels.
     */
    fun registerSdpServer(recordsProvider: () -> List<SdpRecord>) {
        registerService(HciProtocol.L2CAP_PSM_SDP) { channel ->
            val server = SdpServer(recordsProvider)
            val handler: (ByteArray) -> Unit = { req ->
                val rsp = server.handle(req, aclMtu)
                send(channel, rsp)
            }
            handler
        }
    }

    /** Convenience overload for static SDP records. */
    fun registerSdpServer(records: List<SdpRecord>) {
        registerSdpServer { records }
    }

    private data class PendingConnect(
        val psm: Int,
        val localCid: Int,
        @Volatile var remoteCid: Int = -1,
        @Volatile var result: Int = -1,
        val done: CountDownLatch = CountDownLatch(1),
    )

    @Volatile private var closed = false

    private fun nextSignalId(): Int {
        while (true) {
            val cur = nextSignalId.get()
            val next = if (cur >= 255) SIGNAL_ID_START else cur + 1
            if (nextSignalId.compareAndSet(cur, next)) return cur
        }
    }

    private fun allocCid(): Int {
        while (true) {
            val cur = nextCid.get()
            val next = if (cur >= 0xFFFF) MIN_DYNAMIC_CID else cur + 1
            if (nextCid.compareAndSet(cur, next)) return cur
        }
    }

    private fun u16le(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte())

    private fun readU16(data: ByteArray, at: Int): Int? {
        if (at + 1 >= data.size) return null
        return (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
    }

    /**
     * Connect an L2CAP channel to [psm] on the peer. Performs the signaling
     * handshake (Connection Request -> Response, then Configuration).
     */
    fun connect(psm: Int): L2capResult<Channel> {
        if (closed) return L2capResult.Failed("L2CAP layer closed")
        val localCid = allocCid()
        val signalId = nextSignalId()
        val pending = PendingConnect(psm = psm, localCid = localCid)
        pendingConnects[signalId] = pending
        try {
            val req = byteArrayOf(
                L2CAP_CMD_CONNECTION_REQ.toByte(),
                signalId.toByte(),
                0x04, 0x00,
            ) + u16le(psm) + u16le(localCid)
            if (!sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, req))) {
                return L2capResult.Failed("failed to send L2CAP Connection Request (psm=0x${psm.toString(16)})")
            }
            val got = pending.done.await(CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            if (!got) return L2capResult.Failed("L2CAP connect timeout (psm=0x${psm.toString(16)})")
            if (pending.result != L2CAP_CONN_SUCCESS) {
                return L2capResult.Failed(
                    "L2CAP connect rejected: result=0x${pending.result.toString(16)} (psm=0x${psm.toString(16)})",
                )
            }
            val channel = Channel(localCid = localCid, remoteCid = pending.remoteCid, psm = psm)
            channels[localCid] = channel
            if (!exchangeConfig(channel)) {
                disconnect(channel)
                return L2capResult.Failed("L2CAP configuration failed (psm=0x${psm.toString(16)})")
            }
            UsbBtLog.i(
                TAG,
                "L2CAP channel up: psm=0x${psm.toString(16)} localCid=0x${localCid.toString(16)} remoteCid=0x${pending.remoteCid.toString(16)}",
            )
            return L2capResult.Ok(channel)
        } finally {
            pendingConnects.remove(signalId)
        }
    }

    private fun exchangeConfig(channel: Channel): Boolean {
        val state = configurations.getOrPut(channel.localCid) { Configuration() }
        val signalId = nextSignalId()
        configRequests[signalId] = channel.localCid
        val req = byteArrayOf(
            L2CAP_CMD_CONFIG_REQ.toByte(),
            signalId.toByte(),
            0x04, 0x00,
        ) + u16le(channel.remoteCid) + u16le(0)
        try {
            if (!sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, req))) return false
            return state.done.await(CONFIG_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS) &&
                !closed && !state.rejected && state.localAccepted && state.peerAccepted
        } finally {
            configRequests.remove(signalId)
        }
    }

    /**
     * Send [payload] as one L2CAP PDU on [channel]; HCI layer handles ACL packet fragmentation.
     */
    fun send(channel: Channel, payload: ByteArray): Boolean {
        if (closed) return false
        val frame = encodeL2cap(channel.remoteCid, payload)
        return sendAclFrame(aclHandle, frame)
    }

    /** Register a handler for incoming data on [channel]. */
    fun onData(channel: Channel, handler: (ByteArray) -> Unit) {
        dataHandlers[channel.localCid] = handler
    }

    /**
     * Handle one HCI ACL packet from the ACL receive pump, reassembling multi-fragment
     * L2CAP PDUs using PB flags before dispatching.
     */
    fun onAclPacket(packet: HciProtocol.AclPacket) {
        if (closed) return
        val completePdu: ByteArray? = synchronized(rxLock) {
            when (packet.flags) {
                ACL_PB_FIRST_FLUSHABLE, ACL_PB_FIRST_NON_FLUSHABLE -> {
                    rxReassembly.reset()
                    rxExpectedLength = -1
                    if (packet.data.size < 4) {
                        UsbBtLog.w(TAG, "malformed L2CAP start fragment (${packet.data.size} bytes)")
                        return@synchronized null
                    }
                    val l2capLen = (packet.data[0].toInt() and 0xFF) or ((packet.data[1].toInt() and 0xFF) shl 8)
                    val totalNeeded = 4 + l2capLen
                    if (packet.data.size >= totalNeeded) {
                        if (packet.data.size == totalNeeded) packet.data else packet.data.copyOfRange(0, totalNeeded)
                    } else {
                        rxReassembly.write(packet.data, 0, packet.data.size)
                        rxExpectedLength = totalNeeded
                        null
                    }
                }
                ACL_PB_CONTINUING -> {
                    if (rxExpectedLength <= 0) {
                        UsbBtLog.d(TAG, "dropping stray continuing ACL fragment (${packet.data.size} bytes)")
                        return@synchronized null
                    }
                    rxReassembly.write(packet.data, 0, packet.data.size)
                    if (rxReassembly.size() >= rxExpectedLength) {
                        val buf = rxReassembly.toByteArray()
                        val full = if (buf.size == rxExpectedLength) buf else buf.copyOfRange(0, rxExpectedLength)
                        rxReassembly.reset()
                        rxExpectedLength = -1
                        full
                    } else {
                        null
                    }
                }
                else -> {
                    UsbBtLog.w(TAG, "unsupported ACL PB flag=0x${packet.flags.toString(16)}")
                    null
                }
            }
        }
        if (completePdu != null) {
            dispatchL2capPdu(completePdu)
        }
    }

    /**
     * Convenience entry point for a complete/single-packet L2CAP PDU (defaults to PB_FIRST_FLUSHABLE).
     */
    fun onAclData(aclData: ByteArray) {
        onAclPacket(HciProtocol.AclPacket(aclHandle, ACL_PB_FIRST_FLUSHABLE, aclData))
    }

    private fun dispatchL2capPdu(pdu: ByteArray) {
        val packet = parseL2cap(pdu) ?: run {
            UsbBtLog.w(TAG, "malformed L2CAP packet (${pdu.size} bytes)")
            return
        }
        if (packet.cid == L2CAP_CID_SIGNALING) {
            onSignaling(packet.payload)
            return
        }
        val handler = dataHandlers[packet.cid]
        if (handler != null) {
            runCatching { handler(packet.payload) }
                .onFailure { UsbBtLog.w(TAG, "L2CAP data handler failed", it) }
        } else {
            UsbBtLog.w(TAG, "L2CAP data for unknown CID 0x${packet.cid.toString(16)}")
        }
    }

    private fun onSignaling(payload: ByteArray) {
        var at = 0
        while (at + 4 <= payload.size) {
            val code = payload[at].toInt() and 0xFF
            val id = payload[at + 1].toInt() and 0xFF
            val len = readU16(payload, at + 2) ?: return
            if (at + 4 + len > payload.size) {
                UsbBtLog.w(TAG, "truncated L2CAP signaling command")
                return
            }
            val data = payload.copyOfRange(at + 4, at + 4 + len)
            when (code) {
                L2CAP_CMD_CONNECTION_REQ -> onConnectionRequest(id, data)
                L2CAP_CMD_CONNECTION_RSP -> onConnectionResponse(id, data)
                L2CAP_CMD_CONFIG_REQ -> onConfigRequest(id, data)
                L2CAP_CMD_CONFIG_RSP -> onConfigResponse(id, data)
                L2CAP_CMD_DISCONNECTION_REQ -> onDisconnectionRequest(id, data)
                L2CAP_CMD_DISCONNECTION_RSP -> Unit
                L2CAP_CMD_ECHO_REQ -> onEchoRequest(id, data)
                L2CAP_CMD_ECHO_RSP -> Unit
                L2CAP_CMD_INFO_REQ -> onInfoRequest(id, data)
                L2CAP_CMD_INFO_RSP -> Unit
                else -> UsbBtLog.w(TAG, "unhandled L2CAP signaling code 0x${code.toString(16)}")
            }
            at += 4 + len
        }
    }

    private fun onConnectionRequest(id: Int, data: ByteArray) {
        if (data.size < 4) return
        val psm = readU16(data, 0) ?: return
        val scid = readU16(data, 2) ?: return
        val factory = services[psm]
        if (factory == null) {
            val rsp = byteArrayOf(
                L2CAP_CMD_CONNECTION_RSP.toByte(),
                id.toByte(),
                0x08, 0x00,
            ) + u16le(0) + u16le(scid) + u16le(0x0002) + u16le(0)
            sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))
            UsbBtLog.w(TAG, "L2CAP connection request for unsupported PSM 0x${psm.toString(16)} rejected")
            return
        }

        val localCid = allocCid()
        val channel = Channel(localCid = localCid, remoteCid = scid, psm = psm)
        channels[localCid] = channel
        configurations[localCid] = Configuration()
        val handler = factory(channel)
        dataHandlers[localCid] = handler

        val rsp = byteArrayOf(
            L2CAP_CMD_CONNECTION_RSP.toByte(),
            id.toByte(),
            0x08, 0x00,
        ) + u16le(localCid) + u16le(scid) + u16le(L2CAP_CONN_SUCCESS) + u16le(0)
        sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))

        val sigId = nextSignalId()
        configRequests[sigId] = localCid
        val configReq = byteArrayOf(
            L2CAP_CMD_CONFIG_REQ.toByte(),
            sigId.toByte(),
            0x04, 0x00,
        ) + u16le(scid) + u16le(0)
        sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, configReq))
        UsbBtLog.i(
            TAG,
            "L2CAP inbound channel up: psm=0x${psm.toString(16)} localCid=0x${localCid.toString(16)} remoteCid=0x${scid.toString(16)}",
        )
    }

    private fun onConnectionResponse(id: Int, data: ByteArray) {
        if (data.size < 8) return
        val dcid = readU16(data, 0) ?: return
        val scid = readU16(data, 2) ?: return
        val result = readU16(data, 4) ?: return
        val pending = pendingConnects[id] ?: return
        if (pending.localCid != scid) return
        pending.remoteCid = dcid
        pending.result = result
        if (result == L2CAP_CONN_SUCCESS) {
            channels[scid] = Channel(scid, dcid, pending.psm)
            configurations.putIfAbsent(scid, Configuration())
        }
        if (result == L2CAP_CONN_SUCCESS || result != L2CAP_CONN_PENDING) {
            pending.done.countDown()
        }
    }

    private fun onConfigRequest(id: Int, data: ByteArray) {
        if (data.size < 4) return
        val dcid = readU16(data, 0) ?: return
        val channel = channels[dcid] ?: return
        val rsp = byteArrayOf(
            L2CAP_CMD_CONFIG_RSP.toByte(),
            id.toByte(),
            0x06, 0x00,
        ) + u16le(channel.remoteCid) + u16le(0) + u16le(0)
        if (sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))) {
            configurations[dcid]?.let { it.peerAccepted = true; it.signal() }
        }
    }

    private fun onConfigResponse(id: Int, data: ByteArray) {
        if (data.size < 6) return
        val cid = configRequests[id] ?: return
        if (readU16(data, 0) != cid) return
        val state = configurations[cid] ?: return
        if (readU16(data, 2) != 0) return
        when (readU16(data, 4)) {
            0 -> {
                state.localAccepted = true
                configRequests.remove(id)
                state.signal()
            }
            4 -> Unit
            else -> {
                state.rejected = true
                configRequests.remove(id)
                state.signal()
            }
        }
    }

    private fun onDisconnectionRequest(id: Int, data: ByteArray) {
        if (data.size < 4) return
        val dcid = readU16(data, 0) ?: return
        val scid = readU16(data, 2) ?: return
        val rsp = byteArrayOf(
            L2CAP_CMD_DISCONNECTION_RSP.toByte(),
            id.toByte(),
            0x04, 0x00,
        ) + u16le(dcid) + u16le(scid)
        sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))
        val removed = channels.remove(dcid)
        dataHandlers.remove(dcid)
        configurations.remove(dcid)?.done?.countDown()
        if (removed != null) {
            onChannelClosed?.invoke(removed)
        }
        UsbBtLog.i(TAG, "L2CAP channel 0x${dcid.toString(16)} disconnected by peer")
    }

    private fun onEchoRequest(id: Int, data: ByteArray) {
        val rsp = byteArrayOf(
            L2CAP_CMD_ECHO_RSP.toByte(),
            id.toByte(),
        ) + u16le(data.size) + data
        sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))
    }

    private fun onInfoRequest(id: Int, data: ByteArray) {
        if (data.size < 2) return
        val infoType = readU16(data, 0) ?: return
        val rspData = when (infoType) {
            0x0002 -> // Extended Features Mask: basic L2CAP mode (no ERTM/Streaming/FCS)
                u16le(0x0002) + u16le(0x0000) + byteArrayOf(0x00, 0x00, 0x00, 0x00)
            0x0003 -> // Fixed Channels Supported: bit 1 = L2CAP Signaling (CID 0x0001)
                u16le(0x0003) + u16le(0x0000) + byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
            else -> // Not Supported
                u16le(infoType) + u16le(0x0001)
        }
        val rsp = byteArrayOf(
            L2CAP_CMD_INFO_RSP.toByte(),
            id.toByte(),
        ) + u16le(rspData.size) + rspData
        sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, rsp))
    }

    /** Disconnect [channel]. */
    fun disconnect(channel: Channel) {
        val signalId = nextSignalId()
        val req = byteArrayOf(
            L2CAP_CMD_DISCONNECTION_REQ.toByte(),
            signalId.toByte(),
            0x04, 0x00,
        ) + u16le(channel.remoteCid) + u16le(channel.localCid)
        sendAclFrame(aclHandle, encodeL2cap(L2CAP_CID_SIGNALING, req))
        val removed = channels.remove(channel.localCid)
        configurations.remove(channel.localCid)?.done?.countDown()
        dataHandlers.remove(channel.localCid)
        if (removed != null) {
            onChannelClosed?.invoke(removed)
        }
    }

    fun close() {
        closed = true
        val existing = channels.values.toList()
        existing.forEach { ch ->
            runCatching { disconnect(ch) }
        }
        channels.clear()
        dataHandlers.clear()
        pendingConnects.values.forEach { it.done.countDown() }
        pendingConnects.clear()
        configurations.values.forEach { it.done.countDown() }
        configurations.clear()
        configRequests.clear()
        synchronized(rxLock) {
            rxReassembly.reset()
            rxExpectedLength = -1
        }
    }
}
