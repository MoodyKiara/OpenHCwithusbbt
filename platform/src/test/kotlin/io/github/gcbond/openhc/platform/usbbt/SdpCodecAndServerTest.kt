package io.github.gcbond.openhc.platform.usbbt

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpCodecAndServerTest {

    @Test
    fun dynamicRecordsProviderReflectsNewlyRegisteredServices() {
        val records = mutableListOf(
            SdpCodec.rfcommServiceRecord(
                handle = SdpCodec.HANDLE_BASE,
                uuid = HciProtocol.HICAR_SERVICE_UUID,
                rfcommChannel = 4,
                serviceName = "OpenHC",
            ),
        )
        val server = SdpServer { records.toList() }

        // 16-bit UUID search for 0xFE35 matches the 128-bit base-UUID record
        val req16 = buildSearchAttrReq(tid = 1, pattern = DataElement.Sequence(DataElement.Uuid.of16(0xFE35)))
        val rsp1 = server.handle(req16, peerMtu = 512)
        val parsed1 = SdpClient.parseResponse(rsp1, wantTid = 1)!!
        assertEquals(4, SdpClient.extractRfcommChannel(parsed1))

        // Dynamically add auth sub-channel 0xFE36 on channel 9
        val authUuid = UUID.fromString("0000FE36-0000-1000-8000-00805F9B34FB")
        records += SdpCodec.rfcommServiceRecord(
            handle = SdpCodec.HANDLE_BASE + 1,
            uuid = authUuid,
            rfcommChannel = 9,
            serviceName = "OpenHC-Auth",
        )
        val req128 = buildSearchAttrReq(tid = 2, pattern = DataElement.Sequence(DataElement.Uuid.of128(authUuid)))
        val rsp2 = server.handle(req128, peerMtu = 512)
        val parsed2 = SdpClient.parseResponse(rsp2, wantTid = 2)!!
        assertEquals(9, SdpClient.extractRfcommChannel(parsed2))
    }

    @Test
    fun chunkedResponseWithContinuationStateCompletesCleanly() {
        val server = SdpServer(
            listOf(
                SdpCodec.rfcommServiceRecord(
                    handle = SdpCodec.HANDLE_BASE,
                    uuid = HciProtocol.HICAR_SERVICE_UUID,
                    rfcommChannel = 12,
                    serviceName = "OpenHC-Long-Service-Name-For-Continuation",
                ),
            ),
        )
        val req0 = buildSearchAttrReq(tid = 10, pattern = DataElement.Sequence(DataElement.Uuid.of16(0xFE35)))
        val rsp0 = server.handle(req0, peerMtu = 30)
        val p0 = SdpClient.parseResponse(rsp0, wantTid = 10)!!
        assertTrue(p0.continuationState.isNotEmpty())

        val req1 = buildSearchAttrReq(
            tid = 11,
            pattern = DataElement.Sequence(DataElement.Uuid.of16(0xFE35)),
            continuation = p0.continuationState,
        )
        val rsp1 = server.handle(req1, peerMtu = 512)
        val p1 = SdpClient.parseResponse(rsp1, wantTid = 11)!!
        assertEquals(0, p1.continuationState.size)
        val combined = SdpClient.ParsedResponse(p0.attributeLists + p1.attributeLists)
        assertEquals(12, SdpClient.extractRfcommChannel(combined))
    }

    private fun buildSearchAttrReq(
        tid: Int,
        pattern: DataElement.Sequence,
        continuation: ByteArray = byteArrayOf(),
    ): ByteArray {
        val patternBytes = pattern.encode()
        val attrList = DataElement.Sequence(DataElement.UInt(2, 0x0004)).encode()
        val params = patternBytes +
            byteArrayOf(0xFF.toByte(), 0xFF.toByte()) +
            attrList +
            byteArrayOf(continuation.size.toByte()) +
            continuation
        return byteArrayOf(
            SdpCodec.SERVICE_SEARCH_ATTRIBUTE_REQUEST.toByte(),
            ((tid ushr 8) and 0xFF).toByte(),
            (tid and 0xFF).toByte(),
            ((params.size ushr 8) and 0xFF).toByte(),
            (params.size and 0xFF).toByte(),
        ) + params
    }
}
