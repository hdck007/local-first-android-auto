package com.needle.launcher.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.needle.launcher.apps.AppIndex
import com.needle.launcher.engine.NeedleEngine
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Always-on English speech to text with Cactus Whistle, fully on device.
 *
 * The mic runs continuously; a small energy detector (adaptive noise floor)
 * cuts each utterance: it starts after ~60 ms above the floor, keeps 300 ms
 * of pre-roll so the first syllable isn't lost, and ends after 600 ms of
 * quiet (or 7 s). Whistle then transcribes the clip in English, biased
 * towards command words and the names of installed apps. No beeps, no
 * network, no restarts.
 */
class WhistleVoice(
    private val ctx: Context,
    private val onPartial: (String) -> Unit = {},
    private val onFinal: (String) -> Unit,
    private val onLevel: (Float) -> Unit = {},
) : SpeechInput {

    private val main = Handler(Looper.getMainLooper())
    private val decoder = Executors.newSingleThreadExecutor { Thread(it, "whistle-decode") }
    private val decoding = AtomicBoolean(false)
    @Volatile private var running = false
    @Volatile private var lastFrameAt = SystemClock.uptimeMillis()
    private var thread: Thread? = null

    override val available: Boolean get() = NeedleEngine.speechReady

    /** Each start gets a new generation; a loop from an older one exits on its own. */
    @Volatile private var generation = 0

    @Synchronized
    override fun start(continuous: Boolean) {
        if (running) return
        running = true
        lastFrameAt = SystemClock.uptimeMillis()
        val gen = ++generation
        thread = Thread({ loop(gen) }, "whistle-mic").also { it.start() }
    }

    @Synchronized
    override fun stop() { running = false; generation++; thread = null }

    override fun destroy() { stop(); decoder.shutdown() }

    override fun ensureAlive(staleMs: Long) {
        if (!running) return
        if (SystemClock.uptimeMillis() - lastFrameAt < staleMs) return
        Log.i(TAG, "mic silent for ${staleMs}ms; reopening")
        stop()
        main.postDelayed({ start(true) }, 200)
    }

    @SuppressLint("MissingPermission") // the overlay only starts us once RECORD_AUDIO is granted
    private fun loop(gen: Int) {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME * 8 * 2))
        } catch (t: Throwable) { Log.e(TAG, "no mic", t); running = false; return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { Log.e(TAG, "mic init failed"); rec.release(); running = false; return }
        rec.startRecording()
        Log.i(TAG, "listening (whistle, en) gen=$gen")

        val frame = ShortArray(FRAME)
        val preroll = ArrayDeque<FloatArray>()
        val speech = ArrayList<FloatArray>()
        var floor = 0.003f
        var inSpeech = false
        var loud = 0
        var quietMs = 0
        var speechMs = 0
        var lastPartialAt = 0L
        var peak = 0f
        var uttPeak = 0f
        var lastStatAt = 0L

        try {
            while (running && gen == generation) {
                val n = rec.read(frame, 0, FRAME)
                if (n <= 0) { Log.w(TAG, "mic read $n"); SystemClock.sleep(20); continue }
                lastFrameAt = SystemClock.uptimeMillis()
                val f = FloatArray(n) { frame[it] / 32768f }
                var sum = 0.0
                for (v in f) sum += v * v
                val rms = sqrt(sum / n).toFloat()
                main.post { onLevel(20f * log10(maxOf(rms, 1e-5f) / 0.01f) / 2f) }
                peak = maxOf(peak, rms)
                if (lastFrameAt - lastStatAt > 3000) { Log.d(TAG, "mic peak=%.4f floor=%.4f".format(peak, floor)); peak = 0f; lastStatAt = lastFrameAt }

                val startAt = maxOf(floor * START_RATIO, MIN_RMS)
                val keepAt = maxOf(floor * KEEP_RATIO, MIN_RMS * 0.7f)
                if (!inSpeech) {
                    // Track the room's noise while nobody is talking.
                    floor = if (rms < floor) floor * 0.9f + rms * 0.1f else floor * 0.995f + rms * 0.005f
                    preroll.addLast(f); if (preroll.size > PREROLL_FRAMES) preroll.removeFirst()
                    loud = if (rms > startAt) loud + 1 else 0
                    if (loud >= START_FRAMES) {
                        inSpeech = true; speech.clear(); speech.addAll(preroll); preroll.clear(); uttPeak = rms
                        quietMs = 0; speechMs = 0; lastPartialAt = SystemClock.uptimeMillis()
                    }
                } else {
                    speech.add(f); speechMs += FRAME_MS
                    // "Quiet" is relative to how loud this speaker is, so room noise
                    // or a fan between words still ends the utterance.
                    uttPeak = maxOf(uttPeak, rms)
                    quietMs = if (rms < maxOf(keepAt, uttPeak * END_RATIO)) quietMs + FRAME_MS else 0
                    val now = SystemClock.uptimeMillis()
                    if (now - lastPartialAt > PARTIAL_EVERY_MS) { lastPartialAt = now; decode(speech, final = false) }
                    if (quietMs >= END_SILENCE_MS || speechMs >= MAX_MS) {
                        inSpeech = false; loud = 0
                        if (speechMs - quietMs >= MIN_SPEECH_MS) decode(speech, final = true)
                        speech.clear()
                    }
                }
            }
        } finally {
            runCatching { rec.stop() }; rec.release()
            Log.i(TAG, "mic closed gen=$gen")
        }
    }

    private fun decode(frames: List<FloatArray>, final: Boolean) {
        if (!final && decoding.get()) return // a partial is only a preview; never queue them
        val total = frames.sumOf { it.size }
        val pcm = FloatArray(total).also { var o = 0; for (fr in frames) { fr.copyInto(it, o); o += fr.size } }
        decoding.set(true)
        decoder.execute {
            try {
                val t0 = SystemClock.uptimeMillis()
                val text = clean(NeedleEngine.transcribe(pcm, pcm.size, keywords()).orEmpty())
                if (final) Log.i(TAG, "heard \"$text\" (${pcm.size * 1000 / RATE} ms audio, ${SystemClock.uptimeMillis() - t0} ms)")
                if (text.isNotEmpty()) Hearing.snap(text).let { t -> main.post { if (final) onFinal(t) else onPartial(t) } }
            } finally { decoding.set(false) }
        }
    }

    /** Test hook: run a 16 kHz mono PCM16 WAV through the same decode path as the mic. */
    fun hearWav(file: java.io.File) {
        val b = file.readBytes()
        val data = b.copyOfRange(44, b.size)
        val pcm = FloatArray(data.size / 2) { ((data[2 * it].toInt() and 0xff) or (data[2 * it + 1].toInt() shl 8)).toShort() / 32768f }
        decode(listOf(pcm), final = true)
    }

    private var cachedKeywords: String? = null
    private fun keywords(): String = cachedKeywords ?: (COMMAND_WORDS + AppIndex.all().map { it.label })
        .distinct().joinToString("\n").also { if (AppIndex.all().isNotEmpty()) cachedKeywords = it }

    companion object {
        private const val TAG = "NeedleWhistle"
        private const val RATE = 16_000
        private const val FRAME_MS = 20
        private const val FRAME = RATE * FRAME_MS / 1000
        private const val PREROLL_FRAMES = 15        // 300 ms
        private const val START_FRAMES = 3           // 60 ms above the floor
        private const val START_RATIO = 3.0f
        private const val KEEP_RATIO = 1.8f
        private const val MIN_RMS = 0.006f
        private const val END_SILENCE_MS = 500
        private const val END_RATIO = 0.15f
        private const val MIN_SPEECH_MS = 200
        private const val MAX_MS = 5_000
        private const val PARTIAL_EVERY_MS = 900L

        private val COMMAND_WORDS = listOf(
            "open", "close", "tap", "click", "press", "type", "search", "scroll", "swipe",
            "up", "down", "left", "right", "back", "home", "go back", "go home",
            "recent apps", "notifications", "quick settings", "lock screen", "screenshot", "send",
        )

        /** One-word near-misses snap to the direction they almost are ("done" -> "down"). */
        private val SNAP = mapOf("done" to "down", "don" to "down", "town" to "down", "dawn" to "down",
            "op" to "up", "app" to "up", "lift" to "left", "laughed" to "left", "write" to "right", "bag" to "back")

        fun clean(raw: String): String {
            val t = raw.trim().trim('.', '!', '?', ',', ' ').replace(Regex("\\s+"), " ")
            return SNAP[t.lowercase()] ?: t
        }
    }
}
