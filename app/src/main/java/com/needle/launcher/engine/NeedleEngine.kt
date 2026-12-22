package com.needle.launcher.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Needle 3, native. The official Cactus engine for android-arm64
 * (libcactus.a, linked into libneedle_jni.so) loads the bundled needle3.cact
 * and answers each request with one JSON envelope of tool calls.
 *
 *   cactus_init(system, tools, null)   pins tools (+ triggers) as cached KV
 *   cactus_complete(input, ...)        one decision
 *
 * Measured on an Android 11 arm64 emulator through the same engine's CLI:
 * ~700-800 tok/s decode, ~1.4-1.8k tok/s prefill, 75 MB peak RAM.
 *
 * Without the model or the native library the engine stays ABSENT/FAILED and
 * the rule router handles everything on its own.
 */
object NeedleEngine {
    enum class State { ABSENT, LOADING, READY, FAILED }

    private const val TAG = "NeedleEngine"
    const val MODEL_ASSET = "needle/model/needle3.cact"
    const val VISION_ASSET = "needle/model/mirage.cact"
    const val SPEECH_ASSET = "needle/model/whistle.cact"

    /** Whistle loaded: on-device speech to text. */
    @Volatile var speechReady = false; private set

    /** Mirage loaded next to Needle: screenshots -> text and objects with boxes. */
    @Volatile var visionReady = false; private set

    /** The engine's own default; far above any single tool call, well inside the context. */
    private const val MAX_NEW_TOKENS = 512

    @Volatile var state = State.ABSENT; private set
    @Volatile var error: String? = null; private set
    val ready get() = state == State.READY

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<(State) -> Unit>()
    private var pinnedKey: String? = null
    @Volatile private var started = false

    fun onStateChange(l: (State) -> Unit) { main.post { listeners += l; l(state) } }

    private fun setState(s: State, err: String? = null) {
        state = s; error = err
        main.post { listeners.toList().forEach { it(s) } }
    }

    fun modelPresent(ctx: Context): Boolean =
        try { ctx.assets.openFd(MODEL_ASSET).close(); true } catch (e: IOException) {
            try { ctx.assets.open(MODEL_ASSET).close(); true } catch (e2: IOException) { false }
        }

    /** Loads off the main thread. Idempotent. */
    fun start(ctx: Context) {
        synchronized(this) { if (started) return; started = true }
        val app = ctx.applicationContext
        Thread({
            if (!modelPresent(app)) { setState(State.ABSENT, "model not bundled"); return@Thread }
            setState(State.LOADING)
            try {
                val file = materialise(app)
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                val t0 = System.currentTimeMillis()
                val rc = synchronized(this) { NeedleNative.load(file.absolutePath, threads) }
                if (rc < 0) { setState(State.FAILED, "cactus_load rc=$rc ${NeedleNative.lastError()}"); return@Thread }
                Log.i(TAG, "needle ready (native, ${System.currentTimeMillis() - t0} ms, $threads threads)")
                setState(State.READY)
                loadSpeech(app)
                // Mirage is a fallback: load it the first time it is needed, not at start (saves RAM).
                appCtx = app
                visionReady = runCatching { app.assets.open(VISION_ASSET).close(); true }.getOrDefault(false)
            } catch (t: Throwable) {
                Log.e(TAG, "needle failed", t)
                setState(State.FAILED, t.message ?: t.javaClass.simpleName)
            }
        }, "needle-load").start()
    }

    private fun loadSpeech(ctx: Context) {
        val present = runCatching { ctx.assets.open(SPEECH_ASSET).close(); true }.getOrDefault(false)
        if (!present) { Log.i(TAG, "whistle not bundled"); return }
        try {
            val file = materialise(ctx, SPEECH_ASSET, "whistle.cact")
            val t0 = System.currentTimeMillis()
            val rc = synchronized(this) { NeedleNative.load(file.absolutePath, 0).also { pinnedKey = null } }
            speechReady = rc >= 0 && (rc and NeedleNative.SPEECH) != 0
            Log.i(TAG, if (speechReady) "whistle ready (${System.currentTimeMillis() - t0} ms, models=$rc)"
                       else "whistle failed rc=$rc ${NeedleNative.lastError()}")
            if (speechReady) main.post { listeners.toList().forEach { it(state) } }
        } catch (t: Throwable) { Log.e(TAG, "whistle failed", t) }
    }

    /** Whistle on 16 kHz mono PCM; returns the transcript text or null. Blocking. */
    @Synchronized
    fun transcribe(pcm: FloatArray, samples: Int, keywords: String): String? {
        if (!speechReady) return null
        val raw = NeedleNative.transcribe(pcm, samples, "en", keywords)
            ?: return null.also { Log.w(TAG, "cactus_transcribe failed: ${NeedleNative.lastError()}") }
        return runCatching { org.json.JSONObject(raw).optString("text") }.getOrNull()
    }

    @Volatile private var appCtx: Context? = null
    @Volatile private var visionLoaded = false

    private fun loadVision(ctx: Context) {
        if (visionLoaded) return
        val present = runCatching { ctx.assets.open(VISION_ASSET).close(); true }.getOrDefault(false)
        if (!present) { Log.i(TAG, "mirage not bundled"); return }
        try {
            val file = materialise(ctx, VISION_ASSET, "mirage.cact")
            val t0 = System.currentTimeMillis()
            val rc = synchronized(this) { NeedleNative.load(file.absolutePath, 0).also { pinnedKey = null } }
            visionLoaded = rc >= 0 && (rc and NeedleNative.VISION) != 0
            visionReady = visionLoaded
            Log.i(TAG, if (visionLoaded) "mirage ready (${System.currentTimeMillis() - t0} ms, models=$rc)"
                       else "mirage failed rc=$rc ${NeedleNative.lastError()}")
        } catch (t: Throwable) { Log.e(TAG, "mirage failed", t) }
    }

    /** Mirage on packed RGB. Returns its JSON (boxes on a 0..1000 scale), or null. Blocking. */
    @Synchronized
    fun describe(rgb: ByteArray, width: Int, height: Int, options: String): String? {
        if (!visionReady) return null
        check(Looper.myLooper() != Looper.getMainLooper()) { "NeedleEngine.describe blocks; not on the main thread" }
        if (!visionLoaded) appCtx?.let { loadVision(it) }
        if (!visionLoaded) return null
        return NeedleNative.describe(rgb, width, height, options)
            ?: null.also { Log.w(TAG, "cactus_describe failed: ${NeedleNative.lastError()}") }
    }

    /**
     * The engine reads a file path; assets live compressed inside the APK, so
     * copy once to app storage (re-copied when the bundled size changes, i.e.
     * after an update ships new weights).
     */
    private fun materialise(ctx: Context, asset: String = MODEL_ASSET, name: String = "needle3.cact"): File {
        val out = File(ctx.filesDir, name)
        val size = runCatching { ctx.assets.openFd(asset).use { it.length } }.getOrDefault(-1L)
        if (out.exists() && (size < 0 || out.length() == size)) return out
        val tmp = File(ctx.filesDir, "$name.tmp")
        ctx.assets.open(asset).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 16) } }
        if (!tmp.renameTo(out)) throw IOException("could not move model into place")
        return out
    }

    /** Pin a tool surface. Idempotent: re-pinning the same surface is free. Blocking; call off the main thread. */
    @Synchronized
    fun pin(system: String, toolsJson: String): Boolean {
        if (!ready) return false
        val key = system + "\u0000" + toolsJson
        if (key == pinnedKey) return true
        val rc = NeedleNative.init(system, toolsJson)
        if (rc < 0) { Log.w(TAG, "cactus_init rc=$rc ${NeedleNative.lastError()}"); pinnedKey = null; return false }
        pinnedKey = key
        return true
    }

    /** How many CPU threads the engine uses (debug: try what is fastest on a phone). */
    @Synchronized
    fun setThreads(n: Int) { if (ready) NeedleNative.setThreads(n) }

    /** One decision: the engine's raw JSON envelope, or null. Blocking; call off the main thread. */
    @Synchronized
    fun complete(input: String): String? {
        if (!ready) return null
        check(Looper.myLooper() != Looper.getMainLooper()) { "NeedleEngine.complete blocks; not on the main thread" }
        return NeedleNative.complete(input, MAX_NEW_TOKENS)
            ?: null.also { Log.w(TAG, "cactus_complete failed: ${NeedleNative.lastError()}") }
    }
}
