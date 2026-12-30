package app.wavecode.core

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.expm1
import kotlin.math.ln1p
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

private const val M = 2048 // БПФ: окно WIN посередине, вокруг нули
private const val OFF = (M - WIN) / 2
private const val HOP = WIN / 8
private const val BLOCK = 64 // кадров на задачу, чётное
private const val EDGE = SR * 3 / 1000 // спад по краям, 3 мс: иначе части, разрезанные посреди звука, щёлкают на стыке

/** Код -> звук: фазы ведутся по пикам спектра, затем уточняются (быстрый Гриффин-Лим). */
fun synth(code: Code, iterations: Int = 10): FloatArray {
    val size = (code.seconds * SR).roundToInt()
    val frames = size / HOP + 1
    val bins = (rowHz(ROWS - 1) * M / SR).toInt() + 1
    val mag = magnitudes(code, size, frames, bins)
    val re = FloatArray(frames * bins); val im = FloatArray(frames * bins)
    startPhases(mag, frames, bins, re, im)
    val lastRe = FloatArray(re.size); val lastIm = FloatArray(re.size)
    val fft = Fft(M)
    val norm = FloatArray(size)
    for (f in 0 until frames) overlap(f, size) { i, j -> norm[i] += HANN[j] * HANN[j] }
    val blocks = (frames + BLOCK - 1) / BLOCK

    fun signal(): FloatArray {
        val parts = arrayOfNulls<FloatArray>(blocks)
        parallel(blocks) { b ->
            val part = FloatArray(BLOCK * HOP + WIN)
            val r = FloatArray(M); val q = FloatArray(M)
            for (f in b * BLOCK until min(frames, (b + 1) * BLOCK) step 2) { // два кадра одним комплексным БПФ
                r.fill(0f); q.fill(0f)
                val two = f + 1 < frames
                for (k in 1 until bins) {
                    val i = f * bins + k
                    val ar = re[i]; val ai = im[i]
                    val br = if (two) re[i + bins] else 0f; val bi = if (two) im[i + bins] else 0f
                    r[k] = ar - bi; q[k] = ai + br
                    r[M - k] = ar + bi; q[M - k] = br - ai
                }
                fft.run(q, r)
                val at = (f - b * BLOCK) * HOP
                for (j in 0 until WIN) {
                    part[at + j] += r[OFF + j] * HANN[j]
                    if (two) part[at + HOP + j] += q[OFF + j] * HANN[j]
                }
            }
            parts[b] = part
        }
        val y = FloatArray(size)
        for (b in 0 until blocks) {
            val from = b * BLOCK * HOP - WIN / 2; val part = parts[b]!!
            for (j in max(0, -from) until min(part.size, size - from)) y[from + j] += part[j]
        }
        for (i in y.indices) y[i] /= max(norm[i], 1e-3f) * M
        return y
    }

    repeat(iterations) {
        val y = signal()
        parallel(blocks) { b ->
            val r = FloatArray(M); val q = FloatArray(M)
            for (f in b * BLOCK until min(frames, (b + 1) * BLOCK) step 2) {
                r.fill(0f); q.fill(0f)
                overlap(f, size) { i, j -> r[OFF + j] = y[i] * HANN[j] }
                val two = f + 1 < frames
                if (two) overlap(f + 1, size) { i, j -> q[OFF + j] = y[i] * HANN[j] }
                fft.run(r, q)
                for (g in 0..(if (two) 1 else 0)) for (k in 1 until bins) {
                    val n = M - k
                    val yr = 0.5f * if (g == 0) r[k] + r[n] else q[k] + q[n]
                    val yi = 0.5f * if (g == 0) q[k] - q[n] else r[n] - r[k]
                    val i = (f + g) * bins + k
                    val er = yr + 0.99f * (yr - lastRe[i]); val ei = yi + 0.99f * (yi - lastIm[i])
                    lastRe[i] = yr; lastIm[i] = yi
                    val s = mag[i] / max(sqrt(er * er + ei * ei), 1e-9f)
                    re[i] = er * s; im[i] = ei * s
                }
            }
        }
    }
    return signal().also { for (i in 0 until min(EDGE, size / 2)) { val k = (i + 0.5f) / EDGE; it[i] *= k; it[size - 1 - i] *= k } }
}

/** Отсчёты звука i под отсчётами окна j кадра [f]. */
private inline fun overlap(f: Int, size: Int, use: (Int, Int) -> Unit) {
    val from = f * HOP - WIN / 2
    for (j in max(0, -from) until min(WIN, size - from)) use(from + j, j)
}

private fun magnitudes(code: Code, size: Int, frames: Int, bins: Int): FloatArray {
    val cols = code.cols
    val a = FloatArray(code.v.size) { (expm1(code.v[it] * ln1p(K)) / K).toFloat() / BOOST[it / cols] }
    val row = FloatArray(bins) { if (it == 0) -1f else (75 * log2(it * SR / M / LOW)).toFloat() }
    val mag = FloatArray(frames * bins)
    for (f in 0 until frames) {
        val t = (f * HOP.toFloat() * cols / size - 0.5f).coerceIn(0f, cols - 1.001f)
        val c = t.toInt(); val u = t - c
        for (k in 1 until bins) {
            val r = row[k]
            if (r < 0 || r > ROWS - 1) continue
            val i = min(r.toInt(), ROWS - 2); val w = r - i; val p = i * cols + c
            mag[f * bins + k] = (a[p] * (1 - u) + a[p + 1] * u) * (1 - w) + (a[p + cols] * (1 - u) + a[p + cols + 1] * u) * w
        }
    }
    return mag
}

private fun startPhases(mag: FloatArray, frames: Int, bins: Int, re: FloatArray, im: FloatArray) {
    val rnd = Random(1)
    var ph = DoubleArray(bins) { rnd.nextDouble() * 2 * PI }
    var next = DoubleArray(bins)
    val peaks = IntArray(bins)
    for (f in 0 until frames) {
        val o = f * bins
        var n = 0
        for (k in 1 until bins - 1) if (mag[o + k] > mag[o + k - 1] && mag[o + k] >= mag[o + k + 1]) peaks[n++] = k
        if (n > 0) {
            var j = 0
            for (k in 0 until bins) {
                while (j + 1 < n && 2 * k > peaks[j] + peaks[j + 1]) j++
                val p = peaks[j]
                val l = mag[o + p - 1]; val c = mag[o + p]; val r = mag[o + p + 1]
                val at = p + 0.5 * (l - r) / (l - 2 * c + r - 1e-12)
                next[k] = (ph[p] + 2 * PI * HOP * at / M + PI * abs(k - p)) % (2 * PI)
            }
            val t = ph; ph = next; next = t
        }
        for (k in 0 until bins) {
            re[o + k] = mag[o + k] * cos(ph[k]).toFloat()
            im[o + k] = mag[o + k] * sin(ph[k]).toFloat()
        }
    }
}

/** WAV: 16 бит, моно, громкость до 0,9. */
fun wav(x: FloatArray): ByteArray {
    val gain = 0.9f * 32767 / peak(x)
    return ByteArrayOutputStream().also { wav(listOf(ShortArray(x.size) { i -> (x[i] * gain).toInt().toShort() }), it) }.toByteArray()
}

/** Части подряд одним WAV: 16 бит, моно. */
fun wav(parts: List<ShortArray>, out: OutputStream) {
    val size = 2 * parts.sumOf { it.size }
    val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    b.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
    b.putShort(1).putShort(1).putInt(SR).putInt(2 * SR).putShort(2).putShort(16)
    b.put("data".toByteArray()).putInt(size)
    out.write(b.array())
    for (x in parts) out.write(ByteBuffer.allocate(2 * x.size).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(x) }.array())
}

private const val KNEE = 0.8f

/** Отсчёты 16 бит для проигрывания; пики выше 0,8 плавно прижаты и за предел не выходят. */
fun samples(x: FloatArray, gain: Float) = ShortArray(x.size) {
    val s = x[it] * gain
    val a = abs(s)
    ((if (a <= KNEE) s else sign(s) * (KNEE + (1 - KNEE) * tanh((a - KNEE) / (1 - KNEE)))) * 32767).toInt().toShort()
}

fun peak(x: FloatArray) = max(x.maxOf { abs(it) }, 1e-9f)
