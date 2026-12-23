package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class L2capReassemblyTest {

    @Test
    fun `reassembles multi-fragment L2CAP PDU across start and continuing ACL packets`() {
        val received = CopyOnWriteArrayList<ByteArray>()
        val serverToClient = Executors.newSingleThreadExecutor()
        val clientToServer = Executors.newSingleThreadExecutor()
        lateinit var client: L2capLayer
        lateinit var server: L2capLayer

        server = L2capLayer(
            aclHandle = 0x0040,
            sendAclFrame = { _, frame ->
                serverToClient.execute { client.onAclPacket(HciProtocol.AclPacket(0x0040, HciProtocol.ACL_PB_FIRST_FLUSHABLE, frame)) }
                true
            },
        )
        client = L2capLayer(
            aclHandle = 0x0040,
            sendAclFrame = { _, frame ->
                clientToServer.execute {
                    // Fragment every frame larger than 27 bytes across PB_FIRST + PB_CONTINUING.
                    val chunkSize = 27
                    if (frame.size <= chunkSize) {
                        server.onAclPacket(HciProtocol.AclPacket(0x0040, HciProtocol.ACL_PB_FIRST_FLUSHABLE, frame))
                    } else {
                        var offset = 0
                        var first = true
                        while (offset < frame.size) {
                            val end = minOf(offset + chunkSize, frame.size)
                            val pb = if (first) HciProtocol.ACL_PB_FIRST_FLUSHABLE else HciProtocol.ACL_PB_CONTINUING
                            server.onAclPacket(HciProtocol.AclPacket(0x0040, pb, frame.copyOfRange(offset, end)))
                            first = false
                            offset = end
                        }
                    }
                }
                true
            },
        )

        try {
            server.registerService(0x1001) { _ ->
                { payload -> received.add(payload) }
            }
            val res = client.connect(0x1001)
            assertTrue("Expected L2CAP connect success, got $res", res is L2capLayer.L2capResult.Ok)
            val ch = (res as L2capLayer.L2capResult.Ok).value

            val largePayload = ByteArray(1200) { i -> (i * 7 + 3).toByte() }
            assertTrue(client.send(ch, largePayload))

            val deadline = System.currentTimeMillis() + 2_000L
            while (received.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals(1, received.size)
            assertArrayEquals(largePayload, received[0])
        } finally {
            client.close()
            server.close()
            serverToClient.shutdownNow()
            clientToServer.shutdownNow()
        }
    }

    @Test
    fun `drops stray continuing fragment and accepts subsequent non-flushable start packet`() {
        val sentFrames = mutableListOf<ByteArray>()
        val serverToClient = Executors.newSingleThreadExecutor()
        val clientToServer = Executors.newSingleThreadExecutor()
        lateinit var client: L2capLayer
        lateinit var server: L2capLayer
        val received = CopyOnWriteArrayList<ByteArray>()

        server = L2capLayer(
            aclHandle = 0x0041,
            sendAclFrame = { _, frame ->
                serverToClient.execute { client.onAclData(frame) }
                true
            },
        )
        client = L2capLayer(
            aclHandle = 0x0041,
            sendAclFrame = { _, frame ->
                sentFrames += frame
                clientToServer.execute { server.onAclData(frame) }
                true
            },
        )

        try {
            server.registerService(0x1003) { _ ->
                { payload -> received.add(payload) }
            }
            val ch = (client.connect(0x1003) as L2capLayer.L2capResult.Ok).value
            sentFrames.clear()

            // Stray PB_CONTINUING must be ignored cleanly.
            server.onAclPacket(HciProtocol.AclPacket(0x0041, HciProtocol.ACL_PB_CONTINUING, byteArrayOf(0xAA.toByte(), 0xBB.toByte())))

            // Next valid PDU arriving with PB_FIRST_NON_FLUSHABLE (0x00) in two fragments must reassemble intact.
            val payload = ByteArray(64) { it.toByte() }
            val l2capPdu = HciProtocol.encodeL2cap(ch.remoteCid, payload)
            server.onAclPacket(HciProtocol.AclPacket(0x0041, HciProtocol.ACL_PB_FIRST_NON_FLUSHABLE, l2capPdu.copyOfRange(0, 20)))
            server.onAclPacket(HciProtocol.AclPacket(0x0041, HciProtocol.ACL_PB_CONTINUING, l2capPdu.copyOfRange(20, l2capPdu.size)))

            val deadline = System.currentTimeMillis() + 2_000L
            while (received.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals(1, received.size)
            assertArrayEquals(payload, received[0])

            // Also verify L2capLayer.send emits one single L2CAP PDU (delegating HCI splitting to UsbBtHci).
            val big = ByteArray(900) { 0x5A }
            assertTrue(client.send(ch, big))
            val parsed = HciProtocol.parseL2cap(sentFrames.last())!!
            assertArrayEquals(big, parsed.payload)
        } finally {
            client.close()
            server.close()
            serverToClient.shutdownNow()
            clientToServer.shutdownNow()
        }
    }

    @Test
    fun `responds to L2CAP Echo Request and Information Request signaling commands`() {
        val sent = mutableListOf<ByteArray>()
        val l2cap = L2capLayer(
            aclHandle = 0x0042,
            sendAclFrame = { _, frame ->
                sent += frame
                true
            },
        )
        try {
            // 1. Echo Request (0x08) -> Echo Response (0x09) with identical payload
            val echoPayload = "PING".toByteArray()
            val echoReq = byteArrayOf(
                HciProtocol.L2CAP_CMD_ECHO_REQ.toByte(),
                0x11,
                0x04, 0x00,
            ) + echoPayload
            l2cap.onAclData(HciProtocol.encodeL2cap(HciProtocol.L2CAP_CID_SIGNALING, echoReq))
            val echoRsp = HciProtocol.parseL2cap(sent.last())!!
            assertEquals(HciProtocol.L2CAP_CID_SIGNALING, echoRsp.cid)
            assertArrayEquals(
                byteArrayOf(HciProtocol.L2CAP_CMD_ECHO_RSP.toByte(), 0x11, 0x04, 0x00) + echoPayload,
                echoRsp.payload,
            )

            // 2. Info Request (0x0A) Extended Features Mask (0x0002) -> Success + 4-byte mask
            val infoExtReq = byteArrayOf(
                HciProtocol.L2CAP_CMD_INFO_REQ.toByte(),
                0x12,
                0x02, 0x00,
                0x02, 0x00,
            )
            l2cap.onAclData(HciProtocol.encodeL2cap(HciProtocol.L2CAP_CID_SIGNALING, infoExtReq))
            val infoExtRsp = HciProtocol.parseL2cap(sent.last())!!
            assertArrayEquals(
                byteArrayOf(
                    HciProtocol.L2CAP_CMD_INFO_RSP.toByte(), 0x12, 0x08, 0x00,
                    0x02, 0x00, 0x00, 0x00,
                    0x00, 0x00, 0x00, 0x00,
                ),
                infoExtRsp.payload,
            )

            // 3. Info Request (0x0A) Fixed Channels (0x0003) -> Success + bit 1 (Signaling CID 0x0001)
            val infoFixReq = byteArrayOf(
                HciProtocol.L2CAP_CMD_INFO_REQ.toByte(),
                0x13,
                0x02, 0x00,
                0x03, 0x00,
            )
            l2cap.onAclData(HciProtocol.encodeL2cap(HciProtocol.L2CAP_CID_SIGNALING, infoFixReq))
            val infoFixRsp = HciProtocol.parseL2cap(sent.last())!!
            assertArrayEquals(
                byteArrayOf(
                    HciProtocol.L2CAP_CMD_INFO_RSP.toByte(), 0x13, 0x0C, 0x00,
                    0x03, 0x00, 0x00, 0x00,
                    0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                ),
                infoFixRsp.payload,
            )

            // 4. Info Request (0x0A) unsupported type (0x0001) -> Result 0x0001 (Not Supported)
            val infoUnsupportedReq = byteArrayOf(
                HciProtocol.L2CAP_CMD_INFO_REQ.toByte(),
                0x14,
                0x02, 0x00,
                0x01, 0x00,
            )
            l2cap.onAclData(HciProtocol.encodeL2cap(HciProtocol.L2CAP_CID_SIGNALING, infoUnsupportedReq))
            val infoUnsupportedRsp = HciProtocol.parseL2cap(sent.last())!!
            assertArrayEquals(
                byteArrayOf(
                    HciProtocol.L2CAP_CMD_INFO_RSP.toByte(), 0x14, 0x04, 0x00,
                    0x01, 0x00, 0x01, 0x00,
                ),
                infoUnsupportedRsp.payload,
            )
        } finally {
            l2cap.close()
        }
    }
}
