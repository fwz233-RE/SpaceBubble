package com.psp.spacebubble.state

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class ContestTrialFillResult(
    val settings: ApiSettings,
    val bannerMessage: String,
)

/**
 * Runtime-only persistence for Cloud API keys and model names.
 * Keys are NEVER hardcoded in source code or APK assets.
 * Loads from private SharedPreferences and optional device-local
 * external file (/sdcard/Android/data/<pkg>/files/api_config.json).
 */
object ApiConfigStore {
    private const val TAG = "SpaceBubbleConfig"
    private const val PREF_NAME = "spacebubble_api_prefs"
    private const val KEY_DS_KEY = "deepseek_api_key"
    private const val KEY_DS_MODEL = "deepseek_model"
    private const val KEY_DS_ASR_SOURCE = "deepseek_asr_source"
    private const val KEY_DB_KEY = "doubao_api_key"
    private const val KEY_DB_MODEL = "doubao_model"
    private const val KEY_OFFLINE_NMT_TIER = "offline_nmt_tier"
    private const val KEY_FOREIGN_LANG = "foreign_language"
    private const val KEY_TRANSLATION_DIR = "translation_direction_v2"
    private const val KEY_SELECTED_ENGINE = "selected_engine_v2"
    private const val TRIAL_ENDPOINT_URL = "https://www.fwz233.com/spacebubble/v1/trial-keys"
    private val PICO_HW_MARKERS = listOf("pico", "picovr", "swan", "sparrow", "phoenix")
    private val ATTEST_SEED = byteArrayOf(
        0x53, 0x42, 0x2D, 0x50, 0x49, 0x43, 0x4F, 0x2D,
        0x4F, 0x53, 0x36, 0x2D, 0x41, 0x54, 0x54, 0x45,
        0x53, 0x54, 0x2D, 0x32, 0x30, 0x32, 0x36, 0x2D,
        0x56, 0x31, 0x30, 0x31, 0x2D, 0x47, 0x41, 0x54,
    )

    fun load(context: Context): ApiSettings {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val savedAsr = when (prefs.getString(KEY_DS_ASR_SOURCE, "cloud")) {
            "local" -> DeepSeekAsrSource.LOCAL_ZIPFORMER
            else -> DeepSeekAsrSource.CLOUD_STREAMING
        }
        val savedNmtTier = when (prefs.getString(KEY_OFFLINE_NMT_TIER, "fast_0_5b")) {
            "index_2b" -> OfflineNmtTier.BILIBILI_INDEX_2B
            else -> OfflineNmtTier.FAST_0_5B
        }
        val savedForeignLang = ForeignLanguage.fromCode(prefs.getString(KEY_FOREIGN_LANG, "en"))
        val savedDirection = TranslationDirection.fromKey(prefs.getString(KEY_TRANSLATION_DIR, "foreign_to_zh"))
        var settings = ApiSettings(
            deepSeekApiKey = prefs.getString(KEY_DS_KEY, "").orEmpty(),
            deepSeekModel = prefs.getString(KEY_DS_MODEL, "deepseek-flash").orEmpty().ifBlank { "deepseek-flash" },
            deepSeekAsrSource = savedAsr,
            doubaoApiKey = prefs.getString(KEY_DB_KEY, "").orEmpty(),
            doubaoModel = prefs.getString(KEY_DB_MODEL, "doubao-seed-realtime-1.0").orEmpty()
                .ifBlank { "doubao-seed-realtime-1.0" },
            offlineNmtTier = savedNmtTier,
            foreignLanguage = savedForeignLang,
            translationDirection = savedDirection,
        )

        // Optional local runtime override file pushed via adb (never committed to repo)
        val externalFile = File(context.getExternalFilesDir(null), "api_config.json")
        if (externalFile.exists()) {
            try {
                val json = JSONObject(externalFile.readText(Charsets.UTF_8))
                val dsKey = json.optString("deepseek_api_key", "").trim()
                val dsModel = json.optString("deepseek_model", "").trim()
                val dsAsrRaw = json.optString("deepseek_asr_source", "").trim()
                val dsAsr = when (dsAsrRaw.lowercase()) {
                    "local" -> DeepSeekAsrSource.LOCAL_ZIPFORMER
                    "cloud" -> DeepSeekAsrSource.CLOUD_STREAMING
                    else -> settings.deepSeekAsrSource
                }
                val dbKey = json.optString("doubao_api_key", "").trim()
                val dbModel = json.optString("doubao_model", "").trim()
                val nmtRaw = json.optString("offline_nmt_tier", "").trim().lowercase()
                val nmtTier = when (nmtRaw) {
                    "index_2b", "bilibili", "2b" -> OfflineNmtTier.BILIBILI_INDEX_2B
                    "fast_0_5b", "0.5b", "fast" -> OfflineNmtTier.FAST_0_5B
                    else -> settings.offlineNmtTier
                }
                val langRaw = json.optString("foreign_language", "").trim()
                val foreignLang = if (langRaw.isNotEmpty()) ForeignLanguage.fromCode(langRaw) else settings.foreignLanguage
                val dirRaw = json.optString("translation_direction", "").trim()
                val direction = if (dirRaw.isNotEmpty()) TranslationDirection.fromKey(dirRaw) else settings.translationDirection
                settings = settings.copy(
                    deepSeekApiKey = dsKey.ifEmpty { settings.deepSeekApiKey },
                    deepSeekModel = dsModel.ifEmpty { settings.deepSeekModel },
                    deepSeekAsrSource = dsAsr,
                    doubaoApiKey = dbKey.ifEmpty { settings.doubaoApiKey },
                    doubaoModel = dbModel.ifEmpty { settings.doubaoModel },
                    offlineNmtTier = nmtTier,
                    foreignLanguage = foreignLang,
                    translationDirection = direction,
                )
                save(context, settings)
                Log.i(
                    TAG,
                    "Loaded runtime api_config.json (deepSeekConfigured=${settings.deepSeekApiKey.isNotEmpty()}, " +
                        "deepSeekAsr=${settings.deepSeekAsrSource.name}, " +
                        "doubaoConfigured=${settings.doubaoApiKey.isNotEmpty()})"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading runtime api_config.json: ${e.message}")
            }
        }
        return settings
    }

    fun save(context: Context, settings: ApiSettings) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val asrValue = if (settings.deepSeekAsrSource == DeepSeekAsrSource.LOCAL_ZIPFORMER) "local" else "cloud"
        val nmtValue = if (settings.offlineNmtTier == OfflineNmtTier.BILIBILI_INDEX_2B) "index_2b" else "fast_0_5b"
        prefs.edit()
            .putString(KEY_DS_KEY, settings.deepSeekApiKey.trim())
            .putString(KEY_DS_MODEL, settings.deepSeekModel.trim().ifEmpty { "deepseek-flash" })
            .putString(KEY_DS_ASR_SOURCE, asrValue)
            .putString(KEY_DB_KEY, settings.doubaoApiKey.trim())
            .putString(KEY_DB_MODEL, settings.doubaoModel.trim().ifEmpty { "doubao-seed-realtime-1.0" })
            .putString(KEY_OFFLINE_NMT_TIER, nmtValue)
            .putString(KEY_FOREIGN_LANG, settings.foreignLanguage.code)
            .putString(KEY_TRANSLATION_DIR, settings.translationDirection.storageKey)
            .apply()
    }

    fun loadSavedEngine(context: Context): TranslationEngine? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return when (prefs.getString(KEY_SELECTED_ENGINE, null)?.trim()?.lowercase(Locale.US)) {
            "doubao" -> TranslationEngine.DOUBAO_CLOUD
            "deepseek" -> TranslationEngine.DEEPSEEK_CLOUD
            "offline" -> TranslationEngine.OFFLINE_EDGE
            else -> null
        }
    }

    fun saveSelectedEngine(context: Context, engine: TranslationEngine) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = when (engine) {
            TranslationEngine.DOUBAO_CLOUD -> "doubao"
            TranslationEngine.DEEPSEEK_CLOUD -> "deepseek"
            TranslationEngine.OFFLINE_EDGE -> "offline"
        }
        prefs.edit().putString(KEY_SELECTED_ENGINE, raw).apply()
    }

    private fun hasPicoSpatialOs(context: Context): Boolean {
        return try {
            context.packageManager.getPermissionInfo("com.picovr.permission.SPATIAL_DATA", 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isPicoSpatialDevice(context: Context): Boolean {
        if (hasPicoSpatialOs(context)) return true
        val combined = listOf(
            Build.MANUFACTURER.orEmpty(),
            Build.BRAND.orEmpty(),
            Build.MODEL.orEmpty(),
            Build.DEVICE.orEmpty(),
            Build.PRODUCT.orEmpty(),
        ).joinToString(" ").lowercase(Locale.US)
        return PICO_HW_MARKERS.any { combined.contains(it) }
    }

    private fun ByteArray.toLowerHex(): String {
        val out = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }

    private fun hmacSha256Hex(seed: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(seed, "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).toLowerHex()
    }

    /**
     * Fetches temporary contest evaluation keys over HTTPS after verifying PICO Spatial OS /
     * PICO hardware identity and signing the timestamped device attestation with HMAC-SHA256.
     */
    suspend fun fetchContestTrialConfig(
        context: Context,
        current: ApiSettings,
    ): Result<ContestTrialFillResult> = withContext(Dispatchers.IO) {
        if (!isPicoSpatialDevice(context)) {
            return@withContext Result.failure(
                IllegalStateException("NON_PICO_DEVICE")
            )
        }
        var conn: HttpURLConnection? = null
        try {
            val pkg = context.packageName
            val manufacturer = Build.MANUFACTURER.orEmpty()
            val brand = Build.BRAND.orEmpty()
            val model = Build.MODEL.orEmpty()
            val device = Build.DEVICE.orEmpty()
            val product = Build.PRODUCT.orEmpty()
            val hasPicoOs = hasPicoSpatialOs(context)
            val ts = System.currentTimeMillis() / 1000L
            val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }.toLowerHex()

            val canonical = listOf(
                pkg,
                manufacturer,
                brand,
                model,
                device,
                product,
                if (hasPicoOs) "1" else "0",
                ts.toString(),
                nonce,
            ).joinToString("|")
            val signature = hmacSha256Hex(ATTEST_SEED, canonical)

            val payload = JSONObject().apply {
                put("pkg", pkg)
                put("manufacturer", manufacturer)
                put("brand", brand)
                put("model", model)
                put("device", device)
                put("product", product)
                put("hasPicoOs", hasPicoOs)
                put("ts", ts)
                put("nonce", nonce)
            }

            conn = (URL(TRIAL_ENDPOINT_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("X-Pico-Attest-Sig", signature)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }
            val status = conn.responseCode
            if (status !in 200..299) {
                return@withContext Result.failure(IllegalStateException("HTTP $status"))
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            if (!json.optBoolean("ok", false)) {
                return@withContext Result.failure(IllegalStateException("通道暂未开启"))
            }
            val dsKey = json.optString("deepseek_api_key", "").trim()
            val dbKey = json.optString("doubao_api_key", "").trim()
            if (dsKey.isEmpty() && dbKey.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("未返回有效测试配置"))
            }
            val updated = current.copy(
                deepSeekApiKey = dsKey.ifEmpty { current.deepSeekApiKey },
                deepSeekModel = "deepseek-flash",
                deepSeekAsrSource = DeepSeekAsrSource.CLOUD_STREAMING,
                doubaoApiKey = dbKey.ifEmpty { current.doubaoApiKey },
                doubaoModel = "doubao-seed-realtime-1.0",
            )
            save(context, updated)
            val note = json.optString("note", "").trim()
                .ifEmpty { "PICO 设备鉴权通过，已填入比赛测试 API Key" }
            Result.success(ContestTrialFillResult(updated, note))
        } catch (e: Exception) {
            Log.w(TAG, "Contest trial config fetch failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }
}
