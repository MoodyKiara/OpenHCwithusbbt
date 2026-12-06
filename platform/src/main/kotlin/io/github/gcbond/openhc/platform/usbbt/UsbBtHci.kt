package io.github.gcbond.openhc.platform.usbbt

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.ACL_PB_CONTINUING
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.ACL_PB_FIRST_FLUSHABLE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.MAX_EVENT_PACKET_SIZE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_READ_BD_ADDR
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_READ_BUFFER_SIZE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_READ_INQUIRY_RESPONSE_TX_POWER
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_READ_LOCAL_FEATURES
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_READ_LOCAL_VERSION
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_RESET
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_SET_EVENT_MASK
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_AUTHENTICATION_ENABLE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_CLASS_OF_DEVICE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_DEFAULT_LINK_POLICY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_EXTENDED_INQUIRY_RESPONSE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_INQUIRY_MODE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_INQUIRY_SCAN_ACTIVITY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_INQUIRY_SCAN_TYPE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_LOCAL_NAME
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_PAGE_SCAN_ACTIVITY
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_PAGE_SCAN_TYPE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_SCAN_ENABLE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_SIMPLE_PAIRING_MODE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.SCAN_INQUIRY_AND_PAGE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_BT_CONTROL_REQUEST
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_BT_REQ_TYPE_CLASS_INTERFACE_OUT
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_CLASS_WIRELESS_CONTROLLER
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_PROTOCOL_BLUETOOTH
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.USB_SUBCLASS_RF
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeLocalName
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeSetEventMask
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeWriteClassOfDevice
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeWriteDefaultLinkPolicy
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeWriteExtendedInquiryResponse
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeWriteInquiryMode
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeWriteScanActivity
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeWriteScanType
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.parseBdAddr
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.parseBufferSize
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.parseEvent

/**
 * HCI transport for a USB Bluetooth dongle.
 *
 * Ported from DiPlay Legacy (GPL-3.0) with controller-MTU ACL TX fragmentation
 * and OpenHC branding/logging.
 */
class UsbBtHci private constructor(
    val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val btInterface: UsbInterface,
    private val eventEndpoint: UsbEndpoint,
    private val aclInEndpoint: UsbEndpoint,
    private val aclOutEndpoint: UsbEndpoint,
) : AutoCloseable {

    sealed class HciResult<out T> {
        data class Ok<T>(val value: T) : HciResult<T>()
        data class Failed(val reason: String) : HciResult<Nothing>()
    }

    data class InitResult(
        val bdAddr: String?,
        val bufferSize: HciProtocol.BufferSize?,
        val steps: List<String>,
        val advertisingName: String = "",
    )

    companion object {
        private const val TAG = "OpenHC-UsbBtHci"
        private const val DEFAULT_COMMAND_TIMEOUT_MS = 2_000
        private const val DEFAULT_ACL_DATA_LENGTH = 512
        private const val MIN_ACL_DATA_LENGTH = 64

        fun open(usbManager: UsbManager, device: UsbDevice): UsbBtHci? {
            val btInterface = findBluetoothInterface(device)
                ?: run {
                    UsbBtLog.w(TAG, "no Bluetooth interface on vid=0x${device.vendorId.toString(16)}")
                    return null
                }
            val connection = usbManager.openDevice(device)
                ?: run {
                    UsbBtLog.w(TAG, "openDevice failed")
                    return null
                }
            var opened: UsbBtHci? = null
            try {
                if (!connection.claimInterface(btInterface, true)) {
                    UsbBtLog.w(TAG, "claimInterface failed for interface ${btInterface.id}")
                    return null
                }
                val endpoints = findEndpoints(btInterface)
                if (endpoints == null) {
                    UsbBtLog.w(TAG, "missing interrupt/bulk endpoints on interface ${btInterface.id}")
                    return null
                }
                UsbBtLog.i(
                    TAG,
                    "HCI opened: interface=${btInterface.id} " +
                        "evtEp=${endpoints.event.address} aclIn=${endpoints.aclIn.address} " +
                        "aclOut=${endpoints.aclOut.address}",
                )
                opened = UsbBtHci(
                    device = device,
                    connection = connection,
                    btInterface = btInterface,
                    eventEndpoint = endpoints.event,
                    aclInEndpoint = endpoints.aclIn,
                    aclOutEndpoint = endpoints.aclOut,
                )
            } catch (t: Throwable) {
                UsbBtLog.w(TAG, "open failed", t)
            } finally {
                if (opened == null) {
                    runCatching { connection.releaseInterface(btInterface) }
                    runCatching { connection.close() }
                }
            }
            return opened
        }

        private data class Endpoints(
            val event: UsbEndpoint,
            val aclIn: UsbEndpoint,
            val aclOut: UsbEndpoint,
        )

        private fun findBluetoothInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == USB_CLASS_WIRELESS_CONTROLLER &&
                    intf.interfaceSubclass == USB_SUBCLASS_RF &&
                    intf.interfaceProtocol == USB_PROTOCOL_BLUETOOTH
                ) {
                    return intf
                }
            }
            return if (device.interfaceCount > 0) device.getInterface(0) else null
        }

        private fun findEndpoints(intf: UsbInterface): Endpoints? {
            var event: UsbEndpoint? = null
            var aclIn: UsbEndpoint? = null
            var aclOut: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                val isIn = ep.direction == UsbConstants.USB_DIR_IN
                when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_INT -> if (isIn && event == null) event = ep
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> {
                        if (isIn && aclIn == null) aclIn = ep
                        if (!isIn && aclOut == null) aclOut = ep
                    }
                    else -> Unit
                }
            }
            val e = event ?: return null
            val inEp = aclIn ?: return null
            val outEp = aclOut ?: return null
            return Endpoints(e, inEp, outEp)
        }
    }

    private val aclOutLock = Any()

    @Volatile
    var aclDataPacketLength: Int = DEFAULT_ACL_DATA_LENGTH
        private set

    private val dispatcher = HciEventDispatcher(
        readEvent = { timeoutMs ->
            val bytes = ByteArray(MAX_EVENT_PACKET_SIZE)
            val read = connection.bulkTransfer(eventEndpoint, bytes, bytes.size, timeoutMs)
            if (read > 0) parseEvent(bytes, read) else null
        },
        writeCommand = { payload, timeoutMs ->
            connection.controlTransfer(
                USB_BT_REQ_TYPE_CLASS_INTERFACE_OUT,
                USB_BT_CONTROL_REQUEST,
                0,
                btInterface.id,
                payload,
                payload.size,
                timeoutMs,
            )
        },
    )

    fun sendCommand(
        opcode: Int,
        params: ByteArray = byteArrayOf(),
        timeoutMs: Int = DEFAULT_COMMAND_TIMEOUT_MS,
    ): HciResult<ByteArray> = dispatcher.sendCommand(opcode, params, timeoutMs).fold(
        onSuccess = { HciResult.Ok(it) },
        onFailure = { HciResult.Failed(it.message ?: it.javaClass.simpleName) },
    )

    fun initialize(
        localName: String = UsbBtIdentity.DEFAULT_NAME,
        firmwareLoader: UsbBtFirmwareLoader? = null,
    ): HciResult<InitResult> {
        val steps = mutableListOf<String>()
        val timings = mutableListOf<UsbBtTiming.StepTiming>()
        fun step(text: String) {
            steps.add(text)
            UsbBtLog.i(TAG, text)
        }

        fun timed(
            name: String,
            policy: UsbBtTiming.RetryPolicy,
            opcode: Int,
            params: ByteArray = byteArrayOf(),
        ): HciResult<ByteArray> {
            val (result, timing) = UsbBtTiming.runTimed<ByteArray>(name, policy) { timeout ->
                when (val r = sendCommand(opcode, params, timeout)) {
                    is HciResult.Ok -> Result.success(r.value)
                    is HciResult.Failed -> Result.failure(RuntimeException(r.reason))
                }
            }
            timings.add(timing)
            step(
                "$name: ${if (timing.success) "OK" else "FAIL"} " +
                    "${timing.durationMs}ms attempts=${timing.attempts}" +
                    (timing.lastError?.let { " (${it.take(80)})" } ?: ""),
            )
            return result.fold(
                onSuccess = { HciResult.Ok(it) },
                onFailure = { HciResult.Failed(timing.lastError ?: "failed") },
            )
        }

        val reset = timed("HCI_Reset", UsbBtTiming.RESET_POLICY, OP_RESET)
        if (reset is HciResult.Failed) {
            val fwResult = firmwareLoader?.loadForDevice(device.vendorId, device.productId)
            if (fwResult is UsbBtFirmwareLoader.LoadResult.Uploaded) {
                step("firmware uploaded (${fwResult.detail}); re-running init")
                return initialize(localName, null)
            }
            val hint = when (fwResult) {
                is UsbBtFirmwareLoader.LoadResult.Failed -> fwResult.reason
                is UsbBtFirmwareLoader.LoadResult.NoFirmware -> "missing firmware asset: ${fwResult.assetName}"
                is UsbBtFirmwareLoader.LoadResult.NoFirmwareNeeded ->
                    "device is ROM-based (no upload required); check USB bus power or connection"
                is UsbBtFirmwareLoader.LoadResult.Skipped -> fwResult.detail
                else -> "no response to HCI_Reset"
            }
            return HciResult.Failed("HCI_Reset failed: ${reset.reason}; $hint")
        }

        val version = timed("Read_Local_Version", UsbBtTiming.READ_POLICY, OP_READ_LOCAL_VERSION)
        when (version) {
            is HciResult.Ok -> step("Local_Version ok (${version.value.size} return bytes)")
            is HciResult.Failed -> step("Local_Version failed (non-fatal): ${version.reason}")
        }
        when (val firmware = firmwareLoader?.loadForDevice(
            device.vendorId,
            device.productId,
            (version as? HciResult.Ok)?.value,
        )) {
            is UsbBtFirmwareLoader.LoadResult.Uploaded -> {
                step("firmware uploaded: ${firmware.detail}")
                val patchedReset = timed("Post_Firmware_Reset", UsbBtTiming.RESET_POLICY, OP_RESET)
                if (patchedReset is HciResult.Failed) {
                    return HciResult.Failed("post-firmware reset: ${patchedReset.reason}")
                }
            }
            is UsbBtFirmwareLoader.LoadResult.Failed -> {
                return HciResult.Failed("firmware setup failed: ${firmware.reason}")
            }
            is UsbBtFirmwareLoader.LoadResult.NoFirmware -> step("no optional firmware asset: ${firmware.assetName}")
            is UsbBtFirmwareLoader.LoadResult.NoFirmwareNeeded -> step(firmware.detail)
            is UsbBtFirmwareLoader.LoadResult.Skipped -> step(firmware.detail)
            null -> Unit
        }

        when (val features = timed("Read_Local_Features", UsbBtTiming.READ_POLICY, OP_READ_LOCAL_FEATURES)) {
            is HciResult.Ok -> step("Local_Features ok (${features.value.size} return bytes)")
            is HciResult.Failed -> step("Local_Features failed (non-fatal): ${features.reason}")
        }

        val bdAddr = when (val addr = timed("Read_BD_ADDR", UsbBtTiming.READ_POLICY, OP_READ_BD_ADDR)) {
            is HciResult.Ok -> parseBdAddr(addr.value)?.also { step("BD_ADDR=$it") }
                ?: run { step("Read_BD_ADDR returned malformed address"); null }
            is HciResult.Failed -> return HciResult.Failed("Read_BD_ADDR failed: ${addr.reason}")
        }

        val bufferSize = when (val bs = timed("Read_Buffer_Size", UsbBtTiming.READ_POLICY, OP_READ_BUFFER_SIZE)) {
            is HciResult.Ok -> parseBufferSize(bs.value)?.also {
                aclDataPacketLength = it.aclDataPacketLength.coerceAtLeast(MIN_ACL_DATA_LENGTH)
                step("Buffer_Size aclLen=${it.aclDataPacketLength} aclPkts=${it.totalNumAclPackets}")
            }
            is HciResult.Failed -> {
                step("Read_Buffer_Size failed (non-fatal): ${bs.reason}")
                null
            }
        }

        timed(
            "Set_Event_Mask",
            UsbBtTiming.WRITE_POLICY,
            OP_SET_EVENT_MASK,
            encodeSetEventMask(),
        )

        val suffix = bdAddr?.takeLast(5)?.replace(":", "") ?: "BT"
        val effectiveName = if (localName == UsbBtIdentity.DEFAULT_NAME) "${UsbBtIdentity.DEFAULT_NAME}-$suffix" else localName
        val name = timed(
            "Write_Local_Name",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_LOCAL_NAME,
            encodeLocalName(effectiveName),
        )
        if (name is HciResult.Failed) {
            step("Write_Local_Name failed (non-fatal): ${name.reason}")
        } else {
            step("Local_Name=$effectiveName ok")
        }

        val ssp = timed(
            "Write_Simple_Pairing_Mode",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_SIMPLE_PAIRING_MODE,
            byteArrayOf(0x01),
        )
        if (ssp is HciResult.Failed) {
            step("Write_Simple_Pairing_Mode failed (non-fatal): ${ssp.reason}")
        }

        val authEnable = timed(
            "Write_Authentication_Enable",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_AUTHENTICATION_ENABLE,
            byteArrayOf(0x00),
        )
        if (authEnable is HciResult.Failed) {
            step("Write_Authentication_Enable failed (non-fatal): ${authEnable.reason}")
        }

        timed(
            "Write_Inquiry_Mode",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_INQUIRY_MODE,
            encodeWriteInquiryMode(2),
        )

        timed(
            "Write_Default_Link_Policy",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_DEFAULT_LINK_POLICY,
            encodeWriteDefaultLinkPolicy(5),
        )

        val btIdentity = UsbBtIdentity(name = effectiveName)
        val cod = timed(
            "Write_Class_Of_Device",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_CLASS_OF_DEVICE,
            encodeWriteClassOfDevice(btIdentity.classOfDevice),
        )
        if (cod is HciResult.Failed) {
            step("Write_Class_Of_Device failed (non-fatal): ${cod.reason}")
        }

        val txPower = when (val pwr = timed("Read_Inquiry_Response_TX_Power", UsbBtTiming.READ_POLICY, OP_READ_INQUIRY_RESPONSE_TX_POWER)) {
            is HciResult.Ok -> if (pwr.value.size >= 2 && pwr.value[0] == 0.toByte()) pwr.value[1].toInt() else null
            is HciResult.Failed -> null
        }

        val eirBytes = btIdentity.extendedInquiryResponse(txPower)
        val eirResult = timed(
            "Write_Extended_Inquiry_Response",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_EXTENDED_INQUIRY_RESPONSE,
            encodeWriteExtendedInquiryResponse(eirBytes),
        )
        if (eirResult is HciResult.Failed) {
            step("Write_Extended_Inquiry_Response failed (non-fatal): ${eirResult.reason}")
        } else {
            step("Extended_Inquiry_Response written (${eirBytes.size} bytes)")
        }

        val inqType = timed(
            "Write_Inquiry_Scan_Type",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_INQUIRY_SCAN_TYPE,
            encodeWriteScanType(true),
        )
        if (inqType is HciResult.Failed) {
            timed(
                "Write_Inquiry_Scan_Type_Standard",
                UsbBtTiming.WRITE_POLICY,
                OP_WRITE_INQUIRY_SCAN_TYPE,
                encodeWriteScanType(false),
            )
        }

        timed(
            "Write_Inquiry_Scan_Activity",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_INQUIRY_SCAN_ACTIVITY,
            encodeWriteScanActivity(0x0400, 0x0100),
        )

        val pageType = timed(
            "Write_Page_Scan_Type",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_PAGE_SCAN_TYPE,
            encodeWriteScanType(true),
        )
        if (pageType is HciResult.Failed) {
            timed(
                "Write_Page_Scan_Type_Standard",
                UsbBtTiming.WRITE_POLICY,
                OP_WRITE_PAGE_SCAN_TYPE,
                encodeWriteScanType(false),
            )
        }

        timed(
            "Write_Page_Scan_Activity",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_PAGE_SCAN_ACTIVITY,
            encodeWriteScanActivity(0x0400, 0x0080),
        )

        val scan = timed(
            "Write_Scan_Enable",
            UsbBtTiming.WRITE_POLICY,
            OP_WRITE_SCAN_ENABLE,
            byteArrayOf(SCAN_INQUIRY_AND_PAGE.toByte()),
        )
        if (scan is HciResult.Failed) {
            return HciResult.Failed("Write_Scan_Enable failed: ${scan.reason}")
        }

        return HciResult.Ok(
            InitResult(
                bdAddr = bdAddr,
                bufferSize = bufferSize,
                steps = steps,
                advertisingName = effectiveName,
            ),
        )
    }

    override fun close() {
        dispatcher.close()
        runCatching { connection.releaseInterface(btInterface) }
        runCatching { connection.close() }
        UsbBtLog.i(TAG, "HCI closed")
    }

    /**
     * Send an L2CAP packet (already framed by [HciProtocol.encodeL2cap]) over
     * the ACL bulk-OUT endpoint, fragmenting into HCI ACL packets no larger than
     * [aclDataPacketLength] so multi-packet PDUs preserve HCI PB flags.
     */
    fun sendAcl(handle: Int, l2capPacket: ByteArray, timeoutMs: Int = 2_000): Boolean {
        val maxFrag = aclDataPacketLength.coerceAtLeast(MIN_ACL_DATA_LENGTH)
        synchronized(aclOutLock) {
            var offset = 0
            while (offset < l2capPacket.size || offset == 0) {
                val end = minOf(offset + maxFrag, l2capPacket.size)
                val chunk = l2capPacket.copyOfRange(offset, end)
                val pbFlag = if (offset == 0) ACL_PB_FIRST_FLUSHABLE else ACL_PB_CONTINUING
                val packet = runCatching { HciProtocol.encodeAcl(handle, chunk, pbFlag) }.getOrElse {
                    UsbBtLog.w(TAG, "ACL encode failed: ${it.message}")
                    return false
                }
                val sent = connection.bulkTransfer(aclOutEndpoint, packet, packet.size, timeoutMs)
                if (sent != packet.size) {
                    UsbBtLog.w(TAG, "ACL bulkTransfer sent $sent/${packet.size} (offset=$offset)")
                    return false
                }
                offset = end
                if (l2capPacket.isEmpty()) break
            }
            return true
        }
    }

    fun pollAcl(timeoutMs: Int = 500): HciProtocol.AclPacket? {
        val buf = ByteArray(2048)
        val read = connection.bulkTransfer(aclInEndpoint, buf, buf.size, timeoutMs)
        if (read <= 0) return null
        return HciProtocol.parseAcl(buf, read)
    }

    fun pollAclPackets(timeoutMs: Int = 100): List<HciProtocol.AclPacket> {
        val buf = ByteArray(2048)
        val read = connection.bulkTransfer(aclInEndpoint, buf, buf.size, timeoutMs)
        if (read <= 0) return emptyList()
        return HciProtocol.parseAclPackets(buf, read)
    }

    fun pollEvent(timeoutMs: Int = 500): HciProtocol.HciEvent? = dispatcher.pollEvent(timeoutMs)
}
