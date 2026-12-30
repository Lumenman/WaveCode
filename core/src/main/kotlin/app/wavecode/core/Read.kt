package app.wavecode.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class NoCodeException : Exception("метки не найдены")

/** «Видно камере» для записанной темноты 0, 1/8 .. 1. Одна кривая на все принтеры: на настоящих снимках разница ничтожна. */
private val SEEN = floatArrayOf(0f, .05f, .14f, .26f, .43f, .62f, .81f, .96f, 1f)

private class P(val x: Double, val y: Double)

private class Bar(val c: P, val d: P, val length: Double, val thick: Double, val ends: List<P>)

private fun quantile(sorted: FloatArray, q: Double): Double {
    val at = q * (sorted.size - 1); val i = at.toInt()
    return if (i + 1 < sorted.size) sorted[i] + (at - i) * (sorted[i + 1] - sorted[i]) else sorted[i].toDouble()
}

/** Отрезки тёмных точек (заметно темнее окрестности), по 3 числа: y, начало, конец. */
private fun darkRuns(g: Gray): IntArray {
    val half = max(g.w, g.h) / 20
    val sums = IntArray(g.w)
    for (y in 0 until min(half, g.h)) for (x in 0 until g.w) sums[x] += g[x, y]
    var runs = IntArray(1 shl 16); var n = 0
    for (y in 0 until g.h) {
        if (y + half < g.h) for (x in 0 until g.w) sums[x] += g[x, y + half]
        if (y - half > 0) for (x in 0 until g.w) sums[x] -= g[x, y - half - 1]
        val rows = min(g.h - 1, y + half) - max(0, y - half) + 1
        var s = 0L
        for (x in 0 until min(half, g.w)) s += sums[x]
        var start = -1
        for (x in 0..g.w) {
            var dark = false
            if (x < g.w) {
                if (x + half < g.w) s += sums[x + half]
                if (x - half > 0) s -= sums[x - half - 1]
                val count = rows.toLong() * (min(g.w - 1, x + half) - max(0, x - half) + 1)
                dark = g[x, y] * count < 0.65 * s
            }
            if (dark && start < 0) start = x
            if (!dark && start >= 0) {
                if (n + 3 > runs.size) runs = runs.copyOf(runs.size * 2)
                runs[n++] = y; runs[n++] = start; runs[n++] = x
                start = -1
            }
        }
    }
    return runs.copyOf(n)
}

/** Две толстые полосы меток; порядок полос и концов не определён. */
private fun thickBars(g: Gray): Pair<List<P>, List<P>> {
    val runs = darkRuns(g)
    val n = runs.size / 3
    val root = IntArray(n) { it }
    fun find(i: Int): Int { var a = i; while (root[a] != a) { root[a] = root[root[a]]; a = root[a] }; return a }
    var prev = 0; var cur = 0 // начало прошлой и текущей строки в списке отрезков
    while (cur < n) {
        val y = runs[3 * cur]
        var end = cur
        while (end < n && runs[3 * end] == y) end++
        if (prev < cur && runs[3 * prev] == y - 1) {
            var a = prev; var b = cur
            while (a < cur && b < end) {
                if (runs[3 * a + 1] < runs[3 * b + 2] && runs[3 * b + 1] < runs[3 * a + 2]) root[find(b)] = find(a)
                if (runs[3 * a + 2] < runs[3 * b + 2]) a++ else b++
            }
        }
        prev = cur; cur = end
    }
    val box = HashMap<Int, IntArray>()
    for (i in 0 until n) {
        val b = box.getOrPut(find(i)) { intArrayOf(g.w, g.h, 0, 0) }
        b[0] = min(b[0], runs[3 * i + 1]); b[1] = min(b[1], runs[3 * i])
        b[2] = max(b[2], runs[3 * i + 2]); b[3] = max(b[3], runs[3 * i] + 1)
    }
    val big = box.filterValues { hypot((it[2] - it[0]).toDouble(), (it[3] - it[1]).toDouble()) >= 0.12 * max(g.w, g.h) }.keys
    val shapes = big.associateWith { ArrayList<Int>() }
    for (i in 0 until n) shapes[find(i)]?.add(i)
    val bars = shapes.values.mapNotNull { bar(runs, it) }

    var best: Pair<List<P>, List<P>>? = null; var bestSize = 0.0
    for ((i, p) in bars.withIndex()) for (q in bars.drop(i + 1)) {
        val dx = q.c.x - p.c.x; val dy = q.c.y - p.c.y
        val th = (p.thick + q.thick) / 2
        val gap = hypot(dx, dy) / th / ((C2 - C1) / THICK)
        if (max(p.length, q.length) < 1.3 * min(p.length, q.length) && max(p.thick, q.thick) < 1.6 * min(p.thick, q.thick) &&
            abs(p.d.x * q.d.x + p.d.y * q.d.y) > 0.97 && abs(dx * p.d.x + dy * p.d.y) < 0.3 * p.length &&
            gap > 0.7 && gap < 1.4 && th * p.length > bestSize) {
            bestSize = th * p.length
            best = p.ends to q.ends
        }
    }
    return best ?: throw NoCodeException()
}

/** Ровная полоса из отрезков [ids] или null. */
private fun bar(runs: IntArray, ids: List<Int>): Bar? {
    fun each(f: (Double, Double) -> Unit) { for (i in ids) for (x in runs[3 * i + 1] until runs[3 * i + 2]) f(x.toDouble(), runs[3 * i].toDouble()) }
    var n = 0; var mx = 0.0; var my = 0.0
    each { x, y -> n++; mx += x; my += y }
    mx /= n; my /= n
    var xx = 0.0; var yy = 0.0; var xy = 0.0
    each { x, y -> xx += (x - mx) * (x - mx); yy += (y - my) * (y - my); xy += (x - mx) * (y - my) }
    val angle = 0.5 * atan2(2 * xy, xx - yy)
    val dx = cos(angle); val dy = sin(angle)
    var s0 = Double.MAX_VALUE; var s1 = -Double.MAX_VALUE
    each { x, y -> val s = (x - mx) * dx + (y - my) * dy; s0 = min(s0, s); s1 = max(s1, s) }
    val cnt = FloatArray((s1 - s0).toInt() + 1)
    each { x, y -> cnt[((x - mx) * dx + (y - my) * dy - s0).toInt()]++ }
    val sorted = cnt.sortedArray()
    val thick = quantile(sorted, 0.5)
    val a = cnt.indexOfFirst { it > thick / 2 } + s0
    val b = cnt.indexOfLast { it > thick / 2 } + 1 + s0
    if (b - a < 4 * thick || quantile(sorted, 0.9) > 1.3 * thick || quantile(sorted, 0.1) < 0.7 * thick) return null
    val ends = listOf(a, b).map { e ->
        val t = ArrayList<Float>()
        each { x, y ->
            if (abs((x - mx) * dx + (y - my) * dy - e) < 0.03 * (b - a)) t += ((y - my) * dx - (x - mx) * dy).toFloat()
        }
        val m = quantile(t.toFloatArray().apply { sort() }, 0.5)
        P(mx + dx * e - dy * m + 0.5, my + dy * e + dx * m + 0.5)
    }
    return Bar(P(mx, my), P(dx, dy), b - a, thick, ends)
}

private const val WARP = 4

/** Насколько неохотно меняются эти числа: иначе погрешность замера разводит верх и низ по времени (слышно как лязг). */
private const val STIFF = 0.3

/** Во сколько раз может ошибиться ширина кода, найденная из пропорций. */
private val SCALES = listOf(1.0) + List(401) { 0.9 + it * 0.0005 }

/**
 * Код на снимке. [q] - восемь координат концов толстых полос (верх слева, верх справа, низ слева, низ справа) без искажений
 * и WARP чисел: два, % - сдвиг точек от центра кадра (объектив), два, px картинки - прогиб полос вбок.
 * Остальное показывают линии внутри кода.
 */
private class Pose(val g: Gray, val q: DoubleArray, val focal: Double) {
    private val a00: Double; private val a01: Double; private val a10: Double; private val a11: Double
    private val a20: Double; private val a21: Double
    private val mx = g.w / 2.0; private val my = g.h / 2.0
    var w: Double // ширина кода, px картинки

    init { // единичный квадрат -> четыре конца полос
        val dx1 = q[2] - q[6]; val dy1 = q[3] - q[7]; val dx2 = q[4] - q[6]; val dy2 = q[5] - q[7]
        val sx = q[0] - q[2] + q[6] - q[4]; val sy = q[1] - q[3] + q[7] - q[5]
        val den = dx1 * dy2 - dx2 * dy1
        a20 = (sx * dy2 - dx2 * sy) / den; a21 = (dx1 * sy - sx * dy1) / den
        a00 = q[2] - q[0] + a20 * q[2]; a10 = q[3] - q[1] + a20 * q[3]
        a01 = q[4] - q[0] + a21 * q[4]; a11 = q[5] - q[1] + a21 * q[5]
        fun length(x: Double, y: Double, z: Double) =
            sqrt(((x - mx * z) / focal).let { it * it } + ((y - my * z) / focal).let { it * it } + z * z)
        w = length(a00, a10, a20) / length(a01, a11, a21) * (C2 - C1)
    }

    /** Точка картинки (x от края звука) -> точка снимка. */
    inline fun <T> photo(x: Double, y: Double, use: (Double, Double) -> T): T {
        val u = x / w; val a = 2 * u - 1
        val v = (y + (1 - a * a) * (q[10] + q[11] * a) - C1) / (C2 - C1); val z = a20 * u + a21 * v + 1
        val px = (a00 * u + a01 * v + q[0]) / z - mx
        val py = (a10 * u + a11 * v + q[1]) / z - my
        val r = (px * px + py * py) / (mx * mx + my * my)
        val s = 1 + r * (q[8] + q[9] * r) / 100
        return use(mx + px * s, my + py * s)
    }

    /** Яркость снимка в точке картинки. */
    fun at(x: Double, y: Double): Float = photo(x, y) { sx, sy ->
        val fx = (sx - 0.5).coerceIn(0.0, g.w - 1.001)
        val fy = (sy - 0.5).coerceIn(0.0, g.h - 1.001)
        val i = fx.toInt(); val j = fy.toInt(); val p = (fx - i).toFloat(); val q = (fy - j).toFloat()
        (g[i, j] * (1 - p) + g[i + 1, j] * p) * (1 - q) + (g[i, j + 1] * (1 - p) + g[i + 1, j + 1] * p) * q
    }

    fun mean(xa: Double, xb: Double, ya: Double, yb: Double): Double {
        var s = 0.0
        for (i in 0..8) for (j in 0..8) s += at(xa + (xb - xa) * i / 8, ya + (yb - ya) * j / 8)
        return s / 81
    }

    val marked: Boolean get() {
        val paper = mean(0.0, THICK.toDouble(), END + 25.0, SQ - 25.0)
        val square = mean(20.0, THICK - 20.0, SQ + 20.0, SQ + THICK - 20.0)
        return paper - square > 0.5 * (paper - mean(0.3 * w, 0.7 * w, C2 - 20, C2 + 20))
    }
}

/** Место на полосе ([u] - доля ширины кода, [y]), где оно на снимке ([px], [py]), направление замера и его контраст. */
private class Trace(val u: Double, val y: Double, val px: Double, val py: Double, val dx: Double, val dy: Double, val contrast: Float)

/** Где на снимке на самом деле лежат толстые полосы и их концы. */
private fun traces(pose: Pose): List<Trace> {
    val w = pose.w
    val out = ArrayList<Trace>()
    fun add(u: Double, y: Double, x1: Double, y1: Double, ex: Double, ey: Double, contrast: Float) {
        val (ax, ay) = pose.photo(u * w - ex, y - ey) { a, b -> a to b }
        val (bx, by) = pose.photo(u * w + ex, y + ey) { a, b -> a to b }
        val l = hypot(bx - ax, by - ay)
        pose.photo(x1, y1) { px, py -> out += Trace(u, y, px, py, (bx - ax) / l, (by - ay) / l, contrast) }
    }
    val n = 48
    val h = THICK
    for (y in listOf(C1, C2)) {
        for (c in 0 until n) {
            val u = (c + 0.5) / n
            val dy = DoubleArray(61) { -h / 2.0 - 10 + it * (h + 20) / 60.0 }
            val s = FloatArray(61) { i -> var sum = 0f; for (k in -2..2) sum += pose.at((u + 0.2 * k / n) * w, y + dy[i]); sum / 5 }
            val hi = s.max(); val lo = s.min()
            var sum = 0.0; var at = 0.0
            for (i in s.indices) { val d = max(hi * 0.6f + lo * 0.4f - s[i], 0f); sum += d; at += d * dy[i] }
            add(u, y, u * w, y + at / max(sum, 1e-6), 0.0, 5.0, hi - lo)
        }
        for ((end, sign) in listOf(0.0 to 1, 1.0 to -1)) { // от белого внутрь полосы
            val s = FloatArray(121) { i -> var sum = 0f; for (k in 3..7) sum += pose.at(end * w + sign * (i * 0.5 - 30), y + (0.1 * k - 0.5) * h); sum / 5 }
            val t = (s.max() + s.min()) / 2
            val i = s.indexOfFirst { it < t }
            val e = if (i > 0) sign * ((i - (t - s[i]) / (s[i - 1] - s[i])) * 0.5 - 30) else 0.0
            add(end, y, end * w + e, y, 5.0, 0.0, s.max() - s.min())
        }
    }
    val enough = 0.4 * quantile(FloatArray(out.size) { out[it].contrast }.apply { sort() }, 0.5)
    return out.filter { it.contrast > enough } // закрытое и вышедшее за кадр не в счёт
}

/** Подбор [Pose] методом Гаусса-Ньютона, чтобы обе полосы и их концы встали на свои места. */
private fun straighten(start: Pose): Pose {
    var pose = start
    val n = start.q.size
    repeat(3) {
        val t = traces(pose)
        fun miss(p: Pose) = DoubleArray(t.size) { i -> t[i].run { p.photo(u * p.w, y) { x, y -> (x - px) * dx + (y - py) * dy } } }
        repeat(6) {
            val r = miss(pose)
            fun soft(e: Double) = 1 / sqrt(1 + (e / 1.5) * (e / 1.5)) // большие отклонения тянут слабее: и выбросы, и настоящий изгиб
            val weight = DoubleArray(r.size) { soft(r[it]) }
            val j = Array(n) { k -> miss(Pose(pose.g, pose.q.clone().also { it[k] += 0.01 }, pose.focal)).also { for (i in r.indices) it[i] = (it[i] - r[i]) / 0.01 } }
            val a = Array(n) { k -> DoubleArray(n + 1) { l -> // нормальные уравнения, справа - невязка
                val o = if (l < n) j[l] else r
                var s = 0.0; for (i in r.indices) s += weight[i] * j[k][i] * o[i]
                if (k >= n - WARP && (l == k || l == n)) s += STIFF * STIFF * soft(STIFF * pose.q[k]) * if (l == n) pose.q[k] else 1.0
                s
            } }
            val step = solve(a)
            pose = Pose(pose.g, DoubleArray(n) { pose.q[it] - step[it] }, pose.focal)
        }
    }
    return pose
}

/** Система уравнений [a] (последний столбец - правая часть) методом Гаусса. */
private fun solve(a: Array<DoubleArray>): DoubleArray {
    val n = a.size
    for (c in 0 until n) {
        val p = (c until n).maxByOrNull { abs(a[it][c]) }!!
        val t = a[c]; a[c] = a[p]; a[p] = t
        for (r in 0 until n) if (r != c) { val f = a[r][c] / a[c][c]; for (k in c..n) a[r][k] -= f * a[c][k] }
    }
    return DoubleArray(n) { a[it][n] / a[it][it] }
}

private fun smooth(x: FloatArray, sigma: Double): FloatArray {
    val r = (4 * sigma + 0.5).toInt()
    val k = FloatArray(2 * r + 1) { exp(-0.5 * ((it - r) / sigma) * ((it - r) / sigma)).toFloat() }
    val sum = k.sum()
    return FloatArray(x.size) { i -> var s = 0f; for (j in k.indices) s += k[j] * x[(i + j - r).coerceIn(0, x.size - 1)]; s / sum }
}

/** Сдвиги по времени [side] и по высоте [up], px картинки: 4 линии x столбцы; [w] - настоящая ширина кода. */
private class Guides(val side: List<FloatArray>, val up: List<FloatArray>, val w: Double)

/** Линии внутри кода. [dark] (x, столбец, y) - темнота снимка 0..1. Поправляет ширину [pose]. */
private fun guides(pose: Pose, cols: Int, dark: (Double, Int, Double) -> Float): Guides {
    val col = pose.w / cols
    val up = List(4) { FloatArray(cols) }; val light = List(4) { FloatArray(cols) }
    parallel(4) { g ->
        val y = GUIDES[g]
        val s = Array(49) { i -> FloatArray(cols) { dark((it + 0.5) * col, it, y + i - 24) } }
        val best = FloatArray(cols) { -1f }; val at = IntArray(cols) // линия чёрная по всей длине, звук рядом - нет
        for (k in -16..16) {
            val sum = smooth(FloatArray(cols) { c -> var t = 0f; for (i in k + 24 - LINE / 2..k + 24 + LINE / 2) t += s[i][c]; t }, STEP / col)
            for (c in 0 until cols) if (sum[c] > best[c]) { best[c] = sum[c]; at[c] = k }
        }
        val a = FloatArray(cols); val b = FloatArray(cols)
        for (c in 0 until cols) for (k in at[c] - LINE / 2 - WHITE..at[c] + LINE / 2 + WHITE) if (k in -24..24) {
            val d = max(s[k + 24][c] - 0.5f, 0f); a[c] += d * k; b[c] += d
        }
        val sigma = max(cols / 100.0, LINE / col)
        val sa = smooth(a, sigma); val sb = smooth(b, sigma)
        for (c in 0 until cols) {
            up[g][c] = if (sb[c] > 1e-3f) sa[c] / sb[c] else at[c].toFloat()
            var t = 0f; for (k in -3..3) t += dark((c + 0.5) * col, c, y + up[g][c] + k)
            light[g][c] = 1 - t / 7
        }
    }
    fun value(v: FloatArray, at: Double): Double { // между столбцами
        val p = at.coerceIn(0.0, cols - 1.001); val i = p.toInt()
        return v[i] + (p - i) * (v[i + 1] - v[i])
    }
    // ширина из пропорций неточна: берём ту, при которой разрывы встают через STEP
    val comb = smooth(FloatArray(cols) { c -> light.map { it[c] }.average().toFloat() }, 12 / col)
    val scale = SCALES.maxBy { r -> marks(pose.w * r).map { value(comb, it / r / col - 0.5) }.ifEmpty { listOf(0.0) }.average() }
    pose.w *= scale
    val found = light.map { t -> // место разрыва и его сдвиг
        marks(pose.w).mapNotNull { m ->
            val near = (0 until cols).filter { abs((it + 0.5) * col * scale - m) < STEP / 3 }
            val top = near.maxOf { t[it] }
            var a = 0.0; var b = 0.0
            for (c in near) { val d = max(t[c] - 0.5 * top, 0.0); a += d * ((c + 0.5) * col * scale - m); b += d }
            if (top > 0.3) m to a / b else null
        }
    }
    fun side(g: Int, x: Double): Double { // среднее ближайших разрывов
        var a = 0.0; var b = 1e-300
        for ((m, off) in found[g]) { val k = exp(-0.5 * ((x - m) / STEP) * ((x - m) / STEP)); a += k * off; b += k }
        return a / b
    }
    val w = pose.w - (0..3).map { side(it, pose.w) }.average()
    val s = List(4) { g -> FloatArray(cols) { side(g, (it + 0.5) * w / cols).toFloat() } }
    return Guides(s, List(4) { g -> FloatArray(cols) { value(up[g], ((it + 0.5) * w / cols + s[g][it]) / col / scale - 0.5).toFloat() } }, w)
}

/** Снимок -> код. [focal] - фокусное расстояние, px снимка: по нему из четырёх углов узнаются пропорции (длительность). */
fun readCode(g: Gray, focal: Double): Code {
    val (one, two) = thickBars(g)
    val poses = listOf(one to two, two to one).map { (t, b) -> // какая полоса верхняя
        val dx = b[0].x + b[1].x - t[0].x - t[1].x; val dy = b[0].y + b[1].y - t[0].y - t[1].y
        fun List<P>.leftToRight() = sortedBy { it.x * dy - it.y * dx }
        dy to Pose(g, (t.leftToRight() + b.leftToRight()).flatMap { listOf(it.x, it.y) }.toDoubleArray() + DoubleArray(WARP), focal)
    }
    // без квадрата верх там, где он на снимке
    val pose = straighten(poses.maxWith(compareBy({ it.second.marked }, { it.first })).second)
    var w = pose.w
    val px = max(hypot(one[0].x - one[1].x, one[0].y - one[1].y), hypot(two[0].x - two[1].x, two[0].y - two[1].y))
    val cols = min(px, w).toInt()
    // длиннее листа код не бывает (запас - на неточность пропорций): это не он, а на его чтение не хватило бы памяти
    if (cols < 50 || w > 1.3 * MAX_SECONDS * COLS) throw NoCodeException()
    fun x(c: Int) = (c + 0.5) * w / cols

    // остаток изгиба: насколько середины толстых полос ушли от прямой, по столбцам
    val (bend1, bend2) = listOf(C1, C2).map { mid ->
        smooth(FloatArray(cols) { c ->
            val s = FloatArray(41) { pose.at(x(c), mid - THICK / 2 - 10 + it * (THICK + 20) / 40.0) }
            val level = s.max() * 0.6f + s.min() * 0.4f
            var sum = 0f; var at = 0f
            for (i in s.indices) { val d = max(level - s[i], 0f); sum += d; at += d * (i - 20) * (THICK + 20) / 40f }
            at / max(sum, 1e-6f)
        }, cols / 100.0)
    }
    fun at(x: Double, c: Int, y: Double) = pose.at(x, y + bend1[c] + (bend2[c] - bend1[c]) * (y - C1) / (C2 - C1))
    fun level(from: Double, to: Double) = smooth(FloatArray(cols) { c ->
        var s = 0f; for (i in 0..8) s += at(x(c), c, from + (to - from) * i / 8); s / 9
    }, cols / 60.0)
    val paper1 = level(TOP - 45.0, TOP - 20.0); val paper2 = level(END + 20.0, SQ - 20.0)
    val ink1 = level(C1 - 25, C1 + 25); val ink2 = level(C2 - 25, C2 + 25)

    fun dark(x: Double, c: Int, y: Double): Float { // свет неровный: уровни между верхом и низом
        val u = ((y - C1) / (C2 - C1)).toFloat()
        val p = paper1[c] * (1 - u) + paper2[c] * u
        return (p - at(x, c, y)) / max(p - ink1[c] * (1 - u) - ink2[c] * u, 1f)
    }
    val lines = guides(pose, cols, ::dark)
    w = lines.w

    val sub = max(1, ceil(px / w * AREA / ROWS).toInt()) // пикселей снимка на строку
    val v = FloatArray(ROWS * cols)
    parallel(ROWS - 8) { n -> // крайние 4 строки пусты: белое у меток и его размытый край
        val r = n + 4
        val sum = FloatArray(cols)
        for (i in 0 until sub) {
            val s = (r * sub + i + 0.5) * AREA / (ROWS * sub)
            val y = A0 + s + (s / PART).toInt() * SEAM
            val near = FloatArray(4) { a -> // между линиями - кубическая кривая
                var t = 1.0; for (b in 0..3) if (b != a) t *= (y - GUIDES[b]) / (GUIDES[a] - GUIDES[b]); t.toFloat()
            }
            for (c in 0 until cols) {
                var dx = 0f; var dy = 0f
                for (g in 0..3) { dx += near[g] * lines.side[g][c]; dy += near[g] * lines.up[g][c] }
                sum[c] += dark(x(c) + dx, c, y + dy)
            }
        }
        for (c in 0 until cols) {
            val seen = (sum[c] / sub).coerceIn(0f, 1f)
            var i = 0
            while (i < 7 && seen > SEEN[i + 1]) i++
            val ink = (i + (seen - SEEN[i]) / (SEEN[i + 1] - SEEN[i])) / 8
            v[(ROWS - 1 - r) * cols + c] = ((ink - INK0 - 0.04f) / (1 - INK0 - 0.04f)).coerceIn(0f, 1f)
        }
    }
    return Code(cols, v, w / COLS)
}

/** Это сама картинка из [encode], а не снимок: размер её, полосы и белое точно на своих местах. Пересжатие в JPEG не мешает. */
fun isPage(g: Gray): Boolean {
    if (g.h != SQ + THICK + TOP || g.w <= 2 * SIDE) return false
    val end = SIDE + length(g)
    return end > SIDE + THICK && (SIDE + 4 until g.w - SIDE - 4).all { x ->
        g[x, TOP / 2] > 205 && g[x, TOP + THICK + GAP / 2] > 205 &&
            listOf(C1, C2).all { y -> x in end - 4..end + 4 || if (x < end) g[x, y.toInt()] < 50 else g[x, y.toInt()] > 205 }
    } && (0 until g.h).all { g[SIDE / 2, it] > 205 && g[g.w - SIDE / 2, it] > 205 }
}

/** Длина верхней полосы, она же - звука: у короткой части справа остаётся пустое место. */
private fun length(g: Gray) = ((SIDE + 4 until g.w - SIDE).firstOrNull { g[it, C1.toInt()] > 127 } ?: (g.w - SIDE)) - SIDE

/** Код прямо из картинки, которую сделал [encode], без снимка: послушать, что в ней записано. */
fun readPage(g: Gray): Code {
    val cols = length(g)
    val v = FloatArray(ROWS * cols)
    for (y in 0 until AREA) {
        val at = (ROWS - 1 - y * ROWS / AREA) * cols
        for (c in 0 until cols) {
            val ink = 1 - g[SIDE + c, A0 + y + y / PART * SEAM] / 255f
            v[at + c] += maxOf(0f, (ink - INK0) / (1 - INK0)) * ROWS / AREA
        }
    }
    return Code(cols, v, cols / COLS)
}
