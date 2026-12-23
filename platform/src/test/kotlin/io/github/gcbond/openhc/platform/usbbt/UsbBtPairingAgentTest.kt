package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbBtPairingAgentTest {

    private fun bdAddrBytesReversed(addr: String): ByteArray = HciProtocol.encodeBdAddr(addr)!!

    @Test
    fun `extractSixDigitNumber parses little-endian uint32 modulo one million`() {
        val rawAddr = bdAddrBytesReversed("11:22:33:44:55:66")
        // 1_234_567 = 0x0012D687 -> LE bytes: 87 D6 12 00 -> % 1_000_000 = 234_567
        val params = rawAddr + byteArrayOf(0x87.toByte(), 0xD6.toByte(), 0x12, 0x00)
        assertEquals(234_567, UsbBtPairingAgent.extractSixDigitNumber(params))
        assertNull(UsbBtPairingAgent.extractSixDigitNumber(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `just works mode replies NoInputNoOutput with authReq 0x04 and auto-confirms`() {
        val commands = mutableListOf<Pair<Int, ByteArray>>()
        val storedKeys = mutableMapOf<String, ByteArray>()

        val agent = UsbBtPairingAgent(
            sendCommand = { opcode, params ->
                commands += opcode to params
                UsbBtHci.HciResult.Ok(byteArrayOf(0x00))
            },
            storeLinkKey = { addr, key -> storedKeys[addr] = key },
            loadLinkKey = { addr -> storedKeys[addr] },
            uiCallback = null,
        )

        val peerAddr = "AA:BB:CC:DD:EE:FF"
        val rawAddr = bdAddrBytesReversed(peerAddr)

        agent.handleEvent(HciProtocol.HciEvent(HciProtocol.EVT_IO_CAPABILITY_REQUEST, rawAddr))
        assertEquals(1, commands.size)
        assertEquals(HciProtocol.OP_IO_CAPABILITY_REQUEST_REPLY, commands[0].first)
        assertArrayEquals(
            rawAddr + byteArrayOf(HciProtocol.IO_CAP_NO_INPUT_NO_OUTPUT.toByte(), 0x00, 0x04),
            commands[0].second,
        )

        agent.handleEvent(
            HciProtocol.HciEvent(
                HciProtocol.EVT_USER_CONFIRMATION_REQUEST,
                rawAddr + byteArrayOf(0x39, 0x30, 0x00, 0x00),
            ),
        )
        assertEquals(2, commands.size)
        assertEquals(HciProtocol.OP_USER_CONFIRMATION_REQUEST_REPLY, commands[1].first)
        assertArrayEquals(rawAddr, commands[1].second)
    }

    @Test
    fun `uiCallback mode uses DisplayYesNo with MITM authReq 0x05 and honors rejection`() {
        val commands = mutableListOf<Pair<Int, ByteArray>>()
        var shownNumber: Int? = null
        var shownAddr: String? = null

        val agent = UsbBtPairingAgent(
            sendCommand = { opcode, params ->
                commands += opcode to params
                UsbBtHci.HciResult.Ok(byteArrayOf(0x00))
            },
            storeLinkKey = { _, _ -> },
            loadLinkKey = { null },
            uiCallback = object : UsbBtPairingAgent.PairingUiCallback {
                override fun onNumericComparison(
                    bdAddr: String,
                    sixDigitNumber: Int,
                    confirm: (accepted: Boolean) -> Unit,
                ) {
                    shownAddr = bdAddr
                    shownNumber = sixDigitNumber
                    confirm(false)
                }
            },
        )

        val peerAddr = "01:02:03:04:05:06"
        val rawAddr = bdAddrBytesReversed(peerAddr)

        agent.handleEvent(HciProtocol.HciEvent(HciProtocol.EVT_IO_CAPABILITY_REQUEST, rawAddr))
        assertEquals(HciProtocol.OP_IO_CAPABILITY_REQUEST_REPLY, commands[0].first)
        assertArrayEquals(
            rawAddr + byteArrayOf(HciProtocol.IO_CAP_DISPLAY_YES_NO.toByte(), 0x00, 0x05),
            commands[0].second,
        )

        // 123456 = 0x0001E240 -> LE: 40 E2 01 00
        agent.handleEvent(
            HciProtocol.HciEvent(
                HciProtocol.EVT_USER_CONFIRMATION_REQUEST,
                rawAddr + byteArrayOf(0x40, 0xE2.toByte(), 0x01, 0x00),
            ),
        )
        assertEquals(peerAddr, shownAddr)
        assertEquals(123_456, shownNumber)
        assertEquals(HciProtocol.OP_USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY, commands[1].first)
        assertArrayEquals(rawAddr, commands[1].second)
    }

    @Test
    fun `link key notification persists key and link key request replies positive or negative`() {
        val commands = mutableListOf<Pair<Int, ByteArray>>()
        val storedKeys = mutableMapOf<String, ByteArray>()

        val agent = UsbBtPairingAgent(
            sendCommand = { opcode, params ->
                commands += opcode to params
                UsbBtHci.HciResult.Ok(byteArrayOf(0x00))
            },
            storeLinkKey = { addr, key -> storedKeys[addr] = key },
            loadLinkKey = { addr -> storedKeys[addr] },
        )

        val peerAddr = "12:34:56:78:9A:BC"
        val rawAddr = bdAddrBytesReversed(peerAddr)

        // Missing link key -> negative reply.
        agent.handleEvent(HciProtocol.HciEvent(HciProtocol.EVT_LINK_KEY_REQUEST, rawAddr))
        assertEquals(HciProtocol.OP_LINK_KEY_REQUEST_NEGATIVE_REPLY, commands.last().first)
        assertArrayEquals(rawAddr, commands.last().second)

        // Notification stores 16-byte key, then subsequent request sends stored key.
        val key = ByteArray(16) { (it + 0x10).toByte() }
        val keyType = byteArrayOf(0x04)
        agent.handleEvent(HciProtocol.HciEvent(HciProtocol.EVT_LINK_KEY_NOTIFICATION, rawAddr + key + keyType))
        assertTrue(storedKeys.containsKey(peerAddr))
        assertArrayEquals(key, storedKeys[peerAddr])

        agent.handleEvent(HciProtocol.HciEvent(HciProtocol.EVT_LINK_KEY_REQUEST, rawAddr))
        assertEquals(HciProtocol.OP_LINK_KEY_REQUEST_REPLY, commands.last().first)
        assertArrayEquals(rawAddr + key, commands.last().second)
    }

    @Test
    fun `parseSimplePairingComplete handles spec 7-byte status plus BD_ADDR payload`() {
        val peerAddr = "11:22:33:44:55:66"
        val params = byteArrayOf(0x00) + bdAddrBytesReversed(peerAddr)
        assertEquals(7, params.size)
        assertEquals(0 to peerAddr, UsbBtPairingAgent.parseSimplePairingComplete(params))

        val failedParams = byteArrayOf(0x05) + bdAddrBytesReversed("AA:BB:CC:DD:EE:FF")
        assertEquals(0x05 to "AA:BB:CC:DD:EE:FF", UsbBtPairingAgent.parseSimplePairingComplete(failedParams))
        assertNull(UsbBtPairingAgent.parseSimplePairingComplete(ByteArray(6)))

        val agent = UsbBtPairingAgent(
            sendCommand = { _, _ -> UsbBtHci.HciResult.Ok(byteArrayOf(0x00)) },
            storeLinkKey = { _, _ -> },
            loadLinkKey = { null },
        )
        agent.handleEvent(HciProtocol.HciEvent(HciProtocol.EVT_SIMPLE_PAIRING_COMPLETE, params))
        agent.handleEvent(HciProtocol.HciEvent(HciProtocol.EVT_SIMPLE_PAIRING_COMPLETE, failedParams))
    }
}
