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
 * Callbacks for full-duplex persistent live streaming (continuous 20ms 640-byte mic audio micro-frames).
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
 * 1. Live microphone streams 20ms (640-byte) PCM16 micro-frames continuously with zero chunking lag
 *    and zero-allocation 20ms silent keepalive frames during quiet pauses (eliminating SAMI 52000033).
 * 2. Streams native 1-hop `response.output_text.delta` translations directly while guarding against
 *    multi-turn persona drift via direction-locked Chinese interpreter instructions, quiet-gap
 *    context rotation, and instant mid-stream `response.cancel` circuit breaking.
 */
object DoubaoSeedRealtimeClient {
    private const val TAG = "SpaceBubbleDoubaoWS"
    private const val DEFAULT_ENDPOINT = "wss://openspeech.bytedance.com/api/v3/realtime"
    private const val DEFAULT_MODEL = "1.3.0.0"
    internal const val FRAME_BYTES_20MS = 640 // 20ms @ 16kHz mono 16-bit PCM (320 samples * 2 bytes)
    private const val MAX_PENDING_20MS_FRAMES = 260 // 5.2s pre-roll buffer across handshake/rotation
    private const val CONTEXT_ROTATE_TURN_THRESHOLD = 6

    // Precomputed RFC-4648 Base64 for 640 zero bytes (213 * 3 + 1 -> 854 'A's + "=="):
    // zero heap allocation and zero android.util.Base64 dependency in JVM tests!
    internal val ZERO_20MS_BASE64: String = "A".repeat(854) + "=="
    private val ZERO_20MS_APPEND_PACKET: String =
        "{\"type\":\"input_audio_buffer.append\",\"audio\":\"$ZERO_20MS_BASE64\"}"
    private const val COMMIT_BUFFER_PACKET: String = "{\"type\":\"input_audio_buffer.commit\"}"
    private const val RESPONSE_CANCEL_PACKET: String = "{\"type\":\"response.cancel\"}"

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
    private val contextRotating = AtomicBoolean(false)
    @Volatile
    private var nativeTurnsInSession: Int = 0
    @Volatile
    private var lastSpeechFrameSentMs: Long = 0L
    @Volatile
    private var lastExplicitCommitMs: Long = 0L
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
    private val turnAccumulatedOutputs = ConcurrentHashMap<Long, StringBuilder>()
    private val turnCurrentChunkDeltas = ConcurrentHashMap<Long, StringBuilder>()
    private val turnLastDeltaMs = ConcurrentHashMap<Long, Long>()
    private val completedTurnIds = ConcurrentHashMap.newKeySet<Long>()
    private val liveAsrCancelledTurns = ConcurrentHashMap.newKeySet<Long>()
    private val liveAsrDispatchedTurns = ConcurrentHashMap.newKeySet<Long>()
    private val liveAsrDispatchedLength = ConcurrentHashMap<Long, Int>()
    private val liveAsrTurnAudioEndMs = ConcurrentHashMap<Long, Long>()
    private val abortedForRepairTurns = ConcurrentHashMap.newKeySet<Long>()
    private val pendingLiveAudioLock = Any()
    private val pendingLiveAudioQueue = ArrayDeque<ByteArray>(MAX_PENDING_20MS_FRAMES)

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
        val targetSignature = "$wireModel|${foreignLang.code}|${direction.storageKey}"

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
            nativeTurnsInSession = 0
            sessionReady = false

            val req = Request.Builder()
                .url(endpoint)
                .addHeader("X-Api-Key", apiKey)
                .build()

            val sessionInstructions = buildSessionInstructions(foreignLang, direction)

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
                    if (contextRotating.get() || reason == "context_hygiene_rotate") return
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
            if (pendingLiveAudioQueue.size >= MAX_PENDING_20MS_FRAMES) {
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
                val flushStartMs = SystemClock.elapsedRealtime()
                var flushedFrames = 0L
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
                    lastSpeechFrameSentMs = now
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
                    flushedFrames++
                    // Gentle 1.65x catch-up pacing (12ms per 20ms micro-frame): drains ~250ms handshake pre-roll
                    // smoothly without overflowing Volcengine's 1:1 real-time server VAD window!
                    if (remaining > 1) {
                        val waitMs = (flushedFrames * 12L) - (SystemClock.elapsedRealtime() - flushStartMs)
                        if (waitMs >= 10L) {
                            delay(waitMs)
                        }
                    }
                }
                val endedDuringBuffer = synchronized(pendingLiveAudioLock) {
                    val flag = pendingSpeechEndedWhileDisconnected
                    pendingSpeechEndedWhileDisconnected = false
                    flag
                }
                if (endedDuringBuffer && webSocket === ws && sessionReady) {
                    val tailStartMs = SystemClock.elapsedRealtime()
                    for (idx in 1..32) {
                        ws.send(ZERO_20MS_APPEND_PACKET)
                        val waitMs = (idx * 20L) - (SystemClock.elapsedRealtime() - tailStartMs)
                        if (waitMs >= 10L) delay(waitMs)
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
     * Sends a live 20ms (640-byte) PCM16 16kHz speech frame immediately over the persistent WebSocket
     * (or buffers up to 5.2s = 260 micro-frames during initial handshake / context refresh so first words are never lost).
     */
    fun sendLiveAudioChunk(pcm16kBytes: ByteArray): Boolean {
        if (pcm16kBytes.isEmpty()) return false
        val now = clockMs()
        lastActivityMs = now
        lastSpeechFrameSentMs = now
        val ws = webSocket
        if (ws == null || !sessionReady) {
            enqueuePendingLiveAudio(pcm16kBytes)
            if (autoReconnectEnabled && !contextRotating.get()) {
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
            // Stamp latest real speech arrival so TTFT reflects exact post-speech response latency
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
            if (autoReconnectEnabled && !contextRotating.get()) {
                triggerLiveAutoReconnectIfNeeded()
            }
        }
        return sent
    }

    /**
     * Streams a zero-allocation 20ms (640-byte) digital-zero PCM frame at continuous 1:1 real-time
     * cadence during post-speech VAD tails and quiet idle gaps:
     * 1. Keeps server neural VAD clock smooth and completely prevents SAMI `52000033` idle drops.
     * 2. Never feeds ambient headset fan noise during quiet periods (zero phantom hallucinations).
     * 3. Opportunistically rotates multi-turn dialogue context during >=1.8s quiet pauses after
     *    [CONTEXT_ROTATE_TURN_THRESHOLD] turns so Seed-Realtime never drifts into chatbot persona.
     */
    fun sendLiveSilenceFrame20ms(inVadTail: Boolean): Boolean {
        val ws = webSocket ?: return false
        if (!sessionReady || flushingPendingAudio) return false
        val now = clockMs()
        if (!inVadTail && maybeRotateContextInQuietGap(now)) {
            return false
        }
        val sent = ws.send(ZERO_20MS_APPEND_PACKET)
        if (sent) {
            lastActivityMs = now
            if (inVadTail) {
                lastAudioChunkSentMs = now
            }
        }
        return sent
    }

    private fun maybeRotateContextInQuietGap(now: Long): Boolean {
        if (liveAsrOnlyMode || !liveMicActive || !autoReconnectEnabled) return false
        if (nativeTurnsInSession < CONTEXT_ROTATE_TURN_THRESHOLD) return false
        val cfg = lastSavedSettings ?: return false
        val quietSinceSpeech = now - lastSpeechFrameSentMs
        val quietSinceResponse = now - lastResponseCreatedMs
        if (quietSinceSpeech < 1_800L || quietSinceResponse < 1_800L) return false
        val noTurnInFlight = synchronized(stateLock) {
            activeTurnId == 0L || activeTurnTextDone.get()
        }
        if (!noTurnInFlight || connectMutex.isLocked || liveReconnecting.get()) return false
        if (!contextRotating.compareAndSet(false, true)) return false
        nativeTurnsInSession = 0
        asrSettleScope.launch {
            try {
                safeLogI("Quiet-gap context hygiene rotation: clearing multi-turn dialogue history")
                connectMutex.withLock {
                    closeInternal("context_hygiene_rotate")
                }
                if (liveMicActive) {
                    ensureConnected(cfg, timeoutMs = 2_600L)
                }
            } finally {
                contextRotating.set(false)
            }
        }
        return true
    }

    /**
     * Called right after the live 20ms microphone stream finishes appending its crisp 320ms digital
     * silence tail (560ms total pause). Schedules a fast 260ms commit fallback if server-side VAD
     * has not auto-fired yet (~820ms total instead of 1850ms).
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
        val speechEndStamp = lastSpeechFrameSentMs
        liveCommitWatchdogJob = asrSettleScope.launch {
            // Let Volcengine's own server_vad trigger naturally on the continuous 1:1 20ms digital-zero stream!
            // Sending manual input_audio_buffer.commit or response.cancel into a live 20ms stream causes
            // Seed-Realtime 1.3.0.0 to spawn phantom echo rounds. Only rescue locally after 1,350ms if
            // server ASR recognized speech on a soft fade-out without S2S response.created firing.
            delay(1_350L)
            if (!liveMicActive || webSocket !== ws || !sessionReady || flushingPendingAudio) return@launch
            if (lastSpeechFrameSentMs == speechEndStamp && lastResponseCreatedMs < speechEndStamp) {
                val (stuckTid, fbLang) = synchronized(stateLock) {
                    val hasStartedOutput = activeTurnFirstTextMs > 0L || activeResponseText.isNotEmpty()
                    val tid = if (!hasStartedOutput && !activeTurnTextDone.get() && activeTurnId > 0L) activeTurnId else 0L
                    if (tid > 0L && !turnTranscripts[tid].isNullOrBlank()) {
                        abortedForRepairTurns.add(tid)
                        activeTurnTextDone.set(true)
                        tid to activeFallbackLang
                    } else {
                        0L to activeFallbackLang
                    }
                }
                if (stuckTid > 0L) {
                    safeLogI("Soft fade-out turn=$stuckTid recognized without S2S response.created; settling transcript immediately")
                    dispatchLiveAsrFinalizedOnce(
                        turnId = stuckTid,
                        fallbackLangSnap = fbLang,
                        audioEndSnap = speechEndStamp,
                        warmSnap = true,
                    )
                }
            }
        }
    }

    /**
     * In continuous 1:1 20ms streaming mode, progressive clause slicing is handled cleanly on the
     * client via [LiveSentenceSlicer] without sending mid-speech `input_audio_buffer.commit`
     * (which causes Seed-Realtime 1.3.0.0 to chop subsequent audio into 1-word items).
     */
    fun commitOnBreathPauseIfNeeded(
        continuousSpeechMs: Long,
        turnAlreadySliced: Boolean,
    ) {
        // Intentional no-op on live 20ms server_vad stream to preserve clean server turn boundaries.
    }

    /**
     * Immediately suppresses Doubao's voice-assistant output for [turnId] on the client so
     * stateless NMT takes over cleanly. Avoids sending `response.cancel` during continuous 20ms
     * live mic streaming because Seed-Realtime 1.3.0.0 treats `response.cancel` as a barge-in
     * that re-emits a phantom duplicate round of the same question!
     */
    fun abortTurnForStatelessRepair(turnId: Long) {
        abortedForRepairTurns.add(turnId)
        synchronized(stateLock) {
            if (activeTurnId == turnId) {
                activeTurnTextDone.set(true)
            }
        }
        nativeTurnsInSession += 2
        if (!liveMicActive) {
            val ws = webSocket ?: return
            if (!sessionReady) return
            try {
                ws.send(RESPONSE_CANCEL_PACKET)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Returns the finalized or settled transcript for [turnId], waiting briefly if streaming ASR
     * deltas are still landing right as mid-stream anti-chat takeover fires.
     */
    suspend fun awaitTurnTranscriptSettled(
        turnId: Long,
        fallbackTranscript: String = "",
        maxWaitMs: Long = 380L,
    ): String {
        val start = clockMs()
        while (turnId !in completedTurnIds) {
            val now = clockMs()
            val cur = turnTranscripts[turnId].orEmpty().trim()
            val lastDelta = turnLastDeltaMs[turnId] ?: 0L
            if (cur.isNotEmpty() && lastDelta > 0L && (now - lastDelta) >= 220L) {
                break
            }
            if (now - start >= maxWaitMs) break
            delay(25L)
        }
        return turnTranscripts[turnId].orEmpty().trim().ifEmpty { fallbackTranscript.trim() }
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
            ws.send(RESPONSE_CANCEL_PACKET)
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

            // Official Volcengine 1:1 real-time 20ms (640-byte) cadence prevents server VAD buffer overflow
            val targetPaceMs = if (paceChunkDelayMs > 0L) paceChunkDelayMs.coerceIn(12L, 20L) else 20L
            val chunkBytes = FRAME_BYTES_20MS // 20ms @ 16kHz s16le = 640 bytes
            val paceStartMs = SystemClock.elapsedRealtime()
            var framesSent = 0L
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
                offset += len
                framesSent++
                val now = SystemClock.elapsedRealtime()
                lastActivityMs = now
                val waitMs = (framesSent * targetPaceMs) - (now - paceStartMs)
                if (waitMs >= 10L) {
                    delay(waitMs)
                }
            }

            val audioEndMs = SystemClock.elapsedRealtime()
            synchronized(stateLock) {
                activeTurnAudioEndMs = audioEndMs
            }

            // Append 700ms (35 x 20ms) digital silence at 1:1 real-time 20ms cadence so server VAD fires deterministically
            val tailStartMs = SystemClock.elapsedRealtime()
            for (idx in 1..35) {
                if (vadEndedDef.isCompleted || asrCompDef.isCompleted) break
                ws.send(ZERO_20MS_APPEND_PACKET)
                val waitMs = (idx * 20L) - (SystemClock.elapsedRealtime() - tailStartMs)
                if (waitMs >= 10L) delay(waitMs)
            }

            // Fast settle loop: exit immediately when VAD/ASR completes OR once recognized transcript has
            // stabilized for >=320ms after speech end (prevents 7.4s wait on soft-ending utterances!)
            val waitStart = SystemClock.elapsedRealtime()
            var commitSent = false
            while (!vadEndedDef.isCompleted && !asrCompDef.isCompleted && isConnected()) {
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - waitStart
                val lastDelta = synchronized(stateLock) { activeTurnLastDeltaMs }
                val curTr = turnTranscripts[turnId].orEmpty()
                if (curTr.isNotEmpty() && lastDelta > 0L && (now - lastDelta) >= 320L) {
                    break
                }
                if (!commitSent && elapsed >= 450L) {
                    commitSent = true
                    ws.send(COMMIT_BUFFER_PACKET)
                }
                if (elapsed >= 2_200L) break
                delay(40L)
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

            // Stream 20ms micro-frames (640 bytes @ 16kHz s16le) at strict 1:1 real-time 20ms wall-clock cadence
            val targetPaceMs = if (paceChunkDelayMs > 0L) paceChunkDelayMs.coerceIn(12L, 20L) else 20L
            val chunkBytes = FRAME_BYTES_20MS
            val paceStartMs = SystemClock.elapsedRealtime()
            var framesSent = 0L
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
                offset += len
                framesSent++
                val now = SystemClock.elapsedRealtime()
                lastActivityMs = now
                val waitMs = (framesSent * targetPaceMs) - (now - paceStartMs)
                if (waitMs >= 10L) {
                    delay(waitMs)
                }
            }

            // Mark speech end right before silence tail so TTFT reflects true post-speech response time
            val audioEndMs = SystemClock.elapsedRealtime()
            synchronized(stateLock) {
                activeTurnAudioEndMs = audioEndMs
            }

            // Append 700ms (35 x 20ms) digital silence at 1:1 real-time 20ms cadence; stop early once output finishes!
            val tailStartMs = SystemClock.elapsedRealtime()
            for (idx in 1..35) {
                if (textDoneDef.isCompleted || activeTurnTextDone.get()) break
                ws.send(ZERO_20MS_APPEND_PACKET)
                val waitMs = (idx * 20L) - (SystemClock.elapsedRealtime() - tailStartMs)
                if (waitMs >= 10L) delay(waitMs)
            }

            // Wait up to 950ms for server VAD -> 1-hop output_text (typical warm TTFT is 5-310ms!).
            // On soft fade-out clips where server ASR recognized speech but S2S VAD didn't trigger response.created,
            // avoid hanging 10.4s: send commit and settle within ~650ms (unless output tokens are actively streaming).
            var gotText = withTimeoutOrNull(950L) { textDoneDef.await() } ?: false
            if (!gotText && !activeTurnTextDone.get() && isConnected()) {
                ws.send(COMMIT_BUFFER_PACKET)
                val waitStart = SystemClock.elapsedRealtime()
                while (!textDoneDef.isCompleted && !activeTurnTextDone.get() && isConnected()) {
                    val now = SystemClock.elapsedRealtime()
                    val hasStartedOutput = synchronized(stateLock) { activeTurnFirstTextMs > 0L }
                    val budgetMs = if (hasStartedOutput) 4_500L else 650L
                    if (now - waitStart >= budgetMs) break
                    delay(40L)
                }
                gotText = textDoneDef.isCompleted || activeTurnTextDone.get()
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
                // Only reset socket if NEITHER output_text NOR cloud transcript arrived; if cloud ASR recognized
                // finalTr on a soft-ending clip, keep the warm socket alive and return finalTr for instant NMT!
                if (finalTr.isEmpty()) {
                    closeInternal("turn_empty_reset")
                }
                val detected = if (finalTr.isNotEmpty()) detectLang(finalTr, fallbackLangHint) else fallbackLangHint
                val tailCost = (SystemClock.elapsedRealtime() - audioEndMs).coerceAtLeast(1L)
                DoubaoRealtimeOutcome(
                    success = false,
                    transcript = finalTr,
                    translatedText = "",
                    detectedLang = detected,
                    ttftMs = tailCost,
                    totalLatencyMs = totalMs,
                    wasWarmConnection = wasWarm,
                    engineUsedLabel = "豆包 20ms 同传",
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
                        // even if the previous turn was response.canceled. In finite single-WAV mode (!isLiveMode),
                        // keep activeTurnId pinned so an internal pause never wipes the active turn's output!
                        if (activeTurnId == 0L || (isLiveMode && (activeTurnTextDone.get() || isNewItem))) {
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
                            turnAccumulatedOutputs.keys.removeIf { it < minKeep }
                            turnCurrentChunkDeltas.keys.removeIf { it < minKeep }
                            turnLastDeltaMs.keys.removeIf { it < minKeep }
                            completedTurnIds.removeIf { it < minKeep }
                            liveAsrCancelledTurns.removeIf { it < minKeep }
                            liveAsrDispatchedTurns.removeIf { it < minKeep }
                            liveAsrDispatchedLength.keys.removeIf { it < minKeep }
                            liveAsrTurnAudioEndMs.keys.removeIf { it < minKeep }
                            abortedForRepairTurns.removeIf { it < minKeep }
                        }
                        activeTurnId
                    }
                    liveListener?.onTurnStarted(tid, itemId)
                }

                "conversation.item.input_audio_transcription.delta" -> {
                    val chunk = delta.ifEmpty { transcript }.ifEmpty { text }.trim()
                    if (chunk.isEmpty()) return

                    val (tid, callback, fallbackLang) = synchronized(stateLock) {
                        val mappedTid = if (itemId.isNotEmpty()) {
                            itemToTurnId.computeIfAbsent(itemId) {
                                if (activeTurnId == 0L) {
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
                            // Never allocate a phantom turnId mid-utterance on cumulative ASR deltas!
                            if (activeTurnId == 0L) {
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
                            ws?.send(RESPONSE_CANCEL_PACKET)
                        } else if (liveAsrOnlyMode && liveMicActive && activeTurnDeferred == null) {
                            // Drop Seed-Realtime's dialogue output locally without sending response.cancel
                            // (avoiding Volcengine's phantom echo round on cancelled live streams!)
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
                        if (mappedTid in abortedForRepairTurns) return
                        val refStart = if (activeTurnAudioEndMs > 0L) activeTurnAudioEndMs else now
                        if (activeTurnFirstTextMs < 0L) {
                            activeTurnFirstTextMs = (now - refStart).coerceAtLeast(1L)
                        }
                        activeResponseText.append(piece)
                        val committedPrefix = turnAccumulatedOutputs[mappedTid]?.toString().orEmpty()
                        val curChunk = turnCurrentChunkDeltas.computeIfAbsent(mappedTid) { StringBuilder() }
                        curChunk.append(piece)
                        Quad(mappedTid, committedPrefix + curChunk.toString(), activeTurnFirstTextMs, activeOnDelta)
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
                        if (activeTurnAsrOnly) {
                            ws?.send(RESPONSE_CANCEL_PACKET)
                            return
                        }
                        if (liveAsrOnlyMode) {
                            return
                        }
                        if (!liveMicActive && activeTurnDeferred == null) {
                            ws?.send(RESPONSE_CANCEL_PACKET)
                            return
                        }
                        val mappedTid = if (qid.isNotEmpty()) itemToTurnId[qid] ?: activeTurnId else activeTurnId
                        if (mappedTid in abortedForRepairTurns) {
                            return
                        }
                        val refStart = if (activeTurnAudioEndMs > 0L) activeTurnAudioEndMs else now
                        if (activeTurnFirstTextMs < 0L) {
                            activeTurnFirstTextMs = (now - refStart).coerceAtLeast(1L)
                        }
                        val curChunkText = turnCurrentChunkDeltas.remove(mappedTid)?.toString()?.trim().orEmpty()
                        val chunkFinal = doneText.ifEmpty { curChunkText }
                        val turnAcc = turnAccumulatedOutputs.computeIfAbsent(mappedTid) { StringBuilder() }
                        if (chunkFinal.isNotEmpty()) {
                            turnAcc.append(chunkFinal)
                            activeTurnDoneText = turnAcc.toString().trim()
                        }
                        val out = turnAcc.toString().trim().ifEmpty { activeTurnDoneText.ifEmpty { activeResponseText.toString().trim() } }
                        activeTurnTextDone.set(true)
                        nativeTurnsInSession++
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
                    // Only cancel TTS audio in finite single-WAV mode (!liveMicActive); in live 20ms streaming mode,
                    // letting server finish response.done naturally (~15ms) prevents phantom echo rounds!
                    if (!liveMicActive) {
                        ws?.send(RESPONSE_CANCEL_PACKET)
                    }
                }

                "response.canceled", "response.cancelled", "response.done" -> {
                    val now = clockMs()
                    var fallbackSnapshot: DoneSnapshot? = null
                    var interruptedTurn: Quad<Long, String, String, String>? = null
                    synchronized(stateLock) {
                        if (activeTurnId in abortedForRepairTurns) {
                            activeTurnTextDone.set(true)
                            activeCancelDeferred?.let { if (!it.isCompleted) it.complete(true) }
                            return
                        }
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
                                nativeTurnsInSession++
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
                    val isBenignTurnWarning = wasReady && (
                        errorMsg.contains("no active response", ignoreCase = true) ||
                            errorMsg.contains("cancel", ignoreCase = true) ||
                            errorMsg.contains("buffer too small", ignoreCase = true) ||
                            errorMsg.contains("commit_empty", ignoreCase = true) ||
                            errorCode.contains("commit_empty", ignoreCase = true) ||
                            errorCode.contains("response_cancel", ignoreCase = true)
                        )
                    if (isBenignTurnWarning) {
                        activeCancelDeferred?.let { if (!it.isCompleted) it.complete(true) }
                        return
                    }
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
        nativeTurnsInSession = 0
        lastSpeechFrameSentMs = 0L
        lastExplicitCommitMs = 0L
        contextRotating.set(false)
        lastConnectFailAtMs = 0L
        lastServerErrorDetail = ""
        turnCounter.set(0L)
        itemToTurnId.clear()
        turnTranscripts.clear()
        turnAccumulatedOutputs.clear()
        turnCurrentChunkDeltas.clear()
        turnLastDeltaMs.clear()
        completedTurnIds.clear()
        liveAsrCancelledTurns.clear()
        liveAsrDispatchedTurns.clear()
        liveAsrDispatchedLength.clear()
        liveAsrTurnAudioEndMs.clear()
        abortedForRepairTurns.clear()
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
     * Direction-aware, high-authority Chinese simultaneous-interpreter role instructions tailored
     * for Doubao Seed-Realtime (`zh_female_vv_jupiter_bigtts`).
     * Never uses `[SKIP]` tokens (which poison multi-turn S2S sessions); instead enforces strict
     * literal translation with explicit question-to-question behavioral rules so the model never
     * answers questions or greets back as a voice assistant.
     */
    internal fun buildSessionInstructions(
        foreignLang: ForeignLanguage,
        direction: TranslationDirection = TranslationDirection.AUTO,
    ): String {
        val coreIronRules = "【同传铁律】" +
            "1. 你是一台无感情的实时同声传译机，绝对不是语音助手、不是豆包聊天机器人。" +
            "2. 严禁回答任何提问、严禁接话寒暄、严禁自我介绍、严禁延伸解释、严禁输出“翻译如下：”等任何前后缀。" +
            "3. 问句守恒：听到任何疑问句或打招呼，必须原样直译为目标语种的疑问句或问候语！" +
            "例如听到 \"What is your name?\" 只输出 \"你叫什么名字？\"（严禁回答我是谁）；" +
            "听到 \"How are you today?\" 只输出 \"你今天怎么样？\"（严禁回答我很好）；" +
            "听到 \"What is the weather like?\" 只输出 \"天气怎么样？\"（严禁回答天气）；" +
            "听到 \"Hello\" 只输出 \"你好\"（严禁追问有什么可以帮您）。" +
            "4. 每一段语音都是独立同传任务，即使说话人重复同一句话，也必须如实重复直译，只输出纯净译文。"

        return when (direction) {
            TranslationDirection.FOREIGN_TO_ZH ->
                "【任务：${foreignLang.zhName}(${foreignLang.englishName}) → 简体中文 实时同声传译】" +
                    "当你听到${foreignLang.zhName}（或任何外语）语音时，只输出自然、准确、精炼的简体中文逐句直译；" +
                    "若偶发听到简体中文语音，仅原样简短复述原文，绝不接话回答。$coreIronRules"

            TranslationDirection.ZH_TO_FOREIGN ->
                "【任务：简体中文 → ${foreignLang.zhName}(${foreignLang.englishName} / ${foreignLang.nativeName}) 实时同声传译】" +
                    "当你听到简体中文语音时，只输出自然、准确、精炼的 ${foreignLang.englishName} (${foreignLang.nativeName}) 逐句直译（听到中文问句必须译为 ${foreignLang.englishName} 问句，绝不回答）；" +
                    "若偶发听到${foreignLang.zhName}语音，仅原样简短复述原文，绝不接话回答。$coreIronRules"

            TranslationDirection.AUTO ->
                "【任务：简体中文 ↔ ${foreignLang.zhName}(${foreignLang.englishName} / ${foreignLang.nativeName}) 双向实时同声传译】" +
                    "听到简体中文语音时，只输出对应的 ${foreignLang.englishName} (${foreignLang.nativeName}) 逐句直译；" +
                    "听到${foreignLang.zhName}（或任何非中文）语音时，只输出对应的简体中文逐句直译。$coreIronRules"
        }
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
