package com.needle.launcher.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Speech-to-text through the platform recogniser, offline-preferred. One-shot
 * for the mic button; [continuous] restarts after every result or timeout,
 * which is how invisible mode keeps listening.
 *
 * Must be created and driven on the main thread.
 */
class Voice(
    private val ctx: Context,
    private val onPartial: (String) -> Unit = {},
    private val onFinal: (String) -> Unit,
    private val onState: (listening: Boolean) -> Unit = {},
    /** A recogniser error the user should see, in words. */
    private val onError: (String) -> Unit = {},
    /** Input loudness in dB, roughly -2..10: drives the listening pulse. */
    private val onLevel: (Float) -> Unit = {},
    /** You spoke but Google made no words of it: say so, don't sit on "Listening…". */
    private val onMissed: () -> Unit = {},
) : SpeechInput {
    /** Last words Google showed this session: used when it then gives up with "no match". */
    private var lastPartial = ""
    @Volatile private var ready = false
    private val unanswered = Runnable {
        if (active && !ready) { Log.i(TAG, "start not answered in 3 s; rebuilding recogniser"); sr?.destroy(); sr = null; listen() }
    }
    private var spoke = false
    private val main = Handler(Looper.getMainLooper())
    private var sr: SpeechRecognizer? = null
    private var continuous = false
    private var active = false

    /**
     * Start offline (private, no network). Measured on Android 11: with no
     * offline voice pack installed, Google's recogniser answers an
     * offline-preferred request with ERROR_SERVER in ~150 ms, before recording
     * anything. That error switches this to online for the rest of the process.
     */
    /**
     * Online first: Google's server recogniser is far more accurate than the
     * on-device pack (measured on the emulator: offline heard "scroll down"
     * as "school down"). Offline is only a fallback while the network is down.
     */
    var preferOffline = false

    override val available: Boolean get() = SpeechRecognizer.isRecognitionAvailable(ctx)

    /** Idempotent: starting an already-running continuous session does nothing (a second startListening is ERROR_RECOGNIZER_BUSY). */
    override fun start(continuous: Boolean) {
        if (active && this.continuous == continuous && continuous) return
        this.continuous = continuous
        active = true
        listen()
    }

    @Volatile var lastActivityAt = android.os.SystemClock.uptimeMillis(); private set
    val listening: Boolean get() = active

    /**
     * Watchdog for always-on listening: some recogniser builds stop calling
     * back after an error burst or a screen-off. Restart if silent too long.
     */
    override fun ensureAlive(staleMs: Long) {
        if (!active || !continuous) return
        if (android.os.SystemClock.uptimeMillis() - lastActivityAt < staleMs) return
        Log.i(TAG, "recogniser silent for ${staleMs}ms; restarting")
        sr?.destroy(); sr = null
        listen()
    }

    override fun stop() {
        active = false
        continuous = false
        main.removeCallbacksAndMessages(null)
        sr?.cancel()
        silence.end()
        onState(false)
    }

    override fun destroy() {
        stop()
        silence.end()
        sr?.destroy()
        sr = null
    }

    /**
     * One listening session ends exactly once. Google sometimes delivers the
     * same onResults twice (seen 9 ms apart): the copy would run the command
     * again and start a second session that the service rejects as busy.
     */
    /** Chooses among the recogniser's guesses; set by the overlay, which knows what a command is. */
    var pick: (List<String>) -> String = { it.firstOrNull()?.let(Hearing::snap).orEmpty() }

    private var sessionOver = true
    private var busyStreak = 0
    private var peak = -10f // loudest input this session, dB: tells "mic silent" from "heard noise"
    private val restart = Runnable { listen() }

    private fun listen() {
        if (!active) return
        main.removeCallbacks(restart)
        sessionOver = false
        lastPartial = ""; spoke = false
        peak = -10f
        val r = sr ?: SpeechRecognizer.createSpeechRecognizer(ctx).also {
            it.setRecognitionListener(listener)
            sr = it
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5) // alternatives: the right one is often #2
        lastActivityAt = android.os.SystemClock.uptimeMillis()
        Log.i(TAG, "startListening continuous=$continuous preferOffline=$preferOffline")
        if (preferOffline) com.needle.launcher.ui.DebugLog.add("mic: listening (offline recogniser)")
        silence.begin()
        r.startListening(intent)
        onState(true)
        // A start Google never answers leaves "Listening" with no mic: rebuild after 3 s, not the 15 s watchdog.
        ready = false
        main.removeCallbacks(unanswered); main.postDelayed(unanswered, 3000)
    }

    /**
     * No sounds at all: Google's recogniser beeps on start, on "didn't catch
     * that" and on timeouts, on the media and system streams. While Needle
     * listens those streams stay muted. Media is unmuted the moment something
     * real plays (a video, music), and everything is unmuted when listening
     * stops. A muted flag survives a killed process, so the next start undoes it.
     */
    private val silence = object {
        private val am = ctx.getSystemService(android.media.AudioManager::class.java)
        private val prefs = ctx.getSharedPreferences("needle_silence", Context.MODE_PRIVATE)
        private val muted = mutableSetOf<Int>()
        private var holding = false

        private fun realPlayback(configs: List<android.media.AudioPlaybackConfiguration>) = configs.any {
            val u = it.audioAttributes.usage
            u == android.media.AudioAttributes.USAGE_MEDIA || u == android.media.AudioAttributes.USAGE_GAME ||
                u == android.media.AudioAttributes.USAGE_UNKNOWN && it.audioAttributes.contentType == android.media.AudioAttributes.CONTENT_TYPE_MOVIE
        }

        private val playback = object : android.media.AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>) {
                if (!holding) return
                if (realPlayback(configs)) unmute(android.media.AudioManager.STREAM_MUSIC)
                else if (!am.isMusicActive) mute(android.media.AudioManager.STREAM_MUSIC)
            }
        }

        init {
            // Muted by a previous process that was killed: give the sound back.
            prefs.getStringSet("muted", emptySet())!!.forEach { st ->
                runCatching { am.adjustStreamVolume(st.toInt(), android.media.AudioManager.ADJUST_UNMUTE, 0) }
            }
            // Builds before this one muted these briefly without a record; a kill mid-beep left them muted. Once.
            if (!prefs.getBoolean("cleaned_v1", false)) {
                for (st in listOf(android.media.AudioManager.STREAM_SYSTEM, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.STREAM_NOTIFICATION))
                    runCatching { am.adjustStreamVolume(st, android.media.AudioManager.ADJUST_UNMUTE, 0) }
            }
            prefs.edit().remove("muted").putBoolean("cleaned_v1", true).apply()
        }

        private fun save() = prefs.edit().putStringSet("muted", muted.map { it.toString() }.toSet()).apply()

        private fun mute(st: Int) {
            if (st in muted || am.isStreamMute(st)) return
            runCatching { am.adjustStreamVolume(st, android.media.AudioManager.ADJUST_MUTE, 0) }.onSuccess { muted += st; save() }
        }

        private fun unmute(st: Int) {
            if (st !in muted) return
            runCatching { am.adjustStreamVolume(st, android.media.AudioManager.ADJUST_UNMUTE, 0) }
            muted -= st; save()
        }

        /** Listening on: mute the beep streams until [end]. */
        fun begin() {
            if (!holding) { holding = true; runCatching { am.registerAudioPlaybackCallback(playback, main) } }
            mute(android.media.AudioManager.STREAM_SYSTEM)
            if (!am.isMusicActive && !realPlayback(am.activePlaybackConfigurations)) mute(android.media.AudioManager.STREAM_MUSIC)
        }

        fun endSoon() {} // kept muted for the whole listening time

        fun end() {
            if (holding) { holding = false; runCatching { am.unregisterAudioPlaybackCallback(playback) } }
            for (st in muted.toList()) unmute(st)
        }
    }

    private fun again(delayMs: Long) {
        main.removeCallbacks(restart) // at most one restart queued
        if (continuous && active) main.postDelayed(restart, delayMs) else { active = false; onState(false) }
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            if (sessionOver) { Log.i(TAG, "duplicate onResults ignored"); return }
            sessionOver = true
            busyStreak = 0
            Log.i("NeedleTiming", "voice onResults")
            lastActivityAt = android.os.SystemClock.uptimeMillis()
            Log.i(TAG, "peak level ${"%.1f".format(peak)} dB"); Log.i(TAG, "onResults ${results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)}")
            val alts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val text = pick(alts)
            Hearing.record(ctx, alts, results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES), text)
            if (alts.size > 1 && text != alts.first()) Log.i(TAG, "picked \"$text\" over \"${alts.first()}\"")
            if (text.isNotBlank()) onFinal(text)
            again(250)
        }

        override fun onPartialResults(partial: Bundle?) {
            lastActivityAt = android.os.SystemClock.uptimeMillis()
            Log.d(TAG, "partial ${partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()}")
            partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let { lastPartial = it; onPartial(Hearing.snap(it)) }
        }

        override fun onError(error: Int) {
            if (sessionOver && error != SpeechRecognizer.ERROR_RECOGNIZER_BUSY) { Log.i(TAG, "late onError $error ignored"); return }
            sessionOver = true
            lastActivityAt = android.os.SystemClock.uptimeMillis()
            Log.w(TAG, "onError $error ${describe(error)} (peak level ${"%.1f".format(peak)} dB)")
            busyStreak = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) busyStreak + 1 else 0
            // A single "busy" is a restart racing the previous session; it recovers by itself. Only report a stuck one.
            val quiet = error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && busyStreak < 3
            if (!quiet) com.needle.launcher.ui.DebugLog.add("mic: ${describe(error)} (error $error)")
            if (!preferOffline && error in NETWORK_FAILED) {
                Log.i(TAG, "online recognition failed ($error); using offline for a minute")
                preferOffline = true
                main.postDelayed({ preferOffline = false }, 60_000)
                sr?.destroy(); sr = null
                main.removeCallbacks(restart); main.postDelayed(restart, 100)
                return
            }
            if (preferOffline && error in OFFLINE_REFUSED) {
                Log.i(TAG, "offline recognition refused; back to online")
                preferOffline = false
                sr?.destroy(); sr = null
                main.removeCallbacks(restart); main.postDelayed(restart, 100)
                return
            }
            if (!continuous) onError(describe(error))
            if (error == SpeechRecognizer.ERROR_NO_MATCH && lastPartial.isNotBlank()) {
                // Google showed words, then gave up on them: the words it showed are better than nothing.
                Log.i(TAG, "no match; using last partial \"$lastPartial\"")
                val alts = listOf(lastPartial)
                Hearing.record(ctx, alts, null, Hearing.snap(lastPartial))
                onFinal(Hearing.snap(lastPartial))
                return again(300)
            }
            if (error == SpeechRecognizer.ERROR_NO_MATCH && spoke) onMissed()
            when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    // Let the service finish the old session, then retry; rebuild only if it stays stuck.
                    sr?.cancel()
                    if (busyStreak >= 2) { sr?.destroy(); sr = null }
                    again(250L * busyStreak)
                }
                SpeechRecognizer.ERROR_CLIENT -> {
                    sr?.destroy(); sr = null
                    again(400)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { active = false; onState(false) }
                // No match / speech timeout: listen again at once, so the start of the next try isn't lost.
                else -> again(300)
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {
            ready = true; main.removeCallbacks(unanswered)
            Log.i("NeedleTiming", "voice onReadyForSpeech"); Log.i(TAG, "onReadyForSpeech"); silence.endSoon() }
        override fun onBeginningOfSpeech() {
            spoke = true; Log.i("NeedleTiming", "voice onBeginningOfSpeech"); Log.i(TAG, "onBeginningOfSpeech") }
        override fun onRmsChanged(rmsdB: Float) { onLevel(rmsdB); if (rmsdB > peak) peak = rmsdB }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            Log.i("NeedleTiming", "voice onEndOfSpeech"); Log.i(TAG, "onEndOfSpeech"); silence.begin() }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    companion object {
        const val TAG = "NeedleVoice"

        /** Remembered across instances: once offline has failed, don't pay for it again. */
        @Volatile private var offlineWorks = true

        /** Errors meaning "can't do this offline": server, network, language unavailable (13, API 31+). */
        /** Server unreachable: fall back to the on-device pack for a while. */
        private val NETWORK_FAILED = setOf(SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT)

        private val OFFLINE_REFUSED = setOf(
            SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT, 13,
        )

        fun describe(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't hear anything."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is off for Needle."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech needs a connection (no offline voice pack)."
            SpeechRecognizer.ERROR_SERVER -> "The speech service failed (error $error)."
            SpeechRecognizer.ERROR_AUDIO -> "Couldn't record audio."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The speech service is busy."
            SpeechRecognizer.ERROR_CLIENT -> "Speech client error."
            else -> "Speech error $error."
        }
    }
}
