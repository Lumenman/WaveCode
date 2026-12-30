package app.wavecode.core

import java.util.stream.IntStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin

// Формат кода. Те же числа - в tools/ppcode.py (образец алгоритма).

const val SR = 44100
const val ROWS = 600
const val LOW = 65.40625 // Гц, нижняя строка; 75 строк на октаву
const val WIN = 1472 // окно Ханна, общее для записи и чтения: разные окна портят голос
const val K = 72.0
const val INK0 = 0.09f // запись начинается с мёртвой зоны принтера
const val MAX_SECONDS = 30 // больше на один лист не помещается без потери качества
internal const val MIN_PART = 6 // последняя из нескольких дополняется тишиной: на снимке листа, рассчитанного на 30 с, полосы короче не найти
const val MIN_SECONDS = 2 // у более коротких полосы не отличить от других пятен на снимке

// Кадр, px картинки. Область звука без разрезов 16:9 = 10 с.
internal const val AREA = 1200
internal const val GAP = 20
internal const val THICK = 88
const val SIDE = 150
internal const val TOP = 70
const val COLS = AREA * 16 / 9.0 / 10 // столбцов в секунду
internal const val PART = AREA / 3 // часть звука
internal const val LAP = 8 // столько у разреза напечатано на обеих частях: край части на снимке размыт
internal const val LINE = 10 // линия внутри кода
internal const val WHITE = 8 // белое по сторонам от неё
internal const val SEAM = LINE + 2 * WHITE + 2 * LAP // на столько раздвинуты части
internal const val STEP = COLS / 2 // разрывы линий шириной LINE - каждые полсекунды от начала
internal const val A0 = TOP + THICK + GAP + LINE // верх области звука
internal const val A1 = A0 + AREA + 2 * SEAM // и низ
internal val GUIDES = doubleArrayOf(A0 - LINE / 2.0, A0 + PART + SEAM / 2.0, A0 + 2 * PART + 1.5 * SEAM, A1 + LINE / 2.0) // середины линий
internal const val END = A1 + LINE + GAP + THICK // низ нижней полосы
internal const val C1 = TOP + THICK / 2.0 // середины толстых полос
internal const val C2 = END - THICK / 2.0
internal const val SQ = END + THICK // верх образцов серого, первый - чёрный: «низ здесь»
internal val GRAYS = doubleArrayOf(1.0, 1 / 2.0, 1 / 4.0, 1 / 8.0)
const val TEXT_X = SIDE + 5 * THICK // подпись справа от образцов: левый край и середина
const val TEXT_Y = SQ + THICK / 2

/** Места разрывов на линии кода шириной [w]. */
internal fun marks(w: Double) = generateSequence(1) { it + 1 }.map { it * STEP }.takeWhile { it < w - 2 * LINE }.toList()

internal fun rowHz(r: Int) = LOW * 2.0.pow(r / 75.0)

/** Подъём верхов 6 дБ/окт от 120 Гц до 4 кГц: тихие согласные выше шума бумаги. */
internal val BOOST = FloatArray(ROWS) { 10.0.pow(6 * log2(rowHz(it).coerceIn(120.0, 4000.0) / 120) / 20).toFloat() }

internal val HANN = FloatArray(WIN) { (0.5 - 0.5 * cos(2 * PI * it / (WIN - 1))).toFloat() }

/** Серая картинка, 0 - чёрное. */
class Gray(val w: Int, val h: Int, val px: ByteArray = ByteArray(w * h) { -1 }) {
    operator fun get(x: Int, y: Int) = px[y * w + x].toInt() and 255
    fun fill(x0: Int, y0: Int, width: Int, height: Int, v: Int) {
        for (y in y0 until y0 + height) px.fill(v.toByte(), y * w + x0, y * w + x0 + width)
    }
}

/** Код: [v] - ROWS строк (нулевая - нижняя) по [cols] столбцов, 0..1. */
class Code(val cols: Int, val v: FloatArray, val seconds: Double)

internal inline fun parallel(n: Int, crossinline f: (Int) -> Unit) = IntStream.range(0, n).parallel().forEach { f(it) }

/** Комплексное БПФ на месте, длина - степень двойки. Обратное без деления на n: run(im, re). */
internal class Fft(private val n: Int) {
    private val c = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val s = FloatArray(n / 2) { -sin(2 * PI * it / n).toFloat() }
    private val rev = IntArray(n).also { for (i in 1 until n) it[i] = it[i shr 1] shr 1 or if (i and 1 == 1) n shr 1 else 0 }

    fun run(re: FloatArray, im: FloatArray) {
        for (i in 0 until n) {
            val j = rev[i]
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var half = 1
        while (half < n) {
            val step = n / 2 / half
            var i = 0
            while (i < n) {
                for (k in 0 until half) {
                    val wr = c[k * step]; val wi = s[k * step]
                    val a = i + k; val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                }
                i += 2 * half
            }
            half *= 2
        }
    }
}
