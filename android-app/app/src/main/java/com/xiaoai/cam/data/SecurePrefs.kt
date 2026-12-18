package com.xiaoai.cam.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class SecurePrefs(context: Context) {
    private val gson = Gson()
    private val prefs: SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "xiao_ai_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Exception) {
        context.getSharedPreferences("xiao_ai_fallback_prefs", Context.MODE_PRIVATE)
    }

    var deviceIp: String
        get() = prefs.getString("device_ip", "192.168.4.1") ?: "192.168.4.1"
        set(value) = prefs.edit().putString("device_ip", value.trim()).apply()

    var authSecret: String
        get() = prefs.getString("auth_secret", "123456") ?: "123456"
        set(value) = prefs.edit().putString("auth_secret", value.trim()).apply()

    var sessionToken: String
        get() = prefs.getString("session_token", "") ?: ""
        set(value) = prefs.edit().putString("session_token", value).apply()

    var lastBleAddress: String
        get() = prefs.getString("ble_addr", "") ?: ""
        set(value) = prefs.edit().putString("ble_addr", value).apply()

    // Live video transport preference: "AUTO" (UDP+FEC with auto TCP promotion), "TCP", or "UDP"
    var liveTransportMode: String
        get() = prefs.getString("live_transport_mode", "AUTO") ?: "AUTO"
        set(value) = prefs.edit().putString("live_transport_mode", value).apply()

    // Speech-to-Text (ASR) & Translation settings
    var asrUrl: String
        get() = prefs.getString("asr_url", SpeechPreset.SILICONFLOW.asrUrl) ?: SpeechPreset.SILICONFLOW.asrUrl
        set(value) = prefs.edit().putString("asr_url", value.trim()).apply()

    var asrApiKey: String
        get() = prefs.getString("asr_key", "") ?: ""
        set(value) = prefs.edit().putString("asr_key", value.trim()).apply()

    var asrModel: String
        get() = prefs.getString("asr_model", SpeechPreset.SILICONFLOW.asrModel) ?: SpeechPreset.SILICONFLOW.asrModel
        set(value) = prefs.edit().putString("asr_model", value.trim()).apply()

    var translateUrl: String
        get() = prefs.getString("tr_url", SpeechPreset.SILICONFLOW.translateUrl) ?: SpeechPreset.SILICONFLOW.translateUrl
        set(value) = prefs.edit().putString("tr_url", value.trim()).apply()

    var translateApiKey: String
        get() = prefs.getString("tr_key", "") ?: ""
        set(value) = prefs.edit().putString("tr_key", value.trim()).apply()

    var translateModel: String
        get() = prefs.getString("tr_model", SpeechPreset.SILICONFLOW.translateModel) ?: SpeechPreset.SILICONFLOW.translateModel
        set(value) = prefs.edit().putString("tr_model", value.trim()).apply()

    var targetLanguage: String
        get() = prefs.getString("target_lang", "中文") ?: "中文"
        set(value) = prefs.edit().putString("target_lang", value).apply()

    // Alibaba Cloud DashScope Real-Time WebSocket ASR (paraformer-realtime-v2, ~250ms latency)
    var useRealtimeWsAsr: Boolean
        get() = prefs.getBoolean("use_realtime_ws_asr", true)
        set(value) = prefs.edit().putBoolean("use_realtime_ws_asr", value).apply()

    var dashScopeApiKey: String
        get() = prefs.getString("dashscope_api_key", "") ?: ""
        set(value) = prefs.edit().putString("dashscope_api_key", value.trim()).apply()

    var dashScopeAsrModel: String
        get() = prefs.getString("dashscope_asr_model", "fun-asr-realtime") ?: "fun-asr-realtime"
        set(value) = prefs.edit().putString("dashscope_asr_model", value.trim()).apply()

    // Use DashScope fast translation model (defaults to free-quota deepseek-v4.1-flash-1017, ~437ms TTFT)
    var useDashScopeFastTranslate: Boolean
        get() = prefs.getBoolean("use_dashscope_fast_translate", true)
        set(value) = prefs.edit().putBoolean("use_dashscope_fast_translate", value).apply()

    var dashScopeTranslateModel: String
        get() = prefs.getString("dashscope_translate_model", "deepseek-v4.1-flash-1017") ?: "deepseek-v4.1-flash-1017"
        set(value) = prefs.edit().putString("dashscope_translate_model", value.trim()).apply()

    fun effectiveTranslateKey(): String = translateApiKey.ifBlank { asrApiKey }

    fun getTranscriptMap(): MutableMap<String, TranscriptRecord> {
        val raw = prefs.getString("transcripts_json", "{}") ?: "{}"
        return try {
            val type = object : TypeToken<MutableMap<String, TranscriptRecord>>() {}.type
            gson.fromJson(raw, type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    fun saveTranscript(record: TranscriptRecord) {
        val map = getTranscriptMap()
        map[record.audioName] = record
        prefs.edit().putString("transcripts_json", gson.toJson(map)).apply()
    }

    fun deleteTranscript(audioName: String) {
        val map = getTranscriptMap()
        map.remove(audioName)
        prefs.edit().putString("transcripts_json", gson.toJson(map)).apply()
    }
}
