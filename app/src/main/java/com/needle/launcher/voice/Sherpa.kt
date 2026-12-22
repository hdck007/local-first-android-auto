package com.needle.launcher.voice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * On-device speech to text with sherpa-onnx (Apache-2.0). Two English models:
 *  - kroko: streaming Zipformer transducer, words appear while you speak.
 *  - moonshine: Moonshine tiny (MIT), whole-utterance, cut by a VAD.
 * Both load from assets; nothing goes over the network.
 */
object Sherpa {
    private const val TAG = "NeedleSherpa"
    const val RATE = 16_000

    @Volatile var kroko: OnlineRecognizer? = null; private set
    @Volatile var moonshine: OfflineRecognizer? = null; private set

    private fun threads() = Runtime.getRuntime().availableProcessors().coerceIn(1, 4).let { if (it > 2) 2 else it }

    @Synchronized fun loadKroko(ctx: Context): OnlineRecognizer? {
        kroko?.let { return it }
        val t0 = SystemClock.uptimeMillis()
        return runCatching {
            OnlineRecognizer(ctx.assets, OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig("sherpa/kroko/encoder.onnx", "sherpa/kroko/decoder.onnx", "sherpa/kroko/joiner.onnx"),
                    tokens = "sherpa/kroko/tokens.txt", numThreads = threads(), modelType = "zipformer2",
                ),
                // End of a phrase: 0.35 s of quiet after words, 2.4 s with none, 12 s at most.
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 2.4f, 0f), rule2 = EndpointRule(true, 0.35f, 0f), rule3 = EndpointRule(false, 0f, 12f),
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search",
            ))
        }.onSuccess { Log.i(TAG, "kroko ready ${SystemClock.uptimeMillis() - t0} ms") }
            .onFailure { Log.e(TAG, "kroko failed", it) }.getOrNull().also { kroko = it }
    }

    @Synchronized fun loadMoonshine(ctx: Context): OfflineRecognizer? {
        moonshine?.let { return it }
        val t0 = SystemClock.uptimeMillis()
        return runCatching {
            OfflineRecognizer(ctx.assets, OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        preprocessor = "sherpa/moonshine/preprocess.onnx", encoder = "sherpa/moonshine/encode.int8.onnx",
                        uncachedDecoder = "sherpa/moonshine/uncached_decode.int8.onnx", cachedDecoder = "sherpa/moonshine/cached_decode.int8.onnx",
                    ),
                    tokens = "sherpa/moonshine/tokens.txt", numThreads = threads(),
                ),
            ))
        }.onSuccess { Log.i(TAG, "moonshine ready ${SystemClock.uptimeMillis() - t0} ms") }
            .onFailure { Log.e(TAG, "moonshine failed", it) }.getOrNull().also { moonshine = it }
    }

    /** Whole clip through the streaming model, as if spoken. */
    fun krokoClip(ctx: Context, pcm: FloatArray): String {
        val r = loadKroko(ctx) ?: return ""
        val s = r.createStream("")
        val chunk = RATE / 10
        s.acceptWaveform(quiet(RATE / 5), RATE) // 0.2 s lead-in, as a mic would give
        var i = 0
        while (i < pcm.size) { val n = minOf(chunk, pcm.size - i); s.acceptWaveform(pcm.copyOfRange(i, i + n), RATE); i += n; while (r.isReady(s)) r.decode(s) }
        s.acceptWaveform(quiet(RATE * 3 / 2), RATE) // 1.5 s of room tone: a streaming model emits the last word only after it hears past it
        s.inputFinished()
        while (r.isReady(s)) r.decode(s)
        return r.getResult(s).text.trim().also { s.release() }
    }

    fun moonshineClip(ctx: Context, pcm: FloatArray): String {
        val r = loadMoonshine(ctx) ?: return ""
        val s = r.createStream()
        s.acceptWaveform(pcm, RATE)
        r.decode(s)
        return r.getResult(s).text.trim().also { s.release() }
    }

    private val rnd = java.util.Random(7)
    /** Faint noise, like a real room: pure digital zeros are not what the models were trained on. */
    fun quiet(n: Int) = FloatArray(n) { (rnd.nextGaussian() * 0.0015).toFloat() }

    fun readWav(file: java.io.File): FloatArray {
        val b = file.readBytes()
        val data = b.copyOfRange(44, b.size)
        return FloatArray(data.size / 2) { ((data[2 * it].toInt() and 0xff) or (data[2 * it + 1].toInt() shl 8)).toShort() / 32768f }
    }
}
