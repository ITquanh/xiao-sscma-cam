package com.xiaoai.cam.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class SpeechTranslateService(
    private val context: Context,
    private val prefs: SecurePrefs
) {
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(4, 2, TimeUnit.MINUTES))
        .build()

    // 1. Export WAV file to phone Music/XiaoAICam (MediaStore on API 29+) and return saved path/label
    suspend fun exportWavToPhone(fileName: String, wavBytes: ByteArray): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val safeName = if (fileName.endsWith(".wav", true)) fileName else "$fileName.wav"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, safeName)
                        put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                        put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/XiaoAICam")
                    }
                    val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv)
                        ?: return@withContext Result.failure(IOException("无法创建系统媒体文件"))
                    context.contentResolver.openOutputStream(uri)?.use { it.write(wavBytes) }
                    Result.success("Music/XiaoAICam/$safeName")
                } else {
                    val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "XiaoAICam")
                    dir.mkdirs()
                    val out = File(dir, safeName)
                    out.writeBytes(wavBytes)
                    Result.success(out.absolutePath)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // Export JPEG photo to system gallery (Pictures/XiaoAICam)
    suspend fun exportPhotoToGallery(fileName: String, jpegBytes: ByteArray): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val safeName = if (fileName.endsWith(".jpg", true)) fileName else "$fileName.jpg"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/XiaoAICam")
                    }
                    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                        ?: return@withContext Result.failure(IOException("无法写入系统相册"))
                    context.contentResolver.openOutputStream(uri)?.use { it.write(jpegBytes) }
                    Result.success("Pictures/XiaoAICam/$safeName")
                } else {
                    val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "XiaoAICam")
                    dir.mkdirs()
                    val out = File(dir, safeName)
                    out.writeBytes(jpegBytes)
                    Result.success(out.absolutePath)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // Export AVI video to system Movies/XiaoAICam
    suspend fun exportVideoToPhone(fileName: String, aviBytes: ByteArray): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val safeName = if (fileName.endsWith(".avi", true)) fileName else "$fileName.avi"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, safeName)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/x-msvideo")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/XiaoAICam")
                    }
                    val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                        ?: return@withContext Result.failure(IOException("无法写入系统视频目录"))
                    context.contentResolver.openOutputStream(uri)?.use { it.write(aviBytes) }
                    Result.success("Movies/XiaoAICam/$safeName")
                } else {
                    val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "XiaoAICam")
                    dir.mkdirs()
                    val out = File(dir, safeName)
                    out.writeBytes(aviBytes)
                    Result.success(out.absolutePath)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    fun shareFile(fileName: String, bytes: ByteArray, mimeType: String) {
        val f = File(context.cacheDir, fileName)
        f.writeBytes(bytes)
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "分享 $fileName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun shareText(title: String, text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // 2. Speech-to-Text via OpenAI-compatible /v1/audio/transcriptions (SiliconFlow SenseVoice / Whisper / Groq / Local)
    suspend fun transcribeWav(wavBytes: ByteArray, fileName: String = "audio.wav"): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val url = prefs.asrUrl
                val key = prefs.asrApiKey
                if (url.isBlank()) {
                    return@withContext Result.failure(IOException("请先在「设置」中配置语音转写 API 地址"))
                }
                val mp = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("model", prefs.asrModel)
                    .addFormDataPart(
                        "file",
                        fileName,
                        wavBytes.toRequestBody("audio/wav".toMediaType())
                    )
                    .build()

                val reqBuilder = Request.Builder().url(url).post(mp)
                if (key.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer $key")
                }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val body = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(IOException("转写失败 HTTP ${resp.code}: ${body.take(180)}"))
                    }
                    val parsed = parseTranscriptionResponse(body)
                    Result.success(parsed)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun buildTranslateRequest(
        cleanText: String,
        targetLang: String,
        stream: Boolean
    ): Pair<Request, String>? {
        val useDashMt = prefs.useDashScopeFastTranslate && prefs.dashScopeApiKey.isNotBlank()
        val url = if (useDashMt) {
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
        } else {
            prefs.translateUrl
        }
        val key = if (useDashMt) prefs.dashScopeApiKey else prefs.effectiveTranslateKey()
        val model = if (useDashMt) {
            prefs.dashScopeTranslateModel.ifBlank { "deepseek-v4.1-flash-1017" }
        } else {
            prefs.translateModel
        }
        if (url.isBlank()) return null

        val payload = if (model.startsWith("qwen-mt", ignoreCase = true) && !targetLang.contains("⇄")) {
            val mtTarget = mapMtLanguage(targetLang)
            JsonObject().apply {
                addProperty("model", model)
                if (stream) addProperty("stream", true)
                add("messages", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", cleanText)
                    })
                })
                add("translation_options", JsonObject().apply {
                    addProperty("source_lang", "auto")
                    addProperty("target_lang", mtTarget)
                })
            }
        } else {
            val sysPrompt = buildTranslateSystemPrompt(targetLang)
            val messages = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", sysPrompt)
                })
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", cleanText)
                })
            }
            JsonObject().apply {
                addProperty("model", model)
                addProperty("temperature", 0.1)
                addProperty("max_tokens", 160)
                if (stream) addProperty("stream", true)
                if (useDashMt) addProperty("enable_thinking", false)
                add("messages", messages)
            }
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .post(gson.toJson(payload).toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (stream) {
            reqBuilder.header("Accept", "text/event-stream")
        }
        if (key.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $key")
        }
        return reqBuilder.build() to model
    }

    // 3. Translate text via DashScope qwen-mt-flash or OpenAI-compatible /v1/chat/completions
    suspend fun translateText(text: String, targetLang: String = prefs.targetLanguage): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val clean = text.trim()
                if (clean.isEmpty()) return@withContext Result.success("")
                val (req, _) = buildTranslateRequest(clean, targetLang, stream = false)
                    ?: return@withContext Result.failure(IOException("请先在「设置」中配置翻译 API 地址"))

                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(IOException("翻译失败 HTTP ${resp.code}: ${body.take(180)}"))
                    }
                    Result.success(parseTranslationResponse(body))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // 4. Ultra-low-latency SSE Streaming Translation (stream=true, qwen-mt-flash ~245ms TTFT)
    suspend fun translateTextStreaming(
        text: String,
        targetLang: String = prefs.targetLanguage,
        onPartial: (String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val clean = text.trim()
            if (clean.isEmpty()) return@withContext Result.success("")
            val (req, _) = buildTranslateRequest(clean, targetLang, stream = true)
                ?: return@withContext Result.failure(IOException("请先在「设置」中配置翻译 API 地址"))

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string() ?: ""
                    return@withContext Result.failure(IOException("翻译失败 HTTP ${resp.code}: ${errBody.take(180)}"))
                }
                val contentType = resp.header("Content-Type") ?: ""
                if (!contentType.contains("event-stream", ignoreCase = true)) {
                    val body = resp.body?.string() ?: ""
                    val full = parseTranslationResponse(body)
                    if (full.isNotEmpty()) onPartial(full)
                    return@withContext Result.success(full)
                }

                val source = resp.body?.source()
                    ?: return@withContext Result.failure(IOException("空响应流"))
                val sb = StringBuilder()
                var lastEmitMs = 0L
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    if (data.isEmpty()) continue
                    val delta = parseSseDelta(data)
                    if (delta.isNotEmpty()) {
                        sb.append(delta)
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 30L) {
                            lastEmitMs = now
                            onPartial(sb.toString().trim())
                        }
                    }
                }
                val finalOut = sb.toString().trim()
                if (finalOut.isNotEmpty()) onPartial(finalOut)
                Result.success(finalOut)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        fun buildTranslateSystemPrompt(targetLang: String): String {
            return when (targetLang.trim()) {
                "中文", "English", "中 ⇄ 英" ->
                    "You are a real-time face-to-face interpreter between Chinese and English. If the input is mainly Chinese, translate it into natural English; if the input is English or any other non-Chinese language, translate it into natural Chinese. Output ONLY the translation, no quotes or explanations."
                "日本語", "中 ⇄ 日" ->
                    "You are a real-time face-to-face interpreter between Chinese and Japanese. If the input is mainly Chinese, translate it into natural Japanese; if the input is Japanese or any other non-Chinese language, translate it into natural Chinese. Output ONLY the translation, no quotes or explanations."
                "한국어", "中 ⇄ 韩" ->
                    "You are a real-time face-to-face interpreter between Chinese and Korean. If the input is mainly Chinese, translate it into natural Korean; if the input is Korean or any other non-Chinese language, translate it into natural Chinese. Output ONLY the translation, no quotes or explanations."
                else -> {
                    val target = mapMtLanguage(targetLang)
                    "Translate the user text into natural $target. Output ONLY the translation, no quotes or explanations."
                }
            }
        }

        fun mapMtLanguage(lang: String): String = when (lang.trim()) {
            "中文", "简体中文", "zh", "zh-CN" -> "Chinese"
            "English", "英文", "英语", "en" -> "English"
            "日本語", "日文", "日语", "ja" -> "Japanese"
            "한국어", "韩文", "韩语", "ko" -> "Korean"
            "Français", "法语", "fr" -> "French"
            "Deutsch", "德语", "de" -> "German"
            "Español", "西班牙语", "es" -> "Spanish"
            else -> lang.trim().ifEmpty { "Chinese" }
        }

        fun parseSseDelta(rawJson: String): String {
            return try {
                val obj = Gson().fromJson(rawJson, JsonObject::class.java)
                val choices = obj.getAsJsonArray("choices")
                if (choices == null || choices.size() == 0) return ""
                val choice = choices.get(0)?.asJsonObject
                val delta = choice?.getAsJsonObject("delta")
                delta?.get("content")?.takeIf { !it.isJsonNull }?.asString ?: ""
            } catch (_: Exception) {
                ""
            }
        }
        fun parseTranscriptionResponse(raw: String): String {
            return try {
                val obj = Gson().fromJson(raw, JsonObject::class.java)
                obj.get("text")?.asString?.trim() ?: raw.trim()
            } catch (_: Exception) {
                raw.trim()
            }
        }

        fun parseTranslationResponse(raw: String): String {
            return try {
                val obj = Gson().fromJson(raw, JsonObject::class.java)
                obj.getAsJsonArray("choices")
                    ?.get(0)?.asJsonObject
                    ?.getAsJsonObject("message")
                    ?.get("content")?.asString?.trim()
                    ?: raw.trim()
            } catch (_: Exception) {
                raw.trim()
            }
        }
    }
}
