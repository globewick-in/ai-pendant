package `in`.globewick.daynotes

import kotlin.math.*

/** Makes a clip nicer to listen to: takes out rumble and steady noise, and brings voices to an even level. Never used for the text, which gets worse from it. */
object Clean {
    private const val N = 512; private const val H = 128; private const val B = N / 2 + 1
    private const val OVER = 1.2f; private const val FLOOR = 0.25f // -12 dB: more makes voices sound hollow
    private val win = DoubleArray(N) { sqrt(0.5 - 0.5 * cos(2 * PI * it / N)) }
    private val cs = DoubleArray(N / 2) { cos(2 * PI * it / N) }; private val sn = DoubleArray(N / 2) { sin(2 * PI * it / N) }

    private fun fft(re: DoubleArray, im: DoubleArray, back: Boolean) {
        var j = 0
        for (i in 1 until N) { var b = N shr 1; while (j and b != 0) { j = j xor b; b = b shr 1 }; j = j or b; if (i < j) { val r = re[i]; re[i] = re[j]; re[j] = r; val q = im[i]; im[i] = im[j]; im[j] = q } }
        var l = 2
        while (l <= N) { val st = N / l
            for (i in 0 until N step l) for (k in 0 until l / 2) { val c = cs[k * st]; val s = if (back) sn[k * st] else -sn[k * st]; val a = i + k; val b = a + l / 2
                val x = re[b] * c - im[b] * s; val y = re[b] * s + im[b] * c; re[b] = re[a] - x; im[b] = im[a] - y; re[a] += x; im[a] += y }
            l *= 2 }
        if (back) for (i in 0 until N) { re[i] /= N.toDouble(); im[i] /= N.toDouble() }
    }

    /** Fourth order high-pass at 110 Hz. */
    private fun rumble(x: FloatArray): DoubleArray {
        val y = DoubleArray(x.size) { x[it].toDouble() }; val w = 2 * PI * 110 / Store.RATE
        for (q in doubleArrayOf(0.54119610, 1.30656296)) { val al = sin(w) / (2 * q); val c = cos(w); val a0 = 1 + al
            val b0 = (1 + c) / 2 / a0; val b1 = -(1 + c) / a0; val a1 = -2 * c / a0; val a2 = (1 - al) / a0; var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            for (i in y.indices) { val v = y[i]; val o = b0 * v + b1 * x1 + b0 * x2 - a1 * y1 - a2 * y2; x2 = x1; x1 = v; y2 = y1; y1 = o; y[i] = o } }
        return y
    }

    fun noise(x: FloatArray): FloatArray {
        val p = DoubleArray(x.size + 2 * N); rumble(x).copyInto(p, N); val T = (p.size - N) / H
        val re = Array(T) { DoubleArray(N) }; val im = Array(T) { DoubleArray(N) }; val pw = Array(T) { FloatArray(B) }; val sm = Array(T) { FloatArray(B) }
        for (t in 0 until T) { for (i in 0 until N) re[t][i] = p[t * H + i] * win[i]; fft(re[t], im[t], false)
            for (b in 0 until B) { pw[t][b] = (re[t][b] * re[t][b] + im[t][b] * im[t][b]).toFloat(); sm[t][b] = if (t == 0) pw[0][b] else .8f * sm[t - 1][b] + .2f * pw[t][b] } }
        val out = DoubleArray(p.size); val w = 3 * Store.RATE / 2 / H; val raw = FloatArray(B); val est = FloatArray(B); val prev = FloatArray(B) { 1f }
        for (t in 0 until T) {
            if (t % 8 == 0) { // the quietest moment within 1.5 s, for every pitch
                raw.fill(Float.MAX_VALUE); for (u in maxOf(0, t - w) until minOf(T, t + w)) { val s = sm[u]; for (b in 0 until B) if (s[b] < raw[b]) raw[b] = s[b] }
                for (b in 0 until B) { var s = 0f; for (k in -2..2) s += raw[(b + k).coerceIn(0, B - 1)]; est[b] = s / 5 * 2 }
            }
            for (b in 0 until B) { val post = pw[t][b] / (OVER * est[b] + 1e-13f); val n = maxOf(post - 1, 0f); val pri = if (t == 0) n else .96f * prev[b] + .04f * n
                val g = maxOf(pri / (1 + pri), FLOOR); prev[b] = g * g * post
                re[t][b] *= g.toDouble(); im[t][b] *= g.toDouble(); if (b in 1 until N / 2) { re[t][N - b] = re[t][b]; im[t][N - b] = -im[t][b] } }
            fft(re[t], im[t], true); for (i in 0 until N) out[t * H + i] += re[t][i] * win[i] / 2
        }
        return FloatArray(x.size) { out[N + it].toFloat() }
    }

    /** Voices to an even level. A knock must not decide how loud a clip is, so it looks at the loud parts, not at the peak. */
    fun level(x: FloatArray): FloatArray {
        val f = Store.RATE / 50; if (x.size < f) return x
        val r = FloatArray(x.size / f) { t -> var s = 0f; for (i in t * f until t * f + f) s += x[i] * x[i]; sqrt(s / f) }.also { it.sort() }
        val g = (0.12f / r[(r.size * 0.85f).toInt()].coerceAtLeast(1e-4f)).coerceIn(1f, 5f)
        return FloatArray(x.size) { val v = x[it] * g; val a = abs(v); if (a <= .6f) v else sign(v) * (.6f + .38f * tanh((a - .6f) / .38f)) }
    }
    fun forEars(x: FloatArray) = level(if (Store.cleanSound) noise(x) else x)
}
