package com.needle.launcher.voice

/** An always-on listener: Whistle (on-device, English) or the system recogniser as a fallback. */
interface SpeechInput {
    val available: Boolean
    fun start(continuous: Boolean)
    fun stop()
    fun destroy()
    /** Watchdog hook: restart if the listener went silent for [staleMs]. */
    fun ensureAlive(staleMs: Long = 15_000)
}
