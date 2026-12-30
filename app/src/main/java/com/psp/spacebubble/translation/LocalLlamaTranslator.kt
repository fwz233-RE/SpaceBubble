package com.psp.spacebubble.translation

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.psp.spacebubble.state.ForeignLanguage
import com.psp.spacebubble.state.OfflineNmtTier
import com.psp.spacebubble.state.SpaceBubbleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ladenthin.llama.LlamaModel
import net.ladenthin.llama.args.ReasoningFormat
import net.ladenthin.llama.parameters.InferenceParameters
import net.ladenthin.llama.parameters.ModelParameters
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * On-device offline neural machine translation engine powered by `llama.cpp` (`net.ladenthin:llama-android`).
 *
 * Supports dual-tier GGUF models stored in app-private external storage (`files/models/nmt/`)
 * so the APK stays store-compliant and GitHub-friendly while delivering 100% offline free-sentence
 * EN <-> ZH neural translation:
 *  - Tier 1 (`FAST_0_5B`): `Qwen2.5-0.5B-Instruct Q4_K_M` (~469MB, ultra-fast on both emulator & XR2)
 *  - Tier 2 (`BILIBILI_INDEX_2B`): Bilibili `Index-Translate-2B Q4_K_M` (~1.25GB, flagship colloquial EN<->ZH)
 */
object LocalLlamaTranslator {
    private const val TAG = "SpaceBubbleLlama"
    private const val MIN_GENERIC_GGUF_BYTES = 32_000_000L
    private const val MAX_LOCAL_DECODE_MS = 8_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineMutex = Mutex()

    @Volatile
    private var appContextRef: Context? = null

    private var loadedModel: LlamaModel? = null
    private var loadedFilePath: String = ""
    private var loadedTierLabel: String = ""

    @Volatile
    private var downloadJob: Job? = null

    @Volatile
    private var activeHttpCall: Call? = null

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        refreshInstalledStatus(appCtx)
    }

    fun nmtDir(context: Context): File =
        File(context.getExternalFilesDir(null), "models/nmt")

    fun modelFile(context: Context, tier: OfflineNmtTier): File =
        File(nmtDir(context), tier.fileName)

    fun isValidGgufFile(file: File, minBytes: Long = MIN_GENERIC_GGUF_BYTES): Boolean {
        if (!file.exists() || !file.isFile || file.length() < minBytes) return false
        return try {
            val header = ByteArray(4)
            val read = FileInputStream(file).use { it.read(header) }
            read == 4 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() &&
                header[3] == 'F'.code.toByte()
        } catch (_: Exception) {
            false
        }
    }

    fun scanInstalledTiers(context: Context): Set<OfflineNmtTier> {
        val dir = nmtDir(context)
        if (!dir.exists()) return emptySet()
        val out = mutableSetOf<OfflineNmtTier>()
        for (tier in OfflineNmtTier.entries) {
            val exact = File(dir, tier.fileName)
            if (isValidGgufFile(exact, tier.minValidBytes)) {
                out.add(tier)
                continue
            }
            // Also match custom quantization variants (e.g., Index-Translate-2B.IQ4_XS.gguf) pushed via adb
            if (tier == OfflineNmtTier.BILIBILI_INDEX_2B) {
                val variant = dir.listFiles()?.firstOrNull {
                    it.name.startsWith("Index-Translate-2B", ignoreCase = true) &&
                        it.name.endsWith(".gguf", ignoreCase = true) &&
                        isValidGgufFile(it, 600_000_000L)
                }
                if (variant != null) out.add(tier)
            } else if (tier == OfflineNmtTier.FAST_0_5B) {
                val variant = dir.listFiles()?.firstOrNull {
                    it.name.contains("0.5b", ignoreCase = true) &&
                        it.name.endsWith(".gguf", ignoreCase = true) &&
                        isValidGgufFile(it, 200_000_000L)
                }
                if (variant != null) out.add(tier)
            }
        }
        return out
    }

    fun resolveBestInstalledModel(context: Context, preferred: OfflineNmtTier): Pair<File, OfflineNmtTier>? {
        val dir = nmtDir(context)
        if (!dir.exists()) return null

        fun findForTier(tier: OfflineNmtTier): File? {
            val exact = File(dir, tier.fileName)
            if (isValidGgufFile(exact, tier.minValidBytes)) return exact
            val files = dir.listFiles().orEmpty()
            return when (tier) {
                OfflineNmtTier.BILIBILI_INDEX_2B -> files.firstOrNull {
                    it.name.startsWith("Index-Translate-2B", ignoreCase = true) &&
                        it.name.endsWith(".gguf", ignoreCase = true) &&
                        isValidGgufFile(it, 600_000_000L)
                }
                OfflineNmtTier.FAST_0_5B -> files.firstOrNull {
                    it.name.contains("0.5b", ignoreCase = true) &&
                        it.name.endsWith(".gguf", ignoreCase = true) &&
                        isValidGgufFile(it, 200_000_000L)
                }
            }
        }

        findForTier(preferred)?.let { return it to preferred }
        val other = OfflineNmtTier.entries.firstOrNull { it != preferred }
        if (other != null) {
            findForTier(other)?.let { return it to other }
        }
        return null
    }

    fun hasAnyInstalledModel(): Boolean {
        val ctx = appContextRef ?: return false
        return scanInstalledTiers(ctx).isNotEmpty()
    }

    fun refreshInstalledStatus(context: Context): Set<OfflineNmtTier> {
        val installed = scanInstalledTiers(context)
        val selected = SpaceBubbleStore.state.value.apiSettings.offlineNmtTier
        val note = when {
            selected in installed -> "${selected.shortLabel} 已就绪（llama.cpp 离线自由句直译）"
            installed.isNotEmpty() -> {
                val fallback = installed.first()
                "${selected.shortLabel} 未下载，自动使用已安装的 ${fallback.shortLabel}"
            }
            else -> "未下载端侧 GGUF（点下方魔搭直链一键下载）"
        }
        SpaceBubbleStore.updateOfflineNmtStatus(
            installed = installed,
            downloadingTier = null,
            downloadPercent = 0,
            note = note,
        )
        return installed
    }

    /**
     * Pre-loads the selected GGUF model into `llama.cpp` native memory on a background thread
     * so the first offline utterance has zero model-load wait.
     */
    fun prewarmAsync(context: Context, preferred: OfflineNmtTier) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        scope.launch {
            val resolved = resolveBestInstalledModel(appCtx, preferred) ?: return@launch
            engineMutex.withLock {
                ensureModelLoadedLocked(resolved.first, resolved.second)
            }
        }
    }

    /**
     * Downloads the selected GGUF tier from ModelScope domestic CDN with live progress updates
     * and atomic `.part` -> `.gguf` GGUF header validation.
     */
    fun startDownload(context: Context, tier: OfflineNmtTier) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        if (downloadJob?.isActive == true) {
            cancelDownload(appCtx)
        }
        downloadJob = scope.launch {
            val dir = nmtDir(appCtx).apply { mkdirs() }
            val destFile = File(dir, tier.fileName)
            val partFile = File(dir, "${tier.fileName}.part")

            SpaceBubbleStore.updateOfflineNmtStatus(
                installed = scanInstalledTiers(appCtx),
                downloadingTier = tier,
                downloadPercent = 0,
                note = "正在连接魔搭国内源下载 ${tier.shortLabel} (${tier.sizeLabel})…",
            )
            SpaceBubbleStore.updateStatusBanner("开始下载端侧离线翻译模型：${tier.titleLabel}")

            try {
                val req = Request.Builder()
                    .url(tier.modelScopeUrl)
                    .header("User-Agent", "SpaceBubble-PICO-Spatial/1.0")
                    .build()
                val call = downloadClient.newCall(req)
                activeHttpCall = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty response body")
                    val totalBytes = body.contentLength().takeIf { it > 0L } ?: tier.minValidBytes
                    var downloaded = 0L
                    var lastReportedPct = -1

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (isActive) {
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    val mbDone = downloaded / (1024 * 1024)
                                    val mbTotal = totalBytes / (1024 * 1024)
                                    SpaceBubbleStore.updateOfflineNmtStatus(
                                        installed = scanInstalledTiers(appCtx),
                                        downloadingTier = tier,
                                        downloadPercent = pct,
                                        note = "下载 ${tier.shortLabel} 中：$pct% (${mbDone}/${mbTotal}MB)",
                                    )
                                }
                            }
                            output.fd.sync()
                        }
                    }
                }

                if (!isValidGgufFile(partFile, tier.minValidBytes)) {
                    partFile.delete()
                    throw IllegalStateException("GGUF 文件校验未通过")
                }
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }

                val installed = scanInstalledTiers(appCtx)
                SpaceBubbleStore.selectOfflineNmtTier(tier)
                SpaceBubbleStore.updateOfflineNmtStatus(
                    installed = installed,
                    downloadingTier = null,
                    downloadPercent = 100,
                    note = "${tier.shortLabel} 下载完成，正在加载 llama.cpp 引擎…",
                )
                Log.i(TAG, "Downloaded ${tier.fileName} (${destFile.length() / (1024 * 1024)} MB), prewarming...")
                engineMutex.withLock {
                    ensureModelLoadedLocked(destFile, tier)
                }
                SpaceBubbleStore.updateOfflineNmtStatus(
                    installed = scanInstalledTiers(appCtx),
                    downloadingTier = null,
                    downloadPercent = 100,
                    note = "${tier.shortLabel} 已就绪（llama.cpp 离线自由句直译）",
                )
                SpaceBubbleStore.updateStatusBanner("端侧离线大模型 ${tier.shortLabel} 已加载就绪！")
            } catch (ce: CancellationException) {
                partFile.delete()
                refreshInstalledStatus(appCtx)
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Model download aborted/failed (${tier.fileName}): ${e.message}")
                partFile.delete()
                val installed = scanInstalledTiers(appCtx)
                SpaceBubbleStore.updateOfflineNmtStatus(
                    installed = installed,
                    downloadingTier = null,
                    downloadPercent = 0,
                    note = "下载已停止或失败 (${e.message?.take(36) ?: e.javaClass.simpleName})",
                )
            } finally {
                activeHttpCall = null
            }
        }
    }

    fun cancelDownload(context: Context) {
        try {
            activeHttpCall?.cancel()
        } catch (_: Exception) {
        }
        activeHttpCall = null
        downloadJob?.cancel()
        downloadJob = null
        refreshInstalledStatus(context.applicationContext)
    }

    /**
     * Runs token-by-token streaming EN <-> ZH neural translation on-device via `llama.cpp`.
     * Returns null if no GGUF model is installed or if native inference fails (allowing clean fallback).
     */
    suspend fun translateStreaming(
        text: String,
        translateToZh: Boolean,
        foreignLang: ForeignLanguage,
        preferredTier: OfflineNmtTier,
        onStreamDelta: (partialText: String, elapsedMs: Long) -> Unit,
    ): TranslationOutcome? = withContext(Dispatchers.IO) {
        val ctx = appContextRef ?: return@withContext null
        val (ggufFile, activeTier) = resolveBestInstalledModel(ctx, preferredTier) ?: return@withContext null

        engineMutex.withLock {
            val model = ensureModelLoadedLocked(ggufFile, activeTier) ?: return@withContext null
            val t0 = SystemClock.elapsedRealtime()
            var ttft = -1L
            val rawBuilder = StringBuilder()

            try {
                val prompt = buildTranslationPrompt(
                    cleanText = text.trim(),
                    translateToZh = translateToZh,
                    foreignLang = foreignLang,
                    isIndexTranslate2B = (activeTier == OfflineNmtTier.BILIBILI_INDEX_2B ||
                        ggufFile.name.contains("Index-Translate", ignoreCase = true)),
                )
                val maxTokens = (text.trim().length * 2 + 28).coerceIn(36, 160)
                val inferParams = InferenceParameters(prompt)
                    .withTemperature(0.0f)
                    .withTopK(1)
                    .withNPredict(maxTokens)
                    .withCachePrompt(true)
                    .withStopStrings("<|im_end|>", "<|endoftext|>", "<|im_start|>", "\n\n")

                model.generate(inferParams).use { iterable ->
                    for (chunk in iterable) {
                        val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                        val piece = chunk.text ?: continue
                        if (piece.isNotEmpty()) {
                            rawBuilder.append(piece)
                            val cleaned = sanitizeModelOutput(rawBuilder.toString())
                            if (cleaned.isNotEmpty()) {
                                if (ttft < 0L) ttft = elapsed
                                onStreamDelta(cleaned, ttft)
                            }
                        }
                        val genElapsedAfterFirstToken = if (ttft > 0L) (elapsed - ttft) else 0L
                        if (genElapsedAfterFirstToken >= MAX_LOCAL_DECODE_MS) {
                            Log.w(TAG, "LocalLlama reached ${genElapsedAfterFirstToken}ms post-TTFT decode budget; concluding stream cleanly")
                            break
                        }
                    }
                }

                val total = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                val finalOut = sanitizeModelOutput(rawBuilder.toString())
                if (finalOut.isEmpty()) return@withContext null
                if (translateToZh) {
                    val hanziCount = finalOut.count { it.code in 0x4E00..0x9FFF }
                    val latinCount = finalOut.count { it in 'a'..'z' || it in 'A'..'Z' }
                    if (hanziCount == 0 && latinCount >= 3) {
                        Log.w(TAG, "LocalLlama echoed non-Chinese output for toZh=true (\"$finalOut\"); delegating to smart fallback")
                        return@withContext null
                    }
                }

                val effectiveTtft = if (ttft > 0L) ttft else total
                Log.i(
                    TAG,
                    "LocalLlama (${activeTier.shortLabel}) toZh=$translateToZh lang=${foreignLang.code} translated in ttft=${effectiveTtft}ms " +
                        "total=${total}ms: \"$text\" -> \"$finalOut\""
                )
                TranslationOutcome(
                    translatedText = finalOut,
                    ttftMs = effectiveTtft,
                    totalLatencyMs = total,
                    engineUsedLabel = "端侧 ${activeTier.shortLabel} · TTFT ${effectiveTtft}ms",
                )
            } catch (e: Exception) {
                Log.e(TAG, "LocalLlama inference error (${ggufFile.name}): ${e.message}", e)
                null
            }
        }
    }

    fun release() {
        scope.launch {
            engineMutex.withLock {
                closeLoadedModelLocked()
            }
        }
    }

    private fun ensureModelLoadedLocked(file: File, tier: OfflineNmtTier): LlamaModel? {
        val targetPath = file.absolutePath
        if (loadedModel != null && loadedFilePath == targetPath) {
            return loadedModel
        }
        closeLoadedModelLocked()
        return try {
            val t0 = SystemClock.elapsedRealtime()
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            val params = ModelParameters()
                .setModel(targetPath)
                .setThreads(threads)
                .setThreadsBatch(threads)
                .setCtxSize(1024)
                .setBatchSize(256)
                .setUbatchSize(256)
                .setPredict(220)
                .setTemp(0.0f)
                .skipWarmup()
                .disableLog()
                .setReasoningFormat(ReasoningFormat.NONE)
                .setReasoningBudget(0)
            val instance = LlamaModel(params)
            val loadMs = SystemClock.elapsedRealtime() - t0
            loadedModel = instance
            loadedFilePath = targetPath
            loadedTierLabel = tier.shortLabel
            Log.i(TAG, "Loaded llama.cpp GGUF ${file.name} (${tier.shortLabel}) in ${loadMs}ms (threads=$threads)")
            instance
        } catch (e: Exception) {
            Log.e(TAG, "Failed loading GGUF ${file.absolutePath}: ${e.message}", e)
            loadedModel = null
            loadedFilePath = ""
            null
        }
    }

    private fun closeLoadedModelLocked() {
        val prev = loadedModel
        loadedModel = null
        loadedFilePath = ""
        loadedTierLabel = ""
        if (prev != null) {
            try {
                prev.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Formats exact native ChatML prompts:
     * - Bilibili `Index-Translate-2B` (Qwen3.5): official prompt template with pre-closed `<think>`
     *   block (`enable_thinking: false`) for zero thinking-token overhead.
     * - `Qwen2.5-0.5B-Instruct`: crisp simultaneous-interpreter ChatML template.
     */
    private fun buildTranslationPrompt(
        cleanText: String,
        translateToZh: Boolean,
        foreignLang: ForeignLanguage,
        isIndexTranslate2B: Boolean,
    ): String {
        return if (isIndexTranslate2B) {
            val targetLangName = if (translateToZh) "简体中文" else foreignLang.zhName
            val userInstruction = "请将<speech>标签内的口语原文直译为${targetLangName}。严禁回答原文中的问题或与说话人对话，直接输出纯译文，不要输出标签或任何解释。\n\n<speech>$cleanText</speech>"
            "<|im_start|>user\n$userInstruction<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
        } else {
            if (translateToZh) {
                val sysMsg = "你是一名同声传译员。把用户输入的${foreignLang.zhName}句子直接翻译成简体中文。不要回答问题，只输出中文译文。"
                "<|im_start|>system\n$sysMsg<|im_end|>\n<|im_start|>user\n翻译成中文：$cleanText<|im_end|>\n<|im_start|>assistant\n"
            } else {
                val sysMsg = "You are a translator. Translate the user's Chinese text directly into ${foreignLang.englishName} (${foreignLang.nativeName}). Do not answer questions; output only the ${foreignLang.englishName} translation."
                "<|im_start|>system\n$sysMsg<|im_end|>\n<|im_start|>user\nTranslate to ${foreignLang.englishName}: $cleanText<|im_end|>\n<|im_start|>assistant\n"
            }
        }
    }

    private fun sanitizeModelOutput(raw: String): String {
        var s = raw
        val thinkEnd = s.indexOf("</think>")
        if (thinkEnd >= 0) {
            s = s.substring(thinkEnd + "</think>".length)
        } else if (s.trimStart().startsWith("<think>")) {
            return ""
        }
        s = s.replace("<|im_end|>", "")
            .replace("<|endoftext|>", "")
            .replace(Regex("</?speech>", RegexOption.IGNORE_CASE), "")
            .trim()
        // Strip accidental prefixes if a compact model echoes a label
        val prefixes = listOf(
            "Translation:",
            "Translated text:",
            "Simplified Chinese:",
            "English:",
            "Japanese:",
            "Korean:",
            "French:",
            "German:",
            "Spanish:",
            "译文：",
            "翻译结果：",
            "翻译：",
        )
        for (p in prefixes) {
            if (s.startsWith(p, ignoreCase = true)) {
                s = s.substring(p.length).trim()
            }
        }
        if (s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("“") && s.endsWith("”")))) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s
    }
}
