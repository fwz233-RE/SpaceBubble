package com.psp.spacebubble.translation

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.psp.spacebubble.state.ApiSettings
import com.psp.spacebubble.state.ForeignLanguage
import com.psp.spacebubble.state.TranslationDirection
import com.psp.spacebubble.state.detectUtteranceLangCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class DoubaoRealtimeOutcome(
    val success: Boolean,
    val transcript: String,
    val translatedText: String,
    val detectedLang: String, // "en" or "zh"
    val ttftMs: Long,
    val totalLatencyMs: Long,
    val wasWarmConnection: Boolean,
    val engineUsedLabel: String,
    val errorNote: String = "",
)

data class CloudAsrOutcome(
    val success: Boolean,
    val transcript: String,
    val detectedLang: String, // "en" or "zh"
    val tailLatencyMs: Long,
    val wasWarmConnection: Boolean,
    val errorNote: String = "",
)

/**
 * Callbacks for full-duplex persistent live streaming (continuous 100ms mic audio chunks).
 */
interface DoubaoLiveStreamListener {
    fun onConnectionState(connected: Boolean, detail: String)
    fun onTurnStarted(turnId: Long, itemId: String)
    fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String)
    fun onLiveTranslationDelta(turnId: Long, partialText: String, ttftMs: Long) {}
    fun onLiveTranslationDone(
        turnId: Long,
        transcript: String,
        translatedText: String,
        detectedLang: String,
        ttftMs: Long,
        totalMs: Long,
        warm: Boolean,
    ) {}
    fun onLiveAsrFinalized(
        turnId: Long,
        transcript: String,
        detectedLang: String,
        tailLatencyMs: Long,
        warm: Boolean,
    ) {}
    fun onLiveResponseInterrupted(
        turnId: Long,
        transcript: String,
        partialTranslation: String,
        detectedLang: String,
    ) {}
    fun onLiveSocketLost(reason: String) {}
}

/**
 * Persistent full-duplex WebSocket client for ByteDance Doubao Seed-Realtime 1.0
 * (`wss://openspeech.bytedance.com/api/v3/realtime`, header `X-Api-Key`, model `1.3.0.0`).
 *
 * Keeps ONE warm WebSocket + `session.create` alive across turns so:
 * 1. Live microphone streams 100ms PCM16 chunks continuously with ZERO 800ms local RMS wait,
 *    scrolling real-time `transcription.delta` while speaking and finalizing translation in ~370-500ms.
 * 2. Multi-turn utterances reuse the warm connection (ZERO TLS/WS handshake overhead),
 *    canceling unused TTS playback (`response.cancel`) cleanly between turns.
 */
object DoubaoSeedRealtimeClient {
    private const val TAG = "SpaceBubbleDoubaoWS"
    private const val DEFAULT_ENDPOINT = "wss://openspeech.bytedance.com/api/v3/realtime"
    private const val DEFAULT_MODEL = "1.3.0.0"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // persistent full-duplex socket
            .writeTimeout(8, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    private val connectMutex = Mutex()
    private val turnMutex = Mutex()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var activeApiKey: String = ""
    @Volatile
    private var activeEndpoint: String = ""
    @Volatile
    private var activeSessionSignature: String = ""
    @Volatile
    private var activeForeignLang: ForeignLanguage = ForeignLanguage.ENGLISH
    @Volatile
    private var activeDirection: TranslationDirection = TranslationDirection.AUTO
    @Volatile
    private var sessionReady: Boolean = false
    @Volatile
    private var lastActivityMs: Long = 0L
    @Volatile
    private var lastConnectFailAtMs: Long = 0L
    @Volatile
    private var lastSavedSettings: ApiSettings? = null
    private val liveReconnecting = AtomicBoolean(false)
    @Volatile
    private var sessionReadyDeferred: CompletableDeferred<Boolean>? = null
    @Volatile
    private var liveListener: DoubaoLiveStreamListener? = null

    private val turnCounter = AtomicLong(0L)
    internal var clockMs: () -> Long = { SystemClock.elapsedRealtime() }

    private fun safeLogI(msg: String) {
        try {
            Log.i(TAG, msg)
        } catch (_: RuntimeException) {
        }
    }

    private fun safeLogW(msg: String) {
        try {
            Log.w(TAG, msg)
        } catch (_: RuntimeException) {
        }
    }
    private val itemToTurnId = ConcurrentHashMap<String, Long>()
    private val turnTranscripts = ConcurrentHashMap<Long, String>()
    private val turnLastDeltaMs = ConcurrentHashMap<Long, Long>()
    private val completedTurnIds = ConcurrentHashMap.newKeySet<Long>()
    private val liveAsrCancelledTurns = ConcurrentHashMap.newKeySet<Long>()
    private val liveAsrDispatchedTurns = ConcurrentHashMap.newKeySet<Long>()
    private val liveAsrDispatchedLength = ConcurrentHashMap<Long, Int>()
    private val liveAsrTurnAudioEndMs = ConcurrentHashMap<Long, Long>()
    private val pendingLiveAudioLock = Any()
    private val pendingLiveAudioQueue = ArrayDeque<ByteArray>(64)

    @Volatile
    private var pendingSpeechEndedWhileDisconnected: Boolean = false
    @Volatile
    private var autoReconnectEnabled: Boolean = true
    @Volatile
    private var flushingPendingAudio: Boolean = false
    @Volatile
    private var lastAudioChunkSentMs: Long = 0L
    @Volatile
    private var lastResponseCreatedMs: Long = 0L
    @Volatile
    private var lastServerErrorDetail: String = ""
    private var liveFlushJob: Job? = null
    private var liveCommitWatchdogJob: Job? = null

    private val asrSettleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Active turn state (shared between live mic mode, WAV translate mode, and Cloud Streaming ASR mode)
    private val stateLock = Any()
    private var activeTurnId: Long = 0L
    private var activeResponseText = StringBuilder()
    private var activeTurnAudioEndMs: Long = 0L
    private var activeTurnFirstTextMs: Long = -1L
    private var activeTurnDoneText: String = ""
    private var activeTurnTextDone = AtomicBoolean(false)
    private var activeTurnDeferred: CompletableDeferred<Boolean>? = null
    private var activeCancelDeferred: CompletableDeferred<Boolean>? = null
    private var activeTurnAsrOnly: Boolean = false
    private var activeTurnVadEndedDeferred: CompletableDeferred<Boolean>? = null
    private var activeTurnAsrCompletedDeferred: CompletableDeferred<Boolean>? = null
    private var activeTurnLastDeltaMs: Long = 0L
    private var activeFallbackLang: String = "en"
    private var activeOnTranscript: ((String, String) -> Unit)? = null
    private var activeOnDelta: ((String, Long) -> Unit)? = null
    private var activeTurnWasWarm: Boolean = false

    fun isConnected(): Boolean = webSocket != null && sessionReady

    fun isRecentlyUnreachable(windowMs: Long = 25_000L): Boolean {
        val failedAt = lastConnectFailAtMs
        return failedAt > 0L && (clockMs() - failedAt) < windowMs
    }

    fun clearUnreachableCooldown() {
        lastConnectFailAtMs = 0L
    }

    fun lastErrorDetail(): String = lastServerErrorDetail

    fun setAutoReconnectEnabled(enabled: Boolean) {
        autoReconnectEnabled = enabled
    }

    fun setLiveListener(listener: DoubaoLiveStreamListener?) {
        liveListener = listener
    }

    /**
     * Pre-warms or ensures a live persistent Seed-Realtime WebSocket session is ready.
     * Returns Pair(ready, wasAlreadyWarm).
     */
    suspend fun ensureConnected(
        settings: ApiSettings,
        timeoutMs: Long = 3_200L,
    ): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        val apiKey = settings.doubaoApiKey.trim()
        if (apiKey.isEmpty()) return@withContext (false to false)
        lastSavedSettings = settings
        val endpoint = settings.doubaoBaseUrl.trim().takeIf { it.startsWith("ws") } ?: DEFAULT_ENDPOINT
        val wireModel = resolveWireModel(settings.doubaoModel)
        val foreignLang = settings.foreignLanguage
        val direction = settings.translationDirection
        activeDirection = direction
        activeForeignLang = foreignLang
        activeFallbackLang = foreignLang.code
        val targetSignature = "$wireModel|${foreignLang.code}"

        connectMutex.withLock {
            val idleTooLong = lastActivityMs > 0L && (SystemClock.elapsedRealtime() - lastActivityMs) > 5_000L
            if (
                webSocket != null &&
                sessionReady &&
                !idleTooLong &&
                activeApiKey == apiKey &&
                activeEndpoint == endpoint &&
                activeSessionSignature == targetSignature
            ) {
                startFlushingPendingLiveAudio(webSocket!!)
                return@withContext (true to true)
            }
            closeInternal(if (idleTooLong) "idle_refresh" else "reconfiguring_or_reconnecting")

            val t0 = SystemClock.elapsedRealtime()
            val readyDef = CompletableDeferred<Boolean>()
            sessionReadyDeferred = readyDef
            lastServerErrorDetail = ""
            activeApiKey = apiKey
            activeEndpoint = endpoint
            activeSessionSignature = targetSignature
            activeForeignLang = foreignLang
            activeDirection = direction
            activeFallbackLang = foreignLang.code
            sessionReady = false

            val req = Request.Builder()
                .url(endpoint)
                .addHeader("X-Api-Key", apiKey)
                .build()

            val sessionInstructions = buildSessionInstructions(foreignLang)

            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (webSocket !== ws) return
                    val elapsed = SystemClock.elapsedRealtime() - t0
                    Log.i(TAG, "Persistent Seed-Realtime WS opened in ${elapsed}ms (HTTP ${response.code}, sig=$targetSignature)")
                    val sessionCreate = JSONObject().apply {
                        put("type", "session.create")
                        put("session", JSONObject().apply {
                            put("model", wireModel)
                            put("instructions", sessionInstructions)
                            put("audio", JSONObject().apply {
                                put("input", JSONObject().apply {
                                    put("format", JSONObject().apply {
                                        put("type", "pcm")
                                        put("rate", 16000)
                                    })
                                })
                                put("output", JSONObject().apply {
                                    put("format", JSONObject().apply {
                                        put("type", "pcm_s16le")
                                        put("rate", 24000)
                                    })
                                    put("voice", "zh_female_vv_jupiter_bigtts")
                                    put("speed", 0)
                                    put("loudness", 0)
                                })
                            })
                            put("tools", JSONArray())
                        })
                    }
                    ws.send(sessionCreate.toString())
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (webSocket !== ws) return
                    handleServerMessage(ws, text, t0)
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code?.let { "HTTP $it" } ?: t.javaClass.simpleName
                    lastServerErrorDetail = "$code: ${t.message.orEmpty()}"
                    if (!readyDef.isCompleted) readyDef.complete(false)
                    // Critical race guard: never let a closing old socket clobber a newly opened active socket!
                    if (webSocket !== ws) return
                    Log.e(TAG, "Persistent WS failure ($code): ${t.message}")
                    sessionReady = false
                    webSocket = null
                    completePendingTurn(false)
                    liveListener?.onConnectionState(false, "豆包连接波动 ($code)，正在自动切换或重连…")
                    if (liveMicActive && autoReconnectEnabled) {
                        triggerLiveAutoReconnectIfNeeded()
                    }
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    if (!readyDef.isCompleted) readyDef.complete(false)
                    // Critical race guard: never let an old socket's delayed close ACK reset sessionReady on the new socket!
                    if (webSocket !== ws) return
                    Log.i(TAG, "Persistent WS closed ($code: $reason)")
                    sessionReady = false
                    webSocket = null
                    completePendingTurn(false)
                    val recentlySpoke = (SystemClock.elapsedRealtime() - lastActivityMs) <= 6_000L
                    if (liveMicActive && autoReconnectEnabled && recentlySpoke) {
                        liveListener?.onConnectionState(false, "豆包长连接重连中…")
                        triggerLiveAutoReconnectIfNeeded()
                    } else if (liveMicActive) {
                        // Quiet room idle close: stay on standby and reconnect seamlessly with buffered pre-roll on next speech
                        liveListener?.onConnectionState(true, "豆包同传待命中（开口即连）")
                    } else {
                        liveListener?.onConnectionState(false, "豆包长连接待命")
                    }
                }
            })
            webSocket = ws

            val ok = withTimeoutOrNull(timeoutMs) { readyDef.await() } ?: false
            if (!ok) {
                lastConnectFailAtMs = SystemClock.elapsedRealtime()
                closeInternal("connect_timeout_or_error")
            } else {
                lastConnectFailAtMs = 0L
                startFlushingPendingLiveAudio(ws)
            }
            return@withContext (ok to false)
        }
    }

    private fun enqueuePendingLiveAudio(chunk: ByteArray) {
        synchronized(pendingLiveAudioLock) {
            if (pendingLiveAudioQueue.size >= 52) {
                pendingLiveAudioQueue.removeFirst()
            }
            pendingLiveAudioQueue.addLast(chunk)
        }
    }

    fun clearPendingLiveAudio() {
        liveFlushJob?.cancel()
        liveFlushJob = null
        flushingPendingAudio = false
        synchronized(pendingLiveAudioLock) {
            pendingLiveAudioQueue.clear()
            pendingSpeechEndedWhileDisconnected = false
        }
    }

    /**
     * Atomically drains any pre-buffered microphone PCM chunks captured during a failed cloud
     * WebSocket handshake so fallback to local Zipformer loses zero syllables.
     */
    fun drainPendingLiveAudio(): List<ByteArray> {
        liveFlushJob?.cancel()
        liveFlushJob = null
        flushingPendingAudio = false
        return synchronized(pendingLiveAudioLock) {
            val copy = pendingLiveAudioQueue.toList()
            pendingLiveAudioQueue.clear()
            pendingSpeechEndedWhileDisconnected = false
            copy
        }
    }

    private fun startFlushingPendingLiveAudio(ws: WebSocket) {
        val hasPending = synchronized(pendingLiveAudioLock) {
            pendingLiveAudioQueue.isNotEmpty() || pendingSpeechEndedWhileDisconnected
        }
        if (!hasPending) return
        if (liveFlushJob?.isActive == true) return
        flushingPendingAudio = true
        liveFlushJob = asrSettleScope.launch {
            try {
                while (webSocket === ws && sessionReady) {
                    val (nextChunk, remaining) = synchronized(pendingLiveAudioLock) {
                        if (pendingLiveAudioQueue.isEmpty()) {
                            flushingPendingAudio = false
                            null to 0
                        } else {
                            pendingLiveAudioQueue.removeFirst() to pendingLiveAudioQueue.size
                        }
                    }
                    if (nextChunk == null) break
                    val now = SystemClock.elapsedRealtime()
                    lastActivityMs = now
                    lastAudioChunkSentMs = now
                    synchronized(stateLock) {
                        if (activeTurnFirstTextMs < 0L) {
                            activeTurnAudioEndMs = now
                        }
                    }
                    val b64 = Base64.encodeToString(nextChunk, Base64.NO_WRAP)
                    val sent = ws.send(
                        JSONObject().apply {
                            put("type", "input_audio_buffer.append")
                            put("audio", b64)
                        }.toString()
                    )
                    if (!sent) break
                    if (remaining > 1) {
                        delay(18L)
                    }
                }
                val endedDuringBuffer = synchronized(pendingLiveAudioLock) {
                    val flag = pendingSpeechEndedWhileDisconnected
                    pendingSpeechEndedWhileDisconnected = false
                    flag
                }
                if (endedDuringBuffer && webSocket === ws && sessionReady) {
                    val silence200ms = Base64.encodeToString(ByteArray(6400), Base64.NO_WRAP)
                    repeat(4) {
                        ws.send(
                            JSONObject().apply {
                                put("type", "input_audio_buffer.append")
                                put("audio", silence200ms)
                            }.toString()
                        )
                        delay(18L)
                    }
                    val now = SystemClock.elapsedRealtime()
                    lastActivityMs = now
                    lastAudioChunkSentMs = now
                    scheduleLiveCommitWatchdog(ws)
                }
            } finally {
                flushingPendingAudio = false
            }
        }
    }

    /**
     * Sends a live 100ms PCM16 16kHz audio chunk immediately over the persistent WebSocket
     * (or buffers up to 5.2s of pre-roll during initial handshake / reconnect so first words are never lost).
     */
    fun sendLiveAudioChunk(pcm16kBytes: ByteArray): Boolean {
        if (pcm16kBytes.isEmpty()) return false
        val now = clockMs()
        lastActivityMs = now
        val ws = webSocket
        if (ws == null || !sessionReady) {
            enqueuePendingLiveAudio(pcm16kBytes)
            if (autoReconnectEnabled) {
                triggerLiveAutoReconnectIfNeeded()
            }
            return false
        }
        // Preserve strict FIFO audio ordering while paced pre-buffer catch-up is draining
        if (flushingPendingAudio || synchronized(pendingLiveAudioLock) { pendingLiveAudioQueue.isNotEmpty() }) {
            enqueuePendingLiveAudio(pcm16kBytes)
            startFlushingPendingLiveAudio(ws)
            return true
        }
        lastAudioChunkSentMs = now
        val b64 = Base64.encodeToString(pcm16kBytes, Base64.NO_WRAP)
        synchronized(stateLock) {
            // Always refresh latest speech timestamp before response starts so TTFT never accumulates full 30s video length
            activeTurnAudioEndMs = now
        }
        val sent = ws.send(
            JSONObject().apply {
                put("type", "input_audio_buffer.append")
                put("audio", b64)
            }.toString()
        )
        if (!sent) {
            enqueuePendingLiveAudio(pcm16kBytes)
            if (autoReconnectEnabled) {
                triggerLiveAutoReconnectIfNeeded()
            }
        }
        return sent
    }

    /**
     * Called right after the live microphone stream finishes appending its post-speech digital
     * silence tail. Schedules a commit fallback if server-side VAD does not auto-fire within 750ms.
     */
    fun notifyLiveSpeechSegmentEnded() {
        val ws = webSocket
        if (ws == null || !sessionReady || flushingPendingAudio) {
            synchronized(pendingLiveAudioLock) {
                pendingSpeechEndedWhileDisconnected = true
            }
            return
        }
        scheduleLiveCommitWatchdog(ws)
    }

    private fun scheduleLiveCommitWatchdog(ws: WebSocket) {
        liveCommitWatchdogJob?.cancel()
        val speechEndStamp = lastAudioChunkSentMs
        liveCommitWatchdogJob = asrSettleScope.launch {
            delay(750L)
            if (!liveMicActive || webSocket !== ws || !sessionReady || flushingPendingAudio) return@launch
            // Only send explicit commit if no new speech arrived AND server hasn't started responding yet
            if (lastAudioChunkSentMs == speechEndStamp && lastResponseCreatedMs < speechEndStamp) {
                Log.i(TAG, "Server VAD quiet after silence tail; sending explicit input_audio_buffer.commit")
                try {
                    ws.send(JSONObject().put("type", "input_audio_buffer.commit").toString())
                    lastActivityMs = SystemClock.elapsedRealtime()
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Soft periodic buffer commit for non-stop audio streams (e.g. multi-minute videos with BGM)
     * invoked only during a natural 200ms inter-word dip after >= 26s without dropping any audio frame.
     */
    fun commitLongContinuousTurnIfNeeded() {
        val ws = webSocket ?: return
        if (!sessionReady || !liveMicActive || flushingPendingAudio) return
        val now = clockMs()
        if (now - lastResponseCreatedMs >= 22_000L) {
            try {
                ws.send(JSONObject().put("type", "input_audio_buffer.commit").toString())
                lastActivityMs = now
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Lightweight 20ms digital-zero heartbeat sent every ~3.5s of room quiet while connected so
     * Doubao's ~10s server idle timer never drops the warm socket right before the user speaks.
     */
    fun sendIdleKeepalive() {
        val ws = webSocket ?: return
        if (!sessionReady || flushingPendingAudio) return
        val idleMs = SystemClock.elapsedRealtime() - lastActivityMs
        if (idleMs < 3_200L) return
        val zero20ms = Base64.encodeToString(ByteArray(640), Base64.NO_WRAP)
        val sent = ws.send(
            JSONObject().apply {
                put("type", "input_audio_buffer.append")
                put("audio", zero20ms)
            }.toString()
        )
        if (sent) {
            lastActivityMs = SystemClock.elapsedRealtime()
        }
    }

    fun cancelActiveResponse() {
        synchronized(stateLock) {
            if (activeTurnDeferred == null) {
                activeTurnTextDone.set(true)
            }
        }
        val ws = webSocket ?: return
        if (!sessionReady) return
        try {
            ws.send(JSONObject().put("type", "response.cancel").toString())
        } catch (_: Exception) {
        }
    }

    private fun triggerLiveAutoReconnectIfNeeded() {
        val cfg = lastSavedSettings ?: return
        if (!liveMicActive || !autoReconnectEnabled) return
        // Never spawn a competing reconnect while ensureConnected is already handshaking
        if (connectMutex.isLocked) return
        if (!liveReconnecting.compareAndSet(false, true)) return
        asrSettleScope.launch {
            try {
                var reconnected = false
                val backoffs = longArrayOf(0L, 650L)
                for ((idx, waitMs) in backoffs.withIndex()) {
                    if (!liveMicActive || !autoReconnectEnabled) return@launch
                    if (waitMs > 0L) delay(waitMs)
                    if (isConnected()) {
                        reconnected = true
                        break
                    }
                    liveListener?.onConnectionState(false, "豆包长连接自动重连中 (${idx + 1}/${backoffs.size})…")
                    val (ok, _) = ensureConnected(cfg, timeoutMs = 2_800L)
                    if (ok) {
                        reconnected = true
                        break
                    }
                }
                if (!reconnected && liveMicActive && autoReconnectEnabled) {
                    liveListener?.onLiveSocketLost("豆包长连接多次重连未就绪，已切换本地流式互备通道")
                }
            } finally {
                delay(500L)
                liveReconnecting.set(false)
            }
        }
    }

    @Volatile
    private var liveMicActive: Boolean = false

    @Volatile
    private var liveAsrOnlyMode: Boolean = false

    fun setLiveMicActive(active: Boolean) {
        liveMicActive = active
        if (!active) {
            liveCommitWatchdogJob?.cancel()
            liveCommitWatchdogJob = null
            clearPendingLiveAudio()
        }
    }

    fun setLiveAsrOnlyMode(asrOnly: Boolean) {
        liveAsrOnlyMode = asrOnly
    }

    /**
     * Streams a finite PCM16 utterance over the persistent Doubao WebSocket in Cloud Streaming ASR
     * mode (used as the fast cloud ASR front-end for DeepSeek Flash no-thinking translation).
     * Emits real-time mid-speech transcripts via [onTranscriptUpdate], cancels Doubao's own reply
     * immediately on VAD end, and returns the finalized accurate transcript for DeepSeek.
     */
    suspend fun streamCloudAsr(
        pcm16kMonoBytes: ByteArray,
        settings: ApiSettings,
        fallbackLangHint: String = "en",
        paceChunkDelayMs: Long = 22L,
        onTranscriptUpdate: (transcript: String, detectedLang: String) -> Unit = { _, _ -> },
    ): CloudAsrOutcome {
        val first = streamCloudAsrOnce(
            pcm16kMonoBytes = pcm16kMonoBytes,
            settings = settings,
            fallbackLangHint = fallbackLangHint,
            paceChunkDelayMs = paceChunkDelayMs,
            onTranscriptUpdate = onTranscriptUpdate,
        )
        if (!first.success && first.wasWarmConnection) {
            Log.i(TAG, "Idle warm socket closed during Cloud ASR; transparently reconnecting once")
            return streamCloudAsrOnce(
                pcm16kMonoBytes = pcm16kMonoBytes,
                settings = settings,
                fallbackLangHint = fallbackLangHint,
                paceChunkDelayMs = paceChunkDelayMs,
                onTranscriptUpdate = onTranscriptUpdate,
            )
        }
        return first
    }

    private suspend fun streamCloudAsrOnce(
        pcm16kMonoBytes: ByteArray,
        settings: ApiSettings,
        fallbackLangHint: String,
        paceChunkDelayMs: Long,
        onTranscriptUpdate: (transcript: String, detectedLang: String) -> Unit,
    ): CloudAsrOutcome = withContext(Dispatchers.IO) {
        val apiKey = settings.doubaoApiKey.trim()
        if (apiKey.isEmpty()) {
            return@withContext CloudAsrOutcome(
                success = false,
                transcript = "",
                detectedLang = fallbackLangHint,
                tailLatencyMs = 0L,
                wasWarmConnection = false,
                errorNote = "Missing Doubao API Key",
            )
        }

        turnMutex.withLock {
            val (ready, wasWarm) = ensureConnected(settings)
            val ws = webSocket
            if (!ready || ws == null) {
                return@withContext CloudAsrOutcome(
                    success = false,
                    transcript = "",
                    detectedLang = fallbackLangHint,
                    tailLatencyMs = 0L,
                    wasWarmConnection = false,
                    errorNote = "Cloud ASR WebSocket connect failed",
                )
            }

            val turnId = turnCounter.incrementAndGet()
            val vadEndedDef = CompletableDeferred<Boolean>()
            val asrCompDef = CompletableDeferred<Boolean>()
            val cancelDoneDef = CompletableDeferred<Boolean>()
            synchronized(stateLock) {
                activeTurnId = turnId
                activeResponseText.setLength(0)
                activeTurnFirstTextMs = -1L
                activeTurnDoneText = ""
                activeTurnTextDone.set(false)
                activeTurnAsrOnly = true
                activeTurnDeferred = vadEndedDef
                activeTurnVadEndedDeferred = vadEndedDef
                activeTurnAsrCompletedDeferred = asrCompDef
                activeCancelDeferred = cancelDoneDef
                activeTurnLastDeltaMs = 0L
                activeFallbackLang = fallbackLangHint
                activeOnTranscript = onTranscriptUpdate
                activeOnDelta = null
                activeTurnWasWarm = wasWarm
                activeTurnAudioEndMs = 0L
            }

            val effectivePace = if (paceChunkDelayMs > 0L) paceChunkDelayMs else 22L
            val chunkBytes = 3200 // 100ms @ 16kHz s16le
            var offset = 0
            while (offset < pcm16kMonoBytes.size) {
                val len = minOf(chunkBytes, pcm16kMonoBytes.size - offset)
                val b64 = Base64.encodeToString(pcm16kMonoBytes, offset, len, Base64.NO_WRAP)
                ws.send(
                    JSONObject().apply {
                        put("type", "input_audio_buffer.append")
                        put("audio", b64)
                    }.toString()
                )
                lastActivityMs = SystemClock.elapsedRealtime()
                offset += len
                delay(effectivePace)
            }

            val audioEndMs = SystemClock.elapsedRealtime()
            synchronized(stateLock) {
                activeTurnAudioEndMs = audioEndMs
            }

            // Append 1.0s silence so server-side VAD triggers cleanly
            val silence200ms = Base64.encodeToString(ByteArray(6400), Base64.NO_WRAP)
            repeat(5) {
                ws.send(
                    JSONObject().apply {
                        put("type", "input_audio_buffer.append")
                        put("audio", silence200ms)
                    }.toString()
                )
                delay(20L)
            }

            var vadDone = withTimeoutOrNull(2_400L) { vadEndedDef.await() } ?: false
            if (!vadDone && !asrCompDef.isCompleted && isConnected()) {
                ws.send(JSONObject().put("type", "input_audio_buffer.commit").toString())
                vadDone = withTimeoutOrNull(5_000L) { vadEndedDef.await() } ?: false
            }

            // Wait briefly for trailing transcription deltas to finish settling (so final words are never clipped)
            if (!asrCompDef.isCompleted) {
                val settleStart = SystemClock.elapsedRealtime()
                while (!asrCompDef.isCompleted) {
                    val now = SystemClock.elapsedRealtime()
                    val lastDelta = synchronized(stateLock) { activeTurnLastDeltaMs }
                    val curTr = turnTranscripts[turnId].orEmpty()
                    if (curTr.isNotEmpty() && lastDelta > 0L && (now - lastDelta) >= 240L) {
                        break
                    }
                    if (now - settleStart >= 680L) break
                    delay(30L)
                }
            }

            // Drain response.canceled briefly so socket stays spotless for next turn
            withTimeoutOrNull(250L) { cancelDoneDef.await() }

            val (finalTr, lastDeltaAt) = synchronized(stateLock) {
                val tr = turnTranscripts[turnId].orEmpty().trim()
                val lastAt = activeTurnLastDeltaMs
                activeTurnAsrOnly = false
                activeOnTranscript = null
                activeTurnDeferred = null
                activeTurnVadEndedDeferred = null
                activeTurnAsrCompletedDeferred = null
                activeCancelDeferred = null
                tr to lastAt
            }

            val refEnd = if (lastDeltaAt >= audioEndMs) lastDeltaAt else SystemClock.elapsedRealtime()
            val tailMs = (refEnd - audioEndMs).coerceAtLeast(1L)

            if (finalTr.isNotEmpty()) {
                val lang = detectLang(finalTr, fallbackLangHint)
                Log.i(
                    TAG,
                    "CloudStreamingASR (${if (wasWarm) "warm" else "cold"}) turn=$turnId tailMs=${tailMs}ms lang=$lang tr=\"$finalTr\""
                )
                CloudAsrOutcome(
                    success = true,
                    transcript = finalTr,
                    detectedLang = lang,
                    tailLatencyMs = tailMs,
                    wasWarmConnection = wasWarm,
                )
            } else {
                closeInternal("cloud_asr_empty_reset")
                CloudAsrOutcome(
                    success = false,
                    transcript = "",
                    detectedLang = fallbackLangHint,
                    tailLatencyMs = tailMs,
                    wasWarmConnection = wasWarm,
                    errorNote = "No cloud transcript received",
                )
            }
        }
    }

    /**
     * Streams a finite PCM16 utterance (e.g., WAV test clip) over the PERSISTENT warm WebSocket.
     * Supports optional real-time chunk pacing so mid-speech scrolling subtitles can be observed,
     * and reuses the warm connection with ZERO handshake overhead across turns.
     */
    suspend fun streamAudioTranslate(
        pcm16kMonoBytes: ByteArray,
        settings: ApiSettings,
        fallbackLangHint: String = "en",
        paceChunkDelayMs: Long = 0L,
        onTranscriptUpdate: (transcript: String, detectedLang: String) -> Unit = { _, _ -> },
        onTranslationDelta: (partialText: String, ttftMs: Long) -> Unit = { _, _ -> },
    ): DoubaoRealtimeOutcome {
        val first = streamAudioTranslateOnce(
            pcm16kMonoBytes = pcm16kMonoBytes,
            settings = settings,
            fallbackLangHint = fallbackLangHint,
            paceChunkDelayMs = paceChunkDelayMs,
            onTranscriptUpdate = onTranscriptUpdate,
            onTranslationDelta = onTranslationDelta,
        )
        // If server closed an idle persistent socket (code 1000 after ~10s silence), transparently reconnect once
        if (!first.success && first.wasWarmConnection) {
            Log.i(TAG, "Idle warm socket closed by server; transparently reconnecting once")
            return streamAudioTranslateOnce(
                pcm16kMonoBytes = pcm16kMonoBytes,
                settings = settings,
                fallbackLangHint = fallbackLangHint,
                paceChunkDelayMs = paceChunkDelayMs,
                onTranscriptUpdate = onTranscriptUpdate,
                onTranslationDelta = onTranslationDelta,
            )
        }
        return first
    }

    private suspend fun streamAudioTranslateOnce(
        pcm16kMonoBytes: ByteArray,
        settings: ApiSettings,
        fallbackLangHint: String,
        paceChunkDelayMs: Long,
        onTranscriptUpdate: (transcript: String, detectedLang: String) -> Unit,
        onTranslationDelta: (partialText: String, ttftMs: Long) -> Unit,
    ): DoubaoRealtimeOutcome = withContext(Dispatchers.IO) {
        val apiKey = settings.doubaoApiKey.trim()
        if (apiKey.isEmpty()) {
            return@withContext DoubaoRealtimeOutcome(
                success = false,
                transcript = "",
                translatedText = "",
                detectedLang = fallbackLangHint,
                ttftMs = 0L,
                totalLatencyMs = 0L,
                wasWarmConnection = false,
                engineUsedLabel = "端侧兜底 (未填豆包 Key)",
                errorNote = "Missing Doubao API Key",
            )
        }

        turnMutex.withLock {
            val tTotalStart = SystemClock.elapsedRealtime()
            val (ready, wasWarm) = ensureConnected(settings)
            val ws = webSocket
            if (!ready || ws == null) {
                val cost = (SystemClock.elapsedRealtime() - tTotalStart).coerceAtLeast(1L)
                return@withContext DoubaoRealtimeOutcome(
                    success = false,
                    transcript = "",
                    translatedText = "",
                    detectedLang = fallbackLangHint,
                    ttftMs = cost,
                    totalLatencyMs = cost,
                    wasWarmConnection = false,
                    engineUsedLabel = "端侧兜底 (豆包建连失败)",
                    errorNote = "WebSocket connect failed",
                )
            }

            // Prepare clean per-turn state
            val turnId = turnCounter.incrementAndGet()
            val textDoneDef = CompletableDeferred<Boolean>()
            val cancelDoneDef = CompletableDeferred<Boolean>()
            synchronized(stateLock) {
                activeTurnId = turnId
                activeResponseText.setLength(0)
                activeTurnFirstTextMs = -1L
                activeTurnDoneText = ""
                activeTurnTextDone.set(false)
                activeTurnAsrOnly = false
                activeTurnDeferred = textDoneDef
                activeTurnVadEndedDeferred = null
                activeTurnAsrCompletedDeferred = null
                activeCancelDeferred = cancelDoneDef
                activeFallbackLang = fallbackLangHint
                activeOnTranscript = onTranscriptUpdate
                activeOnDelta = onTranslationDelta
                activeTurnWasWarm = wasWarm
                activeTurnAudioEndMs = 0L // 0 = still sending audio; ignore stale responses until audio finishes
            }

            // Stream 100ms chunks (3200 bytes @ 16kHz s16le) over the persistent WS
            val effectivePace = if (paceChunkDelayMs > 0L) paceChunkDelayMs else 22L
            val chunkBytes = 3200
            var offset = 0
            while (offset < pcm16kMonoBytes.size) {
                val len = minOf(chunkBytes, pcm16kMonoBytes.size - offset)
                val b64 = Base64.encodeToString(pcm16kMonoBytes, offset, len, Base64.NO_WRAP)
                ws.send(
                    JSONObject().apply {
                        put("type", "input_audio_buffer.append")
                        put("audio", b64)
                    }.toString()
                )
                lastActivityMs = SystemClock.elapsedRealtime()
                offset += len
                delay(effectivePace)
            }

            // Mark speech end right before silence tail so TTFT reflects true post-speech response time
            val audioEndMs = SystemClock.elapsedRealtime()
            synchronized(stateLock) {
                activeTurnAudioEndMs = audioEndMs
            }

            // Append 1.0s silence so server-side full-duplex VAD triggers cleanly
            val silence200ms = Base64.encodeToString(ByteArray(6400), Base64.NO_WRAP)
            repeat(5) {
                ws.send(
                    JSONObject().apply {
                        put("type", "input_audio_buffer.append")
                        put("audio", silence200ms)
                    }.toString()
                )
                delay(20L)
            }

            // Wait for server VAD -> translation output_text.done (fallback commit if quiet clip didn't auto-trigger)
            var gotText = withTimeoutOrNull(2_400L) { textDoneDef.await() } ?: false
            if (!gotText && !activeTurnTextDone.get() && isConnected()) {
                ws.send(JSONObject().put("type", "input_audio_buffer.commit").toString())
                gotText = withTimeoutOrNull(8_000L) { textDoneDef.await() } ?: false
            }

            // Drain response.canceled / response.done briefly so next turn never collides
            if (gotText) {
                withTimeoutOrNull(700L) { cancelDoneDef.await() }
            }

            val totalMs = (SystemClock.elapsedRealtime() - tTotalStart).coerceAtLeast(1L)
            val (finalText, ttft, finalTr) = synchronized(stateLock) {
                val txt = activeTurnDoneText.ifEmpty { activeResponseText.toString().trim() }
                val first = if (activeTurnFirstTextMs > 0L) activeTurnFirstTextMs else (SystemClock.elapsedRealtime() - audioEndMs).coerceAtLeast(1L)
                val tr = turnTranscripts[turnId].orEmpty().trim()
                activeOnTranscript = null
                activeOnDelta = null
                activeTurnDeferred = null
                activeCancelDeferred = null
                Triple(txt, first, tr)
            }

            if (finalText.isNotEmpty()) {
                val lang = detectLang(
                    text = finalTr.ifEmpty { finalText },
                    fallback = fallbackLangHint,
                    invertedIfNoTranscript = finalTr.isEmpty(),
                )
                val warmTag = if (wasWarm) "长连接热态" else "长连接首帧"
                Log.i(
                    TAG,
                    "Seed-Realtime PERSISTENT ($warmTag) turn=$turnId ttft=${ttft}ms total=${totalMs}ms " +
                        "lang=$lang tr=\"$finalTr\" out=\"$finalText\""
                )
                DoubaoRealtimeOutcome(
                    success = true,
                    transcript = finalTr.ifEmpty { if (lang == "zh") "（豆包实时中文语音）" else "(Doubao live English speech)" },
                    translatedText = finalText,
                    detectedLang = lang,
                    ttftMs = ttft,
                    totalLatencyMs = totalMs,
                    wasWarmConnection = wasWarm,
                    engineUsedLabel = "豆包 Realtime ($warmTag) · ${ttft}ms",
                )
            } else {
                // Socket may be stale; reset so next call reconnects cleanly
                closeInternal("turn_empty_reset")
                DoubaoRealtimeOutcome(
                    success = false,
                    transcript = finalTr,
                    translatedText = "",
                    detectedLang = fallbackLangHint,
                    ttftMs = totalMs,
                    totalLatencyMs = totalMs,
                    wasWarmConnection = wasWarm,
                    engineUsedLabel = "端侧兜底 (豆包超时重试)",
                    errorNote = "No output_text received",
                )
            }
        }
    }

    fun disconnect() {
        closeInternal("client_disconnect")
    }

    private fun handleServerMessage(ws: WebSocket?, raw: String, connectStartMs: Long) {
        try {
            val obj = JSONObject(raw)
            val type = obj.optString("type", "")
            val itemId = obj.optString("item_id", "")
                .ifEmpty { obj.optJSONObject("item")?.optString("id", "").orEmpty() }
            val qid = obj.optString("question_id", "")
                .ifEmpty { obj.optJSONObject("response")?.optString("question_id", "").orEmpty() }
            val delta = obj.optString("delta", "")
            val text = obj.optString("text", "")
            val transcript = obj.optString("transcript", "")
            val errObj = obj.optJSONObject("error")
            val errCode = errObj?.optString("code", "").orEmpty()
            val errMsg = errObj?.optString("message", "")
                ?.ifEmpty { obj.optString("message", raw.take(160)) }
                ?: obj.optString("message", if (type == "error") raw.take(160) else "")
            handleParsedEvent(
                ws = ws,
                type = type,
                itemId = itemId,
                questionId = qid,
                delta = delta,
                text = text,
                transcript = transcript,
                errorCode = errCode,
                errorMsg = errMsg,
                connectStartMs = connectStartMs,
            )
        } catch (e: Exception) {
            safeLogW("Error handling persistent WS frame: ${e.message}")
        }
    }

    internal fun handleParsedEvent(
        ws: WebSocket?,
        type: String,
        itemId: String = "",
        questionId: String = "",
        delta: String = "",
        text: String = "",
        transcript: String = "",
        errorCode: String = "",
        errorMsg: String = "",
        connectStartMs: Long = clockMs(),
    ) {
        try {
            when (type) {
                "response.output_audio.delta", "response.audio.delta" -> return

                "session.created", "session.updated" -> {
                    val now = clockMs()
                    val readyMs = (now - connectStartMs).coerceAtLeast(1L)
                    sessionReady = true
                    lastConnectFailAtMs = 0L
                    lastActivityMs = now
                    safeLogI("Persistent Seed-Realtime $type in ${readyMs}ms")
                    sessionReadyDeferred?.let { if (!it.isCompleted) it.complete(true) }
                    liveListener?.onConnectionState(true, "豆包全双工长连接就绪 (${readyMs}ms)")
                }

                "conversation.item.input_audio_transcription.started" -> {
                    val tid = synchronized(stateLock) {
                        val isLiveMode = (activeTurnDeferred == null)
                        val isNewItem = itemId.isEmpty() || !itemToTurnId.containsKey(itemId)
                        // In live mic mode, EVERY new server transcription item MUST allocate a fresh turnId
                        // even if the previous turn was response.canceled (where output_text.done never fired).
                        if (activeTurnId == 0L || activeTurnTextDone.get() || (isLiveMode && isNewItem)) {
                            val next = turnCounter.incrementAndGet()
                            activeTurnId = next
                            activeResponseText.setLength(0)
                            activeTurnDoneText = ""
                            activeTurnFirstTextMs = -1L
                            activeTurnTextDone.set(false)
                            activeTurnWasWarm = true
                            activeTurnAudioEndMs = clockMs()
                        }
                        if (itemId.isNotEmpty()) {
                            if (itemToTurnId.size > 64) itemToTurnId.clear()
                            itemToTurnId[itemId] = activeTurnId
                        }
                        if (turnTranscripts.size > 64) {
                            val minKeep = activeTurnId - 32L
                            turnTranscripts.keys.removeIf { it < minKeep }
                            turnLastDeltaMs.keys.removeIf { it < minKeep }
                            completedTurnIds.removeIf { it < minKeep }
                            liveAsrCancelledTurns.removeIf { it < minKeep }
                            liveAsrDispatchedTurns.removeIf { it < minKeep }
                            liveAsrDispatchedLength.keys.removeIf { it < minKeep }
                            liveAsrTurnAudioEndMs.keys.removeIf { it < minKeep }
                        }
                        activeTurnId
                    }
                    liveListener?.onTurnStarted(tid, itemId)
                }

                "conversation.item.input_audio_transcription.delta" -> {
                    val chunk = delta.ifEmpty { transcript }.ifEmpty { text }.trim()
                    if (chunk.isEmpty()) return

                    val (tid, callback, fallbackLang) = synchronized(stateLock) {
                        val isLiveMode = (activeTurnDeferred == null)
                        val mappedTid = if (itemId.isNotEmpty()) {
                            itemToTurnId.computeIfAbsent(itemId) {
                                if (activeTurnId == 0L || (isLiveMode && activeTurnTextDone.get())) {
                                    turnCounter.incrementAndGet().also { next ->
                                        activeTurnId = next
                                        activeResponseText.setLength(0)
                                        activeTurnDoneText = ""
                                        activeTurnFirstTextMs = -1L
                                        activeTurnTextDone.set(false)
                                    }
                                } else {
                                    activeTurnId
                                }
                            }
                        } else {
                            if (activeTurnId == 0L || (isLiveMode && activeTurnTextDone.get())) {
                                turnCounter.incrementAndGet().also { next ->
                                    activeTurnId = next
                                    activeResponseText.setLength(0)
                                    activeTurnDoneText = ""
                                    activeTurnFirstTextMs = -1L
                                    activeTurnTextDone.set(false)
                                }
                            } else {
                                activeTurnId
                            }
                        }
                        // Always accept latest cumulative ASR revision (including shorter ITN refinements like "2026")
                        turnTranscripts[mappedTid] = chunk
                        val nowDelta = clockMs()
                        turnLastDeltaMs[mappedTid] = nowDelta
                        if (mappedTid in liveAsrDispatchedTurns) {
                            val prevDispatchedLen = liveAsrDispatchedLength[mappedTid] ?: 0
                            if (chunk.length > prevDispatchedLen + 2) {
                                completedTurnIds.remove(mappedTid)
                            }
                        }
                        if (mappedTid == activeTurnId) {
                            activeTurnLastDeltaMs = nowDelta
                        }
                        val cb = if (mappedTid == activeTurnId) activeOnTranscript else null
                        Triple(mappedTid, cb, activeFallbackLang)
                    }
                    val latest = turnTranscripts[tid].orEmpty()
                    val lang = detectLang(latest, fallbackLang)
                    callback?.invoke(latest, lang)
                    liveListener?.onLiveTranscript(tid, itemId, latest, lang)
                }

                "conversation.item.input_audio_transcription.completed" -> {
                    val finalTr = transcript.ifEmpty { text }.trim()
                    val (tid, callback, fallbackLang) = synchronized(stateLock) {
                        val mappedTid = if (itemId.isNotEmpty()) itemToTurnId[itemId] ?: activeTurnId else activeTurnId
                        if (finalTr.isNotEmpty()) {
                            turnTranscripts[mappedTid] = finalTr
                        }
                        val nowComp = clockMs()
                        turnLastDeltaMs[mappedTid] = nowComp
                        completedTurnIds.add(mappedTid)
                        if (mappedTid == activeTurnId) {
                            activeTurnLastDeltaMs = nowComp
                            if (activeTurnAsrOnly) {
                                activeTurnAsrCompletedDeferred?.let { if (!it.isCompleted) it.complete(true) }
                                activeTurnVadEndedDeferred?.let { if (!it.isCompleted) it.complete(true) }
                            }
                        }
                        val cb = if (mappedTid == activeTurnId) activeOnTranscript else null
                        Triple(mappedTid, cb, activeFallbackLang)
                    }
                    val latest = turnTranscripts[tid].orEmpty()
                    if (latest.isNotEmpty()) {
                        val lang = detectLang(latest, fallbackLang)
                        callback?.invoke(latest, lang)
                        liveListener?.onLiveTranscript(tid, itemId, latest, lang)
                        // If response.created already cancelled Seed-Realtime's chatty reply for this turn,
                        // finalize immediately on the exact frame transcription completes (0ms polling wait)!
                        if (tid in liveAsrCancelledTurns) {
                            dispatchLiveAsrFinalizedOnce(
                                turnId = tid,
                                fallbackLangSnap = fallbackLang,
                                audioEndSnap = liveAsrTurnAudioEndMs[tid] ?: clockMs(),
                                warmSnap = true,
                            )
                        }
                    }
                }

                "response.created" -> {
                    val now = clockMs()
                    lastResponseCreatedMs = now
                    var asrOnlyTurnId = 0L
                    var shouldDispatchLiveAsr = false
                    var fallbackLangSnap = "en"
                    var audioEndSnap = now
                    var warmSnap = true
                    synchronized(stateLock) {
                        if (activeTurnDeferred == null && (activeTurnId == 0L || activeTurnTextDone.get())) {
                            activeTurnId = turnCounter.incrementAndGet()
                            activeTurnWasWarm = true
                        }
                        if (lastAudioChunkSentMs > 0L && (now - lastAudioChunkSentMs) <= 4_000L) {
                            activeTurnAudioEndMs = lastAudioChunkSentMs
                        } else if (activeTurnAudioEndMs <= 0L || (now - activeTurnAudioEndMs) > 4_000L) {
                            activeTurnAudioEndMs = now
                        }
                        activeResponseText.setLength(0)
                        activeTurnDoneText = ""
                        activeTurnFirstTextMs = -1L
                        activeTurnTextDone.set(false)
                        if (activeTurnAsrOnly) {
                            activeTurnVadEndedDeferred?.let { if (!it.isCompleted) it.complete(true) }
                            ws?.send(JSONObject().put("type", "response.cancel").toString())
                        } else if (liveAsrOnlyMode && liveMicActive && activeTurnDeferred == null) {
                            // Silence Seed-Realtime's conversational voice-assistant mouth at 0 tokens!
                            ws?.send(JSONObject().put("type", "response.cancel").toString())
                            val targetTid = if (questionId.isNotEmpty()) {
                                itemToTurnId[questionId] ?: activeTurnId
                            } else {
                                activeTurnId
                            }
                            asrOnlyTurnId = targetTid
                            shouldDispatchLiveAsr = (asrOnlyTurnId > 0L)
                            fallbackLangSnap = activeFallbackLang
                            audioEndSnap = if (activeTurnAudioEndMs > 0L) activeTurnAudioEndMs else now
                            warmSnap = activeTurnWasWarm
                            if (targetTid == activeTurnId) {
                                activeTurnTextDone.set(true)
                            }
                            if (shouldDispatchLiveAsr) {
                                liveAsrTurnAudioEndMs.putIfAbsent(asrOnlyTurnId, audioEndSnap)
                                liveAsrCancelledTurns.add(asrOnlyTurnId)
                            }
                        }
                    }
                    if (shouldDispatchLiveAsr) {
                        val capturedTid = asrOnlyTurnId
                        if (capturedTid in completedTurnIds) {
                            dispatchLiveAsrFinalizedOnce(
                                turnId = capturedTid,
                                fallbackLangSnap = fallbackLangSnap,
                                audioEndSnap = audioEndSnap,
                                warmSnap = warmSnap,
                            )
                        } else {
                            asrSettleScope.launch {
                                val settleStart = clockMs()
                                while (capturedTid !in completedTurnIds) {
                                    val nowLoop = clockMs()
                                    val curText = turnTranscripts[capturedTid].orEmpty().trim()
                                    if (
                                        capturedTid in liveAsrDispatchedTurns &&
                                        curText.length <= (liveAsrDispatchedLength[capturedTid] ?: 0) + 2
                                    ) {
                                        return@launch
                                    }
                                    val lastDeltaAt = turnLastDeltaMs[capturedTid] ?: 0L
                                    val activelyStreaming = lastDeltaAt > 0L && (nowLoop - lastDeltaAt) < 280L
                                    if (activelyStreaming && (nowLoop - settleStart) < 2_400L) {
                                        delay(30L)
                                        continue
                                    }
                                    val maxWaitMs = if (curText.isNotEmpty()) 420L else 1_400L
                                    if (nowLoop - settleStart >= maxWaitMs) break
                                    delay(25L)
                                }
                                dispatchLiveAsrFinalizedOnce(
                                    turnId = capturedTid,
                                    fallbackLangSnap = fallbackLangSnap,
                                    audioEndSnap = audioEndSnap,
                                    warmSnap = warmSnap,
                                )
                            }
                        }
                    }
                }

                "response.output_text.delta", "response.text.delta" -> {
                    val piece = delta.ifEmpty { text }
                    if (piece.isEmpty()) return
                    val qid = questionId
                    val now = clockMs()
                    lastResponseCreatedMs = now
                    val (tid, partial, ttft, cb) = synchronized(stateLock) {
                        if (activeTurnAsrOnly || liveAsrOnlyMode) return
                        if (!liveMicActive && activeTurnDeferred == null) return
                        if (activeTurnDeferred == null && (activeTurnId == 0L || (qid.isEmpty() && activeTurnTextDone.get()))) {
                            activeTurnId = turnCounter.incrementAndGet()
                            activeResponseText.setLength(0)
                            activeTurnDoneText = ""
                            activeTurnFirstTextMs = -1L
                            activeTurnTextDone.set(false)
                        }
                        val mappedTid = if (qid.isNotEmpty()) itemToTurnId[qid] ?: activeTurnId else activeTurnId
                        val refStart = if (activeTurnAudioEndMs > 0L) activeTurnAudioEndMs else now
                        if (activeTurnFirstTextMs < 0L) {
                            activeTurnFirstTextMs = (now - refStart).coerceAtLeast(1L)
                        }
                        activeResponseText.append(piece)
                        Quad(mappedTid, activeResponseText.toString(), activeTurnFirstTextMs, activeOnDelta)
                    }
                    if (com.psp.spacebubble.state.isSkippedOwnVoiceToken(partial)) return
                    cb?.invoke(partial, ttft)
                    liveListener?.onLiveTranslationDelta(tid, partial, ttft)
                }

                "response.output_text.done", "response.text.done" -> {
                    val doneText = text.ifEmpty { delta }.trim()
                    val qid = questionId
                    val now = clockMs()
                    lastResponseCreatedMs = now
                    val (tid, finalOut, ttft, totalFromEnd, tr, fallbackLang, warm, cb) = synchronized(stateLock) {
                        if (activeTurnAsrOnly || liveAsrOnlyMode) {
                            ws?.send(JSONObject().put("type", "response.cancel").toString())
                            return
                        }
                        if (!liveMicActive && activeTurnDeferred == null) {
                            ws?.send(JSONObject().put("type", "response.cancel").toString())
                            return
                        }
                        val mappedTid = if (qid.isNotEmpty()) itemToTurnId[qid] ?: activeTurnId else activeTurnId
                        val refStart = if (activeTurnAudioEndMs > 0L) activeTurnAudioEndMs else now
                        if (activeTurnFirstTextMs < 0L) {
                            activeTurnFirstTextMs = (now - refStart).coerceAtLeast(1L)
                        }
                        if (doneText.isNotEmpty()) activeTurnDoneText = doneText
                        val out = activeTurnDoneText.ifEmpty { activeResponseText.toString().trim() }
                        activeTurnTextDone.set(true)
                        val dur = (now - refStart).coerceAtLeast(activeTurnFirstTextMs)
                        val transcript = turnTranscripts[mappedTid].orEmpty()
                        activeTurnDeferred?.let { if (!it.isCompleted) it.complete(true) }
                        DoneSnapshot(
                            tid = mappedTid,
                            out = out,
                            ttft = activeTurnFirstTextMs,
                            totalFromEnd = dur,
                            tr = transcript,
                            fallbackLang = activeFallbackLang,
                            warm = activeTurnWasWarm,
                            cb = activeOnDelta,
                        )
                    }
                    if (finalOut.isNotEmpty() && !com.psp.spacebubble.state.isSkippedOwnVoiceToken(finalOut)) {
                        cb?.invoke(finalOut, ttft)
                        val lang = detectLang(tr.ifEmpty { finalOut }, fallbackLang, invertedIfNoTranscript = tr.isEmpty())
                        liveListener?.onLiveTranslationDone(
                            turnId = tid,
                            transcript = tr,
                            translatedText = finalOut,
                            detectedLang = lang,
                            ttftMs = ttft,
                            totalMs = totalFromEnd,
                            warm = warm,
                        )
                    } else if (com.psp.spacebubble.state.isSkippedOwnVoiceToken(finalOut)) {
                        liveListener?.onLiveTranslationDone(
                            turnId = tid,
                            transcript = tr,
                            translatedText = "[SKIP]",
                            detectedLang = "zh",
                            ttftMs = ttft,
                            totalMs = totalFromEnd,
                            warm = warm,
                        )
                    }
                    ws?.send(JSONObject().put("type", "response.cancel").toString())
                }

                "response.canceled", "response.cancelled", "response.done" -> {
                    val now = clockMs()
                    var fallbackSnapshot: DoneSnapshot? = null
                    var interruptedTurn: Quad<Long, String, String, String>? = null
                    synchronized(stateLock) {
                        val wasPendingLiveTurn = !activeTurnTextDone.get() &&
                            !activeTurnAsrOnly &&
                            !liveAsrOnlyMode &&
                            liveMicActive &&
                            activeTurnDeferred == null &&
                            activeTurnId > 0L
                        if (
                            type == "response.done" &&
                            !activeTurnTextDone.get() &&
                            !activeTurnAsrOnly &&
                            !liveAsrOnlyMode &&
                            (liveMicActive || activeTurnDeferred != null)
                        ) {
                            val out = activeTurnDoneText.ifEmpty { activeResponseText.toString().trim() }
                            if (out.isNotEmpty()) {
                                val refStart = if (activeTurnAudioEndMs > 0L) activeTurnAudioEndMs else now
                                val rawFirst = if (activeTurnFirstTextMs > 0L) activeTurnFirstTextMs else (now - refStart).coerceIn(1L, 3_500L)
                                val clampedFirst = rawFirst.coerceIn(1L, 3_500L)
                                val dur = (now - refStart).coerceAtLeast(clampedFirst)
                                val tr = turnTranscripts[activeTurnId].orEmpty()
                                activeTurnDeferred?.let { if (!it.isCompleted) it.complete(true) }
                                fallbackSnapshot = DoneSnapshot(
                                    tid = activeTurnId,
                                    out = out,
                                    ttft = clampedFirst,
                                    totalFromEnd = dur,
                                    tr = tr,
                                    fallbackLang = activeFallbackLang,
                                    warm = activeTurnWasWarm,
                                    cb = activeOnDelta,
                                )
                            } else if (wasPendingLiveTurn) {
                                val tr = turnTranscripts[activeTurnId].orEmpty()
                                if (tr.isNotBlank()) {
                                    interruptedTurn = Quad(activeTurnId, tr, "", activeFallbackLang)
                                }
                            }
                        } else if (wasPendingLiveTurn && type != "response.done") {
                            // Barge-in cancelled mid-sentence before output_text.done!
                            val tr = turnTranscripts[activeTurnId].orEmpty()
                            val partialOut = activeResponseText.toString().trim()
                            if (tr.isNotBlank()) {
                                interruptedTurn = Quad(activeTurnId, tr, partialOut, activeFallbackLang)
                            }
                        }
                        activeTurnTextDone.set(true)
                        activeCancelDeferred?.let { if (!it.isCompleted) it.complete(true) }
                    }
                    fallbackSnapshot?.let { snap ->
                        if (!com.psp.spacebubble.state.isSkippedOwnVoiceToken(snap.out)) {
                            snap.cb?.invoke(snap.out, snap.ttft)
                            val lang = detectLang(
                                snap.tr.ifEmpty { snap.out },
                                snap.fallbackLang,
                                invertedIfNoTranscript = snap.tr.isEmpty(),
                            )
                            liveListener?.onLiveTranslationDone(
                                turnId = snap.tid,
                                transcript = snap.tr,
                                translatedText = snap.out,
                                detectedLang = lang,
                                ttftMs = snap.ttft,
                                totalMs = snap.totalFromEnd,
                                warm = snap.warm,
                            )
                        }
                    }
                    interruptedTurn?.let { (tid, tr, partialOut, fbLang) ->
                        val lang = detectLang(tr, fbLang)
                        liveListener?.onLiveResponseInterrupted(
                            turnId = tid,
                            transcript = tr,
                            partialTranslation = partialOut,
                            detectedLang = lang,
                        )
                    }
                }

                "error" -> {
                    lastServerErrorDetail = if (errorCode.isNotEmpty()) "$errorCode: $errorMsg" else errorMsg
                    safeLogW("Persistent Seed-Realtime error event ($errorCode): $errorMsg")
                    val wasReady = sessionReady
                    if (!wasReady) {
                        sessionReadyDeferred?.let { if (!it.isCompleted) it.complete(false) }
                    }
                    synchronized(stateLock) {
                        if (activeTurnDeferred == null) {
                            activeTurnTextDone.set(true)
                        }
                    }
                    completePendingTurn(false)
                    if (wasReady) {
                        // SAMI idle errors (e.g. 52000033 AudioServerNoAudioInputTooLongError) invalidate the server
                        // audio stream even before TCP closes; reset immediately so next speech reconnects cleanly!
                        val isIdleNoAudio = errorMsg.contains("52000033") ||
                            errorMsg.contains("NoAudioInput", ignoreCase = true)
                        closeInternal(if (isIdleNoAudio) "sami_idle_reset" else "sami_error_reset")
                        if (isIdleNoAudio) {
                            lastConnectFailAtMs = 0L
                            if (liveMicActive) {
                                liveListener?.onConnectionState(true, "豆包同传待命中（开口即连）")
                            }
                        } else if (liveMicActive && autoReconnectEnabled) {
                            triggerLiveAutoReconnectIfNeeded()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            safeLogW("Error handling persistent WS event: ${e.message}")
        }
    }

    private fun dispatchLiveAsrFinalizedOnce(
        turnId: Long,
        fallbackLangSnap: String,
        audioEndSnap: Long,
        warmSnap: Boolean,
    ) {
        val finalTr: String
        val lastDelta: Long
        synchronized(stateLock) {
            finalTr = turnTranscripts[turnId].orEmpty().trim()
            if (finalTr.isEmpty()) return
            val prevLen = liveAsrDispatchedLength[turnId] ?: 0
            if (turnId in liveAsrDispatchedTurns && finalTr.length <= prevLen + 2) {
                return
            }
            liveAsrDispatchedTurns.add(turnId)
            liveAsrDispatchedLength[turnId] = finalTr.length
            lastDelta = turnLastDeltaMs[turnId] ?: activeTurnLastDeltaMs
        }
        val now = clockMs()
        val refEnd = if (lastDelta >= audioEndSnap) lastDelta else now
        val tailMs = (refEnd - audioEndSnap).coerceAtLeast(1L)
        val lang = detectLang(finalTr, fallbackLangSnap)
        liveListener?.onLiveAsrFinalized(
            turnId = turnId,
            transcript = finalTr,
            detectedLang = lang,
            tailLatencyMs = tailMs,
            warm = warmSnap,
        )
    }

    internal fun attachSessionDeferredForTest(def: CompletableDeferred<Boolean>) {
        sessionReady = false
        sessionReadyDeferred = def
    }

    internal fun markSessionReadyForTest(ready: Boolean) {
        sessionReady = ready
    }

    internal fun resetForTests() {
        closeInternal("test_reset")
        clearPendingLiveAudio()
        clockMs = { SystemClock.elapsedRealtime() }
        liveListener = null
        liveMicActive = false
        liveAsrOnlyMode = false
        autoReconnectEnabled = true
        lastConnectFailAtMs = 0L
        lastServerErrorDetail = ""
        turnCounter.set(0L)
        itemToTurnId.clear()
        turnTranscripts.clear()
        turnLastDeltaMs.clear()
        completedTurnIds.clear()
        liveAsrCancelledTurns.clear()
        liveAsrDispatchedTurns.clear()
        liveAsrDispatchedLength.clear()
        liveAsrTurnAudioEndMs.clear()
        synchronized(stateLock) {
            activeTurnId = 0L
            activeResponseText.setLength(0)
            activeTurnDoneText = ""
            activeTurnFirstTextMs = -1L
            activeTurnTextDone.set(false)
            activeTurnAsrOnly = false
            activeTurnDeferred = null
            activeTurnVadEndedDeferred = null
            activeTurnAsrCompletedDeferred = null
            activeCancelDeferred = null
        }
    }

    private fun completePendingTurn(ok: Boolean) {
        synchronized(stateLock) {
            activeTurnDeferred?.let { if (!it.isCompleted) it.complete(ok) }
            activeTurnVadEndedDeferred?.let { if (!it.isCompleted) it.complete(ok) }
            activeTurnAsrCompletedDeferred?.let { if (!it.isCompleted) it.complete(ok) }
            activeCancelDeferred?.let { if (!it.isCompleted) it.complete(ok) }
        }
    }

    private fun closeInternal(reason: String) {
        sessionReady = false
        val ws = webSocket
        webSocket = null
        if (ws != null) {
            try {
                ws.send(JSONObject().put("type", "session.close").toString())
                ws.close(1000, reason)
            } catch (_: Exception) {
            }
        }
        completePendingTurn(false)
    }

    private fun resolveWireModel(configured: String): String {
        val clean = configured.trim()
        if (clean.isEmpty() || clean.equals("doubao-seed-realtime-1.0", ignoreCase = true)) {
            return DEFAULT_MODEL
        }
        return clean
    }

    /**
     * Always prompt Seed-Realtime as a clean, stateless-style symmetrical bilingual translator
     * WITHOUT `[SKIP]` tokens. In multi-turn audio sessions, prompting an end-to-end speech model
     * to emit `[SKIP]` poisons subsequent English turns spoken by the same user's voice.
     * Single-direction own-voice filtering is enforced deterministically on the client via
     * `input_audio_transcription` Unicode script checks and target-language output verification.
     */
    internal fun buildSessionInstructions(foreignLang: ForeignLanguage): String {
        val strictRule = "CRITICAL ANTI-CHAT RULE: You are a pure speech translation machine, NOT a voice assistant and NOT a conversational AI. " +
            "NEVER answer questions, NEVER reply to greetings, NEVER introduce yourself, and NEVER hold a conversation. " +
            "If the speaker asks 'What is your name?', 'How are you?', 'What is the weather today?', or says 'Hello', you MUST translate that exact question or greeting literally into the target language instead of answering it. " +
            "Each audio turn is an independent literal translation task; even if the speaker repeats the exact same phrase, translate it again literally. " +
            "Output ONLY the translated text without prefixes or explanations."
        return "You are a simultaneous bilingual speech translator between Simplified Chinese and ${foreignLang.englishName} (${foreignLang.nativeName}). " +
            "When the speaker talks in Simplified Chinese, output ONLY the literal, natural ${foreignLang.englishName} (${foreignLang.nativeName}) translation. " +
            "When the speaker talks in ${foreignLang.englishName} (or any non-Chinese language), output ONLY the literal, natural Simplified Chinese translation. " +
            strictRule
    }

    private fun detectLang(text: String, fallback: String, invertedIfNoTranscript: Boolean = false): String {
        val effectiveFallback = fallback.ifBlank { activeForeignLang.code }
        if (text.isBlank()) {
            return when (activeDirection) {
                TranslationDirection.FOREIGN_TO_ZH -> activeForeignLang.code
                TranslationDirection.ZH_TO_FOREIGN -> "zh"
                TranslationDirection.AUTO -> effectiveFallback
            }
        }
        val textLang = detectUtteranceLangCode(text, effectiveFallback)
        return if (invertedIfNoTranscript) {
            if (textLang == "zh") activeForeignLang.code else "zh"
        } else {
            textLang
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
    private data class DoneSnapshot(
        val tid: Long,
        val out: String,
        val ttft: Long,
        val totalFromEnd: Long,
        val tr: String,
        val fallbackLang: String,
        val warm: Boolean,
        val cb: ((String, Long) -> Unit)?,
    )
}
