package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RfcommLayerTest {

    private data class BridgedPair(
        val clientL2cap: L2capLayer,
        val serverL2cap: L2capLayer,
        val clientRfcomm: RfcommLayer,
        val serverRfcomm: RfcommLayer,
        val serverOutboundFrames: CopyOnWriteArrayList<ByteArray>,
        val closeAll: () -> Unit,
    )

    private fun createBridgedRfcomm(): BridgedPair {
        val serverToClient = Executors.newSingleThreadExecutor()
        val clientToServer = Executors.newSingleThreadExecutor()
        val serverOutbound = CopyOnWriteArrayList<ByteArray>()
        lateinit var clientL2cap: L2capLayer
        lateinit var serverL2cap: L2capLayer

        serverL2cap = L2capLayer(
            aclHandle = 0x0040,
            sendAclFrame = { _, frame ->
                serverOutbound.add(frame)
                serverToClient.execute { clientL2cap.onAclData(frame) }
                true
            },
        )
        clientL2cap = L2capLayer(
            aclHandle = 0x0040,
            sendAclFrame = { _, frame ->
                clientToServer.execute { serverL2cap.onAclData(frame) }
                true
            },
        )

        val serverChannelLatch = CountDownLatch(1)
        lateinit var serverChannel: L2capLayer.Channel
        lateinit var serverRfcomm: RfcommLayer
        serverL2cap.registerService(HciProtocol.L2CAP_PSM_RFCOMM) { ch ->
            serverChannel = ch
            serverRfcomm = RfcommLayer(serverL2cap, ch, initiator = false)
            serverChannelLatch.countDown()
            val handler: (ByteArray) -> Unit = { payload -> serverRfcomm.onRfcommFrame(payload) }
            handler
        }

        try {
            val connectResult = clientL2cap.connect(HciProtocol.L2CAP_PSM_RFCOMM)
            assertTrue("L2CAP RFCOMM connect failed: $connectResult", connectResult is L2capLayer.L2capResult.Ok)
            assertTrue("Server L2CAP channel not established", serverChannelLatch.await(2, TimeUnit.SECONDS))

            val clientChannel = (connectResult as L2capLayer.L2capResult.Ok).value
            val clientRfcomm = RfcommLayer(clientL2cap, clientChannel, initiator = true)

            return BridgedPair(
                clientL2cap = clientL2cap,
                serverL2cap = serverL2cap,
                clientRfcomm = clientRfcomm,
                serverRfcomm = serverRfcomm,
                serverOutboundFrames = serverOutbound,
                closeAll = {
                    runCatching { clientRfcomm.close() }
                    runCatching { serverRfcomm.close() }
                    runCatching { clientL2cap.close() }
                    runCatching { serverL2cap.close() }
                    serverToClient.shutdownNow()
                    clientToServer.shutdownNow()
                },
            )
        } catch (t: Throwable) {
            runCatching { clientL2cap.close() }
            runCatching { serverL2cap.close() }
            serverToClient.shutdownNow()
            clientToServer.shutdownNow()
            throw t
        }
    }

    @Test
    fun `concurrent multi-DLC open and closeDlc preserves sibling DLC`() {
        val pair = createBridgedRfcomm()
        try {
            val serverInboundDlcs = mutableMapOf<Int, RfcommLayer.Dlc>()
            val serverReceived = mutableMapOf<Int, CopyOnWriteArrayList<ByteArray>>()
            val closedChannels = CopyOnWriteArrayList<Int>()

            pair.serverRfcomm.onDlcOpened = { dlc ->
                serverInboundDlcs[dlc.serverChannel] = dlc
                val list = CopyOnWriteArrayList<ByteArray>()
                serverReceived[dlc.serverChannel] = list
                pair.serverRfcomm.onData(dlc) { data -> list.add(data) }
            }
            pair.serverRfcomm.onDlcClosed = { ch -> closedChannels.add(ch) }

            val dlc1Res = pair.clientRfcomm.openDlc(1)
            val dlc2Res = pair.clientRfcomm.openDlc(2)
            assertTrue(dlc1Res is RfcommLayer.RfcommResult.Ok)
            assertTrue(dlc2Res is RfcommLayer.RfcommResult.Ok)
            val dlc1 = (dlc1Res as RfcommLayer.RfcommResult.Ok).value
            val dlc2 = (dlc2Res as RfcommLayer.RfcommResult.Ok).value

            val clientRx2 = CopyOnWriteArrayList<ByteArray>()
            pair.clientRfcomm.onData(dlc2) { data -> clientRx2.add(data) }

            assertTrue(pair.clientRfcomm.send(dlc1, "ctrl-hello".toByteArray()))
            assertTrue(pair.clientRfcomm.send(dlc2, "auth-hello".toByteArray()))
            awaitCondition { serverReceived[1]?.size == 1 && serverReceived[2]?.size == 1 }

            assertArrayEquals("ctrl-hello".toByteArray(), serverReceived[1]!![0])
            assertArrayEquals("auth-hello".toByteArray(), serverReceived[2]!![0])

            // Closing channel 1 must close only channel 1 and keep channel 2 alive bidirectionally.
            pair.clientRfcomm.closeDlc(dlc1)
            awaitCondition { dlc1.dlci in closedChannels }
            assertEquals(listOf(dlc1.dlci), closedChannels.toList())
            assertTrue(pair.serverRfcomm.activeDlcs.containsKey(dlc2.dlci))

            assertTrue(pair.clientRfcomm.send(dlc2, "still-open".toByteArray()))
            assertTrue(pair.serverRfcomm.send(serverInboundDlcs[2]!!, "server-reply".toByteArray()))
            awaitCondition { serverReceived[2]?.size == 2 && clientRx2.size == 1 }

            assertArrayEquals("still-open".toByteArray(), serverReceived[2]!![1])
            assertArrayEquals("server-reply".toByteArray(), clientRx2[0])
        } finally {
            pair.closeAll()
        }
    }

    @Test
    fun `credit-only UIH frames do not consume RX credits`() {
        val pair = createBridgedRfcomm()
        try {
            val openLatch = CountDownLatch(1)
            val receivedCount = CopyOnWriteArrayList<ByteArray>()
            pair.serverRfcomm.onDlcOpened = { dlc ->
                pair.serverRfcomm.onData(dlc) { data -> receivedCount.add(data) }
                openLatch.countDown()
            }

            val dlcRes = pair.clientRfcomm.openDlc(1)
            assertTrue(dlcRes is RfcommLayer.RfcommResult.Ok)
            val dlc = (dlcRes as RfcommLayer.RfcommResult.Ok).value
            assertTrue(openLatch.await(2, TimeUnit.SECONDS))

            // Let handshake frames settle, then record baseline outbound L2CAP frame count.
            Thread.sleep(50L)
            val baselineCount = pair.serverOutboundFrames.size

            // Send 10 empty credit-only UIH frames directly into responder RFCOMM layer.
            val creditOnly = buildEmptyCreditUihFrame(dlci = dlc.dlci, initiatorSender = true, credits = 2)
            repeat(10) {
                pair.serverRfcomm.onRfcommFrame(creditOnly)
            }
            Thread.sleep(50L)

            val afterCreditOnly = pair.serverOutboundFrames.drop(baselineCount)
            val topUpsDuringEmpty = countEmptyCreditUihFrames(afterCreditOnly, dlci = dlc.dlci)
            assertEquals(0, topUpsDuringEmpty)
            assertEquals(0, receivedCount.size)

            // Now send 4 real 1-byte data frames (initial RX credits = 7 -> drops to 3 == threshold).
            repeat(4) { i ->
                assertTrue(pair.clientRfcomm.send(dlc, byteArrayOf(i.toByte())))
            }
            awaitCondition {
                receivedCount.size == 4 &&
                    countEmptyCreditUihFrames(pair.serverOutboundFrames.drop(baselineCount), dlc.dlci) >= 1
            }
            assertEquals(4, receivedCount.size)
            assertTrue(countEmptyCreditUihFrames(pair.serverOutboundFrames.drop(baselineCount), dlc.dlci) >= 1)
        } finally {
            pair.closeAll()
        }
    }

    @Test
    fun `acceptInboundDlc false replies DM and rejects openDlc`() {
        val pair = createBridgedRfcomm()
        try {
            pair.serverRfcomm.acceptInboundDlc = { ch -> ch == 1 }

            val rejected = pair.clientRfcomm.openDlc(2)
            assertTrue("Expected DM refusal for channel 2, got $rejected", rejected is RfcommLayer.RfcommResult.Failed)

            val allowed = pair.clientRfcomm.openDlc(1)
            assertTrue("Expected channel 1 to succeed, got $allowed", allowed is RfcommLayer.RfcommResult.Ok)
        } finally {
            pair.closeAll()
        }
    }

    @Test
    fun `close notifies onDlcClosed for all active channels`() {
        val pair = createBridgedRfcomm()
        try {
            val closedOnServer = CopyOnWriteArrayList<Int>()
            val closedOnClient = CopyOnWriteArrayList<Int>()
            pair.serverRfcomm.onDlcClosed = { dlci -> closedOnServer.add(dlci) }
            pair.clientRfcomm.onDlcClosed = { dlci -> closedOnClient.add(dlci) }

            val dlc1 = (pair.clientRfcomm.openDlc(1) as RfcommLayer.RfcommResult.Ok).value
            val dlc2 = (pair.clientRfcomm.openDlc(2) as RfcommLayer.RfcommResult.Ok).value
            awaitCondition { pair.serverRfcomm.activeDlcs.size == 2 }

            pair.serverRfcomm.close()
            assertTrue(closedOnServer.containsAll(listOf(dlc1.dlci, dlc2.dlci)))

            pair.clientRfcomm.close()
            assertTrue(closedOnClient.containsAll(listOf(dlc1.dlci, dlc2.dlci)))
        } finally {
            pair.closeAll()
        }
    }

    @Test
    fun `inbound and outbound DLCs on same serverChannel coexist by DLCI`() {
        val pair = createBridgedRfcomm()
        try {
            val serverInboundRx = CopyOnWriteArrayList<ByteArray>()
            val clientInboundRx = CopyOnWriteArrayList<ByteArray>()
            val serverClosedDlcis = CopyOnWriteArrayList<Int>()

            pair.serverRfcomm.onDlcOpened = { dlc ->
                pair.serverRfcomm.onData(dlc) { data -> serverInboundRx.add(data) }
            }
            pair.clientRfcomm.onDlcOpened = { dlc ->
                pair.clientRfcomm.onData(dlc) { data -> clientInboundRx.add(data) }
            }
            pair.serverRfcomm.onDlcClosed = { dlci -> serverClosedDlcis.add(dlci) }

            // Client opens serverChannel 1 -> dlci = 2 (D = 0).
            val forward = (pair.clientRfcomm.openDlc(1) as RfcommLayer.RfcommResult.Ok).value
            assertEquals(2, forward.dlci)
            awaitCondition { pair.serverRfcomm.activeDlcs.containsKey(forward.dlci) }

            // Server (responder) opens outbound serverChannel 1 -> dlci = 3 (D = 1) on the same session.
            val reverseRes = pair.serverRfcomm.openDlc(1)
            assertTrue("Expected reverse openDlc(1) to succeed, got $reverseRes", reverseRes is RfcommLayer.RfcommResult.Ok)
            val reverse = (reverseRes as RfcommLayer.RfcommResult.Ok).value
            assertEquals(3, reverse.dlci)
            awaitCondition { pair.clientRfcomm.activeDlcs.containsKey(reverse.dlci) }

            assertTrue(pair.clientRfcomm.send(forward, "forward-ch1".toByteArray()))
            assertTrue(pair.serverRfcomm.send(reverse, "reverse-ch1".toByteArray()))
            awaitCondition { serverInboundRx.size == 1 && clientInboundRx.size == 1 }
            assertArrayEquals("forward-ch1".toByteArray(), serverInboundRx[0])
            assertArrayEquals("reverse-ch1".toByteArray(), clientInboundRx[0])

            // Closing reverse (dlci=3) must leave forward (dlci=2) active and unaffected.
            pair.serverRfcomm.closeDlc(reverse)
            awaitCondition { !pair.clientRfcomm.activeDlcs.containsKey(reverse.dlci) }
            assertTrue(pair.serverRfcomm.activeDlcs.containsKey(forward.dlci))
            assertTrue(pair.clientRfcomm.send(forward, "forward-still-alive".toByteArray()))
            awaitCondition { serverInboundRx.size == 2 }
            assertArrayEquals("forward-still-alive".toByteArray(), serverInboundRx[1])
            assertTrue(forward.dlci !in serverClosedDlcis)
        } finally {
            pair.closeAll()
        }
    }

    private fun awaitCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertTrue("Timed out waiting for condition", predicate())
    }

    private fun buildEmptyCreditUihFrame(dlci: Int, initiatorSender: Boolean, credits: Int): ByteArray {
        val addr = (0x01 or (if (initiatorSender) 0x02 else 0x00) or (dlci shl 2)).toByte()
        val ctrl = (0x10 or (HciProtocol.RFCOMM_UIH and 0xEF)).toByte() // UIH with P/F=1
        val len = 0x01.toByte() // length = 0, EA = 1
        val fcsByte = ts0710Fcs(byteArrayOf(addr, ctrl), 2)
        return byteArrayOf(addr, ctrl, len, (credits and 0xFF).toByte(), fcsByte)
    }

    private fun countEmptyCreditUihFrames(l2capFrames: List<ByteArray>, dlci: Int): Int {
        var count = 0
        for (l2capRaw in l2capFrames) {
            val l2cap = HciProtocol.parseL2cap(l2capRaw) ?: continue
            val rfcomm = l2cap.payload
            if (rfcomm.size == 5) {
                val frameDlci = (rfcomm[0].toInt() ushr 2) and 0x3F
                val ctrl = rfcomm[1].toInt() and 0xFF
                val frameType = ctrl and 0xEF
                val pf = (ctrl and 0x10) != 0
                val lenByte = rfcomm[2].toInt() and 0xFF
                if (frameDlci == dlci && frameType == HciProtocol.RFCOMM_UIH && pf && lenByte == 0x01) {
                    count++
                }
            }
        }
        return count
    }

    private fun ts0710Fcs(bytes: ByteArray, len: Int): Byte {
        var crc = 0xFF
        for (i in 0 until len) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x01 != 0) (crc ushr 1) xor 0xE0 else crc ushr 1
            }
        }
        return (0xFF - crc).toByte()
    }
}
