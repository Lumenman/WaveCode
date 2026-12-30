package app.wavecode.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.sound.sampled.AudioSystem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CoreTest {
    /** Снимок листа: поворот [spin] градусов, объектив отодвигает углы кадра на [lens], бумага 200, чернила 40, свет слабеет вправо. */
    private fun photo(code: Gray, w: Int, h: Int, spin: Double, lens: Double = 0.0): Gray {
        val a = spin * PI / 180; val scale = 0.9 * minOf(w, h) / maxOf(code.w, code.h)
        val g = Gray(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            var k = 1.0; val far = ((x + 0.5 - w / 2) * (x + 0.5 - w / 2) + (y + 0.5 - h / 2) * (y + 0.5 - h / 2)) * 4 / (w * w + h * h)
            repeat(4) { k = 1 + lens * far / (k * k) }
            val dx = (x + 0.5 - w / 2) / scale / k; val dy = (y + 0.5 - h / 2) / scale / k
            val u = (dx * cos(a) + dy * sin(a) + code.w / 2 - 0.5); val v = (-dx * sin(a) + dy * cos(a) + code.h / 2 - 0.5)
            val i = u.toInt(); val j = v.toInt()
            val p = if (u < 0 || v < 0 || i + 1 >= code.w || j + 1 >= code.h) 255.0 else
                (code[i, j] * (1 - u + i) + code[i + 1, j] * (u - i)) * (1 - v + j) + (code[i, j + 1] * (1 - u + i) + code[i + 1, j + 1] * (u - i)) * (v - j)
            g.fill(x, y, 1, 1, ((40 + p * 160 / 255) * (1 - 0.3 * x / w)).toInt())
        }
        return g
    }

    private fun hz(y: FloatArray, from: Double, to: Double): Double {
        val n = 1 shl 18; val re = FloatArray(n); val im = FloatArray(n)
        val a = (from * SR).toInt(); val len = ((to - from) * SR).toInt()
        for (i in 0 until len) re[i] = y[a + i] * (0.5 - 0.5 * cos(2 * PI * i / len)).toFloat()
        Fft(n).run(re, im)
        return (1 until n / 2).maxBy { hypot(re[it], im[it]) } * SR / n.toDouble()
    }

    @Test fun soundSurvivesPaper() {
        val x = FloatArray(8 * SR) { val t = it / SR.toDouble()
            (if (t < 5) sin(2 * PI * 440 * t) else if (t > 6) sin(2 * PI * 3000 * t) else 0.0).toFloat() }
        val page = encode(x).single()
        for ((spin, w, h) in listOf(Triple(0.0, 3000, 2250), Triple(178.0, 3000, 2250), Triple(91.0, 2250, 3000))) {
            val code = readCode(photo(page, w, h, spin), 26 / 43.27 * hypot(3000.0, 2250.0))
            assertEquals(8.0, code.seconds, 0.02, "поворот $spin")
            val y = synth(code)
            assertEquals(0.0, 1200 * log2(hz(y, 1.0, 4.0) / 440), 12.0, "440 Гц, центы, поворот $spin")
            assertEquals(0.0, 1200 * log2(hz(y, 6.5, 7.5) / 3000), 12.0, "3000 Гц, центы, поворот $spin")
            fun loud(t: Double) = (0 until SR * 2 / 5).sumOf { abs(y[(t * SR).toInt() + it]).toDouble() }
            assertTrue(loud(5.3) < 0.05 * loud(4.0), "тишина осталась тишиной")
        }
    }

    @Test fun lensDoesNotShiftTime() {
        val x = FloatArray(12 * SR) { val t = it / SR.toDouble(); if (t % 3 > 1.5) sin(2 * PI * 1000 * t).toFloat() else 0f }
        val y = synth(readCode(photo(encode(x).single(), 3000, 2250, 2.0, 0.05), 26 / 43.27 * hypot(3000.0, 2250.0)))
        fun loud(t: Double) = (0 until SR / 100).sumOf { abs(y[(t * SR).toInt() - SR / 200 + it]).toDouble() }
        for (edge in listOf(1.5, 4.5, 7.5, 10.5)) { // начало звука - по половине громкости
            val half = loud(edge + 0.5) / 2
            val at = (-150..150).first { loud(edge + it / 1000.0) > half }
            assertEquals(0.0, at.toDouble(), 8.0, "начало в $edge с сдвинуто, мс")
        }
    }

    @Test fun pageIsHeardWithoutPhoto() {
        val x = FloatArray(4 * SR) { val t = it / SR.toDouble() // тона по обе стороны разреза кода
            (if (t < 2) sin(2 * PI * 400 * t) else 0.5 * sin(2 * PI * 2700 * t)).toFloat() }
        val code = readPage(encode(x).single())
        assertEquals(4.0, code.seconds, 0.01)
        val y = synth(code)
        assertEquals(0.0, 1200 * log2(hz(y, 0.5, 1.5) / 400), 5.0, "400 Гц, центы")
        assertEquals(0.0, 1200 * log2(hz(y, 2.5, 3.5) / 2700), 5.0, "2700 Гц, центы")
        fun loud(t: Double) = (0 until SR / 2).sumOf { abs(y[(t * SR).toInt() + it]).toDouble() }
        assertEquals(2.0, loud(0.75) / loud(2.75), 0.5, "громкость тонов") // верх тише на 1,5 дБ: строки там реже
    }

    @Test fun ownPictureIsToldFromPhoto() {
        val page = encode(FloatArray(MIN_SECONDS * SR) { sin(2 * PI * 1000 * it / SR).toFloat() }).single()
        assertTrue(isPage(page))
        val rnd = java.util.Random(0)
        assertTrue(isPage(Gray(page.w, page.h, ByteArray(page.px.size) { ((page.px[it].toInt() and 255) + rnd.nextInt(41) - 20).coerceIn(0, 255).toByte() })), "JPEG")
        assertTrue(!isPage(photo(page, page.w, page.h, 0.0)), "снимок того же размера")
        assertTrue(!isPage(Gray(page.w, page.h)), "пустой лист")
    }

    @Test fun shortestCodeIsRead() {
        val x = FloatArray(MIN_SECONDS * SR) { sin(2 * PI * 1000 * it / SR).toFloat() }
        for (spin in listOf(0.0, 3.0, 91.0)) {
            val code = readCode(photo(encode(x).single(), 3000, 2250, spin), 26 / 43.27 * hypot(3000.0, 2250.0))
            assertEquals(MIN_SECONDS.toDouble(), code.seconds, 0.02, "поворот $spin")
        }
    }

    @Test fun resampleKeepsPitchAndLoudness() {
        for (rate in listOf(8000, 22050, 44100, 48000, 96000)) {
            val y = resample(FloatArray(2 * rate) { sin(2 * PI * 3000 * it / rate).toFloat() }, rate)
            assertEquals(2.0, y.size / SR.toDouble(), 0.001, "$rate")
            for (i in SR / 2 until SR * 3 / 2) assertEquals(sin(2 * PI * 3000 * i / SR), y[i].toDouble(), 0.01, "$rate Гц, отсчёт $i")
        }
        val high = resample(FloatArray(96000) { sin(2 * PI * 30000 * it / 96000).toFloat() }, 96000)
        assertTrue((SR / 4 until SR * 3 / 4).all { abs(high[it]) < 0.01 }, "30 кГц не превращаются в слышимый звук")
    }

    @Test fun noCode() {
        assertFailsWith<NoCodeException> { readCode(Gray(800, 600), 500.0) }
        val long = encode(FloatArray(45 * SR) { sin(2 * PI * 1000 * it / SR).toFloat() }, 45).single()
        assertFailsWith<NoCodeException>("длиннее листа") { readCode(photo(long, 4000, 3000, 0.0), 26 / 43.27 * hypot(4000.0, 3000.0)) }
    }

    @Test fun longSoundIsCutIntoParts() {
        for ((sec, parts) in mapOf(2.0 to listOf(2.0), 30.0 to listOf(30.0), 30.1 to listOf(30.0, 6.0), 31.7 to listOf(30.0, 6.0),
            45.0 to listOf(30.0, 15.0), 60.0 to listOf(30.0, 30.0), 180.0 to List(6) { 30.0 }))
            assertEquals(parts, cuts((sec * SR).roundToInt()).zipWithNext { a, b -> (b - a) / SR.toDouble() }, "$sec")
        val pages = encode(FloatArray(23 * SR) { sin(2 * PI * 1000 * it / SR).toFloat() }, 10)
        assertEquals(3, pages.size)
        for ((sec, g) in listOf(10.0, 10.0, 6.0).zip(pages)) assertEquals(sec, readPage(g).seconds, 0.005, "листы по 10 с") // до целого столбца
        assertEquals(1, pages.map { it.w }.distinct().size, "ширина")
    }

    @Test fun partsHaveOneSizeAndMarksEndWithSound() {
        val x = FloatArray(33 * SR) { val t = it / SR.toDouble() // вторая часть - 3 с звука и 3 с тишины
            sin(2 * PI * (if (t < 30) 440 else 1000) * t).toFloat() }
        val pages = encode(x)
        assertEquals(2, pages.size)
        assertEquals(1, pages.map { it.w }.distinct().size, "ширина")
        val b = listOf(30.0, 6.0)
        for ((i, g) in pages.withIndex()) {
            assertTrue(isPage(g))
            assertEquals(b[i], readPage(g).seconds, 0.01, "часть $i")
            for (spin in listOf(0.0, 178.0)) assertEquals(b[i], readCode(photo(g, 4000, 3000, spin), 26 / 43.27 * hypot(4000.0, 3000.0)).seconds, 0.03, "снимок части $i, поворот $spin")
        }
        val y = synth(readPage(pages[1]))
        assertEquals(0.0, 1200 * log2(hz(y, 0.5, 2.5) / 1000), 5.0, "1000 Гц, центы")
        assertTrue(abs(y.first()) + abs(y.last()) < 0.02 * y.maxOf { abs(it) }, "края для стыка без щелчка")
        fun loud(from: Double, to: Double) = ((from * SR).toInt() until (to * SR).toInt()).maxOf { abs(y[it]) }
        assertTrue(loud(3.1, 5.9) < 0.02 * loud(0.5, 2.5), "после звука тишина")
    }

    @Test fun loudPartsAreSoftened() {
        val y = samples(FloatArray(4001) { (it - 2000) / 1000f }, 1f) // от -2 до 2
        assertEquals(16383, y[2500].toInt(), "тихое не меняется")
        assertTrue((1 until y.size).all { y[it] >= y[it - 1] }, "без переворота и ступенек вниз")
        assertTrue(y.last() > 32000 && y.first() < -32000)
    }

    @Test fun partsBecomeOneWav() {
        val out = ByteArrayOutputStream()
        wav(listOf(shortArrayOf(1, -2), shortArrayOf(300)), out)
        val f = AudioSystem.getAudioInputStream(ByteArrayInputStream(out.toByteArray()))
        assertEquals("$SR 1 16 3", f.format.run { "${sampleRate.toInt()} $channels $sampleSizeInBits ${f.frameLength}" })
        assertEquals(listOf<Byte>(1, 0, -2, -1, 44, 1), f.readBytes().toList())
    }
}
