package com.psp.spacebubble.content

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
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
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.SkeletonPoseComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.psp.spacebubble.BuildConfig
import com.psp.spacebubble.audio.AsrResult
import com.psp.spacebubble.audio.SenseVoiceAsrEngine
import com.psp.spacebubble.spatial.HmdPoseHistory
import com.psp.spacebubble.spatial.SpatialMlFaceTracker
import com.psp.spacebubble.spatial.SpatialMlPipelineGuard
import com.psp.spacebubble.spatial.SpatialMlTrackerPhase
import com.psp.spacebubble.spatial.SpatialPermissionHelper
import com.psp.spacebubble.spatial.SpeakerMotionSimulator
import com.psp.spacebubble.spatial.StageWorldFaceAnchor
import com.psp.spacebubble.spatial.rotateVectorByQuat
import com.psp.spacebubble.state.ApiConfigStore
import com.psp.spacebubble.state.ApiSettings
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
import com.psp.spacebubble.state.detectUtteranceLangCode
import com.psp.spacebubble.state.hasEnoughSpeechForLivePreview
import com.psp.spacebubble.state.isPlaceholderTranslationText
import com.psp.spacebubble.state.isSkippedOwnVoiceToken
import com.psp.spacebubble.state.isWrongTargetLanguageOutput
import com.psp.spacebubble.state.resolveTurnDirection
import com.psp.spacebubble.state.shouldFilterOwnVoiceForLockedDirection
import com.psp.spacebubble.translation.DoubaoLiveStreamListener
import com.psp.spacebubble.translation.DoubaoOutputGuard
import com.psp.spacebubble.translation.DoubaoSeedRealtimeClient
import com.psp.spacebubble.translation.LiveSentenceSlicer
import com.psp.spacebubble.translation.LocalLlamaTranslator
import com.psp.spacebubble.translation.TranslationRouter
import java.util.concurrent.ConcurrentHashMap
import com.psp.spacebubble.ui.CONSOLE_WINDOW_ID
import com.psp.spacebubble.ui.CONSOLE_WINDOW_TAG
import com.psp.spacebubble.ui.ControlDockPanel
import com.psp.spacebubble.ui.SpeakerBubblePanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.atan2
import kotlin.math.sqrt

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
    var bubblePanelEntity: Entity? = null
    var dockPanelEntity: Entity? = null
    var ringUnlitMat: UnlitMaterial? = null
    private var appliedEnSpeaker: Boolean? = null

    fun setSpeakerAccent(isEnSpeaker: Boolean) {
        if (appliedEnSpeaker == isEnSpeaker) return
        appliedEnSpeaker = isEnSpeaker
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
        sceneRoot?.destroy(true)
        sceneRoot = null
        speakerRoot = null
        alexAvatarEntity = null
        linAvatarEntity = null
        haloRingEntity = null
        bubblePanelEntity = null
        dockPanelEntity = null
        ringUnlitMat = null
        appliedEnSpeaker = null
    }
}

@Composable
fun HomeStage() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val translationScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val state by SpaceBubbleStore.state.collectAsState()
    val owner = remember { SpaceBubbleSceneOwner() }
    val motionSimulator = remember { SpeakerMotionSimulator() }
    val hmdPoseHistory = remember { HmdPoseHistory() }
    val worldFaceAnchor = remember { StageWorldFaceAnchor() }
    val hmdTrackingProvider = remember(state.isEmulator) {
        if (!state.isEmulator) HMDTrackingProvider() else null
    }
    val faceTracker = remember(context) { SpatialMlFaceTracker(context.applicationContext) }
    val trialFetchMutex = remember { Mutex() }
    var lastTrialFetchAttemptMs by remember { mutableStateOf(0L) }

    suspend fun ensureCloudTrialKeysIfMissing(targetEngine: TranslationEngine): ApiSettings {
        val cur = SpaceBubbleStore.state.value.apiSettings
        val needsDoubao = targetEngine == TranslationEngine.DOUBAO_CLOUD ||
            (targetEngine == TranslationEngine.DEEPSEEK_CLOUD &&
                cur.deepSeekAsrSource == DeepSeekAsrSource.CLOUD_STREAMING)
        val needsDeepSeek = targetEngine == TranslationEngine.DEEPSEEK_CLOUD ||
            targetEngine == TranslationEngine.DOUBAO_CLOUD // Doubao hot-standby fallback also uses DeepSeek key
        val missingRequired = (needsDoubao && cur.doubaoApiKey.isBlank()) ||
            (needsDeepSeek && cur.deepSeekApiKey.isBlank())
        if (!missingRequired || !ApiConfigStore.isPicoSpatialDevice(context)) {
            return cur
        }
        return trialFetchMutex.withLock {
            val latest = SpaceBubbleStore.state.value.apiSettings
            val stillMissing = (needsDoubao && latest.doubaoApiKey.isBlank()) ||
                (needsDeepSeek && latest.deepSeekApiKey.isBlank())
            if (!stillMissing) return@withLock latest
            val now = SystemClock.elapsedRealtime()
            if (lastTrialFetchAttemptMs > 0L && (now - lastTrialFetchAttemptMs) < 12_000L) {
                return@withLock latest
            }
            lastTrialFetchAttemptMs = now
            SpaceBubbleStore.updateStatusBanner("正在为 PICO 设备自动配置云端测试密钥…")
            val res = ApiConfigStore.fetchContestTrialConfig(context, latest)
            res.getOrNull()?.let { filled ->
                val merged = SpaceBubbleStore.mergeTrialKeysPreservingUserChoices(filled.settings)
                ApiConfigStore.save(context, merged)
                SpaceBubbleStore.updateStatusBanner(filled.bannerMessage)
                merged
            } ?: SpaceBubbleStore.state.value.apiSettings
        }
    }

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
        translationScope.launch {
            try {
                val latestSettings = ensureCloudTrialKeysIfMissing(snap.engine)
                val outcome = TranslationRouter.translate(
                    text = asr.text,
                    sourceLang = asr.detectedLang,
                    engine = snap.engine,
                    settings = latestSettings,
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
                val safeOut = outcome.translatedText.trim().ifEmpty { asr.text }
                SpaceBubbleStore.updateBubbleTranslation(
                    id = msgId,
                    translatedText = safeOut,
                    latencyMs = displayLatency,
                    engineLabel = "${outcome.engineUsedLabel} · $sourceTag",
                    isStreaming = false,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Translation coroutine failed, guaranteeing bubble completion: ${e.message}")
                SpaceBubbleStore.updateBubbleTranslation(
                    id = msgId,
                    translatedText = "【翻译重试】${asr.text}",
                    latencyMs = asr.asrLatencyMs.coerceAtLeast(1L),
                    engineLabel = "端侧保底 · $sourceTag",
                    isStreaming = false,
                )
            }
        }
    }

    suspend fun runDoubaoRealtimePcm(
        pcmBytes: ByteArray,
        fallbackLangHint: String,
        paceChunkDelayMs: Long = 0L,
    ): Boolean {
        val snap = SpaceBubbleStore.state.value
        val freshSettings = ensureCloudTrialKeysIfMissing(TranslationEngine.DOUBAO_CLOUD)
        if (snap.engine != TranslationEngine.DOUBAO_CLOUD || freshSettings.doubaoApiKey.isBlank()) {
            return false
        }
        val initPlan = resolveTurnDirection(
            detectedLangCode = fallbackLangHint,
            foreignLang = freshSettings.foreignLanguage,
            direction = freshSettings.translationDirection,
        )
        val msgId = SpaceBubbleStore.pushBubble(
            speaker = initPlan.speaker,
            originalText = if (DoubaoSeedRealtimeClient.isConnected()) "豆包 20ms 长连接实时听译中…" else "正在建立豆包 20ms 长连接…",
            translatedText = "同声传译中…",
            engineLabel = "豆包 20ms 直出",
            latencyMs = 0L,
            isStreaming = true,
            roleLabel = initPlan.roleLabel,
            directionLabel = initPlan.directionLabel,
        )
        var latestTranscript = ""
        var latestDetectedLang = fallbackLangHint
        var midStreamSuppressed = false
        val outcome = DoubaoSeedRealtimeClient.streamAudioTranslate(
            pcm16kMonoBytes = pcmBytes,
            settings = freshSettings,
            fallbackLangHint = fallbackLangHint,
            paceChunkDelayMs = paceChunkDelayMs,
            onTranscriptUpdate = { tr, lang ->
                latestTranscript = tr
                latestDetectedLang = lang
                val curCfg = SpaceBubbleStore.state.value.apiSettings
                val plan = resolveTurnDirection(lang, curCfg.foreignLanguage, curCfg.translationDirection)
                SpaceBubbleStore.updateBubbleTranslation(
                    id = msgId,
                    translatedText = SpaceBubbleStore.state.value.activeBubble?.translatedText ?: "同声传译中…",
                    latencyMs = SpaceBubbleStore.state.value.activeBubble?.latencyMs ?: 0L,
                    engineLabel = "豆包 20ms 直出 · 听译中",
                    isStreaming = true,
                    originalText = tr,
                    speaker = plan.speaker,
                    roleLabel = plan.roleLabel,
                    directionLabel = plan.directionLabel,
                    unhideIfDismissed = true,
                )
            },
            onTranslationDelta = { partial, ttftMs ->
                if (midStreamSuppressed) return@streamAudioTranslate
                val cleaned = DoubaoOutputGuard.sanitizeTranslation(partial)
                if (cleaned.isNotEmpty()) {
                    if (
                        DoubaoOutputGuard.needsMidStreamAbort(
                            transcript = latestTranscript,
                            cleanedPartial = cleaned,
                            detectedSourceLang = latestDetectedLang,
                            foreignLang = freshSettings.foreignLanguage,
                            direction = freshSettings.translationDirection,
                        )
                    ) {
                        midStreamSuppressed = true
                        DoubaoSeedRealtimeClient.cancelActiveResponse()
                        return@streamAudioTranslate
                    }
                    SpaceBubbleStore.updateBubbleTranslation(
                        id = msgId,
                        translatedText = cleaned,
                        latencyMs = ttftMs,
                        engineLabel = "豆包 20ms 直出 · ${ttftMs}ms",
                        isStreaming = true,
                        unhideIfDismissed = true,
                    )
                }
            },
        )
        val effectiveTranscript = outcome.transcript.ifBlank { latestTranscript }.trim()
        val effectiveLang = if (outcome.transcript.isNotBlank()) outcome.detectedLang else latestDetectedLang
        if (
            effectiveTranscript.isNotBlank() &&
            shouldFilterOwnVoiceForLockedDirection(
                effectiveTranscript,
                freshSettings.foreignLanguage,
                freshSettings.translationDirection,
            )
        ) {
            SpaceBubbleStore.discardProvisionalBubble(
                msgId,
                "已过滤本方说话声（当前锁定：${freshSettings.translationDirection.dockLabel(freshSettings.foreignLanguage)}）",
            )
            return true
        }
        if (outcome.success || effectiveTranscript.isNotBlank()) {
            val cleanedFinal = DoubaoOutputGuard.sanitizeTranslation(outcome.translatedText)
            if (
                !outcome.success ||
                midStreamSuppressed ||
                (effectiveTranscript.isNotBlank() && DoubaoOutputGuard.needsStatelessRepair(
                    transcript = effectiveTranscript,
                    cleanedTranslation = cleanedFinal,
                    detectedSourceLang = effectiveLang,
                    foreignLang = freshSettings.foreignLanguage,
                    direction = freshSettings.translationDirection,
                ))
            ) {
                if (effectiveTranscript.isNotBlank()) {
                    handleAsrAndTranslate(
                        asr = AsrResult(
                            text = effectiveTranscript,
                            detectedLang = effectiveLang,
                            asrLatencyMs = outcome.ttftMs.coerceIn(1L, 450L),
                            usedRealSenseVoice = false,
                            usedStreamingZipformer = false,
                            usedCloudStreamingAsr = true,
                            totalDecodeMs = outcome.ttftMs.coerceIn(1L, 450L),
                        ),
                        existingBubbleId = msgId,
                    )
                    return true
                }
            }
            val finalPlan = resolveTurnDirection(
                detectedLangCode = outcome.detectedLang,
                foreignLang = freshSettings.foreignLanguage,
                direction = freshSettings.translationDirection,
            )
            Log.i(
                TAG,
                "E2E_DOUBAO_PERSISTENT warm=${outcome.wasWarmConnection} role=${finalPlan.roleLabel} " +
                    "lang=${outcome.detectedLang} ttftMs=${outcome.ttftMs} totalMs=${outcome.totalLatencyMs} " +
                    "orig=\"${outcome.transcript}\" trans=\"$cleanedFinal\""
            )
            SpaceBubbleStore.updateBubbleTranslation(
                id = msgId,
                translatedText = cleanedFinal.ifEmpty { outcome.translatedText },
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
    val finalizedTurnToBubbleId = remember { ConcurrentHashMap<Long, Long>() }
    val liveTurnLatestTranscript = remember { ConcurrentHashMap<Long, Pair<String, String>>() }
    val liveTurnSlicedCount = remember { ConcurrentHashMap<Long, Int>() }
    val cloudSlicer = remember { LiveSentenceSlicer() }
    val localActiveBubbleRef = remember { arrayOf<Long?>(null) }
    val localActivePartialRef = remember { arrayOf<Pair<String, String>?>(null) }
    val filteredTurnIds = remember { ConcurrentHashMap.newKeySet<Long>() }
    val confirmedForeignTurnIds = remember { ConcurrentHashMap.newKeySet<Long>() }
    val midStreamRepairedTurnIds = remember { ConcurrentHashMap.newKeySet<Long>() }
    var activeMicRoute by remember { mutableStateOf(ActiveMicRoute.NONE) }
    var micRouteGeneration by remember { mutableIntStateOf(0) }
    var micPermRetryNonce by remember { mutableIntStateOf(0) }

    /**
     * Settles or cleans up any unfinished streaming ASR bubbles ("边说边识中…" / "实时同传中…")
     * before switching engines, handling socket drops, advancing turns, or stopping the mic so
     * recognized speech is translated instead of freezing as a zombie placeholder in history!
     */
    fun flushOrCleanupPendingLiveBubbles(
        onlyBeforeTurnId: Long? = null,
        translateUnfinishedSpeech: Boolean = true,
    ) {
        val now = SystemClock.elapsedRealtime()
        val curCfg = SpaceBubbleStore.state.value.apiSettings
        val orphanIds = mutableListOf<Long>()

        val targetTurns = (liveTurnToBubbleId.keys + liveTurnLatestTranscript.keys).distinct()
            .filter { tid -> onlyBeforeTurnId == null || tid < onlyBeforeTurnId }

        for (tid in targetTurns) {
            if (tid in midStreamRepairedTurnIds) continue
            val bid = liveTurnToBubbleId.remove(tid)
            val latestPair = liveTurnLatestTranscript.remove(tid)
            liveTurnSlicedCount.remove(tid)
            confirmedForeignTurnIds.remove(tid)
            val wasFiltered = filteredTurnIds.remove(tid)
            val remainder = cloudSlicer.flushRemainder(tid, latestPair?.first, now)
            val lang = latestPair?.second ?: curCfg.foreignLanguage.code

            if (
                !wasFiltered &&
                translateUnfinishedSpeech &&
                remainder.isNotBlank() &&
                hasEnoughSpeechForLivePreview(remainder) &&
                !shouldFilterOwnVoiceForLockedDirection(remainder, curCfg.foreignLanguage, curCfg.translationDirection)
            ) {
                handleAsrAndTranslate(
                    asr = AsrResult(
                        text = remainder,
                        detectedLang = lang,
                        asrLatencyMs = 95L,
                        usedRealSenseVoice = false,
                        usedStreamingZipformer = false,
                        usedCloudStreamingAsr = true,
                        totalDecodeMs = 95L,
                    ),
                    existingBubbleId = bid,
                )
            } else if (bid != null) {
                orphanIds.add(bid)
            }
        }

        if (onlyBeforeTurnId == null) {
            val localBid = localActiveBubbleRef[0]
            val localPartial = localActivePartialRef[0]
            localActiveBubbleRef[0] = null
            localActivePartialRef[0] = null
            if (
                translateUnfinishedSpeech &&
                localPartial != null &&
                hasEnoughSpeechForLivePreview(localPartial.first) &&
                !shouldFilterOwnVoiceForLockedDirection(localPartial.first, curCfg.foreignLanguage, curCfg.translationDirection)
            ) {
                handleAsrAndTranslate(
                    asr = AsrResult(
                        text = localPartial.first,
                        detectedLang = localPartial.second,
                        asrLatencyMs = 80L,
                        usedRealSenseVoice = true,
                        usedStreamingZipformer = true,
                        totalDecodeMs = 80L,
                    ),
                    existingBubbleId = localBid,
                )
            } else if (localBid != null) {
                orphanIds.add(localBid)
            }
            midStreamRepairedTurnIds.clear()
            finalizedTurnToBubbleId.clear()
            cloudSlicer.resetAll()
        }

        if (orphanIds.isNotEmpty()) {
            SpaceBubbleStore.discardOrphanedPlaceholders(orphanIds)
        }
    }

    fun resolveDesiredMicRoute(snap: SpaceBubbleUiState): ActiveMicRoute {
        val canAutoFetchOnPico = ApiConfigStore.isPicoSpatialDevice(context) &&
            (lastTrialFetchAttemptMs == 0L || (SystemClock.elapsedRealtime() - lastTrialFetchAttemptMs) >= 12_000L)
        val doubaoCandidateReady = snap.apiSettings.doubaoApiKey.isNotBlank() || canAutoFetchOnPico
        return when {
            snap.engine == TranslationEngine.DOUBAO_CLOUD &&
                doubaoCandidateReady &&
                !DoubaoSeedRealtimeClient.isRecentlyUnreachable(18_000L) ->
                ActiveMicRoute.DOUBAO_FULL_DUPLEX
            snap.engine == TranslationEngine.DEEPSEEK_CLOUD &&
                snap.apiSettings.deepSeekAsrSource == DeepSeekAsrSource.CLOUD_STREAMING &&
                doubaoCandidateReady &&
                !DoubaoSeedRealtimeClient.isRecentlyUnreachable(20_000L) ->
                ActiveMicRoute.DEEPSEEK_CLOUD_ASR
            else ->
                ActiveMicRoute.LOCAL_ZIPFORMER
        }
    }

    fun startLocalZipformerMic(
        bannerMessage: String? = null,
        initialPcmChunks: List<ByteArray> = emptyList(),
    ) {
        flushOrCleanupPendingLiveBubbles(translateUnfinishedSpeech = true)
        activeMicRoute = ActiveMicRoute.LOCAL_ZIPFORMER
        DoubaoSeedRealtimeClient.setAutoReconnectEnabled(true)
        DoubaoSeedRealtimeClient.setLiveMicActive(false)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
        DoubaoSeedRealtimeClient.setLiveListener(null)
        localActiveBubbleRef[0] = null
        localActivePartialRef[0] = null
        val engineLabel = if (SenseVoiceAsrEngine.isStreamingZipformerActive()) "Zipformer 流式" else "端侧 ASR"
        SpaceBubbleStore.setListeningMic(true, bannerMessage ?: "正在启动 $engineLabel 实时麦克风收音…")
        SenseVoiceAsrEngine.startMicCapture(
            context = context,
            scope = scope,
            initialPcmChunks = initialPcmChunks,
            onStatus = { status -> SpaceBubbleStore.updateStatusBanner(status) },
            onPartial = { partialText, detectedLang ->
                val curSnap = SpaceBubbleStore.state.value
                val curLang = curSnap.apiSettings.foreignLanguage
                val curDir = curSnap.apiSettings.translationDirection
                if (shouldFilterOwnVoiceForLockedDirection(partialText, curLang, curDir)) {
                    val oldBid = localActiveBubbleRef[0]
                    localActiveBubbleRef[0] = null
                    localActivePartialRef[0] = null
                    if (oldBid != null) {
                        SpaceBubbleStore.discardProvisionalBubble(
                            oldBid,
                            "已过滤本方说话声（当前锁定：${curDir.dockLabel(curLang)}）",
                        )
                    }
                    return@startMicCapture
                }
                localActivePartialRef[0] = partialText to detectedLang
                val plan = resolveTurnDirection(
                    detectedLangCode = detectedLang,
                    foreignLang = curLang,
                    direction = curDir,
                )
                val bid = localActiveBubbleRef[0]
                if (bid == null) {
                    if (!hasEnoughSpeechForLivePreview(partialText)) {
                        return@startMicCapture
                    }
                    val createdId = SpaceBubbleStore.pushBubble(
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
                    if (createdId > 0L) {
                        localActiveBubbleRef[0] = createdId
                    }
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
                val bid = localActiveBubbleRef[0]
                localActiveBubbleRef[0] = null
                localActivePartialRef[0] = null
                handleAsrAndTranslate(asr, existingBubbleId = bid)
            },
        )
    }

    fun stopMicSession(bannerMessage: String = "已停止麦克风收音") {
        micRouteGeneration++
        activeMicRoute = ActiveMicRoute.NONE
        SenseVoiceAsrEngine.stopMicCapture()
        DoubaoSeedRealtimeClient.setAutoReconnectEnabled(true)
        DoubaoSeedRealtimeClient.setLiveMicActive(false)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
        DoubaoSeedRealtimeClient.setLiveListener(null)
        // Translate any already-recognized sentence before stopping mic so it never vanishes or freezes!
        flushOrCleanupPendingLiveBubbles(translateUnfinishedSpeech = true)
        SpaceBubbleStore.setListeningMic(false, bannerMessage)
    }

    fun launchResolvedMicRoute(snap: SpaceBubbleUiState) {
        val routeGen = ++micRouteGeneration
        val desired = resolveDesiredMicRoute(snap)
        activeMicRoute = desired
        SenseVoiceAsrEngine.stopMicCapture()
        DoubaoSeedRealtimeClient.setLiveMicActive(false)
        DoubaoSeedRealtimeClient.setLiveListener(null)
        flushOrCleanupPendingLiveBubbles(translateUnfinishedSpeech = true)

        when (desired) {
            ActiveMicRoute.DOUBAO_FULL_DUPLEX -> {
                SpaceBubbleStore.setListeningMic(true, "麦克风 20ms 连续收音中，正在握手豆包端到端同传…")
                DoubaoSeedRealtimeClient.clearPendingLiveAudio()
                DoubaoSeedRealtimeClient.setAutoReconnectEnabled(false)
                // True 1-hop native end-to-end audio-to-translation streaming (`response.output_text.delta`)!
                // Anti-chat is enforced via direction-locked Chinese interpreter instructions, quiet-gap
                // context rotation, and instant mid-stream `DoubaoOutputGuard` circuit breaking.
                DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
                DoubaoSeedRealtimeClient.setLiveMicActive(true)

                fun triggerMidStreamStatelessTakeover(turnId: Long) {
                    if (!midStreamRepairedTurnIds.add(turnId)) return
                    DoubaoSeedRealtimeClient.abortTurnForStatelessRepair(turnId)
                    confirmedForeignTurnIds.remove(turnId)
                    val existingBid = liveTurnToBubbleId.remove(turnId) ?: finalizedTurnToBubbleId.remove(turnId)
                    if (existingBid != null) {
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = existingBid,
                            translatedText = "实时同传中…",
                            latencyMs = 0L,
                            engineLabel = "豆包 20ms 同传 · 直译校准",
                            isStreaming = true,
                            unhideIfDismissed = true,
                        )
                    }
                    scope.launch {
                        val fallbackPair = liveTurnLatestTranscript[turnId]
                        val settledRaw = DoubaoSeedRealtimeClient.awaitTurnTranscriptSettled(
                            turnId = turnId,
                            fallbackTranscript = fallbackPair?.first.orEmpty(),
                        )
                        if (routeGen != micRouteGeneration) return@launch
                        liveTurnLatestTranscript.remove(turnId)
                        liveTurnSlicedCount.remove(turnId)
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        val detectedLang = fallbackPair?.second
                            ?: detectUtteranceLangCode(settledRaw, curCfg.foreignLanguage.code)
                        val remainder = cloudSlicer.flushRemainder(
                            turnId = turnId,
                            rawTranscript = settledRaw,
                            nowMs = SystemClock.elapsedRealtime(),
                        )
                        val effectiveText = remainder.ifBlank { LiveSentenceSlicer.normalizeAsrSpacing(settledRaw) }
                        if (
                            effectiveText.isBlank() ||
                            shouldFilterOwnVoiceForLockedDirection(effectiveText, curCfg.foreignLanguage, curCfg.translationDirection)
                        ) {
                            if (existingBid != null) {
                                SpaceBubbleStore.discardOrphanedPlaceholders(listOf(existingBid))
                            }
                            return@launch
                        }
                        Log.i(TAG, "Mid-stream anti-chat takeover turn=$turnId -> stateless NMT: \"$effectiveText\"")
                        handleAsrAndTranslate(
                            asr = AsrResult(
                                text = effectiveText,
                                detectedLang = detectedLang,
                                asrLatencyMs = 65L,
                                usedRealSenseVoice = false,
                                usedStreamingZipformer = false,
                                usedCloudStreamingAsr = true,
                                totalDecodeMs = 65L,
                            ),
                            existingBubbleId = existingBid,
                        )
                    }
                }

                DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
                    override fun onConnectionState(connected: Boolean, detail: String) {
                        if (routeGen != micRouteGeneration) return
                        SpaceBubbleStore.updateStatusBanner(detail)
                    }

                    override fun onTurnStarted(turnId: Long, itemId: String) {
                        if (routeGen != micRouteGeneration) return
                        flushOrCleanupPendingLiveBubbles(onlyBeforeTurnId = turnId, translateUnfinishedSpeech = true)
                    }

                    override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {
                        if (routeGen != micRouteGeneration) return
                        flushOrCleanupPendingLiveBubbles(onlyBeforeTurnId = turnId, translateUnfinishedSpeech = true)
                        if (turnId in midStreamRepairedTurnIds || turnId in filteredTurnIds) return

                        // When Doubao's audio-native 1-hop translation finishes 50-200ms BEFORE final ASR transcription
                        // lands, simply backfill originalText on the already-finalized bubble and never re-slice/duplicate!
                        val alreadyFinalizedBid = finalizedTurnToBubbleId[turnId]
                        if (alreadyFinalizedBid != null) {
                            val cleanOrig = LiveSentenceSlicer.normalizeAsrSpacing(transcript)
                            if (cleanOrig.isNotBlank()) {
                                val curBubble = SpaceBubbleStore.state.value.history.firstOrNull { it.id == alreadyFinalizedBid }
                                if (curBubble != null && !isPlaceholderTranslationText(curBubble.translatedText)) {
                                    SpaceBubbleStore.updateBubbleTranslation(
                                        id = alreadyFinalizedBid,
                                        translatedText = curBubble.translatedText,
                                        latencyMs = curBubble.latencyMs,
                                        engineLabel = curBubble.engineLabel,
                                        isStreaming = false,
                                        originalText = cleanOrig,
                                        unhideIfDismissed = false,
                                    )
                                }
                            }
                            return
                        }

                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        liveTurnLatestTranscript[turnId] = transcript to detectedLang

                        // Progressive sentence/clause slicing FIRST so an interjection mid-turn never clears or blocks
                        // earlier/later opposite-speaker sentences in a 20-30s continuous video turn!
                        val step = cloudSlicer.onPartialTranscript(
                            turnId = turnId,
                            rawTranscript = transcript,
                            nowMs = SystemClock.elapsedRealtime(),
                        )
                        for (committedSlice in step.committedSlices) {
                            liveTurnSlicedCount[turnId] = (liveTurnSlicedCount[turnId] ?: 0) + 1
                            val sliceBid = liveTurnToBubbleId.remove(turnId)
                            handleAsrAndTranslate(
                                asr = AsrResult(
                                    text = committedSlice,
                                    detectedLang = detectedLang,
                                    asrLatencyMs = 75L,
                                    usedRealSenseVoice = false,
                                    usedStreamingZipformer = false,
                                    usedCloudStreamingAsr = true,
                                    totalDecodeMs = 75L,
                                ),
                                existingBubbleId = sliceBid,
                            )
                        }

                        val preview = step.activePreview
                        if (shouldFilterOwnVoiceForLockedDirection(preview, curCfg.foreignLanguage, curCfg.translationDirection)) {
                            confirmedForeignTurnIds.remove(turnId)
                            filteredTurnIds.add(turnId)
                            DoubaoSeedRealtimeClient.abortTurnForStatelessRepair(turnId)
                            val oldBid = liveTurnToBubbleId.remove(turnId) ?: finalizedTurnToBubbleId.remove(turnId)
                            val msg = "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                            if (oldBid != null) {
                                SpaceBubbleStore.discardProvisionalBubble(oldBid, msg)
                            } else {
                                SpaceBubbleStore.updateStatusBanner(msg)
                            }
                            return
                        }

                        filteredTurnIds.remove(turnId)
                        if (preview.isNotBlank()) {
                            confirmedForeignTurnIds.add(turnId)
                        }
                        if (!hasEnoughSpeechForLivePreview(preview)) {
                            return
                        }
                        val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                        val existingBid = liveTurnToBubbleId[turnId]
                        if (existingBid == null) {
                            val created = SpaceBubbleStore.pushBubble(
                                speaker = plan.speaker,
                                originalText = preview,
                                translatedText = "实时同传中…",
                                engineLabel = "豆包 20ms 直出",
                                latencyMs = 0L,
                                isStreaming = true,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                            if (created > 0L) {
                                liveTurnToBubbleId[turnId] = created
                            }
                        } else {
                            val curBubble = SpaceBubbleStore.state.value.history.firstOrNull { it.id == existingBid }
                            val keepLiveTranslation = curBubble?.translatedText?.takeIf { !isPlaceholderTranslationText(it) }
                            SpaceBubbleStore.updateBubbleTranslation(
                                id = existingBid,
                                translatedText = keepLiveTranslation ?: "实时同传中…",
                                latencyMs = curBubble?.latencyMs ?: 0L,
                                engineLabel = "豆包 20ms 直出 · 边说边译",
                                isStreaming = true,
                                originalText = preview,
                                speaker = plan.speaker,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                        }
                    }

                    override fun onLiveTranslationDelta(turnId: Long, partialText: String, ttftMs: Long) {
                        if (routeGen != micRouteGeneration) return
                        if (
                            turnId in filteredTurnIds ||
                            turnId in midStreamRepairedTurnIds ||
                            isSkippedOwnVoiceToken(partialText)
                        ) {
                            return
                        }
                        // If progressive slicer already sliced this long turn, let remainder finish cleanly via slicer
                        if ((liveTurnSlicedCount[turnId] ?: 0) > 0 || cloudSlicer.hasCommittedAnything(turnId)) return
                        val cleanedPartial = DoubaoOutputGuard.sanitizeTranslation(partialText)
                        if (cleanedPartial.isEmpty()) return
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        val latestTr = liveTurnLatestTranscript[turnId]?.first.orEmpty()
                        val latestLang = liveTurnLatestTranscript[turnId]?.second ?: curCfg.foreignLanguage.code
                        // Instant mid-stream circuit breaker: cancel voice-assistant chatter at ~3-10 chars and repair seamlessly!
                        if (
                            DoubaoOutputGuard.needsMidStreamAbort(
                                transcript = latestTr,
                                cleanedPartial = cleanedPartial,
                                detectedSourceLang = latestLang,
                                foreignLang = curCfg.foreignLanguage,
                                direction = curCfg.translationDirection,
                            )
                        ) {
                            triggerMidStreamStatelessTakeover(turnId)
                            return
                        }
                        if (
                            turnId !in confirmedForeignTurnIds &&
                            cleanedPartial.length >= 16 &&
                            isWrongTargetLanguageOutput(cleanedPartial, curCfg.foreignLanguage, curCfg.translationDirection, isFinal = false)
                        ) {
                            filteredTurnIds.add(turnId)
                            DoubaoSeedRealtimeClient.abortTurnForStatelessRepair(turnId)
                            val oldBid = liveTurnToBubbleId.remove(turnId) ?: finalizedTurnToBubbleId.remove(turnId)
                            val msg = "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                            if (oldBid != null) {
                                SpaceBubbleStore.discardProvisionalBubble(oldBid, msg)
                            } else {
                                SpaceBubbleStore.updateStatusBanner(msg)
                            }
                            return
                        }
                        val plan = resolveTurnDirection(
                            detectedLangCode = latestLang,
                            foreignLang = curCfg.foreignLanguage,
                            direction = curCfg.translationDirection,
                        )
                        val clampedTtft = ttftMs.coerceIn(1L, 3_500L)
                        val bid = liveTurnToBubbleId[turnId] ?: finalizedTurnToBubbleId[turnId] ?: run {
                            val created = SpaceBubbleStore.pushBubble(
                                speaker = plan.speaker,
                                originalText = latestTr.ifBlank { "同传听译中…" },
                                translatedText = cleanedPartial,
                                engineLabel = "豆包 20ms 直出 · ${clampedTtft}ms",
                                latencyMs = clampedTtft,
                                isStreaming = true,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                            if (created > 0L) {
                                liveTurnToBubbleId[turnId] = created
                                created
                            } else {
                                return
                            }
                        }
                        SpaceBubbleStore.updateBubbleTranslation(
                            id = bid,
                            translatedText = cleanedPartial,
                            latencyMs = clampedTtft,
                            engineLabel = "豆包 20ms 直出 · ${clampedTtft}ms",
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
                        if (routeGen != micRouteGeneration) return
                        if (turnId in midStreamRepairedTurnIds) return
                        confirmedForeignTurnIds.remove(turnId)
                        val latestRaw = transcript.ifBlank { liveTurnLatestTranscript[turnId]?.first.orEmpty() }
                        liveTurnLatestTranscript.remove(turnId)
                        val slicedSoFar = liveTurnSlicedCount.remove(turnId) ?: 0
                        val alreadySliced = slicedSoFar > 0 || cloudSlicer.hasCommittedAnything(turnId)
                        val remainder = cloudSlicer.flushRemainder(turnId, latestRaw, SystemClock.elapsedRealtime())
                        val curCfg = SpaceBubbleStore.state.value.apiSettings

                        val checkText = remainder.ifBlank { LiveSentenceSlicer.normalizeAsrSpacing(latestRaw) }
                        val ownVoiceByTranscript = checkText.isNotBlank() &&
                            shouldFilterOwnVoiceForLockedDirection(checkText, curCfg.foreignLanguage, curCfg.translationDirection)
                        val ownVoiceByOutputOnly = latestRaw.isBlank() &&
                            isWrongTargetLanguageOutput(translatedText, curCfg.foreignLanguage, curCfg.translationDirection, isFinal = true)
                        val wasFiltered = filteredTurnIds.remove(turnId)
                        if (
                            wasFiltered ||
                            isSkippedOwnVoiceToken(translatedText) ||
                            ownVoiceByTranscript ||
                            ownVoiceByOutputOnly
                        ) {
                            val oldBid = liveTurnToBubbleId.remove(turnId)
                            val msg = "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                            if (oldBid != null) {
                                SpaceBubbleStore.discardProvisionalBubble(oldBid, msg)
                            } else {
                                SpaceBubbleStore.updateStatusBanner(msg)
                            }
                            return
                        }

                        val existingBid = liveTurnToBubbleId.remove(turnId) ?: finalizedTurnToBubbleId[turnId]
                        // 1. If continuous slicer or earlier turn flush already committed prefixes of this turn,
                        //    translate ONLY the uncommitted remainder (never duplicate the whole paragraph)!
                        if (alreadySliced) {
                            if (remainder.isNotBlank() && hasEnoughSpeechForLivePreview(remainder)) {
                                handleAsrAndTranslate(
                                    asr = AsrResult(
                                        text = remainder,
                                        detectedLang = detectedLang,
                                        asrLatencyMs = ttftMs.coerceIn(1L, 900L),
                                        usedRealSenseVoice = false,
                                        usedStreamingZipformer = false,
                                        usedCloudStreamingAsr = true,
                                        totalDecodeMs = ttftMs.coerceIn(1L, 900L),
                                    ),
                                    existingBubbleId = existingBid,
                                )
                            } else if (existingBid != null && existingBid !in finalizedTurnToBubbleId.values) {
                                SpaceBubbleStore.discardOrphanedPlaceholders(listOf(existingBid))
                            }
                            return
                        }

                        // 2. Strip conversational prefixes and auto-repair rare question-answering / cutoff turns
                        val cleanedOut = DoubaoOutputGuard.sanitizeTranslation(translatedText)
                        val effectiveSource = remainder.ifBlank { LiveSentenceSlicer.normalizeAsrSpacing(latestRaw) }
                        if (
                            effectiveSource.isNotBlank() &&
                            DoubaoOutputGuard.needsStatelessRepair(
                                transcript = effectiveSource,
                                cleanedTranslation = cleanedOut,
                                detectedSourceLang = detectedLang,
                                foreignLang = curCfg.foreignLanguage,
                                direction = curCfg.translationDirection,
                            )
                        ) {
                            midStreamRepairedTurnIds.add(turnId)
                            DoubaoSeedRealtimeClient.abortTurnForStatelessRepair(turnId)
                            Log.i(TAG, "Auto-repairing chatty/truncated Doubao reply via stateless NMT: src=\"$effectiveSource\" rawOut=\"$cleanedOut\"")
                            scope.launch {
                                val settledSrc = DoubaoSeedRealtimeClient.awaitTurnTranscriptSettled(
                                    turnId = turnId,
                                    fallbackTranscript = effectiveSource,
                                )
                                if (routeGen != micRouteGeneration) return@launch
                                val finalSrc = LiveSentenceSlicer.normalizeAsrSpacing(settledSrc).ifBlank { effectiveSource }
                                handleAsrAndTranslate(
                                    asr = AsrResult(
                                        text = finalSrc,
                                        detectedLang = detectedLang,
                                        asrLatencyMs = 70L,
                                        usedRealSenseVoice = false,
                                        usedStreamingZipformer = false,
                                        usedCloudStreamingAsr = true,
                                        totalDecodeMs = 70L,
                                    ),
                                    existingBubbleId = existingBid,
                                )
                            }
                            return
                        }

                        val clampedTtft = ttftMs.coerceIn(1L, 3_500L)
                        val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                        if (existingBid == null) {
                            val created = SpaceBubbleStore.pushBubble(
                                speaker = plan.speaker,
                                originalText = effectiveSource.ifEmpty { "（豆包实时语音）" },
                                translatedText = cleanedOut,
                                engineLabel = "豆包 20ms 直出 (${if (warm) "热连接" else "首帧"}) · ${clampedTtft}ms",
                                latencyMs = clampedTtft,
                                isStreaming = false,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                            if (created > 0L) {
                                if (finalizedTurnToBubbleId.size > 48) finalizedTurnToBubbleId.clear()
                                finalizedTurnToBubbleId[turnId] = created
                            }
                        } else {
                            if (finalizedTurnToBubbleId.size > 48) finalizedTurnToBubbleId.clear()
                            finalizedTurnToBubbleId[turnId] = existingBid
                            SpaceBubbleStore.updateBubbleTranslation(
                                id = existingBid,
                                translatedText = cleanedOut,
                                latencyMs = clampedTtft,
                                engineLabel = "豆包 20ms 直出 (${if (warm) "热连接" else "首帧"}) · ${clampedTtft}ms",
                                isStreaming = false,
                                originalText = effectiveSource.ifEmpty { null },
                                speaker = plan.speaker,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                        }
                    }

                    override fun onLiveAsrFinalized(
                        turnId: Long,
                        transcript: String,
                        detectedLang: String,
                        tailLatencyMs: Long,
                        warm: Boolean,
                    ) {
                        if (routeGen != micRouteGeneration || turnId in midStreamRepairedTurnIds) return
                        confirmedForeignTurnIds.remove(turnId)
                        val wasFiltered = filteredTurnIds.remove(turnId)
                        val latestRaw = transcript.ifBlank { liveTurnLatestTranscript[turnId]?.first.orEmpty() }
                        liveTurnLatestTranscript.remove(turnId)
                        liveTurnSlicedCount.remove(turnId)
                        val bid = liveTurnToBubbleId.remove(turnId)
                        val remainder = cloudSlicer.flushRemainder(turnId, latestRaw, SystemClock.elapsedRealtime())
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        val ownVoice = wasFiltered || (
                            remainder.isNotBlank() &&
                                shouldFilterOwnVoiceForLockedDirection(remainder, curCfg.foreignLanguage, curCfg.translationDirection)
                            )
                        if (remainder.isBlank() || ownVoice) {
                            if (bid != null) {
                                if (ownVoice) {
                                    SpaceBubbleStore.discardProvisionalBubble(
                                        bid,
                                        "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）",
                                    )
                                } else {
                                    SpaceBubbleStore.discardOrphanedPlaceholders(listOf(bid))
                                }
                            } else if (ownVoice) {
                                SpaceBubbleStore.updateStatusBanner(
                                    "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                                )
                            }
                            return
                        }
                        val clampedTail = tailLatencyMs.coerceIn(1L, 1_200L)
                        handleAsrAndTranslate(
                            asr = AsrResult(
                                text = remainder,
                                detectedLang = detectedLang,
                                asrLatencyMs = clampedTail,
                                usedRealSenseVoice = false,
                                usedStreamingZipformer = false,
                                usedCloudStreamingAsr = true,
                                totalDecodeMs = clampedTail,
                            ),
                            existingBubbleId = bid,
                        )
                    }

                    override fun onLiveResponseInterrupted(
                        turnId: Long,
                        transcript: String,
                        partialTranslation: String,
                        detectedLang: String,
                    ) {
                        if (routeGen != micRouteGeneration || turnId in midStreamRepairedTurnIds) return
                        confirmedForeignTurnIds.remove(turnId)
                        val wasFiltered = filteredTurnIds.remove(turnId)
                        val latestRaw = transcript.ifBlank { liveTurnLatestTranscript[turnId]?.first.orEmpty() }
                        liveTurnLatestTranscript.remove(turnId)
                        liveTurnSlicedCount.remove(turnId)
                        val existingBid = liveTurnToBubbleId.remove(turnId)
                        val remainder = cloudSlicer.flushRemainder(turnId, latestRaw, SystemClock.elapsedRealtime())
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        if (
                            !wasFiltered &&
                            remainder.isNotBlank() &&
                            hasEnoughSpeechForLivePreview(remainder) &&
                            !shouldFilterOwnVoiceForLockedDirection(remainder, curCfg.foreignLanguage, curCfg.translationDirection)
                        ) {
                            Log.i(TAG, "Completing barge-in interrupted Doubao turn=$turnId via stateless NMT: \"$remainder\"")
                            handleAsrAndTranslate(
                                asr = AsrResult(
                                    text = remainder,
                                    detectedLang = detectedLang,
                                    asrLatencyMs = 80L,
                                    usedRealSenseVoice = false,
                                    usedStreamingZipformer = false,
                                    usedCloudStreamingAsr = true,
                                    totalDecodeMs = 80L,
                                ),
                                existingBubbleId = existingBid,
                            )
                        } else if (existingBid != null) {
                            SpaceBubbleStore.discardOrphanedPlaceholders(listOf(existingBid))
                        }
                    }

                    override fun onLiveSocketLost(reason: String) {
                        if (routeGen == micRouteGeneration && activeMicRoute == ActiveMicRoute.DOUBAO_FULL_DUPLEX) {
                            val preAudio = DoubaoSeedRealtimeClient.drainPendingLiveAudio()
                            flushOrCleanupPendingLiveBubbles(translateUnfinishedSpeech = true)
                            scope.launch {
                                startLocalZipformerMic(
                                    bannerMessage = "豆包多次重连未通，已无感切至本地流式 + DeepSeek 互备",
                                    initialPcmChunks = preAudio,
                                )
                            }
                        }
                    }
                })

                // ZERO DEAD-MIC GAP: open 20ms (640-byte) AudioRecord stream immediately at t=0ms with
                // continuous silent-frame clock maintenance and 160ms breath-pause turn committing!
                SenseVoiceAsrEngine.startLivePcm20msStream(
                    scope = scope,
                    onStatus = { status ->
                        if (routeGen == micRouteGeneration && DoubaoSeedRealtimeClient.isConnected()) {
                            SpaceBubbleStore.updateStatusBanner(status)
                        }
                    },
                    onSpeechFrame20ms = { pcm -> DoubaoSeedRealtimeClient.sendLiveAudioChunk(pcm) },
                    onSilenceFrame20ms = { inVadTail -> DoubaoSeedRealtimeClient.sendLiveSilenceFrame20ms(inVadTail) },
                    onSpeechSegmentEnded = { DoubaoSeedRealtimeClient.notifyLiveSpeechSegmentEnded() },
                    onBreathPause = { speechMs ->
                        val hasSliced = liveTurnSlicedCount.values.any { it > 0 }
                        DoubaoSeedRealtimeClient.commitOnBreathPauseIfNeeded(
                            continuousSpeechMs = speechMs,
                            turnAlreadySliced = hasSliced,
                        )
                    },
                )

                scope.launch {
                    val freshSettings = ensureCloudTrialKeysIfMissing(TranslationEngine.DOUBAO_CLOUD)
                    if (routeGen != micRouteGeneration || !SpaceBubbleStore.state.value.isListeningMic) return@launch
                    DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
                    val ok = if (freshSettings.doubaoApiKey.isNotBlank()) {
                        DoubaoSeedRealtimeClient.ensureConnected(freshSettings, timeoutMs = 2_800L).first
                    } else {
                        false
                    }
                    if (routeGen != micRouteGeneration || !SpaceBubbleStore.state.value.isListeningMic) return@launch
                    if (ok && activeMicRoute == ActiveMicRoute.DOUBAO_FULL_DUPLEX) {
                        DoubaoSeedRealtimeClient.setAutoReconnectEnabled(true)
                        SpaceBubbleStore.updateStatusBanner("豆包 20ms 全双工端到端同传中（声音一步直出译文）…")
                    } else if (!ok && activeMicRoute == ActiveMicRoute.DOUBAO_FULL_DUPLEX) {
                        val preAudio = DoubaoSeedRealtimeClient.drainPendingLiveAudio()
                        startLocalZipformerMic(
                            bannerMessage = "豆包长连接暂不可达，已携缓存语音无缝切至端侧流式 + 云端互备",
                            initialPcmChunks = preAudio,
                        )
                    }
                }
            }

            ActiveMicRoute.DEEPSEEK_CLOUD_ASR -> {
                SpaceBubbleStore.setListeningMic(true, "麦克风已实时收音，正在连接云端流式 ASR → DeepSeek…")
                DoubaoSeedRealtimeClient.clearPendingLiveAudio()
                DoubaoSeedRealtimeClient.setAutoReconnectEnabled(false)
                DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(true)
                DoubaoSeedRealtimeClient.setLiveMicActive(true)
                DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
                    override fun onConnectionState(connected: Boolean, detail: String) {
                        if (routeGen != micRouteGeneration) return
                        SpaceBubbleStore.updateStatusBanner(detail)
                    }

                    override fun onTurnStarted(turnId: Long, itemId: String) {
                        if (routeGen != micRouteGeneration) return
                        flushOrCleanupPendingLiveBubbles(onlyBeforeTurnId = turnId, translateUnfinishedSpeech = true)
                    }

                    override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {
                        if (routeGen != micRouteGeneration) return
                        flushOrCleanupPendingLiveBubbles(onlyBeforeTurnId = turnId, translateUnfinishedSpeech = true)
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        liveTurnLatestTranscript[turnId] = transcript to detectedLang

                        // Progressive sentence/clause slicing FIRST so 30s YouTube monologues translate sentence-by-sentence
                        // without a brief mid-turn interjection wiping or blocking other slices!
                        val step = cloudSlicer.onPartialTranscript(
                            turnId = turnId,
                            rawTranscript = transcript,
                            nowMs = SystemClock.elapsedRealtime(),
                        )
                        for (committedSlice in step.committedSlices) {
                            liveTurnSlicedCount[turnId] = (liveTurnSlicedCount[turnId] ?: 0) + 1
                            val sliceBid = liveTurnToBubbleId.remove(turnId)
                            handleAsrAndTranslate(
                                asr = AsrResult(
                                    text = committedSlice,
                                    detectedLang = detectedLang,
                                    asrLatencyMs = 80L,
                                    usedRealSenseVoice = false,
                                    usedStreamingZipformer = false,
                                    usedCloudStreamingAsr = true,
                                    totalDecodeMs = 80L,
                                ),
                                existingBubbleId = sliceBid,
                            )
                        }

                        val preview = step.activePreview
                        if (shouldFilterOwnVoiceForLockedDirection(preview, curCfg.foreignLanguage, curCfg.translationDirection)) {
                            filteredTurnIds.add(turnId)
                            DoubaoSeedRealtimeClient.abortTurnForStatelessRepair(turnId)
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
                        if (!hasEnoughSpeechForLivePreview(preview)) {
                            return
                        }
                        val plan = resolveTurnDirection(detectedLang, curCfg.foreignLanguage, curCfg.translationDirection)
                        val existingBid = liveTurnToBubbleId[turnId]
                        if (existingBid == null) {
                            val created = SpaceBubbleStore.pushBubble(
                                speaker = plan.speaker,
                                originalText = preview,
                                translatedText = "边说边识中…",
                                engineLabel = "DeepSeek · 云端流式ASR",
                                latencyMs = 0L,
                                isStreaming = true,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                            if (created > 0L) {
                                liveTurnToBubbleId[turnId] = created
                            }
                        } else {
                            SpaceBubbleStore.updateBubbleTranslation(
                                id = existingBid,
                                translatedText = "边说边识中…",
                                latencyMs = 0L,
                                engineLabel = "DeepSeek · 云端流式ASR",
                                isStreaming = true,
                                originalText = preview,
                                speaker = plan.speaker,
                                roleLabel = plan.roleLabel,
                                directionLabel = plan.directionLabel,
                                unhideIfDismissed = true,
                            )
                        }
                    }

                    override fun onLiveAsrFinalized(
                        turnId: Long,
                        transcript: String,
                        detectedLang: String,
                        tailLatencyMs: Long,
                        warm: Boolean,
                    ) {
                        if (routeGen != micRouteGeneration) return
                        filteredTurnIds.remove(turnId)
                        val latestRaw = transcript.ifBlank { liveTurnLatestTranscript[turnId]?.first.orEmpty() }
                        liveTurnLatestTranscript.remove(turnId)
                        liveTurnSlicedCount.remove(turnId)
                        val bid = liveTurnToBubbleId.remove(turnId)
                        val remainder = cloudSlicer.flushRemainder(turnId, latestRaw, SystemClock.elapsedRealtime())
                        val curCfg = SpaceBubbleStore.state.value.apiSettings
                        val ownVoice = remainder.isNotBlank() &&
                            shouldFilterOwnVoiceForLockedDirection(remainder, curCfg.foreignLanguage, curCfg.translationDirection)
                        if (remainder.isBlank() || ownVoice) {
                            if (bid != null) {
                                if (ownVoice) {
                                    SpaceBubbleStore.discardProvisionalBubble(
                                        bid,
                                        "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）",
                                    )
                                } else {
                                    SpaceBubbleStore.discardOrphanedPlaceholders(listOf(bid))
                                }
                            } else if (ownVoice) {
                                SpaceBubbleStore.updateStatusBanner(
                                    "已过滤本方说话声（当前锁定：${curCfg.translationDirection.dockLabel(curCfg.foreignLanguage)}）"
                                )
                            }
                            return
                        }
                        val clampedTail = tailLatencyMs.coerceIn(1L, 1_200L)
                        handleAsrAndTranslate(
                            asr = AsrResult(
                                text = remainder,
                                detectedLang = detectedLang,
                                asrLatencyMs = clampedTail,
                                usedRealSenseVoice = false,
                                usedStreamingZipformer = false,
                                usedCloudStreamingAsr = true,
                                totalDecodeMs = clampedTail,
                            ),
                            existingBubbleId = bid,
                        )
                    }

                    override fun onLiveSocketLost(reason: String) {
                        if (routeGen == micRouteGeneration && activeMicRoute == ActiveMicRoute.DEEPSEEK_CLOUD_ASR) {
                            val preAudio = DoubaoSeedRealtimeClient.drainPendingLiveAudio()
                            flushOrCleanupPendingLiveBubbles(translateUnfinishedSpeech = true)
                            scope.launch {
                                startLocalZipformerMic(
                                    bannerMessage = "云端 ASR 波动，已无感切换至本地极速流式 → DeepSeek",
                                    initialPcmChunks = preAudio,
                                )
                            }
                        }
                    }
                })

                SenseVoiceAsrEngine.startLivePcm20msStream(
                    scope = scope,
                    onStatus = {
                        if (routeGen == micRouteGeneration && DoubaoSeedRealtimeClient.isConnected()) {
                            SpaceBubbleStore.updateStatusBanner("20ms 云端流式 ASR → DeepSeek 无思考实时同传中…")
                        }
                    },
                    onSpeechFrame20ms = { pcm -> DoubaoSeedRealtimeClient.sendLiveAudioChunk(pcm) },
                    onSilenceFrame20ms = { inVadTail -> DoubaoSeedRealtimeClient.sendLiveSilenceFrame20ms(inVadTail) },
                    onSpeechSegmentEnded = { DoubaoSeedRealtimeClient.notifyLiveSpeechSegmentEnded() },
                    onBreathPause = { speechMs ->
                        val hasSliced = liveTurnSlicedCount.values.any { it > 0 }
                        DoubaoSeedRealtimeClient.commitOnBreathPauseIfNeeded(
                            continuousSpeechMs = speechMs,
                            turnAlreadySliced = hasSliced,
                        )
                    },
                )

                scope.launch {
                    val freshSettings = ensureCloudTrialKeysIfMissing(TranslationEngine.DEEPSEEK_CLOUD)
                    if (routeGen != micRouteGeneration || !SpaceBubbleStore.state.value.isListeningMic) return@launch
                    val ok = if (freshSettings.doubaoApiKey.isNotBlank()) {
                        DoubaoSeedRealtimeClient.ensureConnected(freshSettings, timeoutMs = 2_600L).first
                    } else {
                        false
                    }
                    if (routeGen != micRouteGeneration || !SpaceBubbleStore.state.value.isListeningMic) return@launch
                    if (ok && activeMicRoute == ActiveMicRoute.DEEPSEEK_CLOUD_ASR) {
                        DoubaoSeedRealtimeClient.setAutoReconnectEnabled(true)
                        SpaceBubbleStore.updateStatusBanner("20ms 云端流式 ASR → DeepSeek 无思考实时同传中…")
                    } else if (!ok && activeMicRoute == ActiveMicRoute.DEEPSEEK_CLOUD_ASR) {
                        val preAudio = DoubaoSeedRealtimeClient.drainPendingLiveAudio()
                        startLocalZipformerMic(
                            bannerMessage = "云端 ASR 不可用，已携缓存语音自动切回内置 Zipformer Small",
                            initialPcmChunks = preAudio,
                        )
                    }
                }
            }

            ActiveMicRoute.LOCAL_ZIPFORMER, ActiveMicRoute.NONE -> {
                startLocalZipformerMic()
            }
        }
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

        // Launch resolved mic route immediately (AudioRecord opens at t=0ms with zero dead-mic gap;
        // missing cloud trial keys are fetched asynchronously inside the route while audio is already buffered).
        launchResolvedMicRoute(SpaceBubbleStore.state.value)
    }

    fun toggleMicrophone() {
        val currentlyListening = SpaceBubbleStore.state.value.isListeningMic
        if (currentlyListening) {
            stopMicSession()
        } else {
            val curSnap = SpaceBubbleStore.state.value
            if (!curSnap.isEmulator && !worldFaceAnchor.hasEverLockedFace()) {
                worldFaceAnchor.resetToFrontOfViewer(
                    viewerPose = hmdPoseHistory.latest(),
                    depthMeters = curSnap.depthPreset.zMeters,
                    currentSequence = faceTracker.trackState.value.sequence,
                )
            }
            DoubaoSeedRealtimeClient.clearUnreachableCooldown()
            startMicSessionForCurrentConfig()
        }
    }

    // Allow Console Window top bar to toggle live microphone via single authoritative Stage owner
    var handledMicToggleNonce by remember { mutableIntStateOf(state.micToggleRequestNonce) }
    LaunchedEffect(state.micToggleRequestNonce) {
        if (state.micToggleRequestNonce != handledMicToggleNonce) {
            handledMicToggleNonce = state.micToggleRequestNonce
            toggleMicrophone()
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

    // Auto-promote queued completed translations right after the readability hold window
    LaunchedEffect(state.history, state.activeBubble) {
        val waitMs = SpaceBubbleStore.remainingHoldMsForPending()
        if (waitMs > 0L) {
            delay(waitMs + 30L)
        }
        SpaceBubbleStore.promotePendingBubbleIfReady()
    }

    // Auto-fetch PICO contest trial keys whenever user switches to Doubao or DeepSeek without keys configured
    LaunchedEffect(state.engine) {
        if (state.engine == TranslationEngine.DOUBAO_CLOUD || state.engine == TranslationEngine.DEEPSEEK_CLOUD) {
            ensureCloudTrialKeysIfMissing(state.engine)
        }
    }

    // Reset world-space fallback bubble anchor whenever user explicitly requests reset or taps dock re-anchor
    LaunchedEffect(state.worldAnchorResetNonce, state.facePinReacquireNonce) {
        if (state.worldAnchorResetNonce > 0 || state.facePinReacquireNonce > 0) {
            worldFaceAnchor.resetToFrontOfViewer(
                viewerPose = hmdPoseHistory.latest(),
                depthMeters = state.depthPreset.zMeters,
                currentSequence = faceTracker.trackState.value.sequence,
            )
            faceTracker.notifyWorldAnchorReset()
            val perms = SpatialPermissionHelper.snapshot(context)
            SpaceBubbleStore.updatePermissionAndTracker(
                cameraGranted = perms.cameraGranted,
                spatialDataGranted = perms.spatialDataGranted,
                trackingSource = if (state.isEmulator) TrackingSource.EMULATOR_SIM else TrackingSource.SPATIAL_ML_NPU,
                liveFaceLocked = false,
                confidence = 0f,
                note = "正在对准当前视线重新寻人锁定…",
            )
        }
    }

    LaunchedEffect(state.depthPreset) {
        if (!state.isEmulator && !worldFaceAnchor.hasEverLockedFace()) {
            worldFaceAnchor.resetToFrontOfViewer(hmdPoseHistory.latest(), state.depthPreset.zMeters)
        }
    }

    // Manage real-device HMDTrackingProvider lifecycle for capture-time Stage world-space face registration
    DisposableEffect(hmdTrackingProvider) {
        hmdTrackingProvider?.start()
        onDispose {
            hmdTrackingProvider?.stop()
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
        var savedApi = ApiConfigStore.load(context)
        val savedEngine = ApiConfigStore.loadSavedEngine(context)
        SpaceBubbleStore.updateApiSettings { savedApi }
        if (savedEngine != null) {
            SpaceBubbleStore.selectEngine(savedEngine)
        }
        if (savedApi.doubaoApiKey.isBlank() && savedApi.deepSeekApiKey.isBlank() && ApiConfigStore.isPicoSpatialDevice(context)) {
            savedApi = ensureCloudTrialKeysIfMissing(TranslationEngine.DOUBAO_CLOUD)
        }
        // On PICO devices with cloud keys ready and no prior explicit engine choice, default to Doubao real-time
        if (savedEngine == null && ApiConfigStore.isPicoSpatialDevice(context)) {
            when {
                savedApi.doubaoApiKey.isNotBlank() -> SpaceBubbleStore.selectEngine(TranslationEngine.DOUBAO_CLOUD)
                savedApi.deepSeekApiKey.isNotBlank() -> SpaceBubbleStore.selectEngine(TranslationEngine.DEEPSEEK_CLOUD)
            }
        }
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
            trackingSource = when {
                state.isEmulator -> TrackingSource.EMULATOR_SIM
                perms.readbackReady -> TrackingSource.SPATIAL_ML_NPU
                else -> TrackingSource.HEADSET_WORLD_STANDBY
            },
            liveFaceLocked = false,
            confidence = 0f,
            note = mlNote,
            trackerPhase = when {
                state.isEmulator -> SpatialMlTrackerPhase.EMULATOR_BYPASS
                perms.readbackReady -> SpatialMlTrackerPhase.CONNECTING_SERVICE
                else -> SpatialMlTrackerPhase.AWAITING_PERMISSION
            },
        )
        if (state.isEmulator || perms.readbackReady) {
            faceTracker.start(isEmulator = state.isEmulator)
        }
        val asrReady = SenseVoiceAsrEngine.ensureInitialized(context)
        SpaceBubbleStore.setAsrStatus(asrReady, SenseVoiceAsrEngine.statusMessage())
        Log.i(
            TAG,
            "Init complete: spatialML=$mlReady ($mlNote), perms=${perms.summaryLabel()}, " +
                "asr=$asrReady (${SenseVoiceAsrEngine.statusMessage()})"
        )
    }

    // Prompt missing CAMERA + SPATIAL_DATA + RECORD_AUDIO permissions once Full Space Stage is visible
    // on SpatialStubActivity (avoiding the LaunchActivity trampoline transition race on first install)
    LaunchedEffect(state.isEmulator) {
        if (state.isEmulator) return@LaunchedEffect
        delay(380L)
        if (SpatialPermissionHelper.missingPermissions(context, includeAudio = true).isNotEmpty()) {
            val prompted = SpatialPermissionHelper.requestMissingPermissions(context, includeAudio = true)
            if (!prompted) {
                delay(850L)
                SpatialPermissionHelper.requestMissingPermissions(context, includeAudio = true)
            }
        }
    }

    // Automatically re-check CAMERA permission & wake SpatialML tracker on ON_RESUME, and release
    // live microphone + background SpatialML NPU inference when the user presses Home (ON_STOP)!
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    SpaceBubbleStore.requestTrackerRetry()
                }
                Lifecycle.Event.ON_STOP -> {
                    if (SpaceBubbleStore.state.value.isListeningMic) {
                        stopMicSession("应用已退至后台，已自动停止麦克风收音")
                    }
                    DoubaoSeedRealtimeClient.disconnect()
                    faceTracker.stop()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Watch CAMERA + SPATIAL_DATA permissions on cold launch and retries:
    // start SpatialML immediately as soon as CAMERA is granted, and seamlessly refresh if SPATIAL_DATA follows.
    LaunchedEffect(state.isEmulator, state.permissionRetryNonce) {
        if (state.isEmulator) return@LaunchedEffect
        val immediate = SpatialPermissionHelper.snapshot(context)
        if (immediate.readbackReady) {
            faceTracker.start(isEmulator = false)
            if (immediate.fullSpatialReady) {
                return@LaunchedEffect
            }
        }
        repeat(150) {
            delay(400L)
            val perms = SpatialPermissionHelper.snapshot(context)
            if (perms.readbackReady) {
                faceTracker.start(isEmulator = false)
                if (perms.fullSpatialReady) {
                    return@LaunchedEffect
                }
            }
        }
    }

    // Observe SpatialML tracker phase changes into SpaceBubbleStore (throttled while pinned so UI never flickers or over-recomposes)
    LaunchedEffect(faceTracker) {
        var lastPublishedUiMs = 0L
        faceTracker.trackState.collect { frame ->
            val nowMs = SystemClock.elapsedRealtime()
            val perms = SpatialPermissionHelper.snapshot(context)
            val usingRealNpu = frame.phase == SpatialMlTrackerPhase.TRACKING_FACE_LOCKED ||
                frame.phase == SpatialMlTrackerPhase.RUNNING_SEARCHING ||
                frame.phase == SpatialMlTrackerPhase.CONNECTING_SERVICE
            val resolvedSource = when {
                state.isEmulator -> TrackingSource.EMULATOR_SIM
                usingRealNpu -> TrackingSource.SPATIAL_ML_NPU
                else -> TrackingSource.HEADSET_WORLD_STANDBY
            }
            // Anchor lock state is owned by the persistent 3D world pin, except when permissions or NPU enter an error state
            val isErrorOrDenied = !perms.cameraGranted ||
                frame.phase == SpatialMlTrackerPhase.PERMISSION_DENIED ||
                frame.phase == SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK
            val pinnedNow = worldFaceAnchor.isWorldPinned() && !isErrorOrDenied
            val cur = SpaceBubbleStore.state.value
            val keyStateChanged = cur.liveFaceLocked != pinnedNow ||
                cur.trackerPhase != frame.phase ||
                cur.cameraPermissionGranted != perms.cameraGranted ||
                cur.spatialDataPermissionGranted != perms.spatialDataGranted ||
                cur.trackingSource != resolvedSource ||
                cur.spatialMlStatusNote != frame.statusMessage
            if (keyStateChanged || (nowMs - lastPublishedUiMs) >= 1_500L) {
                lastPublishedUiMs = nowMs
                SpaceBubbleStore.updatePermissionAndTracker(
                    cameraGranted = perms.cameraGranted,
                    spatialDataGranted = perms.spatialDataGranted,
                    trackingSource = resolvedSource,
                    liveFaceLocked = pinnedNow,
                    confidence = if (pinnedNow) maxOf(frame.confidence, cur.liveFaceConfidence) else 0f,
                    note = frame.statusMessage,
                    trackerPhase = frame.phase,
                    executedFrames = frame.executedFrames,
                )
            }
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
                        "wav_en_live" -> runAssetWavTest("test_wavs/en.wav", "en.wav (20ms 实时推流)", paceChunkDelayMs = 20L)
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
                        "sim_live_pcm" -> {
                            val fileName = intent.getStringExtra("file")?.trim().orEmpty()
                            val pcmFile = File(context.getExternalFilesDir(null), fileName)
                            flushOrCleanupPendingLiveBubbles(translateUnfinishedSpeech = false)
                            SpaceBubbleStore.clearHistoryOnly()
                            Log.i(TAG, "SIM_LIVE_PCM starting file=${pcmFile.absolutePath} exists=${pcmFile.exists()}")
                            launchResolvedMicRoute(SpaceBubbleStore.state.value)
                            scope.launch {
                                // Wait 1.6s for warm WS session.created before replaying live 20ms mic audio
                                delay(1_600L)
                                SenseVoiceAsrEngine.simulateLivePcm20msFromFile(
                                scope = scope,
                                pcmFile = pcmFile,
                                onSpeechFrame20ms = { pcm -> DoubaoSeedRealtimeClient.sendLiveAudioChunk(pcm) },
                                onSilenceFrame20ms = { inVadTail -> DoubaoSeedRealtimeClient.sendLiveSilenceFrame20ms(inVadTail) },
                                onSpeechSegmentEnded = { DoubaoSeedRealtimeClient.notifyLiveSpeechSegmentEnded() },
                                onBreathPause = { speechMs ->
                                    val hasSliced = liveTurnSlicedCount.values.any { it > 0 }
                                    DoubaoSeedRealtimeClient.commitOnBreathPauseIfNeeded(
                                        continuousSpeechMs = speechMs,
                                        turnAlreadySliced = hasSliced,
                                    )
                                },
                                onCompleted = {
                                    scope.launch {
                                        delay(2_200L)
                                        val hist = SpaceBubbleStore.state.value.history
                                        Log.i(TAG, "SIM_LIVE_PCM_SUMMARY file=$fileName count=${hist.size}")
                                        for ((idx, item) in hist.withIndex()) {
                                            Log.i(
                                                TAG,
                                                "SIM_LIVE_CARD[$idx] engine=\"${item.engineLabel}\" streaming=${item.isStreaming} " +
                                                    "ms=${item.latencyMs} orig=\"${item.originalText}\" trans=\"${item.translatedText}\""
                                            )
                                        }
                                    }
                                },
                            )
                            }
                        }
                        "clear_history" -> SpaceBubbleStore.resetForTests()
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
            translationScope.cancel()
            LocalLlamaTranslator.release()
            faceTracker.stop()
            owner.destroy()
        }
    }

    // Drive VSync-locked 3D speaker tracking:
    // - Physical PICO headset: capture-time HMD pose -> Stage world-space 3D registration so turning your head
    //   never drags the bubble like a visor, and losing face lock keeps the bubble parked at the speaker's world position.
    // - PICO Emulator: silky-smooth 3D trajectory with external demo avatars.
    LaunchedEffect(Unit) {
        var ringYaw = 0f
        var telemetryAccumSec = 0f
        var lastFrameNanos = 0L
        var dockInitializedToHmd = false
        var lastDockResetNonce = 0
        var dockWorldPos = Vector3(0f, 1.04f, -1.28f)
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

            if (!snapshot.isEmulator) {
                owner.speakerRoot?.enabled = false
                // Sample live HMD 6DoF pose into SpatialView world coordinates on @MainThread
                val root = owner.sceneRoot
                val hmdProvider = hmdTrackingProvider
                if (root != null && hmdProvider != null) {
                    try {
                        val hmdPose = hmdProvider.latestData.hmdPose
                        val localPos = root.convertPositionFrom(hmdPose.position, null)
                        val localRot = root.convertRotationFrom(hmdPose.rotation, null)
                        hmdPoseHistory.record(SystemClock.elapsedRealtime(), localPos, localRot)
                    } catch (_: Exception) {
                    }
                }

                val liveFace = faceTracker.trackState.value
                val liveCamPos = if (liveFace.hasFaceLock) liveFace.cameraSpacePosition else null
                val currentHmd = hmdPoseHistory.latest()
                val captureHmd = if (liveCamPos != null) {
                    hmdPoseHistory.atCapture(liveFace.captureElapsedMs) ?: currentHmd
                } else {
                    currentHmd
                }

                // Ergonomically place bottom ControlDock below actual sitting/standing eye height & gaze yaw
                if (currentHmd != null && owner.dockPanelEntity != null) {
                    val viewer = currentHmd.position
                    val fwd = rotateVectorByQuat(currentHmd.rotation, Vector3(0f, 0f, -1f))
                    val fLen = sqrt(fwd.x * fwd.x + fwd.z * fwd.z)
                    val hx = if (fLen > 1e-3f) fwd.x / fLen else 0f
                    val hz = if (fLen > 1e-3f) fwd.z / fLen else -1f
                    val toDockX = dockWorldPos.x - viewer.x
                    val toDockZ = dockWorldPos.z - viewer.z
                    val dockDist = sqrt(toDockX * toDockX + toDockZ * toDockZ)
                    val cosAngle = if (dockDist > 1e-3f) (toDockX * hx + toDockZ * hz) / dockDist else 1f
                    val explicitReset = snapshot.worldAnchorResetNonce != lastDockResetNonce
                    if (!dockInitializedToHmd || explicitReset || dockDist > 2.25f || cosAngle < 0.15f) {
                        dockInitializedToHmd = true
                        lastDockResetNonce = snapshot.worldAnchorResetNonce
                        dockWorldPos = Vector3(
                            viewer.x + hx * 1.24f,
                            (viewer.y - 0.42f).coerceAtLeast(0.58f),
                            viewer.z + hz * 1.24f,
                        )
                        val yawToViewer = Math.toDegrees(
                            atan2((viewer.x - dockWorldPos.x).toDouble(), (viewer.z - dockWorldPos.z).toDouble())
                        ).toFloat()
                        owner.dockPanelEntity?.components?.get(TransformComponent::class.java)?.apply {
                            setPosition(dockWorldPos)
                            setEulerAngles(EulerAngles(-14f, yawToViewer, 0f))
                        }
                    }
                }

                val nowElapsedMs = SystemClock.elapsedRealtime()
                val headSteady = hmdPoseHistory.isHeadSteady(nowElapsedMs)
                val wasPinned = worldFaceAnchor.isWorldPinned()
                val (placement, jitterMetrics) = worldFaceAnchor.stepWorldPlacement(
                    frameSequence = liveFace.sequence,
                    camFacePos = liveCamPos,
                    captureHmdPose = captureHmd,
                    currentHmdPose = currentHmd,
                    depthPreset = snapshot.depthPreset,
                    smoothingEnabled = snapshot.smoothingEnabled,
                    dtSec = dtSec,
                    usedStereoDepth = liveFace.usedStereoDepth,
                    headSteady = headSteady,
                    nowElapsedMs = nowElapsedMs,
                )
                val nowPinned = worldFaceAnchor.isWorldPinned()
                if (nowPinned != wasPinned) {
                    faceTracker.setWorldAnchorPinned(nowPinned)
                    val perms = SpatialPermissionHelper.snapshot(context)
                    SpaceBubbleStore.updatePermissionAndTracker(
                        cameraGranted = perms.cameraGranted,
                        spatialDataGranted = perms.spatialDataGranted,
                        trackingSource = TrackingSource.SPATIAL_ML_NPU,
                        liveFaceLocked = nowPinned,
                        confidence = liveFace.confidence,
                        note = if (nowPinned) "已钉死空间锚点 · 自由转头零抖动（大位移自动平滑搬家）" else liveFace.statusMessage,
                        trackerPhase = if (nowPinned) SpatialMlTrackerPhase.TRACKING_FACE_LOCKED else liveFace.phase,
                        executedFrames = liveFace.executedFrames,
                    )
                }

                owner.bubblePanelEntity?.components?.get(TransformComponent::class.java)?.apply {
                    setPosition(placement.bubblePosition)
                    setEulerAngles(EulerAngles(0f, placement.yawDegrees, 0f))
                }

                if (shouldPublishTelemetry) {
                    val (rawWorldPos, rawMm, smoothMm) = jitterMetrics
                    SpaceBubbleStore.updatePose(
                        SpeakerSpatialPose(
                            rawPosition = rawWorldPos,
                            smoothedPosition = placement.faceWorldPosition,
                            avatarPosition = placement.faceWorldPosition,
                            headOffsetY = 0f,
                            bubbleOffsetX = StageWorldFaceAnchor.REAL_HEAD_CLEARANCE_OFFSET_M,
                            bubbleOffsetY = 0.06f,
                            rawJitterMm = rawMm,
                            smoothedJitterMm = smoothMm,
                        )
                    )
                }
            } else {
                // Emulator demo tracking with external realistic avatars & anti-jitter simulation
                owner.speakerRoot?.enabled = true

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

            // Attach floating speech bubble directly into Stage world space (never visor-glued to camera!)
            val bubbleEntity = attachments.entity(id = BUBBLE_PANEL_ID)
            owner.bubblePanelEntity = bubbleEntity
            Log.i(TAG, "bubbleEntity resolved=${bubbleEntity != null}")
            bubbleEntity?.apply {
                enabled = state.shouldShowFloatingBubble
                val initPos = if (state.isEmulator) {
                    Vector3(
                        state.pose.smoothedPosition.x + state.pose.bubbleOffsetX,
                        state.pose.smoothedPosition.y + state.pose.bubbleOffsetY,
                        state.pose.smoothedPosition.z + 0.14f,
                    )
                } else {
                    Vector3(0.0f, 1.48f, state.depthPreset.zMeters)
                }
                components[TransformComponent::class.java]?.setPosition(initPos)
                content.addEntity(this)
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
                    liveNextOriginal = state.liveNextOriginal,
                    foreignLanguage = state.apiSettings.foreignLanguage,
                    translationDirection = state.apiSettings.translationDirection,
                    activeEngine = state.engine,
                    liveFaceLocked = state.liveFaceLocked,
                    isEmulator = state.isEmulator,
                    onDismiss = { SpaceBubbleStore.dismissBubble() },
                )
            }

            AttachmentPanel(id = CONTROL_DOCK_ID) {
                ControlDockPanel(
                    state = state,
                    onSelectEngine = {
                        SpaceBubbleStore.selectEngine(it)
                        ApiConfigStore.saveSelectedEngine(context, it)
                    },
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
                    onRetryTracking = {
                        val prompted = SpatialPermissionHelper.requestMissingPermissions(context, includeAudio = true)
                        val snapPerms = SpatialPermissionHelper.snapshot(context)
                        val isErrorOrStopped = !snapPerms.readbackReady ||
                            state.trackerPhase == SpatialMlTrackerPhase.PERMISSION_DENIED ||
                            state.trackerPhase == SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK ||
                            !faceTracker.isActivelyRunning()
                        when {
                            !snapPerms.readbackReady -> {
                                SpaceBubbleStore.updateStatusBanner(
                                    if (prompted) "请在系统弹窗中允许相机与空间定位权限…" else "尚未授予相机视觉权限，请在系统设置中开启"
                                )
                                SpaceBubbleStore.requestTrackerRetry()
                            }
                            isErrorOrStopped -> {
                                faceTracker.start(isEmulator = false, forceRestart = true)
                                SpaceBubbleStore.updateStatusBanner(faceTracker.trackState.value.statusMessage)
                                SpaceBubbleStore.requestTrackerRetry()
                            }
                            else -> {
                                // One-tap re-anchor right from the bottom dock without jumping the dock itself away from the pointer!
                                SpaceBubbleStore.requestFacePinReacquire()
                            }
                        }
                    },
                )
            }
        },
    )
}
