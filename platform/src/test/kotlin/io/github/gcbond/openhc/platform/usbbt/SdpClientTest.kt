package io.github.gcbond.openhc.platform.usbbt

import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpClientTest {

    @Test
    fun findsRfcommChannelAcrossSingleAndMultiPageContinuationResponses() {
        val server = SdpServer(
            listOf(
                SdpCodec.rfcommServiceRecord(
                    handle = SdpCodec.HANDLE_BASE,
                    uuid = HciProtocol.HICAR_SERVICE_UUID,
                    rfcommChannel = 7,
                    serviceName = "OpenHC-Control-Channel",
                ),
            ),
        )

        val sentFrames = CopyOnWriteArrayList<ByteArray>()
        lateinit var l2cap: L2capLayer
        var pageSizeMtu = 26 // force multi-page continuation

        l2cap = L2capLayer(
            aclHandle = 0x0040,
            sendAclFrame = { _, frame ->
                sentFrames += frame
                val pkt = HciProtocol.parseL2cap(frame)!!
                if (pkt.cid == HciProtocol.L2CAP_CID_SIGNALING) {
                    handleSignalingAsPeer(l2cap, pkt.payload)
                } else {
                    val sdpRsp = server.handle(pkt.payload, peerMtu = pageSizeMtu)
                    pageSizeMtu = 512
                    l2cap.onAclData(HciProtocol.encodeL2cap(0x0040, sdpRsp))
                }
                true
            },
        )

        val client = SdpClient(l2cap, aclHandle = 0x0040)
        val result = client.findRfcommChannel()
        assertTrue("Expected Ok, got $result", result is SdpClient.SdpResult.Ok)
        assertEquals(7, (result as SdpClient.SdpResult.Ok).value)
        client.close()
    }

    @Test
    fun extractRfcommChannelMatchesUuid16Tag0x19AndRejectsUint16Tag0x09() {
        // Real SDP ProtocolDescriptorList uses UUID16 (0x19 0x00 0x03) + UINT8 channel (0x08 <ch>)
        val validRaw = byteArrayOf(0x35, 0x05, 0x19, 0x00, 0x03, 0x08, 0x0C)
        assertEquals(12, SdpClient.extractRfcommChannel(SdpClient.ParsedResponse(validRaw)))

        // UINT16 (0x09 0x00 0x03) is NOT a UUID16 and must not be matched as RFCOMM
        val bogusRaw = byteArrayOf(0x35, 0x05, 0x09, 0x00, 0x03, 0x08, 0x0C)
        assertNull(SdpClient.extractRfcommChannel(SdpClient.ParsedResponse(bogusRaw)))
    }

    private fun handleSignalingAsPeer(l2cap: L2capLayer, sigPayload: ByteArray) {
        val code = sigPayload[0].toInt() and 0xFF
        val id = sigPayload[1].toInt() and 0xFF
        when (code) {
            HciProtocol.L2CAP_CMD_CONNECTION_REQ -> {
                val scid = (sigPayload[6].toInt() and 0xFF) or ((sigPayload[7].toInt() and 0xFF) shl 8)
                val connRsp = byteArrayOf(
                    HciProtocol.L2CAP_CMD_CONNECTION_RSP.toByte(),
                    id.toByte(),
                    0x08, 0x00,
                    0x50, 0x00, // remoteCid
                    (scid and 0xFF).toByte(), ((scid ushr 8) and 0xFF).toByte(),
                    0x00, 0x00, 0x00, 0x00,
                )
                l2cap.onAclData(HciProtocol.encodeL2cap(HciProtocol.L2CAP_CID_SIGNALING, connRsp))
                val peerCfgReq = byteArrayOf(
                    HciProtocol.L2CAP_CMD_CONFIG_REQ.toByte(),
                    0x22,
                    0x04, 0x00,
                    (scid and 0xFF).toByte(), ((scid ushr 8) and 0xFF).toByte(),
                    0x00, 0x00,
                )
                l2cap.onAclData(HciProtocol.encodeL2cap(HciProtocol.L2CAP_CID_SIGNALING, peerCfgReq))
            }
            HciProtocol.L2CAP_CMD_CONFIG_REQ -> {
                val cfgRsp = byteArrayOf(
                    HciProtocol.L2CAP_CMD_CONFIG_RSP.toByte(),
                    id.toByte(),
                    0x06, 0x00,
                    0x40, 0x00,
                    0x00, 0x00,
                    0x00, 0x00,
                )
                l2cap.onAclData(HciProtocol.encodeL2cap(HciProtocol.L2CAP_CID_SIGNALING, cfgRsp))
            }
        }
    }
}
