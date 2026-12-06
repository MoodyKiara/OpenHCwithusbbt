package io.github.gcbond.openhc.platform.usbbt

import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Bluetooth identity and Extended Inquiry Response (EIR) generator for OpenHC.
 *
 * Advertises HiCar service UUID (0xFE35) alongside Handsfree (0x111E) and
 * local name so phones discovering the dongle see an OpenHC car head-unit.
 *
 * Ported from DiPlay Legacy (GPL-3.0) and adapted for OpenHC/HiCar.
 */
data class UsbBtIdentity(
    val name: String = DEFAULT_NAME,
    val classOfDevice: Int = CLASS_OF_DEVICE_HANDS_FREE,
    val ioCapability: Int = 3, // NoInputNoOutput (Just Works) by default
    val deviceId: DeviceId? = null,
) {
    data class DeviceId(
        val vendorIdSource: Int,
        val vendorId: Int,
        val productId: Int,
        val version: Int,
    )

    companion object {
        const val DEFAULT_NAME = "OpenHC"
        const val CLASS_OF_DEVICE_HANDS_FREE = 0x200408 // Handsfree / car audio

        const val EIR_INCOMPLETE_16_BIT_UUIDS = 2
        const val EIR_COMPLETE_16_BIT_UUIDS = 3
        const val EIR_INCOMPLETE_128_BIT_UUIDS = 6
        const val EIR_COMPLETE_128_BIT_UUIDS = 7
        const val EIR_SHORTENED_LOCAL_NAME = 8
        const val EIR_COMPLETE_LOCAL_NAME = 9
        const val EIR_TX_POWER_LEVEL = 10
        const val EIR_DEVICE_ID = 16
    }

    /**
     * Builds the Extended Inquiry Response (EIR) payload (up to 240 bytes).
     */
    fun extendedInquiryResponse(txPowerLevel: Int? = null): ByteArray {
        val nonNamePayload = ByteArrayOutputStream()

        // Tag 2: Incomplete 16-bit Service Class UUIDs: HiCar (0xFE35) + Handsfree (0x111E)
        writeEirField(
            nonNamePayload,
            EIR_INCOMPLETE_16_BIT_UUIDS,
            byteArrayOf(0x35.toByte(), 0xFE.toByte(), 0x1E.toByte(), 0x11.toByte()),
        )

        // Tag 10: Tx Power Level
        if (txPowerLevel != null) {
            writeEirField(nonNamePayload, EIR_TX_POWER_LEVEL, byteArrayOf(txPowerLevel.toByte()))
        }

        // Tag 16: Device ID (if present)
        deviceId?.let { dev ->
            val devBytes = ByteArrayOutputStream()
            writeLe16(devBytes, dev.vendorIdSource)
            writeLe16(devBytes, dev.vendorId)
            writeLe16(devBytes, dev.productId)
            writeLe16(devBytes, dev.version)
            writeEirField(nonNamePayload, EIR_DEVICE_ID, devBytes.toByteArray())
        }

        val nonNameBytes = nonNamePayload.toByteArray()
        val availableForName = 238 - nonNameBytes.size // 240 minus 2 bytes of name field header (len + type)

        val out = ByteArrayOutputStream()
        val nameRaw = name.toByteArray(Charsets.UTF_8)
        if (nameRaw.size <= availableForName) {
            writeEirField(out, EIR_COMPLETE_LOCAL_NAME, nameRaw)
        } else {
            val truncated = truncateUtf8(nameRaw, availableForName.coerceAtLeast(0))
            writeEirField(out, EIR_SHORTENED_LOCAL_NAME, truncated)
        }
        out.write(nonNameBytes)
        return out.toByteArray()
    }

    private fun writeEirField(out: ByteArrayOutputStream, tag: Int, data: ByteArray) {
        out.write((data.size + 1) and 0xFF)
        out.write(tag and 0xFF)
        out.write(data)
    }

    private fun writeLe16(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun truncateUtf8(raw: ByteArray, maxLen: Int): ByteArray {
        if (raw.size <= maxLen) return raw
        var end = maxLen
        while (end > 0 && (raw[end].toInt() and 0xC0) == 0x80) {
            end-- // backtrack UTF-8 continuation bytes
        }
        return raw.copyOfRange(0, end)
    }
}

/** Convert UUID to 16 bytes Big-Endian. */
fun uuidBigEndian(uuid: UUID): ByteArray {
    val msb = uuid.mostSignificantBits
    val lsb = uuid.leastSignificantBits
    val out = ByteArray(16)
    for (i in 0..7) {
        out[i] = ((msb ushr ((7 - i) * 8)) and 0xFF).toByte()
    }
    for (i in 0..7) {
        out[8 + i] = ((lsb ushr ((7 - i) * 8)) and 0xFF).toByte()
    }
    return out
}

/** Convert UUID to 16 bytes Little-Endian. */
fun uuidLittleEndian(uuid: UUID): ByteArray {
    val be = uuidBigEndian(uuid)
    return ByteArray(16) { i -> be[15 - i] }
}
