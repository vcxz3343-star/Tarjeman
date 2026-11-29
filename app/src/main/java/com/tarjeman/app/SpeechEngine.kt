package com.tarjeman.app

import android.content.Context
import android.media.AudioRecord
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlinePunctuation
import com.k2fsa.sherpa.onnx.OnlinePunctuationConfig
import com.k2fsa.sherpa.onnx.OnlinePunctuationModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentification
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationWhisperConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * Offline speech pipeline (all models from k2-fsa/sherpa-onnx):
 *  - GTCRN speech enhancement: removes music / game noise before recognition.
 *  - Silero VAD: detects real pauses so every sentence gets its own line, even over music.
 *  - Streaming Zipformer (Kroko 2025) English recognizer for live text while someone talks,
 *  - NVIDIA Parakeet TDT-CTC 110M re-recognizes every finished sentence (higher accuracy,
 *    with punctuation and capitals).
 *    -> every new sentence gets its own id, so the UI starts a new line for it.
 *  - Whisper-tiny spoken-language identification -> non-English speech (e.g. Arabic) is ignored.
 *  - English punctuation + casing model -> cleaner sentences for the translator.
 *
 * Events are delivered on the capture thread; the caller must hop to the main thread.
 */
class SpeechEngine(private val context: Context, private val listener: Listener) {

    interface Listener {
        /** [speaker] = voice number (0,1,2…) or -1 when speaker colours are off. */
        fun onPartial(id: Int, english: String, speaker: Int)
        fun onFinal(id: Int, english: String, speaker: Int)
        fun onDrop(id: Int)
    }

    private enum class Lang { UNKNOWN, ENGLISH, OTHER }

    companion object {
        const val SAMPLE_RATE = 16000
        private const val LID_MIN_SECONDS = 1.4f
        private const val LID_MIN_SECONDS_INSTANT = 1.0f
        private const val RECENT_ENGLISH_MS = 30000L
        private const val MAX_UTTERANCE_SECONDS = 30

        /** Codes Whisper-tiny sometimes returns for noisy/accented ENGLISH audio. */
        private val ENGLISH_LIKE = setOf("en", "cy", "nn", "haw", "la", "jw", "sn", "ln", "br", "mi", "so", "tl")

        @Volatile private var recognizer: OnlineRecognizer? = null
        @Volatile private var lid: SpokenLanguageIdentification? = null
        @Volatile private var punct: OnlinePunctuation? = null
        @Volatile private var loadedSpeed: String? = null
        @Volatile private var offline: OfflineRecognizer? = null
        @Volatile private var denoiser: OnlineSpeechDenoiser? = null
        @Volatile private var vadModelReady = false

        private fun hasAsset(context: Context, dir: String, file: String) =
            try { context.assets.list(dir)?.contains(file) == true } catch (_: Exception) { false }

        /** A fresh VAD per session (it keeps internal state). */
        fun newVad(context: Context): Vad? {
            if (!vadModelReady) return null
            return try {
                Vad(
                    assetManager = context.assets,
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = "vad/silero_vad.onnx",
                            threshold = 0.5f,
                            minSilenceDuration = 0.25f,
                            minSpeechDuration = 0.2f,
                            windowSize = 512,
                            maxSpeechDuration = 20f,
                        ),
                        sampleRate = SAMPLE_RATE,
                        numThreads = 1,
                    )
                )
            } catch (e: Throwable) { null }
        }

        /** Loads (or reloads) the models. Slow (1–3 s): call off the main thread. */
        @Synchronized
        fun load(context: Context) {
            val speed = Prefs.speedMode(context)
            val am = context.assets
            if (recognizer == null || loadedSpeed != speed) {
                recognizer?.release()
                val trailing = when (speed) { "fast" -> 0.55f; "accurate" -> 1.1f; else -> 0.8f }
                val threads = when (speed) { "fast" -> 4; "accurate" -> 4; else -> 3 }
                recognizer = OnlineRecognizer(
                    assetManager = am,
                    config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                        modelConfig = OnlineModelConfig(
                            transducer = OnlineTransducerModelConfig(
                                encoder = "asr/encoder.onnx",
                                decoder = "asr/decoder.onnx",
                                joiner = "asr/joiner.onnx",
                            ),
                            tokens = "asr/tokens.txt",
                            numThreads = threads,
                            modelType = "zipformer2",
                        ),
                        endpointConfig = EndpointConfig(
                            rule1 = EndpointRule(false, 2.0f, 0.0f),
                            rule2 = EndpointRule(true, trailing, 0.0f),
                            rule3 = EndpointRule(false, 0.0f, 14.0f),
                        ),
                        enableEndpoint = true,
                        decodingMethod = if (speed == "accurate") "modified_beam_search" else "greedy_search",
                        maxActivePaths = 4,
                    )
                )
                loadedSpeed = speed
            }
            if (lid == null) {
                lid = SpokenLanguageIdentification(
                    assetManager = am,
                    config = SpokenLanguageIdentificationConfig(
                        whisper = SpokenLanguageIdentificationWhisperConfig(
                            encoder = "lid/encoder.onnx",
                            decoder = "lid/decoder.onnx",
                        ),
                        numThreads = 2,
                    )
                )
            }
            if (Prefs.speakerColors(context)) SpeakerTracker.load(context)
            if (offline == null && hasAsset(context, "asr2", "model.int8.onnx")) {
                offline = try {
                    OfflineRecognizer(
                        assetManager = am,
                        config = OfflineRecognizerConfig(
                            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                            modelConfig = OfflineModelConfig(
                                nemo = OfflineNemoEncDecCtcModelConfig(model = "asr2/model.int8.onnx"),
                                tokens = "asr2/tokens.txt",
                                numThreads = 2,
                            ),
                        )
                    )
                } catch (e: Throwable) { null }
            }
            if (denoiser == null && hasAsset(context, "denoise", "gtcrn.onnx")) {
                denoiser = try {
                    OnlineSpeechDenoiser(
                        assetManager = am,
                        config = OnlineSpeechDenoiserConfig(
                            model = OfflineSpeechDenoiserModelConfig(
                                gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = "denoise/gtcrn.onnx"),
                                numThreads = 1,
                            )
                        )
                    )
                } catch (e: Throwable) { null }
            }
            vadModelReady = hasAsset(context, "vad", "silero_vad.onnx")
            if (punct == null) {
                punct = try {
                    OnlinePunctuation(
                        assetManager = am,
                        config = OnlinePunctuationConfig(
                            model = OnlinePunctuationModelConfig(
                                cnnBilstm = "punct/model.onnx",
                                bpeVocab = "punct/bpe.vocab",
                                numThreads = 1,
                            )
                        )
                    )
                } catch (e: Throwable) {
                    null // punctuation is a nice-to-have
                }
            }
        }
    }

    @Volatile private var running = false
    private var thread: Thread? = null
    private val lidExecutor = Executors.newSingleThreadExecutor()

    fun start(record: AudioRecord) {
        val rec = recognizer ?: return
        running = true
        thread = Thread({ loop(rec, record) }, "speech").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        running = false
        thread?.join(800)
        thread = null
    }

    fun shutdown() {
        stop()
        lidExecutor.shutdownNow()
    }

    // ------------------------------------------------------------------

    private fun loop(rec: OnlineRecognizer, record: AudioRecord) {
        val stream = rec.createStream()
        val vad = newVad(context)
        denoiser?.reset()
        var silenceMs = 0
        val chunk = ShortArray(SAMPLE_RATE / 20)          // 50 ms -> lower delay
        val utterance = FloatBuffer(SAMPLE_RATE * MAX_UTTERANCE_SECONDS)
        var gain = 1f

        var id = 1
        var lang = Lang.UNKNOWN
        val langBox = java.util.concurrent.atomic.AtomicReference(Pair(0, Lang.UNKNOWN))
        var lidRequested = false
        var dropped = false
        val spkBox = java.util.concurrent.atomic.AtomicReference(Pair(0, -1))
        var speaker = -1
        SpeakerTracker.reset()
        var lastSent = ""
        var lastEnglishAt = 0L

        try {
            record.startRecording()
            while (running) {
                val n = record.read(chunk, 0, chunk.size)
                if (n <= 0) continue

                // --- convert ---
                var raw = FloatArray(n)
                for (i in 0 until n) raw[i] = chunk[i] / 32768f

                // --- remove music / game noise (GTCRN) ---
                val den = denoiser
                if (den != null && Prefs.noiseRemoval(context)) {
                    raw = try { den.run(raw, SAMPLE_RATE).samples } catch (e: Throwable) { raw }
                    if (raw.isEmpty()) continue
                }

                // --- automatic voice boost (quiet speech) ---
                var sum = 0.0
                for (v in raw) sum += v * v
                val rms = sqrt(sum / raw.size).toFloat()
                if (Prefs.voiceBoost(context)) {
                    if (rms > 0.003f) {
                        val wanted = (0.1f / rms).coerceIn(1f, 6f)
                        gain = gain * 0.85f + wanted * 0.15f
                    }
                } else gain = 1f
                if (gain != 1f) for (i in raw.indices) raw[i] = (raw[i] * gain).coerceIn(-1f, 1f)
                val samples = raw

                // --- voice activity: a real pause ends the sentence even over music ---
                if (vad != null) {
                    try {
                        vad.acceptWaveform(samples)
                        val speaking = vad.isSpeechDetected()
                        while (!vad.empty()) vad.pop()
                        silenceMs = if (speaking) 0 else silenceMs + samples.size * 1000 / SAMPLE_RATE
                    } catch (_: Throwable) {}
                }

                utterance.append(samples)
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (rec.isReady(stream)) rec.decode(stream)

                val text = rec.getResult(stream).text.trim()
                val englishOnly = Prefs.englishOnly(context)

                // pick up an async language result for this sentence
                val box = langBox.get()
                if (box.first == id && lang == Lang.UNKNOWN) lang = box.second
                val colors = Prefs.speakerColors(context)
                val sbox = spkBox.get()
                if (colors && sbox.first == id && sbox.second >= 0) speaker = sbox.second

                if (text.isNotEmpty() && !dropped) {
                    val instant = Prefs.instant(context)
                    val lidAt = if (instant) LID_MIN_SECONDS_INSTANT else LID_MIN_SECONDS
                    if (!lidRequested && utterance.seconds() >= lidAt &&
                        ((englishOnly && lang == Lang.UNKNOWN) || colors)
                    ) {
                        lidRequested = true
                        val audio = utterance.copy()
                        val forId = id
                        val needLid = englishOnly && lang == Lang.UNKNOWN
                        val sens = Prefs.speakerSensitivity(context)
                        lidExecutor.execute {
                            if (needLid) langBox.set(Pair(forId, detect(audio)))
                            if (colors) spkBox.set(Pair(forId, SpeakerTracker.identify(audio, sens, false)))
                        }
                    }
                    if (englishOnly && lang == Lang.OTHER) {
                        dropped = true
                        listener.onDrop(id)
                    } else {
                        val recentEnglish = SystemClock.uptimeMillis() - lastEnglishAt < RECENT_ENGLISH_MS
                        // instant mode shows text immediately; a line is removed if it turns out not to be English
                        val show = !englishOnly || lang == Lang.ENGLISH ||
                            (lang == Lang.UNKNOWN && (instant || recentEnglish))
                        if (show && text != lastSent) {
                            lastSent = text
                            val who = if (!colors) -1 else if (speaker >= 0) speaker else SpeakerTracker.lastSpeaker()
                            listener.onPartial(id, TextCleaner.casing(text), who)
                        }
                    }
                }

                val pauseMs = when (Prefs.speedMode(context)) { "fast" -> 450; "accurate" -> 850; else -> 650 }
                val vadEnd = vad != null && text.isNotEmpty() && silenceMs >= pauseMs
                if (vadEnd || rec.isEndpoint(stream)) {
                    if (text.isNotEmpty() && !dropped) {
                        if (englishOnly && lang == Lang.UNKNOWN) {
                            val recentEnglish = SystemClock.uptimeMillis() - lastEnglishAt < RECENT_ENGLISH_MS
                            lang = if (utterance.seconds() < 0.9f && recentEnglish) Lang.ENGLISH
                            else detect(utterance.copy())
                        }
                        if ((!englishOnly || lang != Lang.OTHER) && TextCleaner.meaningful(text)) {
                            val who = if (!colors) -1 else SpeakerTracker.identify(
                                utterance.copy(), Prefs.speakerSensitivity(context), true
                            )
                            listener.onFinal(id, secondPass(utterance.copy()) ?: punctuate(text), who)
                            lastEnglishAt = SystemClock.uptimeMillis()
                        } else {
                            listener.onDrop(id)
                        }
                    }
                    rec.reset(stream)
                    utterance.clear()
                    if (text.isNotEmpty()) id++
                    lang = Lang.UNKNOWN
                    lidRequested = false
                    dropped = false
                    lastSent = ""
                    speaker = -1
                    silenceMs = 0
                }
            }
        } finally {
            try { record.stop() } catch (_: Exception) {}
            record.release()
            stream.release()
            vad?.release()
        }
    }

    private fun detect(audio: FloatArray): Lang {
        val l = lid ?: return Lang.ENGLISH
        return try {
            val s = l.createStream()
            s.acceptWaveform(audio, SAMPLE_RATE)
            val code = l.compute(s).trim().lowercase()
            s.release()
            if (code in ENGLISH_LIKE) Lang.ENGLISH else Lang.OTHER
        } catch (e: Throwable) {
            Lang.ENGLISH
        }
    }

    /** Re-recognize the whole sentence with Parakeet (more accurate, already punctuated). */
    private fun secondPass(audio: FloatArray): String? {
        val off = offline ?: return null
        if (!Prefs.secondPass(context) || audio.size < SAMPLE_RATE / 2) return null
        return try {
            val s = off.createStream()
            s.acceptWaveform(audio, SAMPLE_RATE)
            off.decode(s)
            val t = off.getResult(s).text.trim()
            s.release()
            if (TextCleaner.meaningful(t)) TextCleaner.fixPronouns(t) else null
        } catch (e: Throwable) {
            null
        }
    }

    private fun punctuate(text: String): String {
        val p = punct ?: return TextCleaner.casing(text, finalSentence = true)
        return try {
            val out = p.addPunctuation(text.lowercase()).trim()
            if (out.isEmpty()) TextCleaner.casing(text, true) else TextCleaner.fixPronouns(out)
        } catch (e: Throwable) {
            TextCleaner.casing(text, true)
        }
    }

    /** Fixed-capacity audio buffer for the current sentence. */
    private class FloatBuffer(private val capacity: Int) {
        private val data = FloatArray(capacity)
        private var size = 0
        fun append(src: FloatArray) {
            if (size + src.size > capacity) {
                // keep the most recent audio
                val keep = capacity - src.size
                System.arraycopy(data, size - keep, data, 0, keep)
                size = keep
            }
            System.arraycopy(src, 0, data, size, src.size)
            size += src.size
        }
        fun clear() { size = 0 }
        fun seconds() = size / SAMPLE_RATE.toFloat()
        fun copy(): FloatArray = data.copyOf(size)
    }
}

/** Makes recognizer output ("HELLO HOW ARE YOU") look like real English for the translator. */
object TextCleaner {
    private val fillers = setOf("uh", "um", "hmm", "mm", "ah", "oh", "er", "the", "a", "and", "i")

    fun casing(raw: String, finalSentence: Boolean = false): String {
        var s = raw.trim().lowercase().replace(Regex("\\s+"), " ")
        if (s.isEmpty()) return s
        s = fixPronouns(s)
        s = s.replaceFirstChar { it.uppercase() }
        if (finalSentence && s.last().isLetterOrDigit()) s += "."
        return s
    }

    fun fixPronouns(s: String): String =
        (" $s ").replace(" i ", " I ").replace(" i'm ", " I'm ").replace(" i've ", " I've ")
            .replace(" i'll ", " I'll ").replace(" i'd ", " I'd ").trim()

    fun meaningful(raw: String): Boolean {
        val words = raw.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return false
        if (words.size == 1 && (words[0].length <= 2 || words[0] in fillers)) return false
        return true
    }
}
