package com.psp.spacebubble.state

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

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
    private const val TRIAL_ENDPOINT_URL = "https://www.fwz233.com/spacebubble/v1/trial-keys"
    private const val TRIAL_APP_TAG = "pico-space-program-2026"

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
        var settings = ApiSettings(
            deepSeekApiKey = prefs.getString(KEY_DS_KEY, "").orEmpty(),
            deepSeekModel = prefs.getString(KEY_DS_MODEL, "deepseek-flash").orEmpty().ifBlank { "deepseek-flash" },
            deepSeekAsrSource = savedAsr,
            doubaoApiKey = prefs.getString(KEY_DB_KEY, "").orEmpty(),
            doubaoModel = prefs.getString(KEY_DB_MODEL, "doubao-seed-realtime-1.0").orEmpty()
                .ifBlank { "doubao-seed-realtime-1.0" },
            offlineNmtTier = savedNmtTier,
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
                settings = settings.copy(
                    deepSeekApiKey = dsKey.ifEmpty { settings.deepSeekApiKey },
                    deepSeekModel = dsModel.ifEmpty { settings.deepSeekModel },
                    deepSeekAsrSource = dsAsr,
                    doubaoApiKey = dbKey.ifEmpty { settings.doubaoApiKey },
                    doubaoModel = dbModel.ifEmpty { settings.doubaoModel },
                    offlineNmtTier = nmtTier,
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
            .apply()
    }

    /**
     * Fetches temporary contest evaluation keys over HTTPS so judges can experience
     * Doubao Seed-Realtime & DeepSeek streaming translation with one tap while keeping
     * zero secrets in source code or the packaged APK.
     */
    suspend fun fetchContestTrialConfig(
        context: Context,
        current: ApiSettings,
    ): Result<ContestTrialFillResult> = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(TRIAL_ENDPOINT_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("X-SpaceBubble-Client", TRIAL_APP_TAG)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write("{}")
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
                .ifEmpty { "已填入比赛测试 API Key，可直接开启豆包或 DeepSeek 云端实时同传" }
            Result.success(ContestTrialFillResult(updated, note))
        } catch (e: Exception) {
            Log.w(TAG, "Contest trial config fetch failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }
}
