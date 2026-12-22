package com.needle.launcher.engine

/** Raw JNI surface over the Cactus C API (native/needle_jni.c + libcactus.a). Not thread-safe: NeedleEngine serialises. */
internal object NeedleNative {
    init { System.loadLibrary("needle_jni") }

    @JvmStatic external fun load(path: String, threads: Int): Int
    @JvmStatic external fun init(system: String, toolsJson: String): Int
    @JvmStatic external fun complete(input: String, maxNewTokens: Int): String?
    @JvmStatic external fun lastError(): String
    @JvmStatic external fun describe(rgb: ByteArray, width: Int, height: Int, options: String): String?
    @JvmStatic external fun models(): Int
    @JvmStatic external fun setThreads(threads: Int)
    @JvmStatic external fun transcribe(pcm: FloatArray, samples: Int, language: String, keywords: String): String?

    const val SPEECH = 2

    const val TEXT = 1
    const val VISION = 4
}
