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
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Always-on English speech to text, fully on device: the mic streams into
 * Kroko (a streaming Zipformer, via sherpa-onnx) 100 ms at a time. Words
 * appear while you speak; the model itself decides where a phrase ends
 * (0.6 s of quiet after words). No beeps, no network, no restarts.
 *
 * Measured against Whistle and Moonshine on 48 spoken commands:
 * 4.9% word errors vs 13–16%.
 */
class SherpaVoice(
    private val ctx: Context,
    private val onPartial: (String) -> Unit = {},
    private val onFinal: (String) -> Unit,
    private val onLevel: (Float) -> Unit = {},
) : SpeechInput {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var generation = 0
    @Volatile private var lastFrameAt = SystemClock.uptimeMillis()

    override val available: Boolean get() = true

    @Synchronized override fun start(continuous: Boolean) {
        if (running) return
        running = true
        lastFrameAt = SystemClock.uptimeMillis()
        val gen = ++generation
        Thread({ loop(gen) }, "sherpa-mic").start()
    }

    @Synchronized override fun stop() { running = false; generation++ }
    override fun destroy() = stop()

    override fun ensureAlive(staleMs: Long) {
        if (!running || SystemClock.uptimeMillis() - lastFrameAt < staleMs) return
        Log.i(TAG, "mic silent for ${staleMs}ms; reopening")
        stop(); main.postDelayed({ start(true) }, 200)
    }

    @SuppressLint("MissingPermission") // started only once RECORD_AUDIO is granted
    private fun loop(gen: Int) {
        val r = Sherpa.loadKroko(ctx) ?: run { Log.e(TAG, "no model"); running = false; return }
        val chunk = Sherpa.RATE / 10
        val min = AudioRecord.getMinBufferSize(Sherpa.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, Sherpa.RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, chunk * 2 * 4))
        } catch (t: Throwable) { Log.e(TAG, "no mic", t); running = false; return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { Log.e(TAG, "mic init failed"); rec.release(); running = false; return }
        rec.startRecording()
        Log.i(TAG, "listening (kroko, en) gen=$gen")
        val stream = r.createStream("")
        val small = Sherpa.RATE / 20 // read 50 ms at a time
        val buf = ShortArray(small)
        var shown = ""
        var heldSince = 0L // phrase ended on "open …", "search for …": keep listening a while
        try {
            while (running && gen == generation) {
                val n = rec.read(buf, 0, small)
                if (n <= 0) { SystemClock.sleep(20); continue }
                lastFrameAt = SystemClock.uptimeMillis()
                val f = FloatArray(n) { buf[it] / 32768f }
                var sum = 0.0; for (v in f) sum += v * v
                val rms = sqrt(sum / n).toFloat()
                main.post { onLevel(20f * log10(maxOf(rms, 1e-5f) / 0.01f) / 2f) }

                stream.acceptWaveform(f, Sherpa.RATE)
                while (r.isReady(stream)) r.decode(stream)
                val text = r.getResult(stream).text.trim()
                if (text.isNotEmpty() && text != shown) { shown = text; heldSince = 0L; Hearing.snap(text).let { t -> main.post { onPartial(t) } } }
                if (!r.isEndpoint(stream)) continue
                if (text.isEmpty()) { r.reset(stream); continue }
                // The model ends a phrase after 0.35 s of quiet; "open …" is mid-sentence, so allow 1.5 s more for the rest.
                val now = SystemClock.uptimeMillis()
                if (DANGLING.containsMatchIn(text)) {
                    if (heldSince == 0L) heldSince = now
                    if (now - heldSince < 1500) continue
                }
                val t = Hearing.snap(text)
                Log.i(TAG, "heard \"$text\"" + if (t != text) " -> \"$t\"" else "")
                main.post { onFinal(t) }
                r.reset(stream); shown = ""; heldSince = 0L
            }
        } finally {
            runCatching { rec.stop() }; rec.release(); stream.release()
            Log.i(TAG, "mic closed gen=$gen")
        }
    }

    companion object {
        private const val TAG = "NeedleSherpa"
        /** "open …", "search for …", "tap the …": a pause there is mid-sentence, so wait for the rest. */
        internal val DANGLING = Regex("(?:^|\\s)(open|launch|tap|click|press|select|type|write|enter|search|find|go|go to|swipe|scroll|long press|double tap|zoom|close|send|call|message|for|to|on|the|a|an|and|then|in|of|with|is|are|can you|could you|please)[.?!,]*$", RegexOption.IGNORE_CASE)
    }
}
