package com.psp.spacebubble.state

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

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

    fun load(context: Context): ApiSettings {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val savedAsr = when (prefs.getString(KEY_DS_ASR_SOURCE, "cloud")) {
            "local" -> DeepSeekAsrSource.LOCAL_ZIPFORMER
            else -> DeepSeekAsrSource.CLOUD_STREAMING
        }
        var settings = ApiSettings(
            deepSeekApiKey = prefs.getString(KEY_DS_KEY, "").orEmpty(),
            deepSeekModel = prefs.getString(KEY_DS_MODEL, "deepseek-flash").orEmpty().ifBlank { "deepseek-flash" },
            deepSeekAsrSource = savedAsr,
            doubaoApiKey = prefs.getString(KEY_DB_KEY, "").orEmpty(),
            doubaoModel = prefs.getString(KEY_DB_MODEL, "doubao-seed-realtime-1.0").orEmpty()
                .ifBlank { "doubao-seed-realtime-1.0" },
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
                settings = settings.copy(
                    deepSeekApiKey = dsKey.ifEmpty { settings.deepSeekApiKey },
                    deepSeekModel = dsModel.ifEmpty { settings.deepSeekModel },
                    deepSeekAsrSource = dsAsr,
                    doubaoApiKey = dbKey.ifEmpty { settings.doubaoApiKey },
                    doubaoModel = dbModel.ifEmpty { settings.doubaoModel },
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
        prefs.edit()
            .putString(KEY_DS_KEY, settings.deepSeekApiKey.trim())
            .putString(KEY_DS_MODEL, settings.deepSeekModel.trim().ifEmpty { "deepseek-flash" })
            .putString(KEY_DS_ASR_SOURCE, asrValue)
            .putString(KEY_DB_KEY, settings.doubaoApiKey.trim())
            .putString(KEY_DB_MODEL, settings.doubaoModel.trim().ifEmpty { "doubao-seed-realtime-1.0" })
            .apply()
    }
}
