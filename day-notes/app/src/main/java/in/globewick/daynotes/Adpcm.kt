package `in`.globewick.daynotes

/** Unpacks sound from the wireless mic. Every packet carries its own start value, so a lost one never spoils the next. */
object Adpcm {
    const val SAMPLES = 320; const val BYTES = 165
    const val EVENT = 3 // kind (0 still here, 1 bookmark, 2 older bookmark), how long ago (u16): in ms, for kind 2 in seconds
    const val MARK_S = 2
    private val STEP = intArrayOf(7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,15289,16818,18500,20350,22385,24623,27086,29794,32767)
    private val MOVE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    fun number(b: ByteArray) = (b[0].toInt() and 255) or ((b[1].toInt() and 255) shl 8)

    fun decode(b: ByteArray): ShortArray {
        var pred = ((b[2].toInt() and 255) or (b[3].toInt() shl 8)); var idx = b[4].toInt().coerceIn(0, 88)
        return ShortArray(SAMPLES) { i ->
            val x = b[5 + i / 2].toInt(); val c = if (i % 2 == 0) x and 15 else (x shr 4) and 15
            val st = STEP[idx]; var v = st shr 3
            if (c and 4 != 0) v += st
            if (c and 2 != 0) v += st shr 1
            if (c and 1 != 0) v += st shr 2
            pred = (if (c and 8 != 0) pred - v else pred + v).coerceIn(-32768, 32767)
            idx = (idx + MOVE[c and 7]).coerceIn(0, 88)
            pred.toShort()
        }
    }
}
