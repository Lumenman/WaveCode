package app.wavecode.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val PAD = 8192 // БПФ окна с запасом: шаг 5 Гц, между отсчётами хватает линейной интерполяции

/** Звук -> ROWS строк по [cols] столбцов: модуль БПФ с окном Ханна на частотах строк. */
internal fun analyze(x: FloatArray, cols: Int): FloatArray {
    val out = FloatArray(ROWS * cols)
    val fft = Fft(PAD)
    val at = DoubleArray(ROWS) { rowHz(it) * PAD / SR }
    parallel((cols + 15) / 16) { block ->
        val re = FloatArray(PAD); val im = FloatArray(PAD)
        for (c in block * 16 until min(cols, block * 16 + 16)) {
            re.fill(0f); im.fill(0f)
            val from = ((c + 0.5) * x.size / cols).toInt() - WIN / 2
            for (i in max(0, -from) until min(WIN, x.size - from)) re[i] = x[from + i] * HANN[i]
            fft.run(re, im)
            for (r in 0 until ROWS) {
                val k = at[r].toInt(); val u = (at[r] - k).toFloat()
                out[r * cols + c] = (hypot(re[k], im[k]) * (1 - u) + hypot(re[k + 1], im[k + 1]) * u) * BOOST[r]
            }
        }
    }
    return out
}

/** Звук с частотой [rate] -> SR: свёртка с sinc под окном Ханна, всё выше новой половины частоты срезано. */
fun resample(x: FloatArray, rate: Int): FloatArray {
    if (rate == SR) return x
    val cut = min(1.0, SR / rate.toDouble())
    val half = 16; val fine = 512 // нулей sinc в каждую сторону; отсчётов таблицы на один ноль
    val table = FloatArray(half * fine + 2) {
        val d = it / fine.toDouble()
        if (d >= half) 0f else ((if (it == 0) 1.0 else sin(PI * d) / (PI * d)) * (0.5 + 0.5 * cos(PI * d / half)) * cut).toFloat()
    }
    val out = FloatArray((x.size.toLong() * SR / rate).toInt())
    parallel((out.size + 4095) / 4096) { block ->
        for (i in block * 4096 until min(out.size, block * 4096 + 4096)) {
            val t = i * rate.toDouble() / SR
            var s = 0f
            for (j in max(0, ceil(t - half / cut).toInt())..min(x.size - 1, (t + half / cut).toInt())) {
                val d = abs(t - j) * cut * fine
                val k = min(d.toInt(), half * fine); val u = (d - k).toFloat()
                s += x[j] * (table[k] * (1 - u) + table[k + 1] * u)
            }
            out[i] = s
        }
    }
    return out
}

/** Границы частей, отсчёты: частей - наименьшее число (не длиннее MAX_SECONDS), граница - самые тихие 0,1 с. */
internal fun cuts(x: FloatArray): List<Int> {
    val h = SR / 50
    val p = DoubleArray(x.size / h) { i -> var s = 0.0; for (j in i * h until i * h + h) s += x[j] * x[j]; s }
    val e = DoubleArray(p.size) { i -> var s = 0.0; for (j in max(0, i - 2)..min(p.size - 1, i + 2)) s += p[j]; s }
    val top = MAX_SECONDS * 50
    val n = x.size / h.toDouble()
    val parts = if (n <= top) 1 else ceil(n / (top - 50)).toInt() // - 1 с: остаётся место для выбора паузы
    val b = mutableListOf(0)
    for (left in parts - 1 downTo 1) {
        val hi = b.last() + top
        val lo = maxOf(hi - 8 * 50, ceil(n - left * top).toInt(), b.last() + 50)
        b += (lo until hi).minByOrNull { e[it] }!!
    }
    return b.map { it * h } + x.size
}

/** Звук -> картинки кодов (без подписи: её рисует приложение). */
fun encode(x: FloatArray): List<Gray> {
    val cols = max(2, (x.size / SR.toDouble() * COLS).roundToInt())
    val a = analyze(x, cols)
    val top = max(a.max(), 1e-9f) // общий для всех частей: громкость не прыгает
    val norm = ln1p(K)
    for (i in a.indices) {
        val v = (ln1p(K * a[i] / top) / norm).toFloat()
        a[i] = if (v > 0.02f) INK0 + (1 - INK0) * v else 0f
    }
    return cuts(x).map { (it / SR.toDouble() * COLS).roundToInt() }.zipWithNext { from, to ->
        val w = to - from
        val img = Gray(w + 2 * SIDE, SQ + THICK + TOP)
        for (k in 0 until 3) for (y in (if (k > 0) k * PART - LAP else WHITE) until (if (k < 2) (k + 1) * PART + LAP else AREA - WHITE)) {
            val r = ((AREA - y - 0.5f) * ROWS / AREA - 0.5f).coerceIn(0f, ROWS - 1.001f)
            val i = r.toInt() * cols + from; val u = r - r.toInt()
            for (c in 0 until w)
                img.px[(A0 + y + k * SEAM) * img.w + SIDE + c] = (255 * (1 - a[i + c] * (1 - u) - a[i + cols + c] * u)).roundToInt().toByte()
        }
        for (y in listOf(C1, C2)) img.fill(SIDE, y.toInt() - THICK / 2, w, THICK, 0)
        for (g in GUIDES) {
            img.fill(SIDE, g.toInt() - LINE / 2, w, LINE, 0)
            for (m in marks(w.toDouble())) img.fill(SIDE + m.roundToInt() - LINE / 2, g.toInt() - LINE / 2, LINE, LINE, 255)
        }
        for ((k, v) in GRAYS.withIndex()) if ((k + 1) * THICK <= w + SIDE) img.fill(SIDE + k * THICK, SQ, THICK, THICK, (255 * (1 - v)).roundToInt())
        img
    }
}
