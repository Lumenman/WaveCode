package app.wavecode

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import app.wavecode.core.COLS
import app.wavecode.core.Code
import app.wavecode.core.Gray
import app.wavecode.core.MAX_SECONDS
import app.wavecode.core.MIN_SECONDS
import app.wavecode.core.NoCodeException
import app.wavecode.core.ROWS
import app.wavecode.core.SIDE
import app.wavecode.core.SR
import app.wavecode.core.TEXT_X
import app.wavecode.core.TEXT_Y
import app.wavecode.core.encode
import app.wavecode.core.isPage
import app.wavecode.core.peak
import app.wavecode.core.readCode
import app.wavecode.core.readPage
import app.wavecode.core.samples
import app.wavecode.core.synth
import app.wavecode.core.wav
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

private const val PHOTO = 1
private const val OPEN = 2
private val PARTS = listOf(10, 15, 20, MAX_SECONDS) // секунд звука на листе, на выбор

/** Картинка на экране и её место в звуке, мс; [side] и [end] - где на ней начало и конец звука, доли ширины. */
private class Page(val image: Bitmap, val from: Int, val ms: Int, val side: Float, val end: Float)

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var player: Player? = null
    private var pages = emptyList<Page>()
    private var title = "" // имя для сохранённого звука
    @Volatile private var recording = false
    private var opening = false // идёт работа, начатая кнопкой «Открыть», она же её остановит
    @Volatile private var cancelled = false
    private var held: Page? = null // картинка, на которую опустили палец, и где
    private var down = 0f
    private var before = -1 // место в звуке до касания; -1 - возвращать нечего
    private var zoom = 1f // увеличение картинки и её сдвиг, px экрана
    private var pan = 0f
    private var span = 0f // между двумя пальцами и их середина от центра; 0 - двух пальцев нет
    private var middle = 0f
    private var scaling = false // пальцы разошлись или сошлись заметно, а не просто двигают картинку
    private var seen = true // курсор был на экране: на ходу вид листается за ним, только пока картинку не отодвинули
    private var photo: Uri? = null // куда приложение камеры пишет снимок

    private val picture by lazy { findViewById<ImageView>(R.id.picture) }
    private val cursor by lazy { findViewById<View>(R.id.cursor) }
    private val seek by lazy { findViewById<SeekBar>(R.id.seek) }
    private val status by lazy { findViewById<TextView>(R.id.status) }
    private val play by lazy { findViewById<View>(R.id.play) }
    private val photoButton by lazy { findViewById<View>(R.id.photo) }
    private val recordButton by lazy { findViewById<View>(R.id.record) }
    private val openButton by lazy { findViewById<View>(R.id.open) }
    private val saveButton by lazy { findViewById<View>(R.id.save) }
    private val settingsButton by lazy { findViewById<View>(R.id.settings) }

    private val settings by lazy { getPreferences(MODE_PRIVATE) }
    private val part get() = settings.getInt("part", MAX_SECONDS)
    private val more get() = settings.getBoolean("more", false) // продолжать на следующих листах
    private val limit get() = if (more) LIMIT else part

    @SuppressLint("ClickableViewAccessibility") // то же самое делает доступная полоса перемотки
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        arrange(resources.configuration)
        photo = state?.getParcelable("photo")
        seek.isEnabled = false // из разметки это читают только кнопки с текстом
        enable(play, false)
        enable(saveButton, false)
        photoButton.setOnClickListener { takePhoto() }
        openButton.setOnClickListener {
            if (opening) stopOpening()
            // не GET_CONTENT: выбор фото прячет имена файлов, а по ним - порядок
            else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "audio/*")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), OPEN)
        }
        recordButton.setOnClickListener { if (recording) stopRecording() else startRecording() }
        saveButton.setOnClickListener { saveSound() }
        settingsButton.setOnClickListener { askSettings() }
        findViewById<View>(R.id.help).setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.help).setMessage(getText(R.string.help_text)).setPositiveButton(android.R.string.ok, null).show()
        }
        play.setOnClickListener { player?.run { if (playing) pause() else play() }; refresh() }
        (picture.parent as View).setOnTouchListener { _, e -> touch(e); true } // не сама картинка: увеличенная, она пересчитала бы координаты
        picture.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> picture.post { refresh() } } // поворот экрана
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, ms: Int, fromUser: Boolean) { if (fromUser) moveTo(ms) }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
        })
    }

    override fun onConfigurationChanged(new: Configuration) {
        super.onConfigurationChanged(new)
        arrange(new)
    }

    /** Лёжа значки и справка стоят столбиком справа, а строка состояния - рядом с полосой: высота нужна картинке. */
    private fun arrange(c: Configuration) {
        val land = c.orientation == Configuration.ORIENTATION_LANDSCAPE
        val fill = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
        fun group(id: Int) = findViewById<LinearLayout>(id)
        fun place(v: View, w: Int, h: Int, weight: Float = 0f) { v.layoutParams = LinearLayout.LayoutParams(w, h, weight) }
        val icons = group(R.id.icons)
        val line = group(R.id.line)
        val help = findViewById<View>(R.id.help)
        for (v in listOf(settingsButton, help)) {
            (v.parent as ViewGroup).removeView(v)
            (if (land) icons else line).addView(v)
        }
        group(R.id.screen).orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        group(R.id.controls).orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        icons.orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (land) {
            place(group(R.id.work), 0, fill, 1f)
            place(icons, dp(72), fill)
            place(group(R.id.bar), 0, wrap, 3f)
            place(line, 0, wrap, 2f)
            for (v in listOf(photoButton, recordButton, openButton, settingsButton, help)) place(v, fill, 0, 1f)
        } else {
            place(group(R.id.work), fill, 0, 1f)
            place(icons, fill, wrap)
            place(group(R.id.bar), fill, wrap)
            place(line, fill, wrap)
            for (v in listOf(photoButton, recordButton, openButton)) place(v, 0, dp(64), 1f)
            place(settingsButton, dp(48), dp(48))
            place(help, dp(36), dp(48))
            (settingsButton.layoutParams as ViewGroup.MarginLayoutParams).marginEnd = dp(-12) // вплотную к справке, а она - под дискетой
            (help.layoutParams as ViewGroup.MarginLayoutParams).marginEnd = dp(10)
        }
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putParcelable("photo", photo)
    }

    override fun onPause() {
        super.onPause()
        stopRecording() // в фоне микрофон недоступен; записанное становится кодом
        player?.pause()
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        recording = false
        cancelled = true
        worker.shutdownNow()
        player?.release()
        player = null
    }

    /** Снимает обычная камера телефона: полное разрешение и автофокус без своего кода. Снимок остаётся в галерее. */
    private fun takePhoto() {
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "WaveCode_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/WaveCode")
        }) ?: return status.setText(R.string.no_camera)
        photo = uri
        try {
            startActivityForResult(Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION), PHOTO)
        } catch (_: ActivityNotFoundException) {
            contentResolver.delete(uri, null, null)
            status.setText(R.string.no_camera)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == OPEN) {
            if (result == RESULT_OK) open(data?.clipData?.run { List(itemCount) { getItemAt(it).uri } } ?: listOfNotNull(data?.data))
            return
        }
        val uri = photo ?: return
        if (result == RESULT_OK) load(listOf(uri)) else contentResolver.delete(uri, null, null) // пустая запись об отменённом снимке
    }

    /** Снимки читаются, звук становится кодом; вперемешку системный выбор файлов не запретить, поэтому проверка здесь. */
    private fun open(uris: List<Uri>) {
        val sounds = uris.count { contentResolver.getType(it)?.startsWith("audio/") == true }
        when {
            uris.isEmpty() -> {}
            sounds == 0 -> load(uris)
            uris.size == 1 -> openSound(uris[0])
            else -> AlertDialog.Builder(this).setMessage(R.string.pick_one).setPositiveButton(android.R.string.ok, null).show()
        }
    }

    /** Снимки по порядку имён: первый можно слушать сразу, остальные дочитываются и встают в конец. */
    private fun load(uris: List<Uri>) {
        work(R.string.working) {
            // shortcut: весь звук и картинки в памяти, около 12 МБ на снимок; для сотни снимков хранить на диске
            var gain = 0f
            val shown = mutableListOf<Page>()
            val bad = mutableListOf<String>()
            var time = ""
            var title = ""
            // имена с номером части или временем съёмки; сначала короткие: IMG_9999 раньше IMG_10000
            val files = uris.map { it to (name(it) ?: "") }.sortedWith(compareBy({ it.second.length }, { it.second }))
            for ((i, file) in files.withIndex()) {
                if (cancelled) break
                if (files.size > 1) runOnUiThread { if (!cancelled) status.text = getString(R.string.working_many, i + 1, files.size) }
                try {
                    val t0 = System.nanoTime()
                    val code = read(file.first)
                    if (cancelled) break
                    val t1 = System.nanoTime()
                    val x = synth(code)
                    if (cancelled) break
                    // громкость задаёт первый снимок, иначе она прыгает на стыках; запас 6 дБ - на снимки громче него
                    gain = if (files.size == 1) 0.9f / peak(x) else if (shown.isEmpty()) 0.45f / peak(x) else minOf(gain, 1.8f / peak(x))
                    val sound = samples(x, gain)
                    if (shown.isEmpty()) title = file.second.substringBeforeLast('.')
                        .run { if (files.size > 1) replace(Regex("_\\d+of\\d+$"), "") else this } // «песня_1of3» -> «песня»
                    shown += Page(image(code), shown.lastOrNull()?.run { from + ms } ?: 0, (x.size * 1000L / SR).toInt(), 0f, 1f)
                    val ready = shown.toList()
                    val name = title
                    runOnUiThread {
                        if (!isDestroyed) {
                            add(ready, listOf(sound), name)
                            refresh()
                        }
                    }
                    time = getString(R.string.done, code.seconds, (t1 - t0) / 1e9, (System.nanoTime() - t1) / 1e9)
                } catch (e: Exception) {
                    if (files.size == 1) throw e
                    bad += file.second
                }
            }
            var text = if (files.size == 1) time else getString(R.string.read_many, shown.size, files.size, (shown.lastOrNull()?.run { from + ms } ?: 0) / 1000.0)
            if (bad.isNotEmpty()) text += " " + getString(R.string.bad, bad.joinToString())
            if (cancelled && shown.isEmpty()) text = getString(R.string.cancelled);
            { status.text = text }
        }
        stoppable()
    }

    private fun stoppable() {
        opening = true
        mark(openButton, true, R.string.open_file)
        enable(openButton, true)
    }

    /** Прочитанные снимки остаются; начатое бросается, как только закончится текущий шаг. */
    private fun stopOpening() {
        cancelled = true
        enable(openButton, false) // до конца работы, включит busy
        status.setText(R.string.stopping)
    }

    /** Пристраивает страницы и их звук в конец; [show] - все страницы вместе с новыми. */
    private fun add(show: List<Page>, sounds: List<ShortArray>, name: String) {
        val p = player ?: Player { refresh() }.also { player = it }
        p.more = opening
        for (x in sounds) p.add(x)
        if (pages.isEmpty()) {
            findViewById<View>(R.id.progress).visibility = View.GONE
            picture.scaleType = if (show[0].side > 0) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.FIT_XY
            seek.isEnabled = true
            enable(play, true)
        }
        pages = show
        title = name
        enable(saveButton, !opening) // файл один на все снимки, поэтому после последнего
        seek.max = p.duration
        refresh()
    }

    private fun name(uri: Uri): String? = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }

    /** Долгая работа вне экрана; [task] возвращает то, что потом сделать на экране. */
    private fun work(what: Int, task: () -> () -> Unit) {
        cancelled = false
        zoom = 1f
        player?.pause()
        refresh() // кнопка снова «Слушать»
        player?.release()
        player = null
        pages = emptyList()
        picture.setImageDrawable(null)
        busy(true)
        status.setText(what)
        worker.execute {
            val show = try {
                task()
            } catch (_: NoCodeException) {
                { status.setText(R.string.no_code) }
            } catch (e: Exception) {
                { status.text = getString(R.string.failed, e.toString()) }
            } catch (e: OutOfMemoryError) {
                { status.text = getString(R.string.failed, e.toString()) }
            }
            runOnUiThread { if (!isDestroyed) { busy(false); show() } }
        }
    }

    // --- создание кода ---

    /** Сколько звука на листе и можно ли продолжать на следующих. */
    private fun askSettings() {
        val row = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL } // в строку: лёжа экран низкий
        for (n in PARTS) row.addView(RadioButton(this).apply { id = n; text = n.toString() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.check(part)
        val next = CheckBox(this).apply { setText(R.string.sheet_more); isChecked = more }
        val side = (24 * resources.displayMetrics.density).toInt()
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, side / 3, side, 0)
            addView(TextView(context).apply { setText(R.string.sheet_part) })
            addView(row)
            addView(next)
        }
        AlertDialog.Builder(this).setTitle(R.string.settings).setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ -> settings.edit().putInt("part", row.checkedRadioButtonId).putBoolean("more", next.isChecked).apply() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 0)
        recording = true
        val part = part; val limit = limit
        work(R.string.record) {
            val x = try {
                record(limit, { recording }) { s -> runOnUiThread { if (recording) status.text = getString(R.string.recording, s, limit) } }
            } finally {
                runOnUiThread { stopRecording() } // вышел предел или ошибка
            }
            create(x, SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(Date()), part)
        }
        status.text = getString(R.string.recording, 0, limit)
        mark(recordButton, true, R.string.record)
        enable(recordButton, true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        status.setText(R.string.making)
        mark(recordButton, false, R.string.record)
        enable(recordButton, false) // до конца работы, включит busy
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(request, permissions, results)
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording() else status.setText(R.string.no_mic)
    }

    private fun openSound(uri: Uri) {
        val part = part; val limit = limit
        work(R.string.making) {
            val name = name(uri)?.substringBeforeLast('.') ?: "WaveCode"
            val sound = decode(this, uri, limit) { !stopped() }
            if (stopped()) { { discard(emptyList()) } }
            else sound?.let { (x, long) -> create(x, name, part, if (!long) "" else if (limit == LIMIT) getString(R.string.cut, LIMIT / 60) else getString(R.string.cut_sheet, limit)) } ?: { status.setText(R.string.no_sound) }
        }
        stoppable()
    }

    /** Остановил пользователь; закрытие экрана создание кода не отменяет: записанное пропало бы. */
    private fun stopped() = cancelled && !isDestroyed

    /** Остановленное создание кода не оставляет ничего, даже уже сохранённых картинок. */
    private fun discard(saved: List<Uri>) {
        for (uri in saved) contentResolver.delete(uri, null, null)
        picture.setImageDrawable(null)
        status.setText(R.string.cancelled)
    }

    /** Звук -> картинки в галерее по [part] секунд -> что показать; [note] - что ещё сказать пользователю. */
    private fun create(x: FloatArray, name: String, part: Int, note: String = ""): () -> Unit {
        if (x.size < MIN_SECONDS * SR) return { status.text = getString(R.string.too_short, MIN_SECONDS) }
        val codes = encode(x, part)
        val shown = mutableListOf<Page>()
        val saved = mutableListOf<Uri>()
        for ((i, g) in codes.withIndex()) {
            if (stopped()) return { discard(saved) }
            val cols = readPage(g).cols // без пустого места после звука
            val page = page(g, name, i + 1, codes.size, cols / COLS)
            val file = (if (codes.size == 1) name else "${name}_${i + 1}of${codes.size}") + ".png"
            saved += save(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, file, "image/png", "Pictures/WaveCode") {
                if (!page.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException(file)
            }
            val k = minOf(1.0, sqrt(2e6 / (page.width * page.height))) // для экрана хватает, а все листы трёх минут должны влезть в память
            val small = Bitmap.createScaledBitmap(page, (page.width * k).toInt(), (page.height * k).toInt(), true)
            if (small !== page) page.recycle()
            shown += Page(small, shown.lastOrNull()?.run { from + ms } ?: 0,
                (cols / COLS * 1000).toInt(), SIDE.toFloat() / g.w, (SIDE + cols).toFloat() / g.w)
        }
        val text = "${getString(R.string.saved, x.size / SR.toDouble(), codes.size)} $note".trim()
        runOnUiThread { // картинки готовы, звук ещё считается
            picture.scaleType = ImageView.ScaleType.FIT_CENTER
            picture.setImageBitmap(shown[0].image)
        }
        val sounds = codes.map { if (stopped()) return { discard(saved) }; synth(readPage(it)) } // то, что записано в картинке, а не исходный звук
        val gain = 0.9f / sounds.maxOf { peak(it) }
        val ready = sounds.map { samples(it, gain) }
        return { if (stopped()) discard(saved) else { add(shown, ready, name); status.text = text } }
    }

    /** Код с подписью справа от образцов серого; на самых коротких кодах для неё нет места. */
    private fun page(g: Gray, name: String, i: Int, n: Int, seconds: Double): Bitmap {
        val page = Bitmap.createBitmap(g.w, g.h, Bitmap.Config.ARGB_8888)
        val row = IntArray(g.w)
        for (y in 0 until g.h) {
            for (x in row.indices) row[x] = 0xFF shl 24 or (g[x, y] * 0x010101)
            page.setPixels(row, 0, g.w, 0, y, g.w, 1)
        }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 64f }
        val tail = "   " + getString(R.string.caption, i, n, seconds)
        val room = g.w - TEXT_X - 20 - paint.measureText(tail)
        if (room > 0) Canvas(page).drawText(TextUtils.ellipsize(name, paint, room, TextUtils.TruncateAt.END).toString() + tail,
            TEXT_X.toFloat(), TEXT_Y - (paint.ascent() + paint.descent()) / 2, paint)
        return page
    }

    /** Всё, что сейчас можно прослушать, - одним WAV; звук при этом не прерывается. */
    private fun saveSound() {
        val p = player ?: return
        val sound = p.sound
        val file = "${title.ifEmpty { "WaveCode" }}.wav"
        enable(saveButton, false)
        worker.execute {
            val text = try {
                val uri = save(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, file, "audio/x-wav", "Music/WaveCode") { wav(sound, it) }
                getString(R.string.sound_saved, name(uri) ?: file) // занятое имя система дополняет номером
            } catch (e: Exception) {
                getString(R.string.failed, e.toString())
            }
            runOnUiThread { if (player === p) { enable(saveButton, true); status.text = text } } // иначе на экране уже другое
        }
    }

    private fun save(where: Uri, file: String, type: String, folder: String, write: (OutputStream) -> Unit): Uri {
        val uri = contentResolver.insert(where, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file)
            put(MediaStore.MediaColumns.MIME_TYPE, type)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        }) ?: throw IOException(file)
        try {
            contentResolver.openOutputStream(uri)!!.use(write)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null) // недописанный файл
            throw e
        }
        return uri
    }

    // --- чтение кода ---

    private fun read(uri: Uri): Code {
        val lens = contentResolver.openInputStream(uri)!!.use { ExifInterface(it) }
            .getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).takeIf { it > 0 } ?: 26 // обычная камера телефона
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            var n = 1
            while (info.size.width / n * (info.size.height / n) > 30_000_000) n *= 2 // снимок 108 Мп не влезет в память
            d.setTargetSampleSize(n)
        }
        val g = Gray(bitmap.width, bitmap.height)
        val row = IntArray(g.w)
        for (y in 0 until g.h) {
            bitmap.getPixels(row, 0, g.w, 0, y, g.w, 1)
            for (x in row.indices) {
                val p = row[x]
                g.px[y * g.w + x] = (((p shr 16 and 255) * 299 + (p shr 8 and 255) * 587 + (p and 255) * 114) / 1000).toByte()
            }
        }
        bitmap.recycle()
        if (isPage(g)) return readPage(g) // готовая картинка: поправка на печать её только испортит
        return readCode(g, lens / 43.27 * hypot(g.w.toDouble(), g.h.toDouble()))
    }

    private fun image(code: Code) = Bitmap.createBitmap(IntArray(code.v.size) {
        val v = 255 - (code.v[(ROWS - 1 - it / code.cols) * code.cols + it % code.cols] * 255).toInt()
        0xFF shl 24 or (v * 0x010101)
    }, code.cols, ROWS, Bitmap.Config.ARGB_8888)

    /** Бледность значка задаём сами: Android 17 не перекрашивает его в неактивной кнопке. */
    private fun enable(icon: View, on: Boolean) {
        icon.isEnabled = on
        icon.alpha = if (on) 1f else 0.38f
    }

    /** Второй значок кнопки (пауза, остановка) и подпись к нему. */
    private fun mark(icon: View, on: Boolean, off: Int, stop: Int = R.string.stop) {
        if (icon.isActivated == on) return
        icon.isActivated = on
        icon.contentDescription = getText(if (on) stop else off)
        icon.tooltipText = icon.contentDescription
    }

    private fun busy(on: Boolean) {
        findViewById<View>(R.id.progress).visibility = if (on) View.VISIBLE else View.GONE
        for (b in listOf(photoButton, recordButton, openButton, settingsButton)) enable(b, !on)
        enable(saveButton, !on && player != null)
        if (!on && opening) {
            opening = false
            player?.more = false
            mark(openButton, false, R.string.open_file)
        }
        if (on) {
            cursor.visibility = View.GONE
            seek.isEnabled = false
            enable(play, false)
        }
    }

    private fun moveTo(ms: Int) {
        player?.seek(ms)
        refresh(true)
    }

    /** Страница, которая звучит на [ms], ширина её картинки на экране и насколько её можно увеличить: пока по высоте видна вся, с полосами. */
    private fun pageAt(ms: Int) = pages.last { it.from <= ms }
    private fun width(p: Page) = if (picture.scaleType == ImageView.ScaleType.FIT_XY) picture.width.toFloat()
        else minOf(picture.width.toFloat(), picture.height * p.image.width / p.image.height.toFloat())
    private fun limit(p: Page) = if (picture.scaleType == ImageView.ScaleType.FIT_XY) 1f
        else maxOf(1f, picture.height / (width(p) * p.image.height / p.image.width))

    /** На сколько увеличенную картинку можно сдвинуть в каждую сторону. */
    private fun room(p: Page) = maxOf(0f, (width(p) * zoom - picture.width) / 2)

    /**
     * Палец на картинке - место в звуке, в пределах той, на которую его опустили. Доведённый до её края - соседняя картинка:
     * начало следующей или конец предыдущей (за 2 с, иначе на ходу звук сразу вернулся бы обратно). Увеличенная сперва листается сама.
     */
    private fun touch(e: MotionEvent) {
        val position = player?.position ?: return
        if (e.pointerCount > 1) return pinch(e, position)
        span = 0f
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        if (e.action == MotionEvent.ACTION_DOWN) { held = pageAt(position); down = e.x; before = -1 }
        val p = held ?: return
        val drag = abs(e.x - down) > slop // касание у края картинку не меняет
        if (before < 0) {
            if (!drag && e.action != MotionEvent.ACTION_UP) return // может быть, сейчас ляжет второй палец
            before = position
        }
        val u = ((e.x - picture.width / 2f - pan) / zoom / width(p) + 0.5f - p.side) / (p.end - p.side)
        val edge = 16 * resources.displayMetrics.density
        val left = drag && e.x < edge
        val right = drag && e.x > picture.width - edge
        val more = left && u > 0 && pan < room(p) || right && u < 1 && pan > -room(p) // увеличенная видна не до конца
        val to = when {
            more -> null
            (left || drag && u <= 0) && p.from > 0 -> maxOf(pageAt(p.from - 1).from, p.from - 2000)
            (right || drag && u >= 1) && p !== pages.last() -> p.from + p.ms
            else -> null
        }
        if (more || to != null) held = null // одно движение - один шаг
        moveTo(to ?: (p.from + (u * p.ms).toInt().coerceIn(0, p.ms - 1)))
        if (more) { pan += (if (left) 0.8f else -0.8f) * picture.width; refresh() }
    }

    /** Два пальца увеличивают и двигают картинку; место в звуке остаётся, каким было до касания. */
    private fun pinch(e: MotionEvent, position: Int) {
        held = null
        if (before >= 0) { player?.seek(before); before = -1 }
        val x = (e.getX(0) + e.getX(1)) / 2 - picture.width / 2f
        val size = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        val move = e.actionMasked == MotionEvent.ACTION_MOVE
        if (move && span > 0) {
            if (!scaling && abs(size - span) > ViewConfiguration.get(this).scaledTouchSlop) { scaling = true; span = size }
            val old = zoom
            if (scaling) zoom = (zoom * size / span).coerceIn(1f, limit(pageAt(position)))
            pan = x - (middle - pan) * zoom / old
        }
        middle = x
        if (!move) { span = 0f; scaling = false } // пальцев стало больше или меньше: мерить заново
        else if (scaling || span == 0f) span = size
        refresh()
    }

    /** Картинка, курсор, полоса и кнопка - по состоянию проигрывателя; пока играет, повторяется каждый кадр. [moved] - сменилось место в звуке. */
    private fun refresh(moved: Boolean = false) {
        val p = player ?: return
        cursor.visibility = View.VISIBLE
        val page = pageAt(p.position)
        if ((picture.drawable as? BitmapDrawable)?.bitmap !== page.image) { picture.setImageBitmap(page.image); seen = true }
        val w = width(page)
        val u = ((p.position - page.from) / page.ms.toFloat()).coerceAtMost(1f)
        zoom = zoom.coerceIn(1f, limit(page)) // после поворота экрана
        val at = picture.width / 2f + w * zoom * (page.side + u * (page.end - page.side) - 0.5f)
        val screen = 0f..picture.width.toFloat()
        if (span == 0f && (moved || p.playing && seen) && at + pan !in screen) pan = 0.1f * picture.width - at // курсор ушёл за край: листаем за ним
        pan = pan.coerceIn(-room(page), room(page))
        seen = at + pan in screen
        picture.scaleX = zoom
        picture.scaleY = zoom
        picture.translationX = pan
        cursor.translationX = at + pan
        cursor.scaleY = if (page.side > 0) w * zoom * page.image.height / page.image.width / picture.height else 1f
        seek.progress = p.position
        mark(play, p.playing, R.string.play, R.string.pause)
        picture.keepScreenOn = p.playing // погасший экран остановил бы звук
        picture.removeCallbacks(tick)
        if (p.playing) picture.postOnAnimation(tick)
    }

    private val tick = Runnable { refresh() }
}
