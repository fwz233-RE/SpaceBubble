package com.psp.spacebubble.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.psp.spacebubble.state.detectEmulator
import com.psp.spacebubble.translation.LiveSentenceSlicer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

data class AsrResult(
    val text: String,
    val detectedLang: String, // "en" or "zh"
    val asrLatencyMs: Long, // Tail latency after speech ends (streaming) or full decode time (offline)
    val usedRealSenseVoice: Boolean, // True when real on-device sherpa-onnx inference ran
    val emotion: String = "",
    val usedStreamingZipformer: Boolean = false,
    val usedCloudStreamingAsr: Boolean = false,
    val totalDecodeMs: Long = asrLatencyMs,
) {
    val engineShortTag: String
        get() = when {
            usedCloudStreamingAsr -> "云端流式ASR ${asrLatencyMs}ms"
            usedStreamingZipformer -> "Zipformer流式 ${asrLatencyMs}ms"
            usedRealSenseVoice -> "SenseVoice ${asrLatencyMs}ms"
            else -> "WAV演示"
        }
}

/**
 * On-device bilingual streaming ASR engine powered by sherpa-onnx.
 *
 * Primary backend: Zipformer Streaming Bilingual ZH-EN INT8 (OnlineRecognizer), which decodes
 * audio incrementally while the speaker is talking so tail latency after speech ends approaches 0ms.
 * Loads model files from external app storage (/sdcard/Android/data/.../files/models/zipformer/)
 * so the APK stays completely lightweight and store-compliant.
 *
 * Automatic fallback: SenseVoice INT8 (OfflineRecognizer) in models/sensevoice/ if Zipformer
 * files have not been pushed yet.
 */
object SenseVoiceAsrEngine {
    private const val TAG = "SpaceBubbleASR"
    private const val SAMPLE_RATE = 16000
    private const val STREAM_CHUNK_SAMPLES = 2560 // 160ms @ 16kHz

    private val initMutex = Mutex()
    private val micSessionMutex = Mutex()
    @Volatile
    private var onlineRecognizer: OnlineRecognizer? = null
    @Volatile
    private var offlineRecognizer: OfflineRecognizer? = null
    @Volatile
    private var usingStreamingZipformer: Boolean = false
    @Volatile
    private var modelReady: Boolean = false
    @Volatile
    private var modelStatusMsg: String = "流式 ASR 模型检测中"

    private var micJob: Job? = null
    @Volatile
    private var lastActiveOrStoppingMicJob: Job? = null

    fun isModelReady(): Boolean = modelReady
    fun isStreamingZipformerActive(): Boolean = usingStreamingZipformer
    fun statusMessage(): String = modelStatusMsg

    fun zipformerModelDir(context: Context): File =
        File(context.getExternalFilesDir(null), "models/zipformer")

    fun modelDir(context: Context): File =
        File(context.getExternalFilesDir(null), "models/sensevoice")

    private const val BUNDLED_ZIPFORMER_ASSET_DIR = "models/zipformer_small"

    suspend fun ensureInitialized(context: Context): Boolean = initMutex.withLock {
        if (modelReady && (onlineRecognizer != null || offlineRecognizer != null)) return true
        return withContext(Dispatchers.IO) {
            // 1. Primary: Built-in APK asset Zipformer Small Bilingual ZH-EN INT8 (~47.5MB, zero setup, works offline out-of-the-box)
            val assetFiles = try {
                context.assets.list(BUNDLED_ZIPFORMER_ASSET_DIR)?.toSet().orEmpty()
            } catch (_: Exception) {
                emptySet()
            }
            if (
                "encoder-epoch-99-avg-1.int8.onnx" in assetFiles &&
                "decoder-epoch-99-avg-1.onnx" in assetFiles &&
                "joiner-epoch-99-avg-1.int8.onnx" in assetFiles &&
                "tokens.txt" in assetFiles
            ) {
                try {
                    val t0 = SystemClock.elapsedRealtime()
                    val config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                        modelConfig = OnlineModelConfig(
                            transducer = OnlineTransducerModelConfig(
                                encoder = "$BUNDLED_ZIPFORMER_ASSET_DIR/encoder-epoch-99-avg-1.int8.onnx",
                                decoder = "$BUNDLED_ZIPFORMER_ASSET_DIR/decoder-epoch-99-avg-1.onnx",
                                joiner = "$BUNDLED_ZIPFORMER_ASSET_DIR/joiner-epoch-99-avg-1.int8.onnx",
                            ),
                            tokens = "$BUNDLED_ZIPFORMER_ASSET_DIR/tokens.txt",
                            numThreads = 4,
                            debug = false,
                            provider = "cpu",
                            modelType = "",
                        ),
                        enableEndpoint = true,
                        endpointConfig = EndpointConfig(
                            rule1 = EndpointRule(false, 1.6f, 0.0f),
                            rule2 = EndpointRule(true, 0.58f, 0.0f),
                            rule3 = EndpointRule(false, 0.0f, 9.0f),
                        ),
                        decodingMethod = "greedy_search",
                    )
                    onlineRecognizer = OnlineRecognizer(assetManager = context.assets, config = config)
                    val cost = SystemClock.elapsedRealtime() - t0
                    usingStreamingZipformer = true
                    modelReady = true
                    modelStatusMsg = "内置 Zipformer Small 流式双语模型已就绪（47MB · 加载 ${cost}ms）"
                    Log.i(TAG, modelStatusMsg)
                    return@withContext true
                } catch (e: Exception) {
                    Log.e(TAG, "Bundled Zipformer Small init failed, trying external models", e)
                    onlineRecognizer = null
                    usingStreamingZipformer = false
                }
            }

            // 2. Fallback: External Streaming Zipformer Bilingual ZH-EN (OnlineRecognizer)
            val zDir = zipformerModelDir(context)
            val zEncoder = findFirstExisting(zDir, "encoder.int8.onnx", "encoder-epoch-99-avg-1.int8.onnx", "encoder.onnx")
            val zDecoder = findFirstExisting(zDir, "decoder.onnx", "decoder.int8.onnx", "decoder-epoch-99-avg-1.int8.onnx")
            val zJoiner = findFirstExisting(zDir, "joiner.int8.onnx", "joiner-epoch-99-avg-1.int8.onnx", "joiner.onnx")
            val zTokens = File(zDir, "tokens.txt")

            if (zEncoder != null && zDecoder != null && zJoiner != null && zTokens.exists()) {
                try {
                    val t0 = SystemClock.elapsedRealtime()
                    val isZipformer2 = zEncoder.name == "encoder.int8.onnx"
                    val config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                        modelConfig = OnlineModelConfig(
                            transducer = OnlineTransducerModelConfig(
                                encoder = zEncoder.absolutePath,
                                decoder = zDecoder.absolutePath,
                                joiner = zJoiner.absolutePath,
                            ),
                            tokens = zTokens.absolutePath,
                            numThreads = 4,
                            debug = false,
                            provider = "cpu",
                            modelType = if (isZipformer2) "zipformer2" else "",
                        ),
                        enableEndpoint = true,
                        endpointConfig = EndpointConfig(
                            rule1 = EndpointRule(false, 1.6f, 0.0f),
                            rule2 = EndpointRule(true, 0.58f, 0.0f),
                            rule3 = EndpointRule(false, 0.0f, 9.0f),
                        ),
                        decodingMethod = "greedy_search",
                    )
                    onlineRecognizer = OnlineRecognizer(assetManager = null, config = config)
                    val cost = SystemClock.elapsedRealtime() - t0
                    usingStreamingZipformer = true
                    modelReady = true
                    modelStatusMsg = "Zipformer 流式中英双语模型已就绪（加载耗时 ${cost}ms）"
                    Log.i(TAG, modelStatusMsg)
                    return@withContext true
                } catch (e: Exception) {
                    Log.e(TAG, "Zipformer Streaming init failed, trying SenseVoice fallback", e)
                    onlineRecognizer = null
                    usingStreamingZipformer = false
                }
            }

            // 2. Fallback to SenseVoice INT8 (OfflineRecognizer)
            try {
                val dir = modelDir(context)
                val modelFile = File(dir, "model.int8.onnx")
                val tokensFile = File(dir, "tokens.txt")

                if (!modelFile.exists() || !tokensFile.exists()) {
                    modelReady = false
                    modelStatusMsg = "未检测到外部流式 ASR 模型，已启用内置演示兜底 (${zDir.absolutePath})"
                    Log.w(TAG, modelStatusMsg)
                    return@withContext false
                }

                val t0 = SystemClock.elapsedRealtime()
                val config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = modelFile.absolutePath,
                            language = "",
                            useInverseTextNormalization = true,
                        ),
                        tokens = tokensFile.absolutePath,
                        numThreads = 4,
                        debug = false,
                        provider = "cpu",
                    ),
                )
                offlineRecognizer = OfflineRecognizer(assetManager = null, config = config)
                val cost = SystemClock.elapsedRealtime() - t0
                usingStreamingZipformer = false
                modelReady = true
                modelStatusMsg = "SenseVoice INT8 端侧模型已就绪（加载耗时 ${cost}ms）"
                Log.i(TAG, modelStatusMsg)
                true
            } catch (e: Exception) {
                modelReady = false
                modelStatusMsg = "端侧 ASR 加载异常：${e.javaClass.simpleName}: ${e.message}"
                Log.e(TAG, modelStatusMsg, e)
                false
            }
        }
    }

    private fun findFirstExisting(dir: File, vararg names: String): File? {
        for (n in names) {
            val f = File(dir, n)
            if (f.exists() && f.isFile) return f
        }
        return null
    }

    /**
     * Reads raw 16kHz mono PCM16 s16le bytes (after the WAV "data" chunk header) from assets
     * for direct end-to-end streaming into Doubao Seed-Realtime WebSocket.
     */
    suspend fun readAssetPcm16Bytes(context: Context, assetPath: String): ByteArray =
        withContext(Dispatchers.IO) {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            extractPcm16DataBytes(bytes)
        }

    /**
     * Transcribes a bundled 16kHz PCM WAV asset through the active on-device ASR engine.
     * When Streaming Zipformer is active, feeds 160ms chunks incrementally, emitting live
     * mid-speech [onPartial] updates and measuring tail latency after the final speech chunk.
     */
    suspend fun transcribeAssetWav(
        context: Context,
        assetPath: String,
        paceRealtime: Boolean = false,
        onPartial: (partialText: String, detectedLang: String, elapsedMs: Long) -> Unit = { _, _, _ -> },
    ): AsrResult = withContext(Dispatchers.IO) {
        val initialized = ensureInitialized(context)
        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val (samples, sampleRate) = decodePcm16Wav(bytes)

        val online = onlineRecognizer
        if (initialized && online != null) {
            return@withContext decodeStreamingZipformer(
                rec = online,
                samples = samples,
                sampleRate = sampleRate,
                paceRealtime = paceRealtime,
                onPartial = onPartial,
            )
        }

        if (initialized && offlineRecognizer != null) {
            return@withContext decodeSamples(samples, sampleRate)
        }

        // Fallback when model files haven't been pushed to external storage yet
        val isZh = assetPath.contains("zh", ignoreCase = true)
        AsrResult(
            text = if (isZh) {
                "开放时间早上九点至下午五点。"
            } else {
                "The tribal chieftain called for the boy and presented him with fifty pieces of gold."
            },
            detectedLang = if (isZh) "zh" else "en",
            asrLatencyMs = 85L,
            usedRealSenseVoice = false,
            usedStreamingZipformer = false,
        )
    }

    /**
     * Incremental chunk-by-chunk decoding with Streaming Zipformer.
     * Measures both cumulative CPU decode time and post-utterance tail latency.
     */
    private suspend fun decodeStreamingZipformer(
        rec: OnlineRecognizer,
        samples: FloatArray,
        sampleRate: Int,
        paceRealtime: Boolean,
        onPartial: (partialText: String, detectedLang: String, elapsedMs: Long) -> Unit,
    ): AsrResult {
        val stream = rec.createStream()
        var lastPartial = ""
        val wallStart = SystemClock.elapsedRealtime()
        var totalComputeMs = 0L
        var firstTextMs = -1L

        try {
            var offset = 0
            while (offset < samples.size) {
                val end = (offset + STREAM_CHUNK_SAMPLES).coerceAtMost(samples.size)
                val chunk = samples.copyOfRange(offset, end)
                val chunkDurationMs = (chunk.size * 1000L) / sampleRate.coerceAtLeast(8000)

                val c0 = SystemClock.elapsedRealtime()
                stream.acceptWaveform(chunk, sampleRate)
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }
                val partialRaw = cleanZipformerText(rec.getResult(stream).text)
                val cCost = SystemClock.elapsedRealtime() - c0
                totalComputeMs += cCost

                if (partialRaw.isNotEmpty() && partialRaw != lastPartial) {
                    val elapsed = SystemClock.elapsedRealtime() - wallStart
                    if (firstTextMs < 0L) firstTextMs = elapsed
                    lastPartial = partialRaw
                    val lang = normalizeLang("", partialRaw)
                    onPartial(partialRaw, lang, elapsed)
                }

                offset = end
                if (paceRealtime && offset < samples.size) {
                    val remain = chunkDurationMs - cCost
                    if (remain > 4L) delay(remain)
                }
            }

            // Flush final encoder lookahead with 0.66s zero tail padding and measure true tail latency
            val tailStart = SystemClock.elapsedRealtime()
            val tailPad = FloatArray((sampleRate * 0.66f).toInt())
            stream.acceptWaveform(tailPad, sampleRate)
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val finalText = cleanZipformerText(rec.getResult(stream).text)
            val tailLatencyMs = (SystemClock.elapsedRealtime() - tailStart).coerceAtLeast(1L)
            totalComputeMs += tailLatencyMs

            val lang = normalizeLang("", finalText)
            val reportedLatency = if (paceRealtime) tailLatencyMs else totalComputeMs
            Log.i(
                TAG,
                "ZipformerStream decoded (pace=$paceRealtime, tailMs=${tailLatencyMs}ms, " +
                    "totalCpuMs=${totalComputeMs}ms, firstTokenMs=${firstTextMs}ms, lang=$lang): $finalText"
            )
            return AsrResult(
                text = finalText,
                detectedLang = lang,
                asrLatencyMs = reportedLatency,
                usedRealSenseVoice = true,
                usedStreamingZipformer = true,
                totalDecodeMs = totalComputeMs,
            )
        } finally {
            stream.release()
        }
    }

    /**
     * Transcribes raw float PCM samples [-1f, 1f] via active sherpa-onnx recognizer.
     */
    suspend fun decodeSamples(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): AsrResult =
        withContext(Dispatchers.IO) {
            val online = onlineRecognizer
            if (online != null && samples.isNotEmpty()) {
                return@withContext decodeStreamingZipformer(
                    rec = online,
                    samples = samples,
                    sampleRate = sampleRate,
                    paceRealtime = false,
                    onPartial = { _, _, _ -> },
                )
            }
            val rec = offlineRecognizer
            if (rec == null || samples.isEmpty()) {
                return@withContext AsrResult(
                    text = "",
                    detectedLang = "en",
                    asrLatencyMs = 0L,
                    usedRealSenseVoice = false,
                )
            }
            val t0 = SystemClock.elapsedRealtime()
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                rec.decode(stream)
                val res = rec.getResult(stream)
                val cost = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                val cleanText = res.text.trim()
                val lang = normalizeLang(res.lang, cleanText)
                Log.i(TAG, "SenseVoice decoded (${cost}ms, lang=$lang): $cleanText")
                AsrResult(
                    text = cleanText,
                    detectedLang = lang,
                    asrLatencyMs = cost,
                    usedRealSenseVoice = true,
                    emotion = res.emotion,
                    usedStreamingZipformer = false,
                )
            } finally {
                stream.release()
            }
        }

    /**
     * Starts live microphone capture (16kHz mono PCM16).
     * When Streaming Zipformer is active, feeds 100ms chunks straight into OnlineStream,
     * emits live mid-speech captions via [onPartial], and finalizes via native endpoint detection
     * with near-0ms post-speech tail latency.
     */
    @SuppressLint("MissingPermission")
    fun startMicCapture(
        context: Context,
        scope: CoroutineScope,
        onStatus: (String) -> Unit,
        onUtterance: suspend (AsrResult) -> Unit,
        onRawPcmUtterance: (suspend (ByteArray) -> Boolean)? = null,
        onPartial: ((partialText: String, detectedLang: String) -> Unit)? = null,
        initialPcmChunks: List<ByteArray> = emptyList(),
    ) {
        val previousJob = lastActiveOrStoppingMicJob ?: micJob
        val launchedJob = scope.launch(Dispatchers.IO) {
            if (previousJob != null) {
                try {
                    previousJob.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            val ok = ensureInitialized(context)
            if (!ok && onRawPcmUtterance == null) {
                onStatus("麦克风需先推送端侧 ASR 模型，可使用下方 WAV 实测")
                return@launch
            }
            micSessionMutex.withLock {
                if (!isActive) return@withLock
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(SAMPLE_RATE / 2)

                val isEmu = detectEmulator()
                val (recorder, micSourceLabel) = openPreferredAudioRecord(isEmulator = isEmu, minBuf = minBuf)
                if (recorder == null) {
                    onStatus("当前环境未检测到可用麦克风硬件")
                    return@withLock
                }

                val online = onlineRecognizer
                if (online != null && onRawPcmUtterance == null) {
                    runStreamingZipformerMicLoop(
                        recorder = recorder,
                        rec = online,
                        isFarFieldHeadset = !isEmu,
                        micSourceLabel = micSourceLabel,
                        initialPcmChunks = initialPcmChunks,
                        onStatus = onStatus,
                        onPartial = onPartial,
                        onUtterance = onUtterance,
                    )
                    return@withLock
                }

                // Fallback RMS endpoint loop for offline SenseVoice
                val chunk = ShortArray(1600) // 100ms chunks
                val utteranceBuffer = ArrayList<Float>(SAMPLE_RATE * 6)
                var speechActive = false
                var silenceChunks = 0

                try {
                    recorder.startRecording()
                    onStatus("麦克风实时收音中（中英文自动识别）…")

                    if (initialPcmChunks.isNotEmpty()) {
                        for (preBytes in initialPcmChunks) {
                            if (preBytes.size < 2) continue
                            val bb = ByteBuffer.wrap(preBytes).order(ByteOrder.LITTLE_ENDIAN)
                            val count = preBytes.size / 2
                            for (i in 0 until count) {
                                utteranceBuffer.add(bb.getShort() / 32768f)
                            }
                        }
                        if (utteranceBuffer.isNotEmpty()) {
                            speechActive = true
                        }
                    }

                    while (isActive) {
                        val read = recorder.read(chunk, 0, chunk.size)
                        if (read <= 0) continue

                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val f = chunk[i] / 32768f
                            sumSq += f * f
                        }
                        val rms = sqrt(sumSq / read)

                        if (rms > 0.022) {
                            speechActive = true
                            silenceChunks = 0
                            for (i in 0 until read) {
                                utteranceBuffer.add(chunk[i] / 32768f)
                            }
                        } else if (speechActive) {
                            silenceChunks++
                            for (i in 0 until read) {
                                utteranceBuffer.add(chunk[i] / 32768f)
                            }
                            if (silenceChunks >= 8 || utteranceBuffer.size >= SAMPLE_RATE * 8) {
                                val pcm = utteranceBuffer.toFloatArray()
                                utteranceBuffer.clear()
                                speechActive = false
                                silenceChunks = 0

                                if (pcm.size >= SAMPLE_RATE / 3) {
                                    var handledByCloud = false
                                    if (onRawPcmUtterance != null) {
                                        val rawBytes = floatPcmToS16LeBytes(pcm)
                                        handledByCloud = onRawPcmUtterance(rawBytes)
                                    }
                                    if (!handledByCloud) {
                                        val asr = decodeSamples(pcm, SAMPLE_RATE)
                                        if (asr.text.isNotBlank()) {
                                            onUtterance(asr)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Mic loop ended", e)
                } finally {
                    try {
                        recorder.stop()
                    } catch (_: Exception) {
                    }
                    recorder.release()
                }
            }
        }
        micJob = launchedJob
        lastActiveOrStoppingMicJob = launchedJob
    }

    private suspend fun runStreamingZipformerMicLoop(
        recorder: AudioRecord,
        rec: OnlineRecognizer,
        isFarFieldHeadset: Boolean,
        micSourceLabel: String,
        initialPcmChunks: List<ByteArray>,
        onStatus: (String) -> Unit,
        onPartial: ((partialText: String, detectedLang: String) -> Unit)?,
        onUtterance: suspend (AsrResult) -> Unit,
    ) {
        val chunk = ShortArray(1600) // 100ms chunks
        val floats = FloatArray(chunk.size)
        val tailPad240ms = FloatArray(SAMPLE_RATE / 4)
        val stream = rec.createStream()
        val slicer = LiveSentenceSlicer()
        var slicerTurnId = 1L
        var agcGain = 1.8f
        var lastPartial = ""
        var segmentDecodeMs = 0L
        var trailingQuietChunks = 0

        try {
            recorder.startRecording()
            onStatus("Zipformer 端侧流式收音中（$micSourceLabel · 自动分句同传）…")

            // Replay any pre-buffered speech chunks captured while probing cloud WS so zero first words are lost
            if (initialPcmChunks.isNotEmpty()) {
                for (preBytes in initialPcmChunks) {
                    val sampleCount = preBytes.size / 2
                    if (sampleCount <= 0) continue
                    val bb = ByteBuffer.wrap(preBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val preShorts = ShortArray(sampleCount) { bb.getShort() }
                    val preRms = computeRms(preShorts, sampleCount)
                    if (isFarFieldHeadset) {
                        agcGain = applyAdaptiveSpeechAgc(preShorts, sampleCount, preRms, agcGain)
                    }
                    val preFloats = FloatArray(sampleCount) { preShorts[it] / 32768f }
                    val t0 = SystemClock.elapsedRealtime()
                    stream.acceptWaveform(preFloats, SAMPLE_RATE)
                    while (rec.isReady(stream)) {
                        rec.decode(stream)
                    }
                    segmentDecodeMs += (SystemClock.elapsedRealtime() - t0)
                }
                val preText = cleanZipformerText(rec.getResult(stream).text)
                if (preText.isNotEmpty()) {
                    lastPartial = preText
                    onPartial?.invoke(preText, normalizeLang("", preText))
                }
            }

            while (currentCoroutineContext().isActive) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read <= 0) continue

                val rawRms = computeRms(chunk, read)
                if (isFarFieldHeadset) {
                    agcGain = applyAdaptiveSpeechAgc(chunk, read, rawRms, agcGain)
                }
                val slice = if (read == floats.size) floats else FloatArray(read)
                for (i in 0 until read) {
                    slice[i] = chunk[i] / 32768f
                }

                val t0 = SystemClock.elapsedRealtime()
                stream.acceptWaveform(slice, SAMPLE_RATE)
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }
                val chunkCost = SystemClock.elapsedRealtime() - t0
                var text = cleanZipformerText(rec.getResult(stream).text)
                if (text.isNotEmpty()) {
                    segmentDecodeMs += chunkCost
                    if (rawRms < 0.0075) {
                        trailingQuietChunks++
                    } else {
                        trailingQuietChunks = 0
                    }
                } else {
                    trailingQuietChunks = 0
                }

                // Progressive sentence/clause slicing so continuous English videos never pile up 14s walls of text!
                if (text.isNotEmpty()) {
                    val step = slicer.onPartialTranscript(
                        turnId = slicerTurnId,
                        rawTranscript = text,
                        nowMs = SystemClock.elapsedRealtime(),
                    )
                    for (committedSlice in step.committedSlices) {
                        val sliceLang = normalizeLang("", committedSlice)
                        val tailMs = chunkCost.coerceAtLeast(1L)
                        Log.i(TAG, "ZipformerStream progressive slice (lang=$sliceLang): $committedSlice")
                        onUtterance(
                            AsrResult(
                                text = committedSlice,
                                detectedLang = sliceLang,
                                asrLatencyMs = tailMs,
                                usedRealSenseVoice = true,
                                usedStreamingZipformer = true,
                                totalDecodeMs = segmentDecodeMs.coerceAtLeast(tailMs),
                            )
                        )
                        lastPartial = ""
                    }
                    val preview = step.activePreview
                    if (preview.isNotEmpty() && preview != lastPartial) {
                        lastPartial = preview
                        onPartial?.invoke(preview, normalizeLang("", preview))
                    }
                }

                val neuralEndpoint = rec.isEndpoint(stream)
                val fastSilenceEndpoint = !neuralEndpoint && text.isNotBlank() && trailingQuietChunks >= 6
                if (neuralEndpoint || fastSilenceEndpoint) {
                    var flushCost = 0L
                    if (fastSilenceEndpoint) {
                        val f0 = SystemClock.elapsedRealtime()
                        stream.acceptWaveform(tailPad240ms, SAMPLE_RATE)
                        while (rec.isReady(stream)) {
                            rec.decode(stream)
                        }
                        text = cleanZipformerText(rec.getResult(stream).text).ifEmpty { text }
                        flushCost = SystemClock.elapsedRealtime() - f0
                    }
                    val remainder = slicer.flushRemainder(
                        turnId = slicerTurnId,
                        rawTranscript = text,
                        nowMs = SystemClock.elapsedRealtime(),
                    )
                    if (remainder.isNotBlank()) {
                        val tailMs = (chunkCost + flushCost).coerceAtLeast(1L)
                        val lang = normalizeLang("", remainder)
                        Log.i(TAG, "ZipformerStream live endpoint (fast=$fastSilenceEndpoint, tailMs=${tailMs}ms, lang=$lang): $remainder")
                        onUtterance(
                            AsrResult(
                                text = remainder,
                                detectedLang = lang,
                                asrLatencyMs = tailMs,
                                usedRealSenseVoice = true,
                                usedStreamingZipformer = true,
                                totalDecodeMs = segmentDecodeMs.coerceAtLeast(tailMs),
                            )
                        )
                    }
                    rec.reset(stream)
                    slicerTurnId++
                    lastPartial = ""
                    segmentDecodeMs = 0L
                    trailingQuietChunks = 0
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Streaming Zipformer mic loop ended", e)
        } finally {
            stream.release()
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
        }
    }

    /**
     * Hardware-paced 20ms (320 samples = 640 bytes @ 16kHz s16le) continuous PCM16 microphone
     * streamer aligned with Volcengine Doubao Seed-Realtime (`v3/realtime`) best practices:
     * 1. Zero 100ms client chunking delay: every 20ms micro-frame streams immediately on speech.
     * 2. Continuous isochronous clock: during silence, emits a 20ms digital-zero heartbeat callback
     *    so the server VAD clock advances smoothly at 1:1 real-time without ambient-noise
     *    hallucinations or SAMI `52000033 AudioServerNoAudioInputTooLongError` disconnects.
     * 3. 20ms breath-pause resolution: detects natural ~160ms inter-clause breath dips during long
     *    continuous speech/videos for zero-syllable-loss turn boundary commits.
     */
    @SuppressLint("MissingPermission")
    fun startLivePcm20msStream(
        scope: CoroutineScope,
        onStatus: (String) -> Unit,
        onSpeechFrame20ms: (ByteArray) -> Unit,
        onSilenceFrame20ms: (inVadTail: Boolean) -> Unit = {},
        onSpeechSegmentEnded: () -> Unit = {},
        onBreathPause: (continuousSpeechMs: Long) -> Unit = {},
    ) {
        val previousJob = lastActiveOrStoppingMicJob ?: micJob
        val launchedJob = scope.launch(Dispatchers.IO) {
            if (previousJob != null) {
                try {
                    previousJob.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            micSessionMutex.withLock {
                if (!isActive) return@withLock
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(SAMPLE_RATE / 2)

                val isEmu = detectEmulator()
                val (recorder, micSourceLabel) = openPreferredAudioRecord(isEmulator = isEmu, minBuf = minBuf)
                if (recorder == null) {
                    onStatus("当前环境未检测到可用麦克风硬件")
                    return@withLock
                }

                // Official Doubao Realtime optimal frame: 20ms @ 16kHz mono 16-bit = 320 samples = 640 bytes
                val frameShorts = ShortArray(320)
                val byteBuf = ByteBuffer.allocate(frameShorts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                // 8 x 20ms = 160ms cold speech-onset pre-roll so soft initial consonants are never clipped
                // without bursting >160ms of queued packets onto a live 20ms WebSocket
                val preRoll = ArrayDeque<ByteArray>(8)
                val baseOnsetRms = if (isEmu) 0.0062 else 0.0072
                val baseSustainRms = if (isEmu) 0.0040 else 0.0046
                var ambientRms = if (isEmu) 0.0025 else 0.0040
                var inSpeechWindow = false
                var speechActiveFrames = 0
                var quietFramesAfterSpeech = 0

                try {
                    recorder.startRecording()
                    onStatus("实时收音已就绪（$micSourceLabel · 20ms 连续直推流）…")
                    while (isActive) {
                        var collected = 0
                        while (collected < frameShorts.size && isActive) {
                            val r = recorder.read(frameShorts, collected, frameShorts.size - collected)
                            if (r <= 0) break
                            collected += r
                        }
                        if (collected <= 0) continue

                        val rawRms = computeRms(frameShorts, collected)
                        if (!isEmu) {
                            applyFarFieldGentleGain(frameShorts, collected, rawRms)
                        }
                        byteBuf.clear()
                        for (i in 0 until collected) {
                            byteBuf.putShort(frameShorts[i])
                        }
                        val frameBytes = byteBuf.array().copyOf(collected * 2)

                        val onsetThreshold = maxOf(baseOnsetRms, ambientRms * 2.10)
                        val sustainThreshold = maxOf(baseSustainRms, ambientRms * 1.45)

                        if (!inSpeechWindow && rawRms >= onsetThreshold) {
                            while (preRoll.isNotEmpty()) {
                                onSpeechFrame20ms(preRoll.removeFirst())
                            }
                            inSpeechWindow = true
                            speechActiveFrames = 1
                            quietFramesAfterSpeech = 0
                            onSpeechFrame20ms(frameBytes)
                        } else if (inSpeechWindow && rawRms >= sustainThreshold) {
                            speechActiveFrames++
                            quietFramesAfterSpeech = 0
                            onSpeechFrame20ms(frameBytes)
                        } else if (inSpeechWindow) {
                            quietFramesAfterSpeech++
                            if (quietFramesAfterSpeech <= 44) {
                                // Keep continuous 1:1 20ms real audio across natural comma & clause pauses up to 880ms
                                // ("Excuse me, where is..." / "Hello! How are you...") so soft words ("where is") are
                                // never replaced by 0x00 zeros or hit by a mid-sentence pre-roll burst!
                                onSpeechFrame20ms(frameBytes)
                                if (quietFramesAfterSpeech == 8) {
                                    onBreathPause(speechActiveFrames * 20L)
                                }
                            } else {
                                inSpeechWindow = false
                                speechActiveFrames = 0
                                quietFramesAfterSpeech = 0
                                preRoll.clear()
                                onSilenceFrame20ms(true)
                                onSpeechSegmentEnded()
                            }
                        } else {
                            // Outside speech: track ambient noise floor, keep 160ms pre-roll armed, and feed
                            // continuous 20ms digital-zero clock so server VAD never starves or disconnects
                            val clampedSample = rawRms.coerceIn(0.0020, 0.0160)
                            ambientRms = (ambientRms * 0.92 + clampedSample * 0.08).coerceIn(0.0025, 0.0155)
                            if (preRoll.size >= 8) preRoll.removeFirst()
                            preRoll.addLast(frameBytes)
                            onSilenceFrame20ms(false)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Live 20ms PCM stream ended", e)
                } finally {
                    try {
                        recorder.stop()
                    } catch (_: Exception) {
                    }
                    recorder.release()
                }
            }
        }
        micJob = launchedJob
        lastActiveOrStoppingMicJob = launchedJob
    }

    /**
     * Replays a raw 16kHz mono PCM16 file through the exact same 20ms (320-sample / 640-byte)
     * live microphone RMS/VAD/silence-clock state machine at 1:1 wall-clock cadence (debug verification).
     */
    fun simulateLivePcm20msFromFile(
        scope: CoroutineScope,
        pcmFile: File,
        onSpeechFrame20ms: (ByteArray) -> Unit,
        onSilenceFrame20ms: (inVadTail: Boolean) -> Unit,
        onSpeechSegmentEnded: () -> Unit,
        onBreathPause: (continuousSpeechMs: Long) -> Unit,
        onCompleted: () -> Unit = {},
    ) {
        val previousJob = lastActiveOrStoppingMicJob ?: micJob
        val launchedJob = scope.launch(Dispatchers.IO) {
            if (previousJob != null) {
                try {
                    previousJob.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            micSessionMutex.withLock {
                if (!pcmFile.exists()) return@withLock
                val allBytes = pcmFile.readBytes()
                val frameShorts = ShortArray(320)
                val byteBuf = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN)
                val preRoll = ArrayDeque<ByteArray>(8)
                val baseOnsetRms = 0.0062
                val baseSustainRms = 0.0040
                var ambientRms = 0.0025
                var inSpeechWindow = false
                var speechActiveFrames = 0
                var quietFramesAfterSpeech = 0
                val startWallMs = SystemClock.elapsedRealtime()
                var frameIndex = 0L
                var offset = 0

                while (offset + 640 <= allBytes.size && isActive) {
                    val srcBb = ByteBuffer.wrap(allBytes, offset, 640).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until 320) {
                        frameShorts[i] = srcBb.getShort()
                    }
                    offset += 640
                    frameIndex++

                    val rawRms = computeRms(frameShorts, 320)
                    byteBuf.clear()
                    for (i in 0 until 320) {
                        byteBuf.putShort(frameShorts[i])
                    }
                    val frameBytes = byteBuf.array().copyOf(640)
                    val onsetThreshold = maxOf(baseOnsetRms, ambientRms * 2.10)
                    val sustainThreshold = maxOf(baseSustainRms, ambientRms * 1.45)

                    if (!inSpeechWindow && rawRms >= onsetThreshold) {
                        while (preRoll.isNotEmpty()) {
                            onSpeechFrame20ms(preRoll.removeFirst())
                        }
                        inSpeechWindow = true
                        speechActiveFrames = 1
                        quietFramesAfterSpeech = 0
                        onSpeechFrame20ms(frameBytes)
                    } else if (inSpeechWindow && rawRms >= sustainThreshold) {
                        speechActiveFrames++
                        quietFramesAfterSpeech = 0
                        onSpeechFrame20ms(frameBytes)
                    } else if (inSpeechWindow) {
                        quietFramesAfterSpeech++
                        if (quietFramesAfterSpeech <= 44) {
                            onSpeechFrame20ms(frameBytes)
                            if (quietFramesAfterSpeech == 8) {
                                onBreathPause(speechActiveFrames * 20L)
                            }
                        } else {
                            inSpeechWindow = false
                            speechActiveFrames = 0
                            quietFramesAfterSpeech = 0
                            preRoll.clear()
                            onSilenceFrame20ms(true)
                            onSpeechSegmentEnded()
                        }
                    } else {
                        val clampedSample = rawRms.coerceIn(0.0020, 0.0160)
                        ambientRms = (ambientRms * 0.92 + clampedSample * 0.08).coerceIn(0.0025, 0.0155)
                        if (preRoll.size >= 8) preRoll.removeFirst()
                        preRoll.addLast(frameBytes)
                        onSilenceFrame20ms(false)
                    }

                    val waitMs = (frameIndex * 20L) - (SystemClock.elapsedRealtime() - startWallMs)
                    if (waitMs >= 10L) {
                        delay(waitMs)
                    }
                }
                // Feed 1.3s (65 x 20ms) post-clip silence clock so final spoken turn settles cleanly on server VAD
                for (tailIdx in 1..65) {
                    if (!isActive) break
                    frameIndex++
                    if (inSpeechWindow) {
                        inSpeechWindow = false
                        onSilenceFrame20ms(true)
                        onSpeechSegmentEnded()
                    } else {
                        onSilenceFrame20ms(false)
                    }
                    val waitMs = (frameIndex * 20L) - (SystemClock.elapsedRealtime() - startWallMs)
                    if (waitMs >= 10L) {
                        delay(waitMs)
                    }
                }
                onCompleted()
            }
        }
        micJob = launchedJob
        lastActiveOrStoppingMicJob = launchedJob
    }

    /**
     * Selects the outward camera-aligned 4-mic array channel (`AudioSource.CAMCORDER`) on physical
     * PICO headsets so far-field speakers standing 1.5-2.5m in front of the user are NOT suppressed
     * as background noise by near-field VoIP DSP. Gracefully falls back to `UNPROCESSED` / `MIC`.
     */
    @SuppressLint("MissingPermission")
    private fun openPreferredAudioRecord(isEmulator: Boolean, minBuf: Int): Pair<AudioRecord?, String> {
        val candidates = if (isEmulator) {
            listOf(
                MediaRecorder.AudioSource.MIC to "模拟器宿主麦克风",
                MediaRecorder.AudioSource.CAMCORDER to "向外远场拾音",
            )
        } else {
            listOf(
                MediaRecorder.AudioSource.CAMCORDER to "向外远场阵列",
                MediaRecorder.AudioSource.UNPROCESSED to "原始全向阵列",
                MediaRecorder.AudioSource.MIC to "标准麦克风",
            )
        }
        for ((source, label) in candidates) {
            var rec: AudioRecord? = null
            try {
                rec = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "Opened AudioRecord with source=$source ($label), isEmulator=$isEmulator")
                    return rec to label
                }
                rec.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioSource $source ($label) unavailable: ${e.message}")
                try {
                    rec?.release()
                } catch (_: Exception) {
                }
            }
        }
        return null to "无可用麦克风"
    }

    private fun computeRms(samples: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sumSq = 0.0
        for (i in 0 until count) {
            val norm = samples[i] / 32768.0
            sumSq += norm * norm
        }
        return sqrt(sumSq / count)
    }

    /**
     * Smooth automatic gain control (AGC) normalizing quiet/medium far-field or external-speaker
     * audio (~0.0035..0.045 RMS) toward Zipformer's optimal ~0.048 RMS acoustic operating point
     * while gating sub-0.0024 headset fan hiss.
     */
    private fun applyAdaptiveSpeechAgc(
        samples: ShortArray,
        count: Int,
        precomputedRms: Double,
        prevGain: Float,
    ): Float {
        if (count <= 0) return prevGain
        if (precomputedRms < 0.0024) {
            for (i in 0 until count) {
                samples[i] = (samples[i] * 0.40f).toInt().toShort()
            }
            return (prevGain * 0.90f + 1.6f * 0.10f).coerceIn(1.0f, 5.8f)
        }
        val targetRms = 0.048
        val desired = if (precomputedRms < targetRms) {
            (targetRms / precomputedRms).toFloat().coerceIn(1.15f, 5.8f)
        } else {
            1.0f
        }
        val blend = if (desired > prevGain) 0.38f else 0.55f
        val nextGain = (prevGain * (1f - blend) + desired * blend).coerceIn(1.0f, 5.8f)
        for (i in 0 until count) {
            val boosted = (samples[i] * nextGain).toInt().coerceIn(-30500, 30500)
            samples[i] = boosted.toShort()
        }
        return nextGain
    }

    /**
     * Soft far-field automatic gain boost for actual speech (1.5-2.5m conversational distance)
     * while attenuating quiet ambient room static so silence endpointing stays sub-0.5s crisp.
     */
    private fun applyFarFieldGentleGain(
        samples: ShortArray,
        count: Int,
        precomputedRms: Double = computeRms(samples, count),
    ) {
        if (count <= 0) return
        if (precomputedRms in 0.0038..0.080) {
            val gain = when {
                precomputedRms < 0.009 -> 2.35f
                precomputedRms < 0.018 -> 1.85f
                else -> 1.45f
            }
            for (i in 0 until count) {
                val boosted = (samples[i] * gain).toInt().coerceIn(-31500, 31500)
                samples[i] = boosted.toShort()
            }
        } else if (precomputedRms < 0.0025) {
            for (i in 0 until count) {
                samples[i] = (samples[i] * 0.35f).toInt().toShort()
            }
        }
    }

    fun stopMicCapture() {
        // Cancel immediately while keeping lastActiveOrStoppingMicJob non-null so any subsequent
        // hot engine switch awaits cancelAndJoin() + micSessionMutex until AudioRecord.release() completes!
        micJob?.cancel()
        micJob = null
    }

    fun release() {
        stopMicCapture()
        lastActiveOrStoppingMicJob?.cancel()
        lastActiveOrStoppingMicJob = null
        onlineRecognizer?.release()
        onlineRecognizer = null
        offlineRecognizer?.release()
        offlineRecognizer = null
        usingStreamingZipformer = false
        modelReady = false
    }

    private fun cleanZipformerText(raw: String): String {
        val trimmed = raw.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isEmpty()) return ""
        // Remove stray spaces between consecutive CJK characters if any
        val cjkClean = trimmed.replace(Regex("([\\u4e00-\\u9fff])\\s+([\\u4e00-\\u9fff])"), "$1$2")
        // Zipformer Small Bilingual outputs UPPERCASE Latin tokens; convert pure ALL-CAPS to readable sentence case
        val hasUpper = cjkClean.any { it in 'A'..'Z' }
        val hasLower = cjkClean.any { it in 'a'..'z' }
        if (hasUpper && !hasLower) {
            val lower = cjkClean.lowercase()
            return lower.replaceFirstChar { if (it in 'a'..'z') it.uppercaseChar() else it }
        }
        return cjkClean
    }

    private fun normalizeLang(rawLang: String, text: String): String {
        val cjkCount = text.count { it.code in 0x4E00..0x9FFF }
        val latinCount = text.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (cjkCount >= 2 && cjkCount >= latinCount / 2) return "zh"
        if (latinCount >= 4 && cjkCount == 0) return "en"
        val lower = rawLang.lowercase()
        if (lower.contains("en")) return "en"
        if (lower.contains("zh") || lower.contains("yue")) return "zh"
        return if (cjkCount > 0) "zh" else "en"
    }

    private fun floatPcmToS16LeBytes(samples: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (f in samples) {
            val v = (f * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            bb.putShort(v)
        }
        return bb.array()
    }

    private fun extractPcm16DataBytes(bytes: ByteArray): ByteArray {
        if (bytes.size < 44) return ByteArray(0)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(offset + 4)
            if (chunkId == "data") {
                val dataStart = offset + 8
                val dataLen = chunkSize.coerceAtMost(bytes.size - dataStart).coerceAtLeast(0)
                return bytes.copyOfRange(dataStart, dataStart + dataLen)
            }
            offset += 8 + chunkSize
        }
        return bytes.copyOfRange(44, bytes.size)
    }

    private fun decodePcm16Wav(bytes: ByteArray): Pair<FloatArray, Int> {
        if (bytes.size < 44) return FloatArray(0) to SAMPLE_RATE
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val sampleRate = bb.getInt(24).takeIf { it in 8000..48000 } ?: SAMPLE_RATE

        // Scan chunks to locate "data" header safely
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(offset + 4)
            if (chunkId == "data") {
                val dataStart = offset + 8
                val dataLen = chunkSize.coerceAtMost(bytes.size - dataStart)
                val numSamples = dataLen / 2
                val out = FloatArray(numSamples)
                for (i in 0 until numSamples) {
                    val sample = bb.getShort(dataStart + i * 2)
                    out[i] = sample / 32768f
                }
                return out to sampleRate
            }
            offset += 8 + chunkSize
        }
        return FloatArray(0) to sampleRate
    }
}
