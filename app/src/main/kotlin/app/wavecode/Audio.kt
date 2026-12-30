package app.wavecode

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import app.wavecode.core.SR
import app.wavecode.core.resample
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/** shortcut: не больше 3 минут звука; весь спектр лежит в памяти, для длинных записей кодировать по частям. */
const val LIMIT = 180

/** Пишет с микрофона, пока [on] и не вышло [limit] секунд; [tick] получает секунды. Разрешение спрашивает экран. */
@SuppressLint("MissingPermission")
fun record(limit: Int, on: () -> Boolean, tick: (Int) -> Unit): FloatArray {
    val size = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val mic = AudioRecord(MediaRecorder.AudioSource.MIC, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(size, 2 * SR))
    try {
        check(mic.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord" }
        mic.startRecording()
        val x = FloatArray(limit * SR)
        val b = ShortArray(SR / 10)
        var n = 0
        while (on() && n < x.size) {
            val got = mic.read(b, 0, minOf(b.size, x.size - n))
            check(got > 0) { "AudioRecord: $got" }
            for (i in 0 until got) x[n + i] = b[i] / 32768f
            if ((n + got) / SR > n / SR) tick((n + got) / SR)
            n += got
        }
        return x.copyOf(n)
    } finally {
        mic.release()
    }
}

/** Звуковой файл -> моно с частотой SR и признак, что взято только начало, [limit] секунд; null - звука в файле нет или [on] велел бросить. */
fun decode(context: Context, uri: Uri, limit: Int, on: () -> Boolean): Pair<FloatArray, Boolean>? {
    val file = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        file.setDataSource(context, uri, null)
        val track = (0 until file.trackCount).firstOrNull { file.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") } ?: return null
        file.selectTrack(track)
        val format = file.getTrackFormat(track)
        val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec = c
        c.configure(format, null, null, 0)
        c.start()
        var x = FloatArray(30 * SR)
        var n = 0
        var rate = SR
        var fed = false
        val info = MediaCodec.BufferInfo()
        while (on()) {
            if (!fed) {
                val i = c.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val size = file.readSampleData(c.getInputBuffer(i)!!, 0)
                    fed = size < 0
                    if (fed) c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    else c.queueInputBuffer(i, 0, size, file.sampleTime, 0)
                    file.advance()
                }
            }
            val o = c.dequeueOutputBuffer(info, 10_000)
            if (o < 0) continue
            val out = c.getOutputFormat(o)
            rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val (bytes, sample) = pcm(out.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT))
            val b = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
            val frames = info.size / bytes / channels
            if (n + frames > x.size) x = x.copyOf(max(2 * x.size, n + frames))
            for (f in 0 until frames) {
                var s = 0f
                for (k in 0 until channels) s += b.sample(info.offset + (f * channels + k) * bytes)
                x[n++] = s / channels
            }
            c.releaseOutputBuffer(o, false)
            val long = n > limit * rate
            if (long || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return resample(x.copyOf(minOf(n, limit * rate)), rate) to long
        }
        return null
    } finally {
        codec?.release()
        file.release()
    }
}

/** Вид отсчётов, которые отдаёт декодер -> (байтов в отсчёте, чтение отсчёта). */
private fun pcm(encoding: Int): Pair<Int, ByteBuffer.(Int) -> Float> = when (encoding) {
    AudioFormat.ENCODING_PCM_16BIT -> 2 to { getShort(it) / 32768f }
    AudioFormat.ENCODING_PCM_FLOAT -> 4 to { getFloat(it) }
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3 to { ((get(it + 2).toInt() shl 16) or (getShort(it).toInt() and 0xFFFF)) / 8388608f }
    AudioFormat.ENCODING_PCM_32BIT -> 4 to { getInt(it) / 2147483648f }
    else -> error("PCM $encoding")
}

/** Играет звук из памяти. [add] пристраивает продолжение на ходу: поток один, на стыке нет паузы. Только для главного потока. */
class Player(private val ended: () -> Unit) {
    // запас - секунда: на столько может задержаться главный поток
    private val track = AudioTrack(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
        AudioFormat.Builder().setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
        2 * SR, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
    private val handler = Handler(Looper.getMainLooper())
    private val parts = mutableListOf<ShortArray>()
    private val silence = ShortArray(SR)
    private var size = 0 // всё ниже - в отсчётах
    private var from = 0 // откуда track начал играть
    private var next = 0 // что писать в него дальше

    /** Будет продолжение: доиграв готовое, ждать его, а не заканчивать. */
    var more = false
    var playing = false
        private set
    val duration get() = ms(size)
    val position get() = ms(at())
    val sound get() = parts.toList()

    fun add(x: ShortArray) { parts += x; size += x.size }

    fun play() {
        if (playing) return
        if (from == size && !more) from = 0
        next = from
        playing = true
        fill()
        track.play()
        handler.postDelayed(pump, 50)
    }

    fun pause() {
        if (!playing) return
        from = at()
        playing = false
        handler.removeCallbacks(pump)
        track.pause()
        track.flush()
    }

    fun seek(ms: Int) {
        val go = playing
        pause()
        from = ((ms * SR.toLong() + 999) / 1000).toInt().coerceIn(0, size) // вверх, иначе position вернёт ms - 1
        if (go) play()
    }

    fun release() {
        pause()
        track.release()
    }

    private val pump = object : Runnable {
        override fun run() {
            fill()
            if (!more && at() == size) { pause(); ended() } else handler.postDelayed(this, 50)
        }
    }

    private fun at() = if (playing) minOf(from + track.playbackHeadPosition, size) else from
    private fun ms(n: Int) = (n * 1000L / SR).toInt()

    /** Дописывает, сколько влезет; после конца - тишину: неполный запас track не начал бы играть. */
    private fun fill() {
        while (true) {
            var i = 0
            var o = next
            while (i < parts.size && o >= parts[i].size) o -= parts[i++].size
            if (i == parts.size) { if (more) return else o = 0 }
            val x = parts.getOrElse(i) { silence }
            val n = track.write(x, o, x.size - o, AudioTrack.WRITE_NON_BLOCKING)
            if (n <= 0) return
            next += n
        }
    }
}
