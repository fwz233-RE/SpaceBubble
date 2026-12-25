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

/**
 * Target foreign languages paired with Simplified Chinese.
 */
enum class ForeignLanguage(
    val code: String,
    val zhName: String,
    val shortZh: String,
    val badgeCode: String,
    val englishName: String,
    val nativeName: String,
) {
    ENGLISH("en", "英语", "英", "EN", "English", "English"),
    JAPANESE("ja", "日语", "日", "JA", "Japanese", "日本語"),
    KOREAN("ko", "韩语", "韩", "KO", "Korean", "한국어"),
    FRENCH("fr", "法语", "法", "FR", "French", "Français"),
    GERMAN("de", "德语", "德", "DE", "German", "Deutsch"),
    SPANISH("es", "西班牙语", "西", "ES", "Spanish", "Español");

    val dockLabel: String
        get() = "$zhName $badgeCode"

    fun next(): ForeignLanguage {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        fun fromCode(code: String?): ForeignLanguage =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: ENGLISH
    }
}

/**
 * Automatic bidirectional vs explicit forward (Foreign -> Chinese) / reverse (Chinese -> Foreign) lock.
 */
enum class TranslationDirection(
    val storageKey: String,
    val titleZh: String,
) {
    AUTO("auto", "自动双向"),
    FOREIGN_TO_ZH("foreign_to_zh", "外语 → 中文"),
    ZH_TO_FOREIGN("zh_to_foreign", "中文 → 外语");

    fun dockLabel(lang: ForeignLanguage): String = when (this) {
        AUTO -> "自动 中↔${lang.shortZh}"
        FOREIGN_TO_ZH -> "仅 ${lang.shortZh}→中"
        ZH_TO_FOREIGN -> "仅 中→${lang.shortZh}"
    }

    fun chipLabel(lang: ForeignLanguage): String = when (this) {
        AUTO -> "自动 (中↔${lang.shortZh})"
        FOREIGN_TO_ZH -> "${lang.shortZh} → 中文"
        ZH_TO_FOREIGN -> "中文 → ${lang.shortZh}"
    }

    fun next(): TranslationDirection {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        fun fromKey(key: String?): TranslationDirection =
            entries.firstOrNull { it.storageKey.equals(key?.trim(), ignoreCase = true) } ?: AUTO
    }
}

data class ResolvedTurnDirection(
    val translateToZh: Boolean,
    val speaker: SpeakerId,
    val roleLabel: String,
    val directionLabel: String,
)

fun resolveTurnDirection(
    detectedLangCode: String,
    foreignLang: ForeignLanguage,
    direction: TranslationDirection,
): ResolvedTurnDirection {
    val toZh = when (direction) {
        TranslationDirection.FOREIGN_TO_ZH -> true
        TranslationDirection.ZH_TO_FOREIGN -> false
        TranslationDirection.AUTO -> !detectedLangCode.equals("zh", ignoreCase = true)
    }
    return if (toZh) {
        ResolvedTurnDirection(
            translateToZh = true,
            speaker = SpeakerId.ALEX_EN,
            roleLabel = "${foreignLang.zhName}发言",
            directionLabel = "${foreignLang.badgeCode} → 中文",
        )
    } else {
        ResolvedTurnDirection(
            translateToZh = false,
            speaker = SpeakerId.LIN_ZH,
            roleLabel = "中文发言",
            directionLabel = "中文 → ${foreignLang.badgeCode}",
        )
    }
}

/**
 * Multi-script utterance language detector distinguishing Japanese Kana, Korean Hangul,
 * Simplified/Traditional Chinese Hanzi, and Latin/European scripts.
 */
fun detectUtteranceLangCode(
    text: String,
    fallbackLangCode: String = "en",
): String {
    var kana = 0
    var hangul = 0
    var hanzi = 0
    var latin = 0
    for (ch in text) {
        val code = ch.code
        when {
            code in 0x3040..0x30FF || code in 0x31F0..0x31FF -> kana++
            code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F -> hangul++
            code in 0x4E00..0x9FFF -> hanzi++
            ch in 'a'..'z' || ch in 'A'..'Z' || code in 0x00C0..0x024F -> latin++
        }
    }
    return when {
        kana >= 1 -> "ja"
        hangul >= 1 -> "ko"
        hanzi >= 1 && latin == 0 -> "zh"
        hanzi >= 2 && hanzi >= latin / 2 -> "zh"
        latin >= 2 && hanzi == 0 -> {
            val fb = fallbackLangCode.lowercase(Locale.US)
            if (fb in setOf("en", "fr", "de", "es")) fb else "en"
        }
        else -> fallbackLangCode.lowercase(Locale.US).ifBlank { "en" }
    }
}

private const val CHINESE_GRAMMAR_MARKERS =
    "的了是在我有你他她它这那不吗呢吧啊就都和与要把被让给对说看听想能会好很真太请您谢咱啥咋们个没也还"

/**
 * When the user explicitly locks single-direction translation (e.g. "仅 英→中" so the headset only
 * translates the person across from them and ignores the wearer's own loud near-field Chinese speech),
 * returns true if [text] is clearly in the target/own language and should be filtered out.
 */
fun shouldFilterOwnVoiceForLockedDirection(
    text: String,
    foreignLang: ForeignLanguage,
    direction: TranslationDirection,
): Boolean {
    if (direction == TranslationDirection.AUTO) return false
    val clean = text.trim()
    if (clean.isEmpty()) return false

    var kana = 0
    var hangul = 0
    var hanzi = 0
    var latin = 0
    for (ch in clean) {
        val code = ch.code
        when {
            code in 0x3040..0x30FF || code in 0x31F0..0x31FF -> kana++
            code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F -> hangul++
            code in 0x4E00..0x9FFF -> hanzi++
            ch in 'a'..'z' || ch in 'A'..'Z' || code in 0x00C0..0x024F -> latin++
        }
    }

    return when (direction) {
        TranslationDirection.FOREIGN_TO_ZH -> {
            // Locked to Foreign -> Chinese: filter out wearer's own Chinese speech
            if (foreignLang == ForeignLanguage.JAPANESE) {
                kana == 0 && hangul == 0 && latin == 0 && hanzi >= 2 &&
                    clean.any { it in CHINESE_GRAMMAR_MARKERS }
            } else {
                hanzi >= 1 && kana == 0 && hangul == 0 && (latin == 0 || hanzi > latin)
            }
        }
        TranslationDirection.ZH_TO_FOREIGN -> {
            // Locked to Chinese -> Foreign: filter out pure foreign-language speech
            hanzi == 0 && (latin >= 3 || kana >= 2 || hangul >= 2)
        }
        TranslationDirection.AUTO -> false
    }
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
    ALEX_EN("外语发言", "EN", "ZH", "EN → 中文"),
    LIN_ZH("中文发言", "ZH", "EN", "中文 → EN"),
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
    val roleLabel: String = speaker.displayName,
    val directionLabel: String = speaker.directionTag,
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
    val foreignLanguage: ForeignLanguage = ForeignLanguage.ENGLISH,
    val translationDirection: TranslationDirection = TranslationDirection.AUTO,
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
    val isBubbleDismissed: Boolean = false,
    val pose: SpeakerSpatialPose = SpeakerSpatialPose(),
    val activeBubble: BubbleMessage? = null,
    val history: List<BubbleMessage> = emptyList(),
    val apiSettings: ApiSettings = ApiSettings(),
    val statusBanner: String = "点击底部「实时同传」开始收音 · 支持多语种与正反向切换",
) {
    /**
     * Never display a permanent uncloseable Welcome bubble on launch.
     * Show the floating 3D bubble only while listening or when a live utterance exists and hasn't been closed.
     */
    val shouldShowFloatingBubble: Boolean
        get() = !isBubbleDismissed && (isListeningMic || activeBubble != null)
}

object SpaceBubbleStore {
    private val _state = MutableStateFlow(SpaceBubbleUiState())
    val state: StateFlow<SpaceBubbleUiState> = _state.asStateFlow()

    private var nextMsgId = 1L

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
        _state.update { current ->
            val lang = current.apiSettings.foreignLanguage
            val dir = current.apiSettings.translationDirection
            val note = if (
                engine == TranslationEngine.OFFLINE_EDGE &&
                lang != ForeignLanguage.ENGLISH &&
                dir != TranslationDirection.ZH_TO_FOREIGN
            ) {
                "已切至离线端侧（内置语音库仅识中/英；识别${lang.zhName}语音建议用豆包或云端ASR）"
            } else {
                "已切换翻译引擎：${engine.label}"
            }
            current.copy(
                engine = engine,
                statusBanner = note,
            )
        }
    }

    fun selectForeignLanguage(language: ForeignLanguage) {
        _state.update { current ->
            val dir = current.apiSettings.translationDirection
            val updatedSettings = current.apiSettings.copy(foreignLanguage = language)
            val needsCloudAsrHint = language != ForeignLanguage.ENGLISH &&
                dir != TranslationDirection.ZH_TO_FOREIGN &&
                (current.engine == TranslationEngine.OFFLINE_EDGE ||
                    (current.engine == TranslationEngine.DEEPSEEK_CLOUD &&
                        current.apiSettings.deepSeekAsrSource == DeepSeekAsrSource.LOCAL_ZIPFORMER))
            val banner = if (needsCloudAsrHint) {
                "已选「${language.zhName}」· 识别${language.zhName}语音请切换豆包或开启云端流式 ASR"
            } else {
                "已切换语种：中 ↔ ${language.zhName}（${dir.chipLabel(language)}）"
            }
            current.copy(
                apiSettings = updatedSettings,
                statusBanner = banner,
            )
        }
    }

    fun selectTranslationDirection(direction: TranslationDirection) {
        _state.update { current ->
            val lang = current.apiSettings.foreignLanguage
            val updatedSettings = current.apiSettings.copy(translationDirection = direction)
            val previewSpeaker = when (direction) {
                TranslationDirection.ZH_TO_FOREIGN -> SpeakerId.LIN_ZH
                TranslationDirection.FOREIGN_TO_ZH -> SpeakerId.ALEX_EN
                TranslationDirection.AUTO -> current.activeSpeaker
            }
            val banner = when (direction) {
                TranslationDirection.FOREIGN_TO_ZH ->
                    "已锁定「仅 ${lang.zhName}→中文」· 自动忽略佩戴者自己的中文说话声"
                TranslationDirection.ZH_TO_FOREIGN ->
                    "已锁定「仅 中文→${lang.zhName}」· 自动忽略纯外语环境声"
                TranslationDirection.AUTO ->
                    "翻译方向已设为：${direction.chipLabel(lang)}"
            }
            current.copy(
                activeSpeaker = previewSpeaker,
                apiSettings = updatedSettings,
                statusBanner = banner,
            )
        }
    }

    fun dismissBubble() {
        _state.update {
            it.copy(
                isBubbleDismissed = true,
                statusBanner = "已关闭空间悬浮字幕气泡（新语音到来或重新开启同传时自动显示）",
            )
        }
    }

    fun restoreBubble() {
        _state.update {
            it.copy(
                isBubbleDismissed = false,
                statusBanner = "已恢复显示空间悬浮字幕气泡",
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
            val nextDir = if (next == SpeakerId.ALEX_EN) {
                TranslationDirection.FOREIGN_TO_ZH
            } else {
                TranslationDirection.ZH_TO_FOREIGN
            }
            it.copy(
                activeSpeaker = next,
                statusBanner = "当前方向：${nextDir.chipLabel(it.apiSettings.foreignLanguage)}",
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
                isBubbleDismissed = if (listening) false else it.isBubbleDismissed,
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
        roleLabel: String? = null,
        directionLabel: String? = null,
        unhideIfDismissed: Boolean = true,
    ): Long {
        val id = nextMsgId++
        val snap = _state.value
        val lang = snap.apiSettings.foreignLanguage
        val defaultRole = if (speaker == SpeakerId.ALEX_EN) "${lang.zhName}发言" else "中文发言"
        val defaultDir = if (speaker == SpeakerId.ALEX_EN) "${lang.badgeCode} → 中文" else "中文 → ${lang.badgeCode}"
        val msg = BubbleMessage(
            id = id,
            speaker = speaker,
            originalText = originalText,
            translatedText = translatedText,
            engineLabel = engineLabel,
            latencyMs = latencyMs,
            timestamp = currentClock(),
            isStreaming = isStreaming,
            roleLabel = roleLabel ?: defaultRole,
            directionLabel = directionLabel ?: defaultDir,
        )
        _state.update { current ->
            current.copy(
                activeSpeaker = speaker,
                activeBubble = msg,
                isBubbleDismissed = if (unhideIfDismissed) false else current.isBubbleDismissed,
                history = (listOf(msg) + current.history).take(30),
                statusBanner = "${msg.roleLabel}已翻译 · ${latencyMs}ms ($engineLabel)",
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
        roleLabel: String? = null,
        directionLabel: String? = null,
        unhideIfDismissed: Boolean = false,
    ) {
        _state.update { current ->
            val curActive = current.activeBubble
            val updatedActive = if (curActive != null && curActive.id == id) {
                curActive.copy(
                    speaker = speaker ?: curActive.speaker,
                    originalText = originalText ?: curActive.originalText,
                    translatedText = translatedText,
                    latencyMs = latencyMs,
                    engineLabel = engineLabel,
                    isStreaming = isStreaming,
                    roleLabel = roleLabel ?: curActive.roleLabel,
                    directionLabel = directionLabel ?: curActive.directionLabel,
                )
            } else {
                curActive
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
                        roleLabel = roleLabel ?: msg.roleLabel,
                        directionLabel = directionLabel ?: msg.directionLabel,
                    )
                } else {
                    msg
                }
            }
            current.copy(
                activeSpeaker = speaker ?: current.activeSpeaker,
                activeBubble = updatedActive,
                isBubbleDismissed = if (unhideIfDismissed) false else current.isBubbleDismissed,
                history = updatedHistory,
                statusBanner = if (isStreaming) "流式翻译中… (${latencyMs}ms)" else "翻译完成 · ${latencyMs}ms ($engineLabel)",
            )
        }
    }

    fun updateStatusBanner(text: String) {
        _state.update { it.copy(statusBanner = text) }
    }

    fun discardProvisionalBubble(id: Long, banner: String) {
        _state.update { current ->
            val remaining = current.history.filterNot { it.id == id }
            val nextActive = if (current.activeBubble?.id == id) {
                remaining.firstOrNull()
            } else {
                current.activeBubble
            }
            current.copy(
                activeBubble = nextActive,
                history = remaining,
                statusBanner = banner,
            )
        }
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
