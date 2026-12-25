package com.psp.spacebubble.content

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.core.ecs.AnchorComponent
import com.pico.spatial.core.ecs.AnchorEntity
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.SkeletonPoseComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.psp.spacebubble.BuildConfig
import com.psp.spacebubble.audio.AsrResult
import com.psp.spacebubble.audio.SenseVoiceAsrEngine
import com.psp.spacebubble.spatial.SpatialMlFaceTracker
import com.psp.spacebubble.spatial.SpatialMlPipelineGuard
import com.psp.spacebubble.spatial.SpatialMlTrackerPhase
import com.psp.spacebubble.spatial.SpatialPermissionHelper
import com.psp.spacebubble.spatial.SpatialPoseSmoother
import com.psp.spacebubble.spatial.SpeakerMotionSimulator
import com.psp.spacebubble.state.ApiConfigStore
import com.psp.spacebubble.state.DeepSeekAsrSource
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.ForeignLanguage
import com.psp.spacebubble.state.OfflineNmtTier
import com.psp.spacebubble.state.SpaceBubbleStore
import com.psp.spacebubble.state.SpaceBubbleUiState
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.SpeakerSpatialPose
import com.psp.spacebubble.state.TrackingSource
import com.psp.spacebubble.state.TranslationDirection
import com.psp.spacebubble.state.TranslationEngine
import com.psp.spacebubble.state.resolveTurnDirection
import com.psp.spacebubble.state.shouldFilterOwnVoiceForLockedDirection
import com.psp.spacebubble.translation.DoubaoLiveStreamListener
import com.psp.spacebubble.translation.DoubaoSeedRealtimeClient
import com.psp.spacebubble.translation.LocalLlamaTranslator
import com.psp.spacebubble.translation.TranslationRouter
import java.util.concurrent.ConcurrentHashMap
import com.psp.spacebubble.ui.CONSOLE_WINDOW_ID
import com.psp.spacebubble.ui.CONSOLE_WINDOW_TAG
import com.psp.spacebubble.ui.ControlDockPanel
import com.psp.spacebubble.ui.SpeakerBubblePanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.atan2

private const val TAG = "SpaceBubble"
private const val BUBBLE_PANEL_ID = "speaker_bubble_panel"
private const val CONTROL_DOCK_ID = "control_dock_panel"
const val ACTION_SPACEBUBBLE_TEST = "com.psp.spacebubble.TEST_CMD"

private enum class ActiveMicRoute {
    NONE,
    DOUBAO_FULL_DUPLEX,
    DEEPSEEK_CLOUD_ASR,
    LOCAL_ZIPFORMER,
}

private class SpaceBubbleSceneOwner {
    var sceneRoot: Entity? = null
    var speakerRoot: Entity? = null
    var alexAvatarEntity: Entity? = null
    var linAvatarEntity: Entity? = null
    var haloRingEntity: Entity? = null
    var cameraBubbleAnchor: AnchorEntity? = null
    var bubblePanelEntity: Entity? = null
    var dockPanelEntity: Entity? = null
    var bubbleAttachedToCamera: Boolean = false
    var ringUnlitMat: UnlitMaterial? = null

    fun setSpeakerAccent(isEnSpeaker: Boolean) {
        // Switch realistic 3D human speaker avatar (Alex male EN vs Lin female ZH)
        alexAvatarEntity?.enabled = isEnSpeaker
        linAvatarEntity?.enabled = !isEnSpeaker

        // Subtle architectural tracking ring accents matching Google Blue / Google Mint
        val accentColor = if (isEnSpeaker) {
            Color4(0.66f, 0.78f, 0.98f, 1.0f) // Google Blue #A8C7FA
        } else {
            Color4(0.43f, 0.84f, 0.55f, 1.0f) // Google Mint #6DD58C
        }
        ringUnlitMat?.setBaseColor(accentColor)
    }

    fun destroy() {
        cameraBubbleAnchor?.destroy(true)
        sceneRoot?.destroy(true)
        cameraBubbleAnchor = null
        sceneRoot = null
        speakerRoot = null
        alexAvatarEntity = null
        linAvatarEntity = null
        haloRingEntity = null
        bubblePanelEntity = null
        dockPanelEntity = null
        bubbleAttachedToCamera = false
        ringUnlitMat = null
    }
}

@Composable
fun HomeStage() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val state by SpaceBubbleStore.state.collectAsState()
    val owner = remember { SpaceBubbleSceneOwner() }
    val motionSimulator = remember { SpeakerMotionSimulator() }
    val realFaceSmoother = remember { SpatialPoseSmoother(alpha = 0.34f) }
    val faceTracker = remember(context) { SpatialMlFaceTracker(context.applicationContext) }

    fun handleAsrAndTranslate(asr: AsrResult, existingBubbleId: Long? = null) {
        val snap = SpaceBubbleStore.state.value
        val curLang = snap.apiSettings.foreignLanguage
        val curDir = snap.apiSettings.translationDirection
        if (shouldFilterOwnVoiceForLockedDirection(asr.text, curLang, curDir)) {
            val filterMsg = "已过滤本方说话声（当前锁定：${curDir.dockLabel(curLang)}）"
            if (existingBubbleId != null) {
                SpaceBubbleStore.discardProvisionalBubble(existingBubbleId, filterMsg)
            } else {
                SpaceBubbleStore.updateStatusBanner(filterMsg)
            }
            return
        }
        val plan = resolveTurnDirection(
            detectedLangCode = asr.detectedLang,
            foreignLang = snap.apiSettings.foreignLanguage,
            direction = snap.apiSettings.translationDirection,
        )
        val speaker = plan.speaker
        val sourceTag = asr.engineShortTag
        val msgId = if (existingBubbleId != null) {
            SpaceBubbleStore.updateBubbleTranslation(
                id = existingBubbleId,
                translatedText = "翻译中…",
                latencyMs = asr.asrLatencyMs,
                engineLabel = "${snap.engine.shortLabel} · $sourceTag",
                isStreaming = true,
                originalText = asr.text,
                speaker = speaker,
                roleLabel = plan.roleLabel,
                directionLabel = plan.directionLabel,
                unhideIfDismissed = true,
            )
            existingBubbleId
        } else {
            SpaceBubbleStore.pushBubble(
                speaker = speaker,
                originalText = asr.text,
                translatedText = "翻译中…",
                engineLabel = "${snap.engine.shortLabel} · $sourceTag",
                latencyMs = asr.asrLatencyMs,
                isStreaming = true,
                roleLabel = plan.roleLabel,
                directionLabel = plan.directionLabel,
                unhideIfDismissed = true,
            )
        }
        scope.launch {
            val outcome = TranslationRouter.translate(
                text = asr.text,
                sourceLang = asr.detectedLang,
                engine = snap.engine,
                settings = snap.apiSettings,
                onStreamDelta = { partial, ttftMs ->
                    SpaceBubbleStore.updateBubbleTranslation(
                        id = msgId,
                        translatedText = partial,
                        latencyMs = asr.asrLatencyMs + ttftMs,
                        engineLabel = "${snap.engine.shortLabel} · $sourceTag",
                        isStreaming = true,
                    )
                },
            )
            val totalMs = asr.asrLatencyMs + outcome.totalLatencyMs
            Log.i(
                TAG,
                "E2E_RESULT speaker=${speaker.displayName} lang=${asr.detectedLang} " +
                    "cloudAsr=${asr.usedCloudStreamingAsr} realAsr=${asr.usedRealSenseVoice} zipformerStream=${asr.usedStreamingZipformer} " +
                    "asrMs=${asr.asrLatencyMs} asrCpuTotalMs=${asr.totalDecodeMs} " +
                    "transTtftMs=${outcome.ttftMs} transTotalMs=${outcome.totalLatencyMs} " +
                    "totalMs=$totalMs orig=\"${asr.text}\" trans=\"${outcome.translatedText}\""
            )
            val displayLatency = if (snap.engine == TranslationEngine.DEEPSEEK_CLOUD) {
                asr.asrLatencyMs + outcome.ttftMs
            } else {
                totalMs
            }
            SpaceBubbleStore.updateBubbleTranslation(
                id = msgId,
                translatedText = outcome.translatedText,
                latencyMs = displayLatency,
                engineLabel = "${outcome.engineUsedLabel} · $sourceTag",
                isStreaming = false,
            )
        }
    }

    suspend fun runDoubaoRealtimePcm(
        pcmBytes: ByteArray,
        fallbackLangHint: String,
        paceChunkDelayMs: Long = 0L,
    ): Boolean {
        val snap = SpaceBubbleStore.state.value
        if (snap.engine != TranslationEngine.DOUBAO_CLOUD || snap.apiSettings.doubaoApiKey.isBlank()) {
            return false
        }
        val initPlan = resolveTurnDirection(
            detectedLangCode = fallbackLangHint,
            foreignLang = snap.apiSettings.foreignLanguage,
            direction = snap.apiSettings.translationDirection,
        )
        val msgId = SpaceBubbleStore.pushBubble(
            speaker = initPlan.speaker,
            originalText = if (DoubaoSeedRealtimeClient.isConnected()) "豆包长连接实时听译中…" else "正在建立豆包长连接…",
            translatedText = "同声传译中…",
            engineLabel = "豆包 Realtime",
            latencyMs = 0L,
            isStreaming = true,
            roleLabel = initPlan.roleLabel,
            directionLabel = initPlan.directionLabel,
        )
        val outcome = DoubaoSeedRealtimeClient.streamAudioTranslate(
            pcm16kMonoBytes = pcmBytes,
            settings = snap.apiSettings,
            fallbackLangHint = fallbackLangHint,
            paceChunkDelayMs = paceChunkDelayMs,
            onTranscriptUpdate = { tr, lang ->
                val curCfg = SpaceBubbleStore.state.value.apiSettings
                val plan = resolveTurnDirection(lang, curCfg.foreignLanguage, curCfg.translationDirection)
                SpaceBubbleStore.updateBubbleTranslation(
                    id = msgId,
                    translatedText = SpaceBubbleStore.state.value.activeBubble?.translatedText ?: "同声传译中…",
                    latencyMs = SpaceBubbleStore.state.value.activeBubble?.latencyMs ?: 0L,
                    engineLabel = "豆包 Realtime · 听译中",
                    isStreaming = true,
                    originalText = tr,
                    speaker = plan.speaker,
                    roleLabel = plan.roleLabel,
                    directionLabel = plan.directionLabel,
                    unhideIfDismissed = true,
                )
            },
            onTranslationDelta = { partial, ttftMs ->
                SpaceBubbleStore.updateBubbleTranslation(
                    id = msgId,
                    translatedText = partial,
                    latencyMs = ttftMs,
                    engineLabel = "豆包 Realtime · ${ttftMs}ms",
                    isStreaming = true,
                    unhideIfDismissed = true,
                )
            },
        )
        if (outcome.success) {
            val finalPlan = resolveTurnDirection(
                detectedLangCode = outcome.detectedLang,
                foreignLang = snap.apiSettings.foreignLanguage,
                direction = snap.apiSettings.translationDirection,
            )
            Log.i(
                TAG,
                "E2E_DOUBAO_PERSISTENT warm=${outcome.wasWarmConnection} role=${finalPlan.roleLabel} " +
                    "lang=${outcome.detectedLang} ttftMs=${outcome.ttftMs} totalMs=${outcome.totalLatencyMs} " +
                    "orig=\"${outcome.transcript}\" trans=\"${outcome.translatedText}\""
            )
            SpaceBubbleStore.updateBubbleTranslation(
                id = msgId,
                translatedText = outcome.translatedText,
                latencyMs = outcome.ttftMs,
                engineLabel = outcome.engineUsedLabel,
                isStreaming = false,
                originalText = outcome.transcript,
                speaker = finalPlan.speaker,
                roleLabel = finalPlan.roleLabel,
                directionLabel = finalPlan.directionLabel,
                unhideIfDismissed = true,
            )
            return true
        }
        // Fallback smoothly inside the same bubble if cloud WS failed
        SpaceBubbleStore.updateBubbleTranslation(
            id = msgId,
            translatedText = "豆包连接重试中，已切回端侧…",
            latencyMs = outcome.totalLatencyMs,
            engineLabel = outcome.engineUsedLabel,
            isStreaming = false,
        )
        return false
    }

    fun runAssetWavTest(
        assetPath: String,
        label: String,
        paceChunkDelayMs: Long = 0L,
        paceLocalRealtime: Boolean = false,
    ) {
        val snap = SpaceBubbleStore.state.value
        val langHint = if (assetPath.contains("zh", ignoreCase = true)) "zh" else "en"
        if (snap.engine == TranslationEngine.DOUBAO_CLOUD && snap.apiSettings.doubaoApiKey.isNotBlank()) {
            SpaceBubbleStore.updateStatusBanner("正在通过豆包长连接实时推流 $label …")
            scope.launch {
                val pcm = SenseVoiceAsrEngine.readAssetPcm16Bytes(context, assetPath)
                val ok = runDoubaoRealtimePcm(pcm, langHint, paceChunkDelayMs = paceChunkDelayMs)
                if (!ok) {
                    val asr = SenseVoiceAsrEngine.transcribeAssetWav(context, assetPath)
                    handleAsrAndTranslate(asr)
                }
            }
            return
        }
        if (
            snap.engine == TranslationEngine.DEEPSEEK_CLOUD &&
            snap.apiSettings.deepSeekAsrSource == DeepSeekAsrSource.CLOUD_STREAMING &&
            snap.apiSettings.doubaoApiKey.isNotBlank()
        ) {
            SpaceBubbleStore.updateStatusBanner("正在通过豆包云端流式 ASR → DeepSeek 推理 $label …")
            scope.launch {
                val pcm = SenseVoiceAsrEngine.readAssetPcm16Bytes(context, assetPath)
                val initPlan = resolveTurnDirection(
                    detectedLangCode = langHint,
                    foreignLang = snap.apiSettings.foreignLanguage,
                    direction = snap.apiSettings.translationDirection,
                )
                val msgId = SpaceBubbleStore.pushBubble(
                    speaker = initPlan.speaker,
                    originalText = "云端流式识别中…",
                    translatedText = "等待 DeepSeek 译文…",
                    engineLabel = "DeepSeek · 云端流式ASR",
                    latencyMs = 0L,
                    isStreaming = true,
                    roleLabel = initPlan.roleLabel,
                    directionLabel = initPlan.directionLabel,
                )
                val cloudAsr = DoubaoSeedRealtimeClient.streamCloudAsr(
                    pcm16kMonoBytes = pcm,
                    settings = snap.apiSettings,
                    fallbackLangHint = langHint,
                    paceChunkDelayMs = if (paceChunkDelayMs > 0L) paceChunkDelayMs else 22L,
                    onTranscriptUpdate = { partial, detectedLang ->
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = msgId,
                            translatedText = "边说边识中…",
                            latencyMs = 0L,
                            engineLabel = "DeepSeek · 云端流式ASR",
                            isStreaming = true,
                            originalText = partial,
                            speaker = plan.speaker,
                            roleLabel = plan.roleLabel,
                            directionLabel = plan.directionLabel,
                            unhideIfDismissed = true,
                        )
                    },
                )
                if (cloudAsr.success && cloudAsr.transcript.isNotBlank()) {
                    handleAsrAndTranslate(
                        asr = AsrResult(
                            text = cloudAsr.transcript,
                            detectedLang = cloudAsr.detectedLang,
                            asrLatencyMs = cloudAsr.tailLatencyMs,
                            usedRealSenseVoice = false,
                            usedStreamingZipformer = false,
                            usedCloudStreamingAsr = true,
                            totalDecodeMs = cloudAsr.tailLatencyMs,
                        ),
                        existingBubbleId = msgId,
                    )
                } else {
                    // Seamless automatic fallback to built-in local Zipformer Small if cloud ASR fails
                    val localAsr = SenseVoiceAsrEngine.transcribeAssetWav(context, assetPath, paceRealtime = paceLocalRealtime)
                    handleAsrAndTranslate(localAsr, existingBubbleId = msgId)
                }
            }
            return
        }
        val engineName = if (SenseVoiceAsrEngine.isStreamingZipformerActive()) "内置 Zipformer Small" else "端侧 ASR"
        SpaceBubbleStore.updateStatusBanner("正在用 $engineName 推理 $label …")
        scope.launch {
            var streamingBubbleId: Long? = null
            val asr = SenseVoiceAsrEngine.transcribeAssetWav(
                context = context,
                assetPath = assetPath,
                paceRealtime = paceLocalRealtime,
                onPartial = { partialText, detectedLang, _ ->
                    val curCfg = SpaceBubbleStore.state.value.apiSettings
                    val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                    val existing = streamingBubbleId
                    if (existing == null) {
                        streamingBubbleId = SpaceBubbleStore.pushBubble(
                            speaker = plan.speaker,
                            originalText = partialText,
                            translatedText = "边说边识中…",
                            engineLabel = "${snap.engine.shortLabel} · Zipformer流式",
                            latencyMs = 0L,
                            isStreaming = true,
                            roleLabel = plan.roleLabel,
                            directionLabel = plan.directionLabel,
                        )
                    } else {
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = existing,
                            translatedText = "边说边识中…",
                            latencyMs = 0L,
                            engineLabel = "${snap.engine.shortLabel} · Zipformer流式",
                            isStreaming = true,
                            originalText = partialText,
                            speaker = plan.speaker,
                            roleLabel = plan.roleLabel,
                            directionLabel = plan.directionLabel,
                            unhideIfDismissed = true,
                        )
                    }
                },
            )
            handleAsrAndTranslate(asr, existingBubbleId = streamingBubbleId)
        }
    }

    val liveTurnToBubbleId = remember { ConcurrentHashMap<Long, Long>() }
    val filteredTurnIds = remember { ConcurrentHashMap.newKeySet<Long>() }
    var activeMicRoute by remember { mutableStateOf(ActiveMicRoute.NONE) }
    var micPermRetryNonce by remember { mutableIntStateOf(0) }

    fun resolveDesiredMicRoute(snap: SpaceBubbleUiState): ActiveMicRoute {
        return when {
            snap.engine == TranslationEngine.DOUBAO_CLOUD && snap.apiSettings.doubaoApiKey.isNotBlank() ->
                ActiveMicRoute.DOUBAO_FULL_DUPLEX
            snap.engine == TranslationEngine.DEEPSEEK_CLOUD &&
                snap.apiSettings.deepSeekAsrSource == DeepSeekAsrSource.CLOUD_STREAMING &&
                snap.apiSettings.doubaoApiKey.isNotBlank() &&
                !DoubaoSeedRealtimeClient.isRecentlyUnreachable() ->
                ActiveMicRoute.DEEPSEEK_CLOUD_ASR
            else ->
                ActiveMicRoute.LOCAL_ZIPFORMER
        }
    }

    fun startLocalZipformerMic(bannerMessage: String? = null) {
        activeMicRoute = ActiveMicRoute.LOCAL_ZIPFORMER
        DoubaoSeedRealtimeClient.setLiveMicActive(false)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
        DoubaoSeedRealtimeClient.setLiveListener(null)
        val activeBubbleRef = arrayOf<Long?>(null)
        val engineLabel = if (SenseVoiceAsrEngine.isStreamingZipformerActive()) "Zipformer 流式" else "端侧 ASR"
        SpaceBubbleStore.setListeningMic(true, bannerMessage ?: "正在启动 $engineLabel 实时麦克风收音…")
        SenseVoiceAsrEngine.startMicCapture(
            context = context,
            scope = scope,
            onStatus = { status -> SpaceBubbleStore.updateStatusBanner(status) },
            onPartial = { partialText, detectedLang ->
                val curSnap = SpaceBubbleStore.state.value
                val curLang = curSnap.apiSettings.foreignLanguage
                val curDir = curSnap.apiSettings.translationDirection
                if (shouldFilterOwnVoiceForLockedDirection(partialText, curLang, curDir)) {
                    val oldBid = activeBubbleRef[0]
                    if (oldBid != null) {
                        activeBubbleRef[0] = null
                        SpaceBubbleStore.discardProvisionalBubble(
                            oldBid,
                            "已过滤本方说话声（当前锁定：${curDir.dockLabel(curLang)}）",
                        )
                    }
                    return@startMicCapture
                }
                val plan = resolveTurnDirection(
                    detectedLangCode = detectedLang,
                    foreignLang = curLang,
                    direction = curDir,
                )
                val bid = activeBubbleRef[0]
                if (bid == null) {
                    activeBubbleRef[0] = SpaceBubbleStore.pushBubble(
                        speaker = plan.speaker,
                        originalText = partialText,
                        translatedText = "边说边识中…",
                        engineLabel = "${curSnap.engine.shortLabel} · Zipformer流式",
                        latencyMs = 0L,
                        isStreaming = true,
                        roleLabel = plan.roleLabel,
                        directionLabel = plan.directionLabel,
                        unhideIfDismissed = true,
                    )
                } else {
                    SpaceBubbleStore.updateBubbleTranslation(
                        id = bid,
                        translatedText = "边说边识中…",
                        latencyMs = 0L,
                        engineLabel = "${curSnap.engine.shortLabel} · Zipformer流式",
                        isStreaming = true,
                        originalText = partialText,
                        speaker = plan.speaker,
                        roleLabel = plan.roleLabel,
                        directionLabel = plan.directionLabel,
                        unhideIfDismissed = true,
                    )
                }
            },
            onUtterance = { asr ->
                val bid = activeBubbleRef[0]
                activeBubbleRef[0] = null
                handleAsrAndTranslate(asr, existingBubbleId = bid)
            },
        )
    }

    fun stopMicSession(bannerMessage: String = "已停止麦克风收音") {
        activeMicRoute = ActiveMicRoute.NONE
        SenseVoiceAsrEngine.stopMicCapture()
        DoubaoSeedRealtimeClient.setLiveMicActive(false)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
        DoubaoSeedRealtimeClient.setLiveListener(null)
        SpaceBubbleStore.setListeningMic(false, bannerMessage)
    }

    fun startMicSessionForCurrentConfig() {
        val perms = SpatialPermissionHelper.snapshot(context)
        if (!perms.audioGranted) {
            val prompted = SpatialPermissionHelper.requestAudioPermission(context)
            activeMicRoute = ActiveMicRoute.NONE
            SpaceBubbleStore.setListeningMic(
                false,
                if (prompted) "请在系统弹窗中允许麦克风录音权限…" else "未授予麦克风录音权限，请在系统设置中开启",
            )
            if (prompted) {
                micPermRetryNonce++
            }
            return
        }

        val snap = SpaceBubbleStore.state.value
        val desired = resolveDesiredMicRoute(snap)
        activeMicRoute = desired

        when (desired) {
            ActiveMicRoute.DOUBAO_FULL_DUPLEX -> {
                SpaceBubbleStore.setListeningMic(true, "正在连接豆包全双工长连接…")
                DoubaoSeedRealtimeClient.setLiveMicActive(false)
                DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
                DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
                    override fun onConnectionState(connected: Boolean, detail: String) {
                        SpaceBubbleStore.updateStatusBanner(detail)
                    }

                    override fun onTurnStarted(turnId: Long, itemId: String) {
                        liveTurnToBubbleId.computeIfAbsent(turnId) {
                            val curSnap = SpaceBubbleStore.state.value
                            SpaceBubbleStore.pushBubble(
                                speaker = curSnap.activeSpeaker,
                                originalText = "正在收音识别…",
                                translatedText = "实时同传中…",
                                engineLabel = "豆包全双工长连接",
                                latencyMs = 0L,
                                isStreaming = true,
                                unhideIfDismissed = false,
                            )
                        }
                    }

                    override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        if (shouldFilterOwnVoiceForLockedDirection(transcript, curCfg.foreignLanguage, curCfg.translationDirection)) {
                            filteredTurnIds.add(turnId)
                            val oldBid = liveTurnToBubbleId.remove(turnId)
                            val msg = "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                            if (oldBid != null) {
                                SpaceBubbleStore.discardProvisionalBubble(oldBid, msg)
                            } else {
                                SpaceBubbleStore.updateStatusBanner(msg)
                            }
                            return
                        }
                        filteredTurnIds.remove(turnId)
                        val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                        val bid = liveTurnToBubbleId.computeIfAbsent(turnId) {
                            SpaceBubbleStore.pushBubble(
                                speaker = plan.speaker,
                                originalText = transcript,
                                translatedText = "实时同传中…",
                                engineLabel = "豆包全双工长连接",
                                latencyMs = 0L,
                                isStreaming = true,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                        }
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = bid,
                            translatedText = SpaceBubbleStore.state.value.activeBubble?.translatedText ?: "实时同传中…",
                            latencyMs = SpaceBubbleStore.state.value.activeBubble?.latencyMs ?: 0L,
                            engineLabel = "豆包全双工 · 边说边译",
                            isStreaming = true,
                            originalText = transcript,
                            speaker = plan.speaker,
                            roleLabel = plan.roleLabel,
                            directionLabel = plan.directionLabel,
                            unhideIfDismissed = true,
                        )
                    }

                    override fun onLiveTranslationDelta(turnId: Long, partialText: String, ttftMs: Long) {
                        if (turnId in filteredTurnIds) return
                        val bid = liveTurnToBubbleId[turnId] ?: return
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = bid,
                            translatedText = partialText,
                            latencyMs = ttftMs,
                            engineLabel = "豆包全双工 · ${ttftMs}ms",
                            isStreaming = true,
                            unhideIfDismissed = true,
                        )
                    }

                    override fun onLiveTranslationDone(
                        turnId: Long,
                        transcript: String,
                        translatedText: String,
                        detectedLang: String,
                        ttftMs: Long,
                        totalMs: Long,
                        warm: Boolean,
                    ) {
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        if (turnId in filteredTurnIds ||
                            (transcript.isNotBlank() && shouldFilterOwnVoiceForLockedDirection(transcript, curCfg.foreignLanguage, curCfg.translationDirection))
                        ) {
                            filteredTurnIds.remove(turnId)
                            val oldBid = liveTurnToBubbleId.remove(turnId)
                            val msg = "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                            if (oldBid != null) {
                                SpaceBubbleStore.discardProvisionalBubble(oldBid, msg)
                            }
                            return
                        }
                        val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                        val bid = liveTurnToBubbleId.computeIfAbsent(turnId) {
                            SpaceBubbleStore.pushBubble(
                                speaker = plan.speaker,
                                originalText = transcript,
                                translatedText = translatedText,
                                engineLabel = "豆包全双工 · ${ttftMs}ms",
                                latencyMs = ttftMs,
                                isStreaming = false,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                        }
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = bid,
                            translatedText = translatedText,
                            latencyMs = ttftMs,
                            engineLabel = "豆包全双工 (${if (warm) "热连接" else "首帧"}) · ${ttftMs}ms",
                            isStreaming = false,
                            originalText = transcript.ifEmpty { null },
                            speaker = plan.speaker,
                            roleLabel = plan.roleLabel,
                            directionLabel = plan.directionLabel,
                            unhideIfDismissed = true,
                        )
                    }

                    override fun onLiveSocketLost(reason: String) {
                        if (activeMicRoute == ActiveMicRoute.DOUBAO_FULL_DUPLEX) {
                            scope.launch {
                                startLocalZipformerMic("豆包连接波动，已自动切至本地流式 + DeepSeek 极速互备")
                            }
                        }
                    }
                })

                scope.launch {
                    val (ok, _) = DoubaoSeedRealtimeClient.ensureConnected(snap.apiSettings)
                    if (ok && activeMicRoute == ActiveMicRoute.DOUBAO_FULL_DUPLEX) {
                        DoubaoSeedRealtimeClient.setLiveMicActive(true)
                        SenseVoiceAsrEngine.startLivePcm100msStream(
                            scope = scope,
                            onStatus = { status -> SpaceBubbleStore.updateStatusBanner(status) },
                            onChunk100ms = { pcm -> DoubaoSeedRealtimeClient.sendLiveAudioChunk(pcm) },
                        )
                    } else if (!ok && activeMicRoute == ActiveMicRoute.DOUBAO_FULL_DUPLEX) {
                        startLocalZipformerMic("豆包长连接不可用，已自动切回内置端侧流式收音")
                    }
                }
            }

            ActiveMicRoute.DEEPSEEK_CLOUD_ASR -> {
                SpaceBubbleStore.setListeningMic(true, "正在连接云端流式 ASR → DeepSeek…")
                DoubaoSeedRealtimeClient.setLiveMicActive(false)
                DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(true)
                DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
                    override fun onConnectionState(connected: Boolean, detail: String) {
                        SpaceBubbleStore.updateStatusBanner(detail)
                    }

                    override fun onTurnStarted(turnId: Long, itemId: String) {
                        liveTurnToBubbleId.computeIfAbsent(turnId) {
                            SpaceBubbleStore.pushBubble(
                                speaker = SpaceBubbleStore.state.value.activeSpeaker,
                                originalText = "云端流式识别中…",
                                translatedText = "边说边识中…",
                                engineLabel = "DeepSeek · 云端流式ASR",
                                latencyMs = 0L,
                                isStreaming = true,
                                unhideIfDismissed = false,
                            )
                        }
                    }

                    override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        if (shouldFilterOwnVoiceForLockedDirection(transcript, curCfg.foreignLanguage, curCfg.translationDirection)) {
                            filteredTurnIds.add(turnId)
                            val oldBid = liveTurnToBubbleId.remove(turnId)
                            val msg = "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                            if (oldBid != null) {
                                SpaceBubbleStore.discardProvisionalBubble(oldBid, msg)
                            }
                            return
                        }
                        filteredTurnIds.remove(turnId)
                        val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                        val bid = liveTurnToBubbleId.computeIfAbsent(turnId) {
                            SpaceBubbleStore.pushBubble(
                                speaker = plan.speaker,
                                originalText = transcript,
                                translatedText = "边说边识中…",
                                engineLabel = "DeepSeek · 云端流式ASR",
                                latencyMs = 0L,
                                isStreaming = true,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                        }
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = bid,
                            translatedText = "边说边识中…",
                            latencyMs = 0L,
                            engineLabel = "DeepSeek · 云端流式ASR",
                            isStreaming = true,
                            originalText = transcript,
                            speaker = plan.speaker,
                            roleLabel = plan.roleLabel,
                            directionLabel = plan.directionLabel,
                            unhideIfDismissed = true,
                        )
                    }

                    override fun onLiveAsrFinalized(
                        turnId: Long,
                        transcript: String,
                        detectedLang: String,
                        tailLatencyMs: Long,
                        warm: Boolean,
                    ) {
                        filteredTurnIds.remove(turnId)
                        val bid = liveTurnToBubbleId.remove(turnId)
                        handleAsrAndTranslate(
                            asr = AsrResult(
                                text = transcript,
                                detectedLang = detectedLang,
                                asrLatencyMs = tailLatencyMs,
                                usedRealSenseVoice = false,
                                usedStreamingZipformer = false,
                                usedCloudStreamingAsr = true,
                                totalDecodeMs = tailLatencyMs,
                            ),
                            existingBubbleId = bid,
                        )
                    }

                    override fun onLiveSocketLost(reason: String) {
                        if (activeMicRoute == ActiveMicRoute.DEEPSEEK_CLOUD_ASR) {
                            scope.launch {
                                startLocalZipformerMic("云端 ASR 波动，已无感切换至本地极速流式 → DeepSeek")
                            }
                        }
                    }
                })

                scope.launch {
                    val (ok, _) = DoubaoSeedRealtimeClient.ensureConnected(snap.apiSettings)
                    if (ok && activeMicRoute == ActiveMicRoute.DEEPSEEK_CLOUD_ASR) {
                        DoubaoSeedRealtimeClient.setLiveMicActive(true)
                        SenseVoiceAsrEngine.startLivePcm100msStream(
                            scope = scope,
                            onStatus = { SpaceBubbleStore.updateStatusBanner("云端流式 ASR → DeepSeek 无思考实时同传中…") },
                            onChunk100ms = { pcm -> DoubaoSeedRealtimeClient.sendLiveAudioChunk(pcm) },
                        )
                    } else if (!ok && activeMicRoute == ActiveMicRoute.DEEPSEEK_CLOUD_ASR) {
                        // Cloud ASR unavailable (e.g. offline): fall back seamlessly to built-in Zipformer Small
                        startLocalZipformerMic("云端 ASR 不可用，已自动切回内置 Zipformer Small")
                    }
                }
            }

            ActiveMicRoute.LOCAL_ZIPFORMER, ActiveMicRoute.NONE -> {
                startLocalZipformerMic()
            }
        }
    }

    fun toggleMicrophone() {
        val currentlyListening = SpaceBubbleStore.state.value.isListeningMic
        if (currentlyListening) {
            stopMicSession()
        } else {
            startMicSessionForCurrentConfig()
        }
    }

    // Auto-start microphone as soon as user grants RECORD_AUDIO in the runtime permission dialog
    LaunchedEffect(micPermRetryNonce) {
        if (micPermRetryNonce <= 0) return@LaunchedEffect
        repeat(20) {
            delay(600L)
            if (SpaceBubbleStore.state.value.isListeningMic) return@LaunchedEffect
            val perms = SpatialPermissionHelper.snapshot(context)
            if (perms.audioGranted) {
                startMicSessionForCurrentConfig()
                return@LaunchedEffect
            }
        }
    }

    // Hot-switch the active live microphone stream whenever user switches Engine, ASR Source, Language, or Direction
    var activeMicSessionKey by remember { mutableStateOf("") }
    LaunchedEffect(
        state.isListeningMic,
        state.engine,
        state.apiSettings.deepSeekAsrSource,
        state.apiSettings.doubaoApiKey,
        state.apiSettings.foreignLanguage,
        state.apiSettings.translationDirection,
    ) {
        if (!state.isListeningMic) {
            activeMicSessionKey = ""
            return@LaunchedEffect
        }
        val snap = SpaceBubbleStore.state.value
        val desired = resolveDesiredMicRoute(snap)
        val newKey = "${desired.name}|${snap.apiSettings.foreignLanguage.code}|${snap.apiSettings.translationDirection.storageKey}"
        if (activeMicRoute != ActiveMicRoute.NONE && (activeMicRoute != desired || (activeMicSessionKey.isNotEmpty() && activeMicSessionKey != newKey))) {
            Log.i(TAG, "Hot-switching live microphone stream: $activeMicSessionKey -> $newKey")
            activeMicSessionKey = newKey
            startMicSessionForCurrentConfig()
        } else if (activeMicSessionKey.isEmpty()) {
            activeMicSessionKey = newKey
        }
    }

    // Auto-prewarm persistent Doubao WebSocket for both Doubao E2E and DeepSeek Cloud Streaming ASR
    LaunchedEffect(
        state.engine,
        state.apiSettings.doubaoApiKey,
        state.apiSettings.deepSeekAsrSource,
        state.apiSettings.foreignLanguage,
        state.apiSettings.translationDirection,
    ) {
        val needsDoubaoWs = state.engine == TranslationEngine.DOUBAO_CLOUD ||
            (state.engine == TranslationEngine.DEEPSEEK_CLOUD &&
                state.apiSettings.deepSeekAsrSource == DeepSeekAsrSource.CLOUD_STREAMING)
        if (needsDoubaoWs && state.apiSettings.doubaoApiKey.isNotBlank() && !state.isListeningMic) {
            val (ok, wasWarm) = DoubaoSeedRealtimeClient.ensureConnected(state.apiSettings)
            if (ok && !wasWarm) {
                val lang = state.apiSettings.foreignLanguage
                val dir = state.apiSettings.translationDirection
                val readyMsg = if (state.engine == TranslationEngine.DOUBAO_CLOUD) {
                    "豆包全双工长连接已就绪（${dir.chipLabel(lang)} · 零握手延迟）"
                } else {
                    "豆包多语种云端 ASR 长连接已就绪（DeepSeek 零握手）"
                }
                SpaceBubbleStore.updateStatusBanner(readyMsg)
            }
        }
    }

    // Auto-prewarm on-device llama.cpp GGUF model whenever Offline Edge mode or tier changes
    LaunchedEffect(state.engine, state.apiSettings.offlineNmtTier, state.offlineNmtInstalledTiers) {
        if (state.engine == TranslationEngine.OFFLINE_EDGE && state.offlineNmtInstalledTiers.isNotEmpty()) {
            LocalLlamaTranslator.prewarmAsync(context, state.apiSettings.offlineNmtTier)
        }
    }

    // Initialize runtime API prefs (never hardcoded), SpatialML tracker, llama.cpp NMT & Zipformer ASR at startup
    LaunchedEffect(Unit) {
        val savedApi = ApiConfigStore.load(context)
        SpaceBubbleStore.updateApiSettings { savedApi }
        LocalLlamaTranslator.init(context)
        if (LocalLlamaTranslator.hasAnyInstalledModel()) {
            LocalLlamaTranslator.prewarmAsync(context, savedApi.offlineNmtTier)
        }
        val (mlReady, mlNote) = SpatialMlPipelineGuard.inspectBundledPipeline(context, state.isEmulator)
        SpaceBubbleStore.setSpatialMlStatus(mlReady, mlNote)
        val perms = SpatialPermissionHelper.snapshot(context)
        SpaceBubbleStore.updatePermissionAndTracker(
            cameraGranted = perms.cameraGranted,
            spatialDataGranted = perms.spatialDataGranted,
            trackingSource = if (!state.isEmulator && perms.readbackReady) {
                TrackingSource.SPATIAL_ML_NPU
            } else {
                TrackingSource.EMULATOR_SIM
            },
            liveFaceLocked = false,
            confidence = 0f,
            note = mlNote,
        )
        faceTracker.start(isEmulator = state.isEmulator)
        val asrReady = SenseVoiceAsrEngine.ensureInitialized(context)
        SpaceBubbleStore.setAsrStatus(asrReady, SenseVoiceAsrEngine.statusMessage())
        Log.i(
            TAG,
            "Init complete: spatialML=$mlReady ($mlNote), perms=${perms.summaryLabel()}, " +
                "asr=$asrReady (${SenseVoiceAsrEngine.statusMessage()})"
        )
    }

    // Automatically re-check CAMERA permission and wake SpatialML face tracker whenever Activity resumes
    // (including right after the first-launch system permission dialog closes or returning from OS settings)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                SpaceBubbleStore.requestTrackerRetry()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Watch CAMERA permission both on initial cold launch (while system permission popup is awaiting user tap)
    // and on explicit/resume retries, immediately launching SpatialML face tracking the instant CAMERA is granted.
    LaunchedEffect(state.isEmulator, state.permissionRetryNonce) {
        if (state.isEmulator) return@LaunchedEffect
        val immediate = SpatialPermissionHelper.snapshot(context)
        if (immediate.readbackReady) {
            if (!faceTracker.isActivelyRunning()) {
                SpaceBubbleStore.updatePermissionAndTracker(
                    cameraGranted = immediate.cameraGranted,
                    spatialDataGranted = immediate.spatialDataGranted,
                    trackingSource = TrackingSource.SPATIAL_ML_NPU,
                    liveFaceLocked = faceTracker.trackState.value.hasFaceLock,
                    confidence = faceTracker.trackState.value.confidence,
                    note = "相机权限已就绪，正在启动 SpatialML NPU 人头追踪…",
                )
                faceTracker.start(isEmulator = false)
            }
            return@LaunchedEffect
        }
        // Poll up to 60s while user is responding to the startup/settings system permission dialog
        repeat(120) {
            delay(500L)
            val perms = SpatialPermissionHelper.snapshot(context)
            if (perms.readbackReady) {
                SpaceBubbleStore.updatePermissionAndTracker(
                    cameraGranted = perms.cameraGranted,
                    spatialDataGranted = perms.spatialDataGranted,
                    trackingSource = TrackingSource.SPATIAL_ML_NPU,
                    liveFaceLocked = faceTracker.trackState.value.hasFaceLock,
                    confidence = faceTracker.trackState.value.confidence,
                    note = "相机权限已授予，正在启动 SpatialML NPU 人头追踪…",
                )
                faceTracker.start(isEmulator = false)
                return@LaunchedEffect
            }
        }
    }

    // Observe SpatialML tracker phase changes into SpaceBubbleStore
    LaunchedEffect(faceTracker) {
        faceTracker.trackState.collect { frame ->
            val perms = SpatialPermissionHelper.snapshot(context)
            val usingRealNpu = frame.phase == SpatialMlTrackerPhase.TRACKING_FACE_LOCKED ||
                frame.phase == SpatialMlTrackerPhase.RUNNING_SEARCHING ||
                frame.phase == SpatialMlTrackerPhase.CONNECTING_SERVICE
            SpaceBubbleStore.updatePermissionAndTracker(
                cameraGranted = perms.cameraGranted,
                spatialDataGranted = perms.spatialDataGranted,
                trackingSource = if (usingRealNpu) TrackingSource.SPATIAL_ML_NPU else TrackingSource.EMULATOR_SIM,
                liveFaceLocked = frame.hasFaceLock,
                confidence = frame.confidence,
                note = frame.statusMessage,
            )
        }
    }

    // Register automated emulator test command receiver ONLY in debug builds (never exported in release APKs)
    DisposableEffect(context) {
        val registeredReceiver: BroadcastReceiver? = if (BuildConfig.DEBUG) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val cmd = intent?.getStringExtra("cmd") ?: return
                    Log.i(TAG, "Received test cmd: $cmd")
                    when (cmd) {
                        "wav_en" -> runAssetWavTest("test_wavs/en.wav", "en.wav")
                        "wav_en_live" -> runAssetWavTest("test_wavs/en.wav", "en.wav (实时推流)", paceChunkDelayMs = 45L)
                        "wav_en_stream" -> runAssetWavTest("test_wavs/en.wav", "en.wav (流式边说边识)", paceLocalRealtime = true)
                        "wav_zh" -> runAssetWavTest("test_wavs/zh.wav", "zh.wav")
                        "wav_zh_stream" -> runAssetWavTest("test_wavs/zh.wav", "zh.wav (流式边说边识)", paceLocalRealtime = true)
                        "depth_near" -> SpaceBubbleStore.selectDepthPreset(DepthPreset.NEAR)
                        "depth_mid" -> SpaceBubbleStore.selectDepthPreset(DepthPreset.MID)
                        "depth_far" -> SpaceBubbleStore.selectDepthPreset(DepthPreset.FAR)
                        "engine_offline" -> SpaceBubbleStore.selectEngine(TranslationEngine.OFFLINE_EDGE)
                        "engine_deepseek" -> SpaceBubbleStore.selectEngine(TranslationEngine.DEEPSEEK_CLOUD)
                        "engine_doubao" -> SpaceBubbleStore.selectEngine(TranslationEngine.DOUBAO_CLOUD)
                        "asr_cloud" -> SpaceBubbleStore.selectDeepSeekAsrSource(DeepSeekAsrSource.CLOUD_STREAMING)
                        "asr_local" -> SpaceBubbleStore.selectDeepSeekAsrSource(DeepSeekAsrSource.LOCAL_ZIPFORMER)
                        "nmt_fast" -> {
                            SpaceBubbleStore.selectOfflineNmtTier(OfflineNmtTier.FAST_0_5B)
                            LocalLlamaTranslator.refreshInstalledStatus(context)
                            LocalLlamaTranslator.prewarmAsync(context, OfflineNmtTier.FAST_0_5B)
                        }
                        "nmt_index2b" -> {
                            SpaceBubbleStore.selectOfflineNmtTier(OfflineNmtTier.BILIBILI_INDEX_2B)
                            LocalLlamaTranslator.refreshInstalledStatus(context)
                            LocalLlamaTranslator.prewarmAsync(context, OfflineNmtTier.BILIBILI_INDEX_2B)
                        }
                        "test_free_en" -> {
                            SpaceBubbleStore.selectEngine(TranslationEngine.OFFLINE_EDGE)
                            LocalLlamaTranslator.refreshInstalledStatus(context)
                            val freeEn = intent.getStringExtra("text")?.takeIf { it.isNotBlank() }
                                ?: "Excuse me, could you tell me when the next train to Shanghai departs?"
                            handleAsrAndTranslate(
                                AsrResult(
                                    text = freeEn,
                                    detectedLang = "en",
                                    asrLatencyMs = 92L,
                                    usedRealSenseVoice = true,
                                    usedStreamingZipformer = true,
                                )
                            )
                        }
                        "test_free_zh" -> {
                            SpaceBubbleStore.selectEngine(TranslationEngine.OFFLINE_EDGE)
                            LocalLlamaTranslator.refreshInstalledStatus(context)
                            val freeZh = intent.getStringExtra("text")?.takeIf { it.isNotBlank() }
                                ?: "麻烦帮我点一杯不加糖的冰美式咖啡，打包带走。"
                            handleAsrAndTranslate(
                                AsrResult(
                                    text = freeZh,
                                    detectedLang = "zh",
                                    asrLatencyMs = 85L,
                                    usedRealSenseVoice = true,
                                    usedStreamingZipformer = true,
                                )
                            )
                        }
                        "switch_speaker" -> SpaceBubbleStore.switchSpeaker()
                        "toggle_walk" -> SpaceBubbleStore.toggleWalking()
                        "dismiss_bubble" -> SpaceBubbleStore.dismissBubble()
                        "restore_bubble" -> SpaceBubbleStore.restoreBubble()
                        "lang_en" -> SpaceBubbleStore.selectForeignLanguage(ForeignLanguage.ENGLISH)
                        "lang_ja" -> SpaceBubbleStore.selectForeignLanguage(ForeignLanguage.JAPANESE)
                        "lang_ko" -> SpaceBubbleStore.selectForeignLanguage(ForeignLanguage.KOREAN)
                        "dir_auto" -> SpaceBubbleStore.selectTranslationDirection(TranslationDirection.AUTO)
                        "dir_to_zh" -> SpaceBubbleStore.selectTranslationDirection(TranslationDirection.FOREIGN_TO_ZH)
                        "dir_to_foreign" -> SpaceBubbleStore.selectTranslationDirection(TranslationDirection.ZH_TO_FOREIGN)
                        "open_console" -> navigator.openWindowContainer(CONSOLE_WINDOW_ID, CONSOLE_WINDOW_TAG)
                        "close_console" -> navigator.closeWindowContainer(CONSOLE_WINDOW_ID, CONSOLE_WINDOW_TAG)
                    }
                }
            }
            val filter = IntentFilter(ACTION_SPACEBUBBLE_TEST)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            receiver
        } else {
            null
        }
        onDispose {
            if (registeredReceiver != null) {
                try {
                    context.unregisterReceiver(registeredReceiver)
                } catch (_: Exception) {
                }
            }
            activeMicRoute = ActiveMicRoute.NONE
            SenseVoiceAsrEngine.stopMicCapture()
            DoubaoSeedRealtimeClient.setLiveMicActive(false)
            DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
            DoubaoSeedRealtimeClient.setLiveListener(null)
            DoubaoSeedRealtimeClient.disconnect()
            LocalLlamaTranslator.release()
            faceTracker.stop()
            owner.destroy()
        }
    }

    // Drive VSync-locked 3D speaker tracking (real-device SpatialML Readback camera anchor when locked,
    // steady forward HUD when real headset awaits face lock, or silky-smooth 3D trajectory on Emulator);
    // throttle Compose telemetry updates to 2Hz.
    LaunchedEffect(Unit) {
        var ringYaw = 0f
        var telemetryAccumSec = 0f
        var lastFrameNanos = 0L
        var wasRealFaceLocked = false
        while (true) {
            val dtSec = withFrameNanos { nowNanos ->
                val prev = lastFrameNanos
                lastFrameNanos = nowNanos
                if (prev == 0L) 0.016f else ((nowNanos - prev) / 1_000_000_000f).coerceIn(0.002f, 0.05f)
            }
            telemetryAccumSec += dtSec
            val shouldPublishTelemetry = telemetryAccumSec >= 0.50f
            if (shouldPublishTelemetry) {
                telemetryAccumSec = 0f
            }

            val snapshot = SpaceBubbleStore.state.value
            owner.bubblePanelEntity?.enabled = snapshot.shouldShowFloatingBubble
            val liveFace = faceTracker.trackState.value
            val liveCamPos = if (liveFace.hasFaceLock) liveFace.cameraSpacePosition else null

            if (liveCamPos != null && owner.cameraBubbleAnchor != null) {
                // Real-device SpatialML NPU face lock: hide simulated bust and anchor bubble directly beside real person
                owner.speakerRoot?.enabled = false
                if (!wasRealFaceLocked) {
                    realFaceSmoother.reset(liveCamPos)
                    wasRealFaceLocked = true
                }
                val (smoothCam, rawDeltaMm, smoothDeltaMm) = realFaceSmoother.filter(
                    raw = liveCamPos,
                    enabled = snapshot.smoothingEnabled,
                    dtSec = dtSec,
                )
                val anchor = owner.cameraBubbleAnchor
                val bubble = owner.bubblePanelEntity
                if (anchor != null && bubble != null) {
                    if (!owner.bubbleAttachedToCamera) {
                        bubble.components[TransformComponent::class.java]?.apply {
                            setPosition(Vector3(0f, 0f, 0f))
                            setEulerAngles(EulerAngles(0f, 0f, 0f))
                        }
                        anchor.addChild(bubble)
                        owner.bubbleAttachedToCamera = true
                    }
                    val targetOffset = Vector3(
                        smoothCam.x + 0.30f,
                        smoothCam.y + 0.08f,
                        smoothCam.z + 0.05f,
                    )
                    val yawToWearer = Math.toDegrees(
                        atan2(-targetOffset.x.toDouble(), -targetOffset.z.toDouble())
                    ).toFloat() * 0.65f
                    anchor.components[AnchorComponent::class.java]?.apply {
                        positionOffset = targetOffset
                        rotationOffset = EulerAngles(0f, yawToWearer, 0f).toQuat()
                    }
                }
                if (shouldPublishTelemetry) {
                    SpaceBubbleStore.updatePose(
                        SpeakerSpatialPose(
                            rawPosition = liveCamPos,
                            smoothedPosition = smoothCam,
                            avatarPosition = smoothCam,
                            headOffsetY = 0f,
                            bubbleOffsetX = 0.30f,
                            bubbleOffsetY = 0.08f,
                            rawJitterMm = rawDeltaMm,
                            smoothedJitterMm = smoothDeltaMm,
                        )
                    )
                }
            } else if (!snapshot.isEmulator) {
                // Physical PICO headset without an active face lock (e.g. searching for face or voice-only mode):
                // keep bubble steady and comfortable in front of the user — NEVER wander along fake emulator motion!
                wasRealFaceLocked = false
                owner.speakerRoot?.enabled = false
                val steadyCamOffset = Vector3(0.0f, -0.04f, snapshot.depthPreset.zMeters)
                val anchor = owner.cameraBubbleAnchor
                val bubble = owner.bubblePanelEntity
                if (anchor != null && bubble != null) {
                    if (!owner.bubbleAttachedToCamera) {
                        bubble.components[TransformComponent::class.java]?.apply {
                            setPosition(Vector3(0f, 0f, 0f))
                            setEulerAngles(EulerAngles(0f, 0f, 0f))
                        }
                        anchor.addChild(bubble)
                        owner.bubbleAttachedToCamera = true
                    }
                    anchor.components[AnchorComponent::class.java]?.apply {
                        positionOffset = steadyCamOffset
                        rotationOffset = Quat.identity()
                    }
                } else if (bubble != null) {
                    bubble.components[TransformComponent::class.java]?.apply {
                        setPosition(Vector3(0.0f, 1.48f, snapshot.depthPreset.zMeters))
                        setEulerAngles(EulerAngles(0f, 0f, 0f))
                    }
                }
                if (shouldPublishTelemetry) {
                    SpaceBubbleStore.updatePose(
                        SpeakerSpatialPose(
                            rawPosition = steadyCamOffset,
                            smoothedPosition = steadyCamOffset,
                            avatarPosition = steadyCamOffset,
                            headOffsetY = 0f,
                            bubbleOffsetX = 0f,
                            bubbleOffsetY = 0f,
                            rawJitterMm = 0f,
                            smoothedJitterMm = 0f,
                        )
                    )
                }
            } else {
                // Emulator demo tracking with external realistic avatars & anti-jitter simulation
                wasRealFaceLocked = false
                owner.speakerRoot?.enabled = true
                if (owner.bubbleAttachedToCamera) {
                    val root = owner.sceneRoot
                    val bubble = owner.bubblePanelEntity
                    if (root != null && bubble != null) {
                        root.addChild(bubble)
                    }
                    owner.bubbleAttachedToCamera = false
                }

                val pose = motionSimulator.step(
                    dtSec = dtSec,
                    isWalking = snapshot.isWalking,
                    depthPreset = snapshot.depthPreset,
                    speaker = snapshot.activeSpeaker,
                    smoothingEnabled = snapshot.smoothingEnabled,
                )
                if (shouldPublishTelemetry) {
                    SpaceBubbleStore.updatePose(pose)
                }

                val avatarPos = pose.avatarPosition
                val smoothPos = pose.smoothedPosition
                owner.speakerRoot?.components?.get(TransformComponent::class.java)?.apply {
                    setPosition(avatarPos)
                    val yawToUser = Math.toDegrees(atan2(-avatarPos.x.toDouble(), -avatarPos.z.toDouble())).toFloat()
                    setEulerAngles(EulerAngles(0f, yawToUser * 0.45f, 0f))
                }

                ringYaw = (ringYaw + 30.0f * dtSec) % 360f
                owner.haloRingEntity?.components?.get(TransformComponent::class.java)?.apply {
                    setEulerAngles(EulerAngles(0f, ringYaw, 0f))
                }

                owner.bubblePanelEntity?.components?.get(TransformComponent::class.java)?.apply {
                    val bubblePos = Vector3(
                        smoothPos.x + pose.bubbleOffsetX,
                        smoothPos.y + pose.bubbleOffsetY,
                        smoothPos.z + 0.14f,
                    )
                    setPosition(bubblePos)
                    val faceYaw = Math.toDegrees(atan2(-bubblePos.x.toDouble(), -bubblePos.z.toDouble())).toFloat()
                    setEulerAngles(EulerAngles(0f, faceYaw * 0.55f, 0f))
                }
            }
        }
    }

    // Follow exact official Stage template: no Modifier.fillMaxSize() on SpatialView
    SpatialView(
        initial = { content, attachments ->
            Log.i(TAG, "SpatialView initial(): building 3D speaker & AttachmentPanels")

            val root = Entity().apply { setName("spacebubble_scene_root") }
            owner.sceneRoot = root
            content.addEntity(root)

            // Official Full Space camera-target anchor for real-device SpatialML Readback Mode
            if (!state.isEmulator) {
                val cameraAnchor = AnchorEntity(AnchorTarget.createCameraTarget()).apply {
                    setName("spatialml_camera_face_anchor")
                    components[AnchorComponent::class.java]?.apply {
                        trackingMode = AnchorComponent.TrackingMode.CONTINUOUS
                        positionOffset = Vector3(0.30f, 0.08f, -1.5f)
                        rotationOffset = Quat.identity()
                    }
                }
                owner.cameraBubbleAnchor = cameraAnchor
                content.addEntity(cameraAnchor)
            }

            val speakerRoot = Entity().apply {
                setName("speaker_avatar_root")
                components[TransformComponent::class.java]?.setPosition(state.pose.rawPosition)
            }
            owner.speakerRoot = speakerRoot
            root.addChild(speakerRoot)

            // Helper to relax T-pose / A-pose arms into a natural standing posture via SkeletonPoseComponent
            fun applyRelaxedStandingPose(model: Entity, lowerDeg: Float, tagName: String) {
                val skinnedMeshes = model.findSkinnedMeshEntity(includeDisabled = true)
                val qLower = EulerAngles(pitch = lowerDeg, yaw = 0f, roll = 0f).toQuat()
                val qForeL = EulerAngles(pitch = 0f, yaw = 0f, roll = 8f).toQuat()
                val qForeR = EulerAngles(pitch = 0f, yaw = 0f, roll = -8f).toQuat()
                var posedCount = 0
                for (mesh in skinnedMeshes) {
                    val pose = SkeletonPoseComponent()
                    mesh.components.set(pose)
                    if (pose.getJointCount() <= 0) continue
                    val okL = pose.getJointTransform("LeftArm")?.let { cur ->
                        pose.setJointRotation("LeftArm", qLower * cur.quaternion)
                    } ?: false
                    val okR = pose.getJointTransform("RightArm")?.let { cur ->
                        pose.setJointRotation("RightArm", qLower * cur.quaternion)
                    } ?: false
                    pose.getJointTransform("LeftForeArm")?.let { cur ->
                        pose.setJointRotation("LeftForeArm", cur.quaternion * qForeL)
                    }
                    pose.getJointTransform("RightForeArm")?.let { cur ->
                        pose.setJointRotation("RightForeArm", cur.quaternion * qForeR)
                    }
                    if (okL || okR) posedCount++
                }
                Log.i(TAG, "applyRelaxedStandingPose($tagName): meshes=${skinnedMeshes.size}, posed=$posedCount")
            }

            // Emulator-only external demo avatars (NEVER bundled into APK or shown on real PICO headsets!)
            if (state.isEmulator) {
                val ringMat = UnlitMaterial.create().apply {
                    setBaseColor(Color4(0.66f, 0.78f, 0.98f, 1.0f))
                }
                owner.ringUnlitMat = ringMat
                val avatarDir = File(context.getExternalFilesDir(null), "emulator_avatars")
                val alexFile = File(avatarDir, "speaker_alex.glb")
                val linFile = File(avatarDir, "speaker_lin.glb")
                if (alexFile.exists() && linFile.exists()) {
                    try {
                        val alexModel = withContext(Dispatchers.IO) {
                            Entity.load(alexFile)
                        }.apply {
                            setName("emulator_demo_alex")
                            components[TransformComponent::class.java]?.apply {
                                setPosition(Vector3(0f, 0f, 0f))
                                scaleBy(0.94f)
                            }
                            enabled = (state.activeSpeaker == SpeakerId.ALEX_EN)
                        }
                        val linModel = withContext(Dispatchers.IO) {
                            Entity.load(linFile)
                        }.apply {
                            setName("emulator_demo_lin")
                            components[TransformComponent::class.java]?.apply {
                                setPosition(Vector3(0f, 0f, 0f))
                                scaleBy(0.94f)
                            }
                            enabled = (state.activeSpeaker == SpeakerId.LIN_ZH)
                        }
                        owner.alexAvatarEntity = alexModel
                        owner.linAvatarEntity = linModel
                        speakerRoot.addChild(alexModel)
                        speakerRoot.addChild(linModel)
                        applyRelaxedStandingPose(alexModel, lowerDeg = 76f, tagName = "Alex")
                        applyRelaxedStandingPose(linModel, lowerDeg = 32f, tagName = "Lin")
                        Log.i(TAG, "Loaded emulator-only external GLB demo avatars from ${avatarDir.absolutePath}")
                    } catch (e: Exception) {
                        Log.w(TAG, "Emulator external avatar skipped: ${e.javaClass.simpleName}: ${e.message}")
                    }
                } else {
                    Log.i(TAG, "No external emulator_avatars pushed; showing minimal spatial tracking rings only")
                }

                // Whisper-thin SpatialML tracking halo + ground reference ring (emulator demo only)
                val haloRingEntity = ModelEntity(
                    MeshResource.createTorus(outerRingRadius = 0.13f, innerRingRadius = 0.123f),
                    ringMat,
                ).apply {
                    setName("face_lock_halo_ring")
                    components[TransformComponent::class.java]?.setPosition(Vector3(0f, 1.76f, 0f))
                }
                owner.haloRingEntity = haloRingEntity

                val floorRingEntity = ModelEntity(
                    MeshResource.createTorus(outerRingRadius = 0.28f, innerRingRadius = 0.272f),
                    ringMat,
                ).apply {
                    setName("depth_reference_ring")
                    components[TransformComponent::class.java]?.setPosition(Vector3(0f, 0.03f, 0f))
                }

                speakerRoot.addChild(haloRingEntity)
                speakerRoot.addChild(floorRingEntity)
            } else {
                // Physical PICO headset: never render fake avatars in real passthrough space
                speakerRoot.enabled = false
            }

            // Attach floating speech bubble directly to camera anchor on physical headsets (official retained hierarchy)
            // or to Stage content beside simulated speaker on Emulator
            val bubbleEntity = attachments.entity(id = BUBBLE_PANEL_ID)
            owner.bubblePanelEntity = bubbleEntity
            Log.i(TAG, "bubbleEntity resolved=${bubbleEntity != null}")
            bubbleEntity?.apply {
                enabled = state.shouldShowFloatingBubble
                val camAnchor = owner.cameraBubbleAnchor
                if (camAnchor != null) {
                    components[TransformComponent::class.java]?.apply {
                        setPosition(Vector3(0f, 0f, 0f))
                        setEulerAngles(EulerAngles(0f, 0f, 0f))
                    }
                    camAnchor.addChild(this)
                    owner.bubbleAttachedToCamera = true
                } else {
                    components[TransformComponent::class.java]?.setPosition(
                        Vector3(
                            state.pose.smoothedPosition.x + state.pose.bubbleOffsetX,
                            state.pose.smoothedPosition.y + state.pose.bubbleOffsetY,
                            state.pose.smoothedPosition.z + 0.14f,
                        )
                    )
                    content.addEntity(this)
                }
            }

            // Position sleek floating Android XR Orbiter capsule comfortably below eye line
            val dockEntity = attachments.entity(id = CONTROL_DOCK_ID)
            owner.dockPanelEntity = dockEntity
            Log.i(TAG, "dockEntity resolved=${dockEntity != null}")
            dockEntity?.apply {
                components[TransformComponent::class.java]?.apply {
                    setPosition(Vector3(0.0f, 1.04f, -1.28f))
                    setEulerAngles(EulerAngles(-12f, 0f, 0f))
                }
                content.addEntity(this)
            }

            Log.i(TAG, "SpatialView initial(): scene + panels attached successfully")
        },
        update = { _, _ ->
            owner.bubblePanelEntity?.enabled = state.shouldShowFloatingBubble
            owner.setSpeakerAccent(state.activeSpeaker == SpeakerId.ALEX_EN)
        },
        attachments = {
            AttachmentPanel(id = BUBBLE_PANEL_ID) {
                SpeakerBubblePanel(
                    message = state.activeBubble,
                    foreignLanguage = state.apiSettings.foreignLanguage,
                    translationDirection = state.apiSettings.translationDirection,
                    activeEngine = state.engine,
                    onDismiss = { SpaceBubbleStore.dismissBubble() },
                )
            }

            AttachmentPanel(id = CONTROL_DOCK_ID) {
                ControlDockPanel(
                    state = state,
                    onSelectEngine = { SpaceBubbleStore.selectEngine(it) },
                    onCycleLanguage = {
                        val next = state.apiSettings.foreignLanguage.next()
                        SpaceBubbleStore.selectForeignLanguage(next)
                        ApiConfigStore.save(context, SpaceBubbleStore.state.value.apiSettings)
                    },
                    onCycleDirection = {
                        val next = state.apiSettings.translationDirection.next()
                        SpaceBubbleStore.selectTranslationDirection(next)
                        ApiConfigStore.save(context, SpaceBubbleStore.state.value.apiSettings)
                    },
                    onToggleMic = { toggleMicrophone() },
                    onToggleConsoleWindow = {
                        if (state.consoleWindowOpen) {
                            navigator.closeWindowContainer(CONSOLE_WINDOW_ID, CONSOLE_WINDOW_TAG)
                        } else {
                            navigator.openWindowContainer(CONSOLE_WINDOW_ID, CONSOLE_WINDOW_TAG)
                        }
                    },
                )
            }
        },
    )
}
