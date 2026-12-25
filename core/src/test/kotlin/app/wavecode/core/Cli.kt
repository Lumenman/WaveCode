package app.wavecode.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.math.hypot

private fun <T> timed(what: String, f: () -> T): T {
    val t = System.nanoTime(); val r = f()
    println("  $what: ${(System.nanoTime() - t) / 1_000_000} мс"); return r
}

/** Сверка с tools/ppcode.py: read фото wav v.f32 | synth v.f32 секунды wav | encode wav png. */
fun main(args: Array<String>) {
    when (args[0]) {
        "read" -> {
            val img = ImageIO.read(File(args[1]))
            val g = Gray(img.width, img.height)
            for (y in 0 until g.h) for (x in 0 until g.w) {
                val p = img.getRGB(x, y)
                g.px[y * g.w + x] = (((p shr 16 and 255) * 299 + (p shr 8 and 255) * 587 + (p and 255) * 114) / 1000).toByte()
            }
            val code = timed("чтение") { readCode(g, 26 / 43.27 * hypot(g.w.toDouble(), g.h.toDouble())) }
            println("  ${code.cols} столбцов, ${code.seconds} с")
            File(args[2]).writeBytes(wav(timed("синтез") { synth(code) }))
            val b = ByteBuffer.allocate(4 * code.v.size).order(ByteOrder.LITTLE_ENDIAN); code.v.forEach { b.putFloat(it) }
            File(args[3]).writeBytes(b.array())
        }
        "synth" -> {
            val b = ByteBuffer.wrap(File(args[1]).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val v = FloatArray(b.remaining()).also { b.get(it) }
            File(args[3]).writeBytes(wav(timed("синтез") { synth(Code(v.size / ROWS, v, args[2].toDouble())) }))
        }
        "encode" -> {
            val b = ByteBuffer.wrap(File(args[1]).readBytes()).order(ByteOrder.LITTLE_ENDIAN).position(44).slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val x = FloatArray(b.remaining()) { b.get(it).toFloat() }
            timed("запись") { encode(x) }.forEachIndexed { i, g ->
                val img = java.awt.image.BufferedImage(g.w, g.h, java.awt.image.BufferedImage.TYPE_BYTE_GRAY)
                img.raster.setDataElements(0, 0, g.w, g.h, g.px)
                ImageIO.write(img, "png", File(args[2] + "_$i.png"))
            }
        }
    }
}
