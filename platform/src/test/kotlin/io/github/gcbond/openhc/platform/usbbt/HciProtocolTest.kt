package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HciProtocolTest {

    @Test
    fun encodeResetCommand() {
        assertArrayEquals(
            byteArrayOf(0x03, 0x0C, 0x00),
            HciProtocol.encodeCommand(HciProtocol.OP_RESET),
        )
        assertEquals(0x0C03, HciProtocol.OP_RESET)
    }

    @Test
    fun encodeCommandWithParams() {
        assertArrayEquals(
            byteArrayOf(0x1A, 0x0C, 0x01, 0x03),
            HciProtocol.encodeCommand(HciProtocol.OP_WRITE_SCAN_ENABLE, byteArrayOf(0x03)),
        )
    }

    @Test
    fun parseCommandCompleteEvent() {
        val packet = byteArrayOf(0x0E, 0x04, 0x01, 0x03, 0x0C, 0x00)
        val event = HciProtocol.parseEvent(packet, packet.size)!!
        assertEquals(0x0E, event.code)
        val complete = HciProtocol.parseCommandComplete(event)!!
        assertEquals(1, complete.numHciCommandPackets)
        assertEquals(0x0C03, complete.opcode)
        assertArrayEquals(byteArrayOf(0x00), complete.returnParams)
    }

    @Test
    fun parseCommandStatusEvent() {
        val packet = byteArrayOf(0x0F, 0x04, 0x00, 0x01, 0x09, 0x10)
        val event = HciProtocol.parseEvent(packet, packet.size)!!
        val status = HciProtocol.parseCommandStatus(event)!!
        assertEquals(0, status.status)
        assertEquals(0x1009, status.opcode)
    }

    @Test
    fun parseMalformedEventsReturnNull() {
        assertNull(HciProtocol.parseEvent(byteArrayOf(0x0E), 1))
        assertNull(HciProtocol.parseEvent(byteArrayOf(0x02, 0x0E, 0x00), 3))
        assertNull(HciProtocol.parseEvent(byteArrayOf(0x0E, 0x04, 0x01), 3))
        val short = HciProtocol.HciEvent(0x0E, byteArrayOf(0x01, 0x03))
        assertNull(HciProtocol.parseCommandComplete(short))
        val wrong = HciProtocol.HciEvent(0x0D, byteArrayOf(0x01, 0x03, 0x0C, 0x00))
        assertNull(HciProtocol.parseCommandComplete(wrong))
    }

    @Test
    fun parseBdAddr() {
        val ret = byteArrayOf(0x00, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11)
        assertEquals("11:22:33:44:55:66", HciProtocol.parseBdAddr(ret))
        assertNull(HciProtocol.parseBdAddr(byteArrayOf(0x01, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11)))
        assertNull(HciProtocol.parseBdAddr(byteArrayOf(0x00, 0x11)))
    }

    @Test
    fun parseBufferSize() {
        val ret = byteArrayOf(0x00, 0xFD.toByte(), 0x03, 0xFF.toByte(), 0x08, 0x00, 0x01, 0x00)
        val bs = HciProtocol.parseBufferSize(ret)!!
        assertEquals(1021, bs.aclDataPacketLength)
        assertEquals(255, bs.scoDataPacketLength)
        assertEquals(8, bs.totalNumAclPackets)
        assertEquals(1, bs.totalNumScoPackets)
        assertNull(HciProtocol.parseBufferSize(byteArrayOf(0x00, 0x01)))
    }

    @Test
    fun encodeLocalNameIsPaddedTo248() {
        val out = HciProtocol.encodeLocalName("OpenHC")
        assertEquals(248, out.size)
        assertEquals("OpenHC", out.copyOfRange(0, 6).toString(Charsets.UTF_8))
        assertEquals(0.toByte(), out[247])
        val long = HciProtocol.encodeLocalName("x".repeat(300))
        assertEquals(248, long.size)
    }

    @Test
    fun aclEncodeParseRoundTripAndPbFlags() {
        val data = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val startPacket = HciProtocol.encodeAcl(handle = 0x0042, data = data)
        assertArrayEquals(byteArrayOf(0x42, 0x20, 0x04, 0x00, 0x01, 0x02, 0x03, 0x04), startPacket)
        val parsedStart = HciProtocol.parseAcl(startPacket)
        assertEquals(0x0042, parsedStart?.handle)
        assertEquals(HciProtocol.ACL_PB_FIRST_FLUSHABLE, parsedStart?.flags)
        assertArrayEquals(data, parsedStart?.data)

        val contPacket = HciProtocol.encodeAcl(
            handle = 0x0042,
            data = data,
            pbFlag = HciProtocol.ACL_PB_CONTINUING,
        )
        assertArrayEquals(byteArrayOf(0x42, 0x10, 0x04, 0x00, 0x01, 0x02, 0x03, 0x04), contPacket)
        val parsedCont = HciProtocol.parseAcl(contPacket)
        assertEquals(0x0042, parsedCont?.handle)
        assertEquals(HciProtocol.ACL_PB_CONTINUING, parsedCont?.flags)
        assertArrayEquals(data, parsedCont?.data)
    }

    @Test
    fun aclParseRejectsTruncatedAndAcceptsTrailingPadding() {
        assertNull(HciProtocol.parseAcl(byteArrayOf(0x02, 0x01)))
        assertNull(HciProtocol.parseAcl(byteArrayOf(0x42, 0x20, 0x10, 0x00, 0x01, 0x02)))

        val data = byteArrayOf(0x01, 0x02)
        val packet = HciProtocol.encodeAcl(handle = 0x0042, data = data) + byteArrayOf(0x00, 0x00, 0x00)
        val parsed = HciProtocol.parseAcl(packet)
        assertNotNull(parsed)
        assertEquals(0x0042, parsed?.handle)
        assertArrayEquals(data, parsed?.data)
    }

    @Test
    fun aclParseMultiplePackets() {
        val p1 = HciProtocol.encodeAcl(handle = 0x01, data = byteArrayOf(0x0A, 0x0B))
        val p2 = HciProtocol.encodeAcl(handle = 0x02, data = byteArrayOf(0x0C, 0x0D, 0x0E))
        val packets = HciProtocol.parseAclPackets(p1 + p2)
        assertEquals(2, packets.size)
        assertEquals(0x01, packets[0].handle)
        assertArrayEquals(byteArrayOf(0x0A, 0x0B), packets[0].data)
        assertEquals(0x02, packets[1].handle)
        assertArrayEquals(byteArrayOf(0x0C, 0x0D, 0x0E), packets[1].data)
    }

    @Test
    fun l2capEncodeParseRoundTrip() {
        val payload = byteArrayOf(0x0A, 0x0B, 0x0C)
        val frame = HciProtocol.encodeL2cap(cid = 0x0040, payload = payload)
        val parsed = HciProtocol.parseL2cap(frame)
        assertEquals(0x0040, parsed?.cid)
        assertArrayEquals(payload, parsed?.payload)
    }

    @Test
    fun bdAddrEncodeParseRoundTrip() {
        val addr = "A1:B2:C3:D4:E5:F6"
        val wire = HciProtocol.encodeBdAddr(addr)
        assertArrayEquals(
            byteArrayOf(0xF6.toByte(), 0xE5.toByte(), 0xD4.toByte(), 0xC3.toByte(), 0xB2.toByte(), 0xA1.toByte()),
            wire,
        )
        assertEquals(addr, wire?.let { HciProtocol.parseBdAddrBytes(it) })
    }

    @Test
    fun connectionCompleteAndDlciEncoding() {
        val packet = byteArrayOf(
            0x03, 0x0B, 0x00,
            0x42, 0x00,
            0xF6.toByte(), 0xE5.toByte(), 0xD4.toByte(), 0xC3.toByte(), 0xB2.toByte(), 0xA1.toByte(),
            0x01, 0x00,
        )
        val event = HciProtocol.parseEvent(packet)
        val cc = event?.let { HciProtocol.parseConnectionComplete(it) }
        assertEquals(0, cc?.status)
        assertEquals(0x0042, cc?.handle)
        assertEquals("A1:B2:C3:D4:E5:F6", cc?.bdAddr)
        assertEquals(2, HciProtocol.rfcommDlci(1, initiator = true))
        assertEquals(5, HciProtocol.rfcommDlci(2, initiator = false))
        assertEquals(0, HciProtocol.RFCOMM_DLCI_CONTROL)
        assertEquals("0000fe35-0000-1000-8000-00805f9b34fb", HciProtocol.HICAR_SERVICE_UUID.toString())
    }
}
