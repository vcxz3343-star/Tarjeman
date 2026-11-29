package com.tarjeman.app

import android.content.Context
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlin.math.sqrt

/**
 * Tells speakers apart by their voice print (sherpa-onnx speaker embedding, CAM++ trained on
 * English VoxCeleb). Each new voice gets the next number 0,1,2,…; the same voice keeps its
 * number for the whole session, so it keeps its colour.
 */
object SpeakerTracker {

    private const val MAX_SPEAKERS = 6
    private const val MIN_SECONDS = 0.8f

    @Volatile private var extractor: SpeakerEmbeddingExtractor? = null
    private val centroids = mutableListOf<FloatArray>()
    private val counts = mutableListOf<Int>()
    private var last = 0

    /** Loads the voice-print model (call off the main thread). Returns false if unavailable. */
    @Synchronized
    fun load(context: Context): Boolean {
        if (extractor != null) return true
        return try {
            val names = context.assets.list("spk") ?: emptyArray()
            if ("model.onnx" !in names) return false
            extractor = SpeakerEmbeddingExtractor(
                assetManager = context.assets,
                config = SpeakerEmbeddingExtractorConfig(
                    model = "spk/model.onnx",
                    numThreads = 2,
                )
            )
            true
        } catch (e: Throwable) {
            false
        }
    }

    @Synchronized
    fun reset() {
        centroids.clear()
        counts.clear()
        last = 0
    }

    /** Last speaker that talked (used while a new sentence is still unknown). */
    @Synchronized
    fun lastSpeaker() = last

    /**
     * Returns the speaker number for this audio.
     * [update] = true adds the audio to that speaker's voice print (use for full sentences).
     */
    @Synchronized
    fun identify(audio: FloatArray, sensitivity: String, update: Boolean): Int {
        val ex = extractor ?: return 0
        if (audio.size < (MIN_SECONDS * SpeechEngine.SAMPLE_RATE)) return last
        val emb = try {
            val s = ex.createStream()
            s.acceptWaveform(audio, SpeechEngine.SAMPLE_RATE)
            s.inputFinished()
            val e = if (ex.isReady(s)) ex.compute(s) else null
            s.release()
            e
        } catch (e: Throwable) {
            null
        } ?: return last
        normalize(emb)

        // how similar two voices must be to count as the same person
        val threshold = when (sensitivity) {
            "low" -> 0.38f      // fewer colours, merges similar voices
            "high" -> 0.58f     // more colours, separates similar voices
            else -> 0.48f
        }

        var best = -1
        var bestScore = -1f
        for (i in centroids.indices) {
            val score = dot(emb, centroids[i])
            if (score > bestScore) { bestScore = score; best = i }
        }

        val speaker = when {
            best >= 0 && bestScore >= threshold -> best
            centroids.size < MAX_SPEAKERS -> {
                centroids += emb.copyOf()
                counts += 0
                centroids.size - 1
            }
            else -> best
        }

        if (update && speaker in centroids.indices) {
            // running average of the voice print, capped so it can follow voice changes
            val n = minOf(counts[speaker], 8).toFloat()
            val c = centroids[speaker]
            for (i in c.indices) c[i] = (c[i] * n + emb[i]) / (n + 1)
            normalize(c)
            counts[speaker] = counts[speaker] + 1
        }
        last = speaker
        return speaker
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in 0 until minOf(a.size, b.size)) s += a[i] * b[i]
        return s
    }

    private fun normalize(v: FloatArray) {
        var s = 0f
        for (x in v) s += x * x
        val n = sqrt(s)
        if (n > 0f) for (i in v.indices) v[i] /= n
    }
}
