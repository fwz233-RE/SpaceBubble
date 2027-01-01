package com.psp.spacebubble.state

import android.os.Build
import com.pico.spatial.core.math.Vector3
import com.psp.spacebubble.spatial.SpatialMlTrackerPhase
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
    HEADSET_WORLD_STANDBY("真机世界空间锚点"),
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
        AUTO -> "双向 中↔${lang.shortZh}"
        FOREIGN_TO_ZH -> "只译 ${lang.shortZh}→中"
        ZH_TO_FOREIGN -> "只译 中→${lang.shortZh}"
    }

    fun chipLabel(lang: ForeignLanguage): String = when (this) {
        AUTO -> "双向互译 (中↔${lang.shortZh})"
        FOREIGN_TO_ZH -> "只译对方 (${lang.shortZh}→中)"
        ZH_TO_FOREIGN -> "只译本方 (中→${lang.shortZh})"
    }

    fun next(): TranslationDirection {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        fun fromKey(key: String?): TranslationDirection =
            entries.firstOrNull { it.storageKey.equals(key?.trim(), ignoreCase = true) } ?: FOREIGN_TO_ZH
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
    val fb = fallbackLangCode.lowercase(Locale.US).ifBlank { "en" }
    return when {
        kana >= 1 -> "ja"
        hangul >= 1 -> "ko"
        fb == "ja" && hanzi in 1..8 && latin == 0 && !hasChineseSpecificMarker(text) -> "ja"
        hanzi >= 1 && latin == 0 -> "zh"
        hanzi >= 2 && hanzi >= latin / 2 -> "zh"
        latin >= 2 && hanzi == 0 -> {
            if (fb in setOf("en", "fr", "de", "es")) fb else "en"
        }
        else -> fb
    }
}

private const val CHINESE_GRAMMAR_AND_SIMPLIFIED_MARKERS =
    "的了是在我有你他她它这那不吗呢吧啊就都把被让给对说看听想很太请您谢咱啥咋们个没也还见现发开关闭动语译试测网络连头显镜设记选刚已从着过哦嗯哈谁哪怎什为因虽但而且并更别甭"

private const val SIMPLIFIED_ONLY_HANZI =
    "车东门问间买书长时电话认识产严业飞风气习乡亚亲亿仅众优伟传伤侧债倾儿兰兴养冈军农冲决况净凉减凤凭凯击划刘则创删剂剑剧劝办务劳势勋华协单卖卫历厉压厌厕厢厦厨县双变叠叹吃吓吵咖响唤唱"

private fun hasChineseSpecificMarker(text: String): Boolean =
    text.any { it in CHINESE_GRAMMAR_AND_SIMPLIFIED_MARKERS || it in SIMPLIFIED_ONLY_HANZI }

private val PLACEHOLDER_TRANSLATION_PREFIXES = listOf(
    "边说边识中",
    "翻译中",
    "实时同传中",
    "同声传译中",
    "等待 DeepSeek 译文",
    "正在收音识别",
    "云端流式识别中",
    "正在连接",
    "正在建立",
)

fun isPlaceholderTranslationText(text: String): Boolean {
    val clean = text.trim()
    if (clean.isEmpty()) return true
    return PLACEHOLDER_TRANSLATION_PREFIXES.any { clean.startsWith(it) }
}

fun isSkippedOwnVoiceToken(text: String): Boolean {
    val clean = text.trim()
    if (clean.isEmpty()) return false
    if ("[".startsWith(clean) || "[SKIP]".startsWith(clean, ignoreCase = true)) {
        return clean.startsWith("[", ignoreCase = true)
    }
    return clean.equals("[SKIP]", ignoreCase = true) ||
        (clean.startsWith("[SKIP]", ignoreCase = true) && clean.length <= 12)
}

/**
 * Prevents 1-2 letter early BPE/phoneme hallucinations (e.g. "He", "Oh", "Th" during the first
 * 150ms of a breath or Chinese syllable) from flashing a provisional live caption prematurely.
 */
fun hasEnoughSpeechForLivePreview(text: String): Boolean {
    val clean = text.trim()
    if (clean.isEmpty()) return false
    var cjkOrKana = 0
    var latin = 0
    for (ch in clean) {
        val code = ch.code
        when {
            code in 0x3040..0x30FF || code in 0x31F0..0x31FF ||
                code in 0xAC00..0xD7AF || code in 0x4E00..0x9FFF -> cjkOrKana++
            ch in 'a'..'z' || ch in 'A'..'Z' || code in 0x00C0..0x024F -> latin++
        }
    }
    return cjkOrKana >= 1 || latin >= 3
}

/**
 * When the user locks single-direction translation (default "只译 英→中" so the headset only
 * translates the person across from them and ignores the wearer's own loud near-field Chinese speech),
 * returns true if [text] is in the wearer's own/target language (including code-switched Chinese
 * mixed with English words like "测一下 DeepSeek" or "OK 好的") and must be filtered out.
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
            // Locked to Foreign -> Chinese: filter out wearer's own Chinese speech (including Chinese mixed with English terms)
            // while protecting pure-Kanji Japanese nouns/phrases (e.g. "東京大学", "会議室", "電話番号")
            if (foreignLang == ForeignLanguage.JAPANESE) {
                kana == 0 && hangul == 0 && hanzi >= 1 &&
                    (latin >= 1 || hanzi >= 9 || hasChineseSpecificMarker(clean))
            } else {
                // Non-Japanese foreign languages (EN/KO/FR/DE/ES) never contain Chinese Hanzi in genuine foreign speech
                hanzi >= 1 && kana == 0 && hangul == 0
            }
        }
        TranslationDirection.ZH_TO_FOREIGN -> {
            // Locked to Chinese -> Foreign: filter out pure foreign-language speech
            hanzi == 0 && (latin >= 2 || kana >= 1 || hangul >= 1)
        }
        TranslationDirection.AUTO -> false
    }
}

/**
 * Guards against end-to-end speech models (e.g. Doubao Seed-Realtime) occasionally ignoring `[SKIP]`
 * when the wearer speaks their own language and instead translating the wearer's speech into the
 * opposite (wrong) target language before `input_audio_transcription` arrives.
 */
fun isWrongTargetLanguageOutput(
    translatedText: String,
    foreignLang: ForeignLanguage,
    direction: TranslationDirection,
    isFinal: Boolean,
): Boolean {
    if (direction == TranslationDirection.AUTO) return false
    val clean = translatedText.trim()
    if (clean.isEmpty() || isPlaceholderTranslationText(clean) || isSkippedOwnVoiceToken(clean)) {
        return false
    }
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
            // Target output MUST be Simplified Chinese. Pure foreign script with zero Hanzi means the model
            // translated the wearer's Chinese speech into foreign text instead of emitting [SKIP].
            val minLatin = if (isFinal) 4 else 8
            hanzi == 0 && (latin >= minLatin || kana >= 2 || hangul >= 2)
        }
        TranslationDirection.ZH_TO_FOREIGN -> {
            if (foreignLang == ForeignLanguage.JAPANESE) {
                // Pure Simplified Chinese sentence with zero Kana and explicit Chinese grammar markers
                val minHanzi = if (isFinal) 3 else 5
                kana == 0 && latin == 0 && hanzi >= minHanzi &&
                    clean.count { it in CHINESE_GRAMMAR_AND_SIMPLIFIED_MARKERS } >= 2
            } else {
                // Target output MUST be EN/KO/FR/DE/ES, never pure Chinese Hanzi
                val minHanzi = if (isFinal) 2 else 4
                hanzi >= minHanzi && latin == 0 && hangul == 0 && kana == 0
            }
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
    val hasRealTranslation: Boolean = !isPlaceholderTranslationText(translatedText),
    val firstRealTranslationAtMs: Long = 0L,
    val shownOnBubbleAtMs: Long = 0L,
    val completedAtMs: Long = 0L,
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
    val translationDirection: TranslationDirection = TranslationDirection.FOREIGN_TO_ZH,
)

data class SpaceBubbleUiState(
    val isEmulator: Boolean = detectEmulator(),
    val trackingSource: TrackingSource = if (detectEmulator()) TrackingSource.EMULATOR_SIM else TrackingSource.HEADSET_WORLD_STANDBY,
    val trackerPhase: SpatialMlTrackerPhase = SpatialMlTrackerPhase.IDLE,
    val spatialMlExecutedFrames: Long = 0L,
    val spatialMlPipelineReady: Boolean = false,
    val spatialMlStatusNote: String = "等待检测管线包",
    val cameraPermissionGranted: Boolean = false,
    val spatialDataPermissionGranted: Boolean = false,
    val liveFaceLocked: Boolean = false,
    val liveFaceConfidence: Float = 0f,
    val permissionRetryNonce: Int = 0,
    val worldAnchorResetNonce: Int = 0,
    val facePinReacquireNonce: Int = 0,
    val micToggleRequestNonce: Int = 0,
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
    val liveNextOriginal: String = "",
    val history: List<BubbleMessage> = emptyList(),
    val apiSettings: ApiSettings = ApiSettings(),
    val statusBanner: String = "默认只译对方外语→中文（自动忽略本方说话）· 点击底部「实时同传」开麦",
) {
    /**
     * Never display a permanent uncloseable Welcome bubble on launch.
     * Show the floating 3D bubble only while listening or when a live utterance exists and hasn't been closed.
     */
    val shouldShowFloatingBubble: Boolean
        get() = !isBubbleDismissed && (isListeningMic || activeBubble != null)
}

object SpaceBubbleStore {
    const val MIN_READABLE_HOLD_MS = 1_450L
    const val QUEUED_READABLE_HOLD_MS = 1_150L
    const val POST_STREAM_READABLE_HOLD_MS = 1_000L
    const val POST_STREAM_BACKLOG_HOLD_MS = 800L
    private const val MAX_ACTIVE_STREAM_PIN_MS = 3_200L

    internal var clockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    private val _state = MutableStateFlow(SpaceBubbleUiState())
    val state: StateFlow<SpaceBubbleUiState> = _state.asStateFlow()

    private var nextMsgId = 1L

    fun requestWorldAnchorReset() {
        _state.update {
            it.copy(
                worldAnchorResetNonce = it.worldAnchorResetNonce + 1,
                isBubbleDismissed = false,
                statusBanner = "已将空间字幕锚点与控制栏重置到当前正前方世界坐标",
            )
        }
    }

    fun requestFacePinReacquire() {
        _state.update {
            it.copy(
                facePinReacquireNonce = it.facePinReacquireNonce + 1,
                isBubbleDismissed = false,
                statusBanner = "已解除旧空间锚点，请看向说话人重新落锁",
            )
        }
    }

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
        trackerPhase: SpatialMlTrackerPhase = _state.value.trackerPhase,
        executedFrames: Long = _state.value.spatialMlExecutedFrames,
    ) {
        _state.update {
            it.copy(
                cameraPermissionGranted = cameraGranted,
                spatialDataPermissionGranted = spatialDataGranted,
                trackingSource = trackingSource,
                trackerPhase = trackerPhase,
                spatialMlExecutedFrames = executedFrames,
                liveFaceLocked = liveFaceLocked,
                liveFaceConfidence = confidence,
                spatialMlStatusNote = note,
            )
        }
    }

    fun requestTrackerRetry() {
        _state.update { it.copy(permissionRetryNonce = it.permissionRetryNonce + 1) }
    }

    fun requestMicToggle() {
        _state.update { it.copy(micToggleRequestNonce = it.micToggleRequestNonce + 1) }
    }

    /**
     * Purges any orphaned placeholder-only cards ("翻译中…" / "边说边识中…" / "实时同传中…") whose IDs
     * are in [orphanIds] so switching engines or handling a socket drop never leaves dead cards in history.
     */
    fun discardOrphanedPlaceholders(orphanIds: Collection<Long>) {
        if (orphanIds.isEmpty()) return
        val idSet = orphanIds.toSet()
        _state.update { current ->
            val remaining = current.history.filterNot { it.id in idSet && !it.hasRealTranslation }
            val activeStillValid = current.activeBubble?.let { act ->
                act.id !in idSet || act.hasRealTranslation
            } ?: true
            val nextActive = if (activeStillValid) {
                current.activeBubble
            } else {
                remaining.firstOrNull { it.hasRealTranslation } ?: remaining.firstOrNull()
            }
            current.copy(
                activeBubble = nextActive,
                liveNextOriginal = "",
                history = remaining,
            )
        }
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

    private fun isActivelyTranslatingPlaceholder(msg: BubbleMessage): Boolean =
        msg.isStreaming && msg.translatedText.trim().startsWith("翻译中")

    fun setListeningMic(listening: Boolean, banner: String? = null) {
        _state.update { current ->
            if (listening) {
                current.copy(
                    isListeningMic = true,
                    isBubbleDismissed = false,
                    statusBanner = banner ?: current.statusBanner,
                )
            } else {
                // Clean up uncommitted ASR-only placeholders ("实时同传中…" / "边说边识中…") while preserving
                // any final sentence already dispatched to NMT ("翻译中…") right before tapping Stop!
                val cleanHistory = current.history.filter {
                    it.hasRealTranslation || isActivelyTranslatingPlaceholder(it)
                }
                val cleanActive = when {
                    current.activeBubble?.let {
                        it.hasRealTranslation || isActivelyTranslatingPlaceholder(it)
                    } == true -> current.activeBubble
                    else -> cleanHistory.firstOrNull { it.hasRealTranslation } ?: cleanHistory.firstOrNull()
                }
                current.copy(
                    isListeningMic = false,
                    activeBubble = cleanActive,
                    liveNextOriginal = "",
                    history = cleanHistory,
                    statusBanner = banner ?: current.statusBanner,
                )
            }
        }
    }

    fun updatePose(pose: SpeakerSpatialPose) {
        _state.update { it.copy(pose = pose) }
    }

    fun updateApiSettings(transform: (ApiSettings) -> ApiSettings) {
        _state.update { it.copy(apiSettings = transform(it.apiSettings)) }
    }

    /**
     * Merges asynchronously fetched contest trial API keys without overwriting any language,
     * direction, ASR source, or offline tier the user may have changed while HTTP was in flight.
     */
    fun mergeTrialKeysPreservingUserChoices(fetched: ApiSettings): ApiSettings {
        var merged = fetched
        _state.update { current ->
            val cur = current.apiSettings
            merged = cur.copy(
                deepSeekApiKey = fetched.deepSeekApiKey.ifEmpty { cur.deepSeekApiKey },
                deepSeekModel = fetched.deepSeekModel.ifEmpty { cur.deepSeekModel },
                doubaoApiKey = fetched.doubaoApiKey.ifEmpty { cur.doubaoApiKey },
                doubaoModel = fetched.doubaoModel.ifEmpty { cur.doubaoModel },
            )
            current.copy(apiSettings = merged)
        }
        return merged
    }

    private fun remainingHoldMs(
        active: BubbleMessage?,
        nowMs: Long,
        hasBacklog: Boolean = false,
    ): Long {
        if (active == null || !active.hasRealTranslation) return 0L
        val shownAnchor = when {
            active.shownOnBubbleAtMs > 0L -> active.shownOnBubbleAtMs
            active.firstRealTranslationAtMs > 0L -> active.firstRealTranslationAtMs
            active.completedAtMs > 0L -> active.completedAtMs
            else -> return 0L
        }
        val targetHoldMs = if (hasBacklog) QUEUED_READABLE_HOLD_MS else MIN_READABLE_HOLD_MS
        val postStreamHoldMs = if (hasBacklog) POST_STREAM_BACKLOG_HOLD_MS else POST_STREAM_READABLE_HOLD_MS
        val shownElapsed = (nowMs - shownAnchor).coerceAtLeast(0L)
        val remainFromShown = (targetHoldMs - shownElapsed).coerceAtLeast(0L)

        // Never yank an actively streaming long sentence off screen mid-sentence, and guarantee at least
        // postStreamHoldMs of reading time AFTER its final streamed token finishes landing!
        if (active.isStreaming && shownElapsed < MAX_ACTIVE_STREAM_PIN_MS) {
            return maxOf(remainFromShown, postStreamHoldMs)
        }
        val doneAnchor = maxOf(shownAnchor, active.completedAtMs)
        val remainFromDone = (postStreamHoldMs - (nowMs - doneAnchor).coerceAtLeast(0L)).coerceAtLeast(0L)
        return maxOf(remainFromShown, remainFromDone)
    }

    fun remainingHoldMsForPending(): Long {
        val current = _state.value
        val curActive = current.activeBubble ?: return 0L
        val pendingCount = current.history.count { it.hasRealTranslation && it.id > curActive.id }
        if (pendingCount == 0) return 0L
        return remainingHoldMs(curActive, clockMs(), hasBacklog = pendingCount >= 2)
    }

    fun promotePendingBubbleIfReady(): Boolean {
        var promoted = false
        _state.update { current ->
            val now = clockMs()
            val curActive = current.activeBubble
            val pendingReal = current.history.filter {
                it.hasRealTranslation && (curActive == null || it.id > curActive.id)
            }
            if (pendingReal.isEmpty()) {
                return@update current
            }
            if (remainingHoldMs(curActive, now, hasBacklog = pendingReal.size >= 2) > 0L) {
                return@update current
            }
            // Promote in strict FIFO order (oldest pending sentence first) and stamp shownOnBubbleAtMs = now
            // so every queued sentence gets its full on-screen reading window and zero sentences are skipped!
            val nextToShow = pendingReal.last()
            val stampedNext = if (nextToShow.shownOnBubbleAtMs > 0L) {
                nextToShow
            } else {
                nextToShow.copy(shownOnBubbleAtMs = now)
            }
            val updatedHistory = current.history.map {
                if (it.id == stampedNext.id) stampedNext else it
            }
            val newerItem = updatedHistory.firstOrNull { it.id > stampedNext.id }
            val previewStrip = when {
                newerItem == null -> ""
                newerItem.hasRealTranslation -> "${newerItem.originalText} → ${newerItem.translatedText}"
                else -> newerItem.originalText
            }
            promoted = true
            current.copy(
                activeSpeaker = stampedNext.speaker,
                activeBubble = stampedNext,
                liveNextOriginal = previewStrip,
                history = updatedHistory,
            )
        }
        return promoted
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
        if (isSkippedOwnVoiceToken(translatedText)) {
            updateStatusBanner("已忽略本方说话声")
            return -1L
        }
        val id = nextMsgId++
        val now = clockMs()
        val snap = _state.value
        val lang = snap.apiSettings.foreignLanguage
        val defaultRole = if (speaker == SpeakerId.ALEX_EN) "${lang.zhName}发言" else "中文发言"
        val defaultDir = if (speaker == SpeakerId.ALEX_EN) "${lang.badgeCode} → 中文" else "中文 → ${lang.badgeCode}"
        val real = !isPlaceholderTranslationText(translatedText)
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
            hasRealTranslation = real,
            firstRealTranslationAtMs = if (real) now else 0L,
            shownOnBubbleAtMs = 0L,
            completedAtMs = if (real && !isStreaming) now else 0L,
        )
        _state.update { current ->
            val curActive = current.activeBubble
            val pendingBeforePush = current.history.count {
                it.hasRealTranslation && (curActive == null || it.id > curActive.id)
            }
            val hasBacklog = (pendingBeforePush + if (real) 1 else 0) >= 2
            // Never let an ASR-only / placeholder turn ("边说边识中…") or sub-1.45s burst wipe out a pinned real translation!
            val keepCurrentPinned = curActive != null &&
                curActive.hasRealTranslation &&
                (!real || remainingHoldMs(curActive, now, hasBacklog = hasBacklog) > 0L)

            if (keepCurrentPinned) {
                val updatedHistory = (listOf(msg) + current.history).take(30)
                val previewStrip = if (real) {
                    "${msg.originalText} → ${msg.translatedText}"
                } else {
                    msg.originalText
                }
                current.copy(
                    isBubbleDismissed = if (unhideIfDismissed) false else current.isBubbleDismissed,
                    liveNextOriginal = previewStrip,
                    history = updatedHistory,
                    statusBanner = if (real) "${msg.roleLabel}已翻译 · ${latencyMs}ms ($engineLabel)" else "正在听译下一句…",
                )
            } else {
                val baseHistory = (listOf(msg) + current.history).take(30)
                // If earlier completed sentences were already waiting behind curActive, show the oldest pending one first!
                val candidate = if (real) {
                    baseHistory.lastOrNull {
                        it.hasRealTranslation && (curActive == null || it.id > curActive.id)
                    } ?: msg
                } else {
                    msg
                }
                val stampedActive = if (candidate.hasRealTranslation && candidate.shownOnBubbleAtMs == 0L) {
                    candidate.copy(shownOnBubbleAtMs = now)
                } else {
                    candidate
                }
                val updatedHistory = baseHistory.map {
                    if (it.id == stampedActive.id) stampedActive else it
                }
                val newerItem = updatedHistory.firstOrNull { it.id > stampedActive.id }
                val previewStrip = when {
                    newerItem == null -> ""
                    newerItem.hasRealTranslation -> "${newerItem.originalText} → ${newerItem.translatedText}"
                    else -> newerItem.originalText
                }
                current.copy(
                    activeSpeaker = stampedActive.speaker,
                    activeBubble = stampedActive,
                    liveNextOriginal = previewStrip,
                    isBubbleDismissed = if (unhideIfDismissed) false else current.isBubbleDismissed,
                    history = updatedHistory,
                    statusBanner = "${msg.roleLabel}已翻译 · ${latencyMs}ms ($engineLabel)",
                )
            }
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
        if (id <= 0L) return
        if (isSkippedOwnVoiceToken(translatedText)) {
            if (!isStreaming || translatedText.trim().length >= 5) {
                discardProvisionalBubble(id, "已自动过滤本方语种声音")
            }
            return
        }
        val now = clockMs()
        val nowReal = !isPlaceholderTranslationText(translatedText)
        _state.update { current ->
            val curActive = current.activeBubble
            val baseHistory = current.history.map { msg ->
                if (msg.id == id) {
                    val hasReal = msg.hasRealTranslation || nowReal
                    val finalTranslation = if (nowReal) {
                        translatedText
                    } else if (msg.hasRealTranslation) {
                        msg.translatedText
                    } else {
                        translatedText
                    }
                    val onBubbleNow = curActive != null && curActive.id == id
                    msg.copy(
                        speaker = speaker ?: msg.speaker,
                        originalText = originalText ?: msg.originalText,
                        translatedText = finalTranslation,
                        latencyMs = latencyMs,
                        engineLabel = engineLabel,
                        isStreaming = isStreaming,
                        roleLabel = roleLabel ?: msg.roleLabel,
                        directionLabel = directionLabel ?: msg.directionLabel,
                        hasRealTranslation = hasReal,
                        firstRealTranslationAtMs = when {
                            msg.firstRealTranslationAtMs > 0L -> msg.firstRealTranslationAtMs
                            nowReal -> now
                            else -> 0L
                        },
                        shownOnBubbleAtMs = when {
                            msg.shownOnBubbleAtMs > 0L -> msg.shownOnBubbleAtMs
                            onBubbleNow && hasReal -> now
                            else -> 0L
                        },
                        completedAtMs = when {
                            msg.completedAtMs > 0L -> msg.completedAtMs
                            !isStreaming && hasReal -> now
                            else -> 0L
                        },
                    )
                } else {
                    msg
                }
            }

            val targetMsg = baseHistory.firstOrNull { it.id == id } ?: return@update current

            when {
                curActive != null && curActive.id == id -> {
                    current.copy(
                        activeSpeaker = targetMsg.speaker,
                        activeBubble = targetMsg,
                        isBubbleDismissed = if (unhideIfDismissed) false else current.isBubbleDismissed,
                        history = baseHistory,
                        statusBanner = if (isStreaming) "流式翻译中… (${latencyMs}ms)" else "翻译完成 · ${latencyMs}ms ($engineLabel)",
                    )
                }

                curActive == null || id > curActive.id -> {
                    val pendingReal = baseHistory.filter {
                        it.hasRealTranslation && (curActive == null || it.id > curActive.id)
                    }
                    val keepPinned = curActive != null &&
                        curActive.hasRealTranslation &&
                        (!targetMsg.hasRealTranslation ||
                            remainingHoldMs(curActive, now, hasBacklog = pendingReal.size >= 2) > 0L)

                    if (keepPinned) {
                        val strip = if (targetMsg.hasRealTranslation) {
                            "${targetMsg.originalText} → ${targetMsg.translatedText}"
                        } else {
                            targetMsg.originalText
                        }
                        current.copy(
                            liveNextOriginal = strip,
                            isBubbleDismissed = if (unhideIfDismissed) false else current.isBubbleDismissed,
                            history = baseHistory,
                            statusBanner = if (isStreaming) "正在同传下一句… (${latencyMs}ms)" else "新译文已就绪 · ${latencyMs}ms",
                        )
                    } else {
                        val candidate = pendingReal.lastOrNull() ?: targetMsg
                        val stampedActive = if (candidate.hasRealTranslation && candidate.shownOnBubbleAtMs == 0L) {
                            candidate.copy(shownOnBubbleAtMs = now)
                        } else {
                            candidate
                        }
                        val updatedHistory = baseHistory.map {
                            if (it.id == stampedActive.id) stampedActive else it
                        }
                        val newerItem = updatedHistory.firstOrNull { it.id > stampedActive.id }
                        val previewStrip = when {
                            newerItem == null -> ""
                            newerItem.hasRealTranslation -> "${newerItem.originalText} → ${newerItem.translatedText}"
                            else -> newerItem.originalText
                        }
                        current.copy(
                            activeSpeaker = stampedActive.speaker,
                            activeBubble = stampedActive,
                            liveNextOriginal = previewStrip,
                            isBubbleDismissed = if (unhideIfDismissed) false else current.isBubbleDismissed,
                            history = updatedHistory,
                            statusBanner = if (isStreaming) "流式翻译中… (${latencyMs}ms)" else "翻译完成 · ${latencyMs}ms ($engineLabel)",
                        )
                    }
                }

                else -> {
                    current.copy(
                        history = baseHistory,
                    )
                }
            }
        }
    }

    fun updateStatusBanner(text: String) {
        _state.update { it.copy(statusBanner = text) }
    }

    fun discardProvisionalBubble(id: Long, banner: String) {
        _state.update { current ->
            val remaining = current.history.filterNot { it.id == id }
            val wasActive = current.activeBubble?.id == id
            val nextActive = if (wasActive) {
                remaining.firstOrNull { it.hasRealTranslation } ?: remaining.firstOrNull()
            } else {
                current.activeBubble
            }
            val newerPre = remaining.firstOrNull {
                !it.hasRealTranslation && (nextActive == null || it.id > nextActive.id)
            }
            current.copy(
                activeBubble = nextActive,
                liveNextOriginal = newerPre?.originalText.orEmpty(),
                history = remaining,
                statusBanner = banner,
            )
        }
    }

    fun clearHistoryOnly() {
        _state.update {
            it.copy(
                history = emptyList(),
                activeBubble = null,
                liveNextOriginal = "",
            )
        }
    }

    internal fun resetForTests() {
        nextMsgId = 1L
        clockMs = { System.nanoTime() / 1_000_000L }
        _state.value = SpaceBubbleUiState()
    }
}

fun detectEmulator(): Boolean {
    val fp = Build.FINGERPRINT.orEmpty().lowercase(Locale.US)
    val model = Build.MODEL.orEmpty().lowercase(Locale.US)
    val product = Build.PRODUCT.orEmpty().lowercase(Locale.US)
    val hardware = Build.HARDWARE.orEmpty().lowercase(Locale.US)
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
