package com.local.aipendant.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bit-exact mirror of ble_pendant_v2.ino IMA-ADPCM encoder.
 * Each BLE packet is 165 bytes:
 *   [0]    seq (u8)
 *   [1..2] pred (i16 LE, state BEFORE decoding this packet)
 *   [3]    stepIndex (u8, 0..88)
 *   [4]    flags (0x01 SPEECH, 0x02 HANGOVER, 0x04 BOOKMARK, 0x08 CONTINUOUS)
 *   [5..164] 160 bytes = 320 nibbles = 20 ms @ 16 kHz mono
 */
object AdpcmDecoder {
    const val SAMPLE_RATE = 16000
    const val HEADER_BYTES = 5
    const val ADPCM_BYTES = 160
    const val PKT_BYTES = HEADER_BYTES + ADPCM_BYTES
    const val SAMPLES_PER_PKT = ADPCM_BYTES * 2

    const val FLAG_SPEECH = 0x01
    const val FLAG_HANGOVER = 0x02
    const val FLAG_BOOKMARK = 0x04
    const val FLAG_CONTINUOUS = 0x08

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    data class DecodedPacket(
        val seq: Int,
        val flags: Int,
        val pcmSamples: ShortArray,
        val pcmBytesLE: ByteArray
    ) {
        val isBookmarked: Boolean get() = (flags and FLAG_BOOKMARK) != 0
        val isSpeech: Boolean get() = (flags and FLAG_SPEECH) != 0
    }

    fun decodePacket(pkt: ByteArray): DecodedPacket? {
        if (pkt.size != PKT_BYTES) return null

        val seq = pkt[0].toInt() and 0xFF
        var pred = ((pkt[1].toInt() and 0xFF) or (pkt[2].toInt() shl 8)).toShort().toInt()
        var index = (pkt[3].toInt() and 0xFF).coerceIn(0, 88)
        val flags = pkt[4].toInt() and 0xFF

        val samples = ShortArray(SAMPLES_PER_PKT)
        val byteBuf = ByteBuffer.allocate(SAMPLES_PER_PKT * 2).order(ByteOrder.LITTLE_ENDIAN)

        var outIdx = 0
        for (i in HEADER_BYTES until PKT_BYTES) {
            val b = pkt[i].toInt() and 0xFF
            for (shift in intArrayOf(0, 4)) {
                val nibble = (b ushr shift) and 0x0F
                val step = STEP_TABLE[index]
                var vpdiff = step ushr 3
                if ((nibble and 4) != 0) vpdiff += step
                if ((nibble and 2) != 0) vpdiff += step ushr 1
                if ((nibble and 1) != 0) vpdiff += step ushr 2
                pred = if ((nibble and 8) != 0) pred - vpdiff else pred + vpdiff
                pred = pred.coerceIn(-32768, 32767)
                index = (index + INDEX_TABLE[nibble]).coerceIn(0, 88)
                val s = pred.toShort()
                samples[outIdx++] = s
                byteBuf.putShort(s)
            }
        }
        return DecodedPacket(seq, flags, samples, byteBuf.array())
    }
}
