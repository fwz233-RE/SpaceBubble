package com.psp.spacebubble.state

import android.os.Build
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

enum class TrackingSource(val label: String) {
    EMULATOR_SIM("模拟器 3D 仿真"),
    SPATIAL_ML_NPU("真机 SpatialML NPU"),
}

enum class TranslationEngine(val label: String, val shortLabel: String) {
    OFFLINE_EDGE("离线端侧 (Zipformer Small 流式)", "离线端侧"),
    DEEPSEEK_CLOUD("DeepSeek 流式互译", "DeepSeek"),
    DOUBAO_CLOUD("豆包云端实时", "豆包云端"),
}

enum class DeepSeekAsrSource(val label: String, val shortLabel: String) {
    CLOUD_STREAMING("云端流式 ASR", "云端流式"),
    LOCAL_ZIPFORMER("本地流式 Zipformer", "本地流式"),
}

enum class OfflineNmtTier(
    val shortLabel: String,
    val titleLabel: String,
    val fileName: String,
    val sizeLabel: String,
    val minValidBytes: Long,
    val modelScopeUrl: String,
) {
    FAST_0_5B(
        shortLabel = "极速 0.5B",
        titleLabel = "Qwen2.5-0.5B Q4_K_M",
        fileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        sizeLabel = "469MB",
        minValidBytes = 450_000_000L,
        modelScopeUrl = "https://www.modelscope.cn/api/v1/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF/repo?Revision=master&FilePath=qwen2.5-0.5b-instruct-q4_k_m.gguf",
    ),
    BILIBILI_INDEX_2B(
        shortLabel = "B站 Index-2B",
        titleLabel = "Index-Translate-2B Q4_K_M",
        fileName = "Index-Translate-2B.Q4_K_M.gguf",
        sizeLabel = "1.25GB",
        minValidBytes = 1_200_000_000L,
        modelScopeUrl = "https://www.modelscope.cn/api/v1/models/IndexTeam/Index-Translate-2B-GGUF/repo?Revision=master&FilePath=Index-Translate-2B.Q4_K_M.gguf",
    ),
}

enum class DepthPreset(val label: String, val zMeters: Float) {
    NEAR("近 1.3m", -1.35f),
    MID("中 1.7m", -1.72f),
    FAR("远 2.4m", -2.40f),
}

enum class SpeakerId(
    val displayName: String,
    val sourceLang: String,
    val targetLang: String,
    val directionTag: String,
) {
    ALEX_EN("Alex", "EN", "ZH", "EN → 中文"),
    LIN_ZH("林悦", "ZH", "EN", "中文 → EN"),
}

data class BubbleMessage(
    val id: Long,
    val speaker: SpeakerId,
    val originalText: String,
    val translatedText: String,
    val engineLabel: String,
    val latencyMs: Long,
    val timestamp: String,
    val isStreaming: Boolean = false,
)

data class SpeakerSpatialPose(
    val rawPosition: Vector3 = Vector3(-0.24f, 0.02f, -1.72f),
    val smoothedPosition: Vector3 = Vector3(-0.24f, 0.02f, -1.72f),
    val avatarPosition: Vector3 = Vector3(-0.24f, 0.02f, -1.72f),
    val headOffsetY: Float = 1.54f,
    val bubbleOffsetX: Float = 0.44f,
    val bubbleOffsetY: Float = 1.56f,
    val rawJitterMm: Float = 16.4f,
    val smoothedJitterMm: Float = 2.1f,
) {
    val distanceMeters: Float
        get() = sqrt(
            smoothedPosition.x * smoothedPosition.x +
                smoothedPosition.y * smoothedPosition.y +
                smoothedPosition.z * smoothedPosition.z
        )
}

data class ApiSettings(
    val deepSeekApiKey: String = "",
    val deepSeekBaseUrl: String = "https://api.deepseek.com/v1/chat/completions",
    val deepSeekModel: String = "deepseek-flash",
    val deepSeekAsrSource: DeepSeekAsrSource = DeepSeekAsrSource.CLOUD_STREAMING,
    val doubaoApiKey: String = "",
    val doubaoBaseUrl: String = "wss://openspeech.bytedance.com/api/v3/realtime",
    val doubaoModel: String = "1.3.0.0",
    val offlineNmtTier: OfflineNmtTier = OfflineNmtTier.FAST_0_5B,
)

data class SpaceBubbleUiState(
    val isEmulator: Boolean = detectEmulator(),
    val trackingSource: TrackingSource = if (detectEmulator()) TrackingSource.EMULATOR_SIM else TrackingSource.SPATIAL_ML_NPU,
    val spatialMlPipelineReady: Boolean = false,
    val spatialMlStatusNote: String = "等待检测管线包",
    val cameraPermissionGranted: Boolean = false,
    val spatialDataPermissionGranted: Boolean = false,
    val liveFaceLocked: Boolean = false,
    val liveFaceConfidence: Float = 0f,
    val permissionRetryNonce: Int = 0,
    val asrModelReady: Boolean = false,
    val asrStatusNote: String = "Zipformer 流式模型检测中",
    val offlineNmtInstalledTiers: Set<OfflineNmtTier> = emptySet(),
    val offlineNmtDownloadingTier: OfflineNmtTier? = null,
    val offlineNmtDownloadPercent: Int = 0,
    val offlineNmtStatusNote: String = "未下载端侧 GGUF（当前使用词表保底）",
    val activeSpeaker: SpeakerId = SpeakerId.ALEX_EN,
    val engine: TranslationEngine = TranslationEngine.OFFLINE_EDGE,
    val depthPreset: DepthPreset = DepthPreset.MID,
    val isWalking: Boolean = true,
    val smoothingEnabled: Boolean = true,
    val isListeningMic: Boolean = false,
    val consoleWindowOpen: Boolean = false,
    val pose: SpeakerSpatialPose = SpeakerSpatialPose(),
    val activeBubble: BubbleMessage = BubbleMessage(
        id = 1L,
        speaker = SpeakerId.ALEX_EN,
        originalText = "Welcome to PICO Space Program! The floating bubble locks onto my 3D head position.",
        translatedText = "欢迎来到 PICO 空间应用大赛！悬浮双语气泡已锁定我的 3D 空间人头位置。",
        engineLabel = "离线端侧 · Zipformer流式",
        latencyMs = 138L,
        timestamp = currentClock(),
    ),
    val history: List<BubbleMessage> = listOf(
        BubbleMessage(
            id = 1L,
            speaker = SpeakerId.ALEX_EN,
            originalText = "Welcome to PICO Space Program! The floating bubble locks onto my 3D head position.",
            translatedText = "欢迎来到 PICO 空间应用大赛！悬浮双语气泡已锁定我的 3D 空间人头位置。",
            engineLabel = "离线端侧 · Zipformer流式",
            latencyMs = 138L,
            timestamp = currentClock(),
        ),
    ),
    val apiSettings: ApiSettings = ApiSettings(),
    val statusBanner: String = "3D 空间人头锚点已锁定 · 气泡实时跟随中",
)

object SpaceBubbleStore {
    private val _state = MutableStateFlow(SpaceBubbleUiState())
    val state: StateFlow<SpaceBubbleUiState> = _state.asStateFlow()

    private var nextMsgId = 2L

    private val enSamples = listOf(
        "Excuse me, where is the main spatial computing showcase hall?" to "请问空间计算主展厅往哪边走？",
        "Even when I walk around, the translation bubble stays right beside me." to "即使我在房间里走动，翻译气泡也会稳稳跟在我头侧。",
        "Can this glasses app translate Chinese and English without internet?" to "这款眼镜软件在没有网络的时候也能中英互译吗？",
        "Let's test the latency difference between local edge AI and DeepSeek." to "我们来测试一下端侧离线模型和 DeepSeek 云端的延迟对比。",
    )

    private val zhSamples = listOf(
        "你好，欢迎体验基于 PICO Spatial SDK 的空间气泡实时同传。" to "Hello, welcome to SpaceBubble real-time spatial translation built on PICO Spatial SDK.",
        "断网时会由本地 Zipformer 流式模型边说边出字幕并完成中英互译。" to "When offline, the on-device streaming Zipformer model transcribes live and translates locally.",
        "有网时一键切换 DeepSeek 或豆包云端接口，首字延迟控制在三百毫秒内。" to "When online, switch to DeepSeek or Doubao cloud API with under 300ms first-token latency.",
        "现在你可以试试拉近或拉远距离，看气泡在 Z 轴深度上的平滑防抖效果。" to "Try changing the Z-depth distance now to see the anti-jitter bubble tracking.",
    )

    private var enCursor = 0
    private var zhCursor = 0

    fun setSpatialMlStatus(ready: Boolean, note: String) {
        _state.update { it.copy(spatialMlPipelineReady = ready, spatialMlStatusNote = note) }
    }

    fun updatePermissionAndTracker(
        cameraGranted: Boolean,
        spatialDataGranted: Boolean,
        trackingSource: TrackingSource,
        liveFaceLocked: Boolean,
        confidence: Float,
        note: String,
    ) {
        _state.update {
            it.copy(
                cameraPermissionGranted = cameraGranted,
                spatialDataPermissionGranted = spatialDataGranted,
                trackingSource = trackingSource,
                liveFaceLocked = liveFaceLocked,
                liveFaceConfidence = confidence,
                spatialMlStatusNote = note,
            )
        }
    }

    fun requestTrackerRetry() {
        _state.update { it.copy(permissionRetryNonce = it.permissionRetryNonce + 1) }
    }

    fun setAsrStatus(ready: Boolean, note: String) {
        _state.update { it.copy(asrModelReady = ready, asrStatusNote = note) }
    }

    fun selectEngine(engine: TranslationEngine) {
        _state.update {
            it.copy(
                engine = engine,
                statusBanner = "已切换翻译引擎：${engine.label}",
            )
        }
    }

    fun selectDeepSeekAsrSource(source: DeepSeekAsrSource) {
        _state.update {
            it.copy(
                apiSettings = it.apiSettings.copy(deepSeekAsrSource = source),
                statusBanner = "DeepSeek 语音识别源已切换为：${source.label}",
            )
        }
    }

    fun selectOfflineNmtTier(tier: OfflineNmtTier) {
        _state.update {
            it.copy(
                apiSettings = it.apiSettings.copy(offlineNmtTier = tier),
                statusBanner = "端侧离线翻译模型档位已切换为：${tier.titleLabel}",
            )
        }
    }

    fun updateOfflineNmtStatus(
        installed: Set<OfflineNmtTier>,
        downloadingTier: OfflineNmtTier? = null,
        downloadPercent: Int = 0,
        note: String,
    ) {
        _state.update {
            it.copy(
                offlineNmtInstalledTiers = installed,
                offlineNmtDownloadingTier = downloadingTier,
                offlineNmtDownloadPercent = downloadPercent,
                offlineNmtStatusNote = note,
            )
        }
    }

    fun selectDepthPreset(preset: DepthPreset) {
        _state.update {
            it.copy(
                depthPreset = preset,
                statusBanner = "说话人 Z 轴深度已切换至 ${preset.label}",
            )
        }
    }

    fun toggleWalking() {
        _state.update {
            val next = !it.isWalking
            it.copy(
                isWalking = next,
                statusBanner = if (next) "说话人 3D 走动跟随已开启" else "说话人已定格在当前空间坐标",
            )
        }
    }

    fun toggleSmoothing() {
        _state.update {
            val next = !it.smoothingEnabled
            it.copy(
                smoothingEnabled = next,
                statusBanner = if (next) "已开启 3D 坐标低通防抖滤除深度噪声" else "已关闭防抖（展示原始双目深度微抖）",
            )
        }
    }

    fun switchSpeaker() {
        _state.update {
            val next = if (it.activeSpeaker == SpeakerId.ALEX_EN) SpeakerId.LIN_ZH else SpeakerId.ALEX_EN
            it.copy(
                activeSpeaker = next,
                statusBanner = "当前锁定说话人：${next.displayName} (${next.directionTag})",
            )
        }
    }

    fun setConsoleWindowOpen(open: Boolean) {
        _state.update { it.copy(consoleWindowOpen = open) }
    }

    fun setListeningMic(listening: Boolean, banner: String? = null) {
        _state.update {
            it.copy(
                isListeningMic = listening,
                statusBanner = banner ?: it.statusBanner,
            )
        }
    }

    fun updatePose(pose: SpeakerSpatialPose) {
        _state.update { it.copy(pose = pose) }
    }

    fun updateApiSettings(transform: (ApiSettings) -> ApiSettings) {
        _state.update { it.copy(apiSettings = transform(it.apiSettings)) }
    }

    fun pushBubble(
        speaker: SpeakerId,
        originalText: String,
        translatedText: String,
        engineLabel: String,
        latencyMs: Long,
        isStreaming: Boolean = false,
    ): Long {
        val id = nextMsgId++
        val msg = BubbleMessage(
            id = id,
            speaker = speaker,
            originalText = originalText,
            translatedText = translatedText,
            engineLabel = engineLabel,
            latencyMs = latencyMs,
            timestamp = currentClock(),
            isStreaming = isStreaming,
        )
        _state.update { current ->
            current.copy(
                activeSpeaker = speaker,
                activeBubble = msg,
                history = (listOf(msg) + current.history).take(30),
                statusBanner = "${speaker.displayName} 发言已翻译 · ${latencyMs}ms ($engineLabel)",
            )
        }
        return id
    }

    fun updateBubbleTranslation(
        id: Long,
        translatedText: String,
        latencyMs: Long,
        engineLabel: String,
        isStreaming: Boolean,
        originalText: String? = null,
        speaker: SpeakerId? = null,
    ) {
        _state.update { current ->
            val updatedActive = if (current.activeBubble.id == id) {
                current.activeBubble.copy(
                    speaker = speaker ?: current.activeBubble.speaker,
                    originalText = originalText ?: current.activeBubble.originalText,
                    translatedText = translatedText,
                    latencyMs = latencyMs,
                    engineLabel = engineLabel,
                    isStreaming = isStreaming,
                )
            } else {
                current.activeBubble
            }
            val updatedHistory = current.history.map { msg ->
                if (msg.id == id) {
                    msg.copy(
                        speaker = speaker ?: msg.speaker,
                        originalText = originalText ?: msg.originalText,
                        translatedText = translatedText,
                        latencyMs = latencyMs,
                        engineLabel = engineLabel,
                        isStreaming = isStreaming,
                    )
                } else {
                    msg
                }
            }
            current.copy(
                activeSpeaker = speaker ?: current.activeSpeaker,
                activeBubble = updatedActive,
                history = updatedHistory,
                statusBanner = if (isStreaming) "流式翻译中… (${latencyMs}ms)" else "翻译完成 · ${latencyMs}ms ($engineLabel)",
            )
        }
    }

    fun triggerSimulatedUtterance(speaker: SpeakerId) {
        val currentEngine = _state.value.engine
        val (orig, trans) = if (speaker == SpeakerId.ALEX_EN) {
            enSamples[enCursor++ % enSamples.size]
        } else {
            zhSamples[zhCursor++ % zhSamples.size]
        }
        val simulatedLatency = when (currentEngine) {
            TranslationEngine.OFFLINE_EDGE -> 115L + (enCursor + zhCursor) % 45
            TranslationEngine.DEEPSEEK_CLOUD -> 240L + (enCursor + zhCursor) % 60
            TranslationEngine.DOUBAO_CLOUD -> 210L + (enCursor + zhCursor) % 50
        }
        pushBubble(
            speaker = speaker,
            originalText = orig,
            translatedText = trans,
            engineLabel = "${currentEngine.shortLabel} · 演示",
            latencyMs = simulatedLatency,
            isStreaming = false,
        )
    }

    fun updateStatusBanner(text: String) {
        _state.update { it.copy(statusBanner = text) }
    }
}

fun detectEmulator(): Boolean {
    val fp = Build.FINGERPRINT.lowercase(Locale.US)
    val model = Build.MODEL.lowercase(Locale.US)
    val product = Build.PRODUCT.lowercase(Locale.US)
    val hardware = Build.HARDWARE.lowercase(Locale.US)
    return fp.contains("generic") ||
        fp.contains("emulator") ||
        model.contains("emulator") ||
        model.contains("sdk") ||
        product.contains("emulator") ||
        product.contains("pico_emulator") ||
        hardware.contains("ranchu") ||
        hardware.contains("goldfish")
}

private fun currentClock(): String =
    SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
