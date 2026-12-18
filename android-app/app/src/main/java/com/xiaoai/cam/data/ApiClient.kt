package com.xiaoai.cam.data

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

class ApiClient(private val prefs: SecurePrefs) {
    private val gson = Gson()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    val baseHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 1; maxRequests = 4 })
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("Connection", "close")
                .build()
            chain.proceed(req)
        }
        .build()

    // Authenticated OkHttpClient used by Coil (photos) and ExoPlayer (HTTP 206 Range WAV)
    // Serialized per-host (maxRequestsPerHost=1) + Connection: close prevents Connection reset on single-threaded ESP32 WebServer
    val authedHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 1; maxRequests = 4 })
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("Connection", "close")
                .apply {
                    val tok = prefs.sessionToken
                    if (tok.isNotBlank()) header("Authorization", "Bearer $tok")
                }
                .build()
            chain.proceed(req)
        }
        .build()

    fun baseUrl(): String {
        val raw = prefs.deviceIp.trim().removePrefix("http://").removeSuffix("/")
        return "http://$raw"
    }

    fun photoUrl(name: String): String = "${baseUrl()}/media/photos/$name"
    fun audioUrl(name: String): String = "${baseUrl()}/media/audio/$name"
    fun videoUrl(name: String): String = "${baseUrl()}/media/videos/$name"
    fun previewUrl(): String = "${baseUrl()}/api/preview?t=${System.currentTimeMillis()}"

    suspend fun login(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val chReq = Request.Builder().url("${baseUrl()}/api/auth/challenge").get().build()
            val chResp = baseHttpClient.newCall(chReq).execute().use { r ->
                if (!r.isSuccessful) return@withContext Result.failure(IOException("Challenge HTTP ${r.code}"))
                gson.fromJson(r.body?.string() ?: "{}", JsonObject::class.java)
            }
            if (chResp.get("locked")?.asBoolean == true) {
                val sec = chResp.get("lockedSec")?.asInt ?: 60
                return@withContext Result.failure(IOException("设备认证锁定中，请 ${sec}s 后重试"))
            }
            val nonce = chResp.get("nonce")?.asString ?: return@withContext Result.failure(IOException("无效 Nonce"))
            val mac = CryptoUtils.hmacSha256Hex(prefs.authSecret, nonce)
            val payload = JsonObject().apply {
                addProperty("nonce", nonce)
                addProperty("hmac", mac)
                addProperty("epoch", System.currentTimeMillis() / 1000L)
            }
            val loginReq = Request.Builder()
                .url("${baseUrl()}/api/auth/login")
                .post(gson.toJson(payload).toRequestBody(jsonType))
                .build()
            val loginResp = baseHttpClient.newCall(loginReq).execute().use { r ->
                val body = r.body?.string() ?: "{}"
                val obj = gson.fromJson(body, JsonObject::class.java)
                if (!r.isSuccessful || obj.get("ok")?.asBoolean != true) {
                    val sec = obj.get("lockedSec")?.asInt ?: 0
                    val msg = if (sec > 0) "口令错误过多，锁定 ${sec}s" else "认证失败（请检查口令，初始 123456）"
                    return@withContext Result.failure(IOException(msg))
                }
                obj
            }
            val tok = loginResp.get("token")?.asString ?: ""
            prefs.sessionToken = tok
            Result.success(tok)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun executeAuthed(buildReq: (String) -> Request): Result<String> = withContext(Dispatchers.IO) {
        var lastErr: Exception? = null
        for (attempt in 0..1) {
            try {
                if (prefs.sessionToken.isBlank()) {
                    val lg = login()
                    if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                }
                var resp = authedHttpClient.newCall(buildReq(baseUrl())).execute()
                if (resp.code == 401) {
                    resp.close()
                    val lg = login()
                    if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                    resp = authedHttpClient.newCall(buildReq(baseUrl())).execute()
                }
                return@withContext resp.use { r ->
                    val text = r.body?.string() ?: ""
                    if (!r.isSuccessful) {
                        Result.failure(IOException("HTTP ${r.code}: $text"))
                    } else {
                        Result.success(text)
                    }
                }
            } catch (e: IOException) {
                lastErr = e
                if (attempt == 0) Thread.sleep(250)
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
        }
        Result.failure(lastErr ?: IOException("请求失败"))
    }

    suspend fun fetchStatus(): Result<DeviceStatus> =
        executeAuthed { Request.Builder().url("$it/api/status").get().build() }
            .mapCatching { gson.fromJson(it, DeviceStatus::class.java) }

    suspend fun fetchPhotos(page: Int = 1, size: Int = 36, aiOnly: Boolean = false): Result<PhotoPageResp> =
        executeAuthed {
            val f = if (aiOnly) "ai" else "all"
            Request.Builder().url("$it/api/photos?page=$page&size=$size&filter=$f").get().build()
        }.mapCatching { gson.fromJson(it, PhotoPageResp::class.java) }

    suspend fun fetchAudios(page: Int = 1, size: Int = 40): Result<AudioPageResp> =
        executeAuthed {
            Request.Builder().url("$it/api/audio?page=$page&size=$size").get().build()
        }.mapCatching { gson.fromJson(it, AudioPageResp::class.java) }

    suspend fun fetchVideos(page: Int = 1, size: Int = 24): Result<VideoPageResp> =
        executeAuthed {
            Request.Builder().url("$it/api/videos?page=$page&size=$size").get().build()
        }.mapCatching { gson.fromJson(it, VideoPageResp::class.java) }

    suspend fun deletePhoto(name: String): Result<Boolean> =
        executeAuthed { Request.Builder().url("$it/media/photos/$name").delete().build() }.map { true }

    suspend fun deleteAudio(name: String): Result<Boolean> =
        executeAuthed { Request.Builder().url("$it/media/audio/$name").delete().build() }.map { true }

    suspend fun deleteVideo(name: String): Result<Boolean> =
        executeAuthed { Request.Builder().url("$it/media/videos/$name").delete().build() }.map { true }

    suspend fun setVideoRecording(on: Boolean, maxSec: Int = 30): Result<Boolean> =
        executeAuthed {
            val body = """{"on":$on,"maxSec":$maxSec}""".toRequestBody(jsonType)
            Request.Builder().url("$it/api/video/record").post(body).build()
        }.map { true }

    suspend fun setUdpVideoStream(on: Boolean, udpPort: Int): Result<Boolean> =
        executeAuthed {
            val body = """{"on":$on,"port":$udpPort}""".toRequestBody(jsonType)
            Request.Builder().url("$it/api/video/udp").post(body).build()
        }.map { true }

    suspend fun triggerSnapshot(): Result<String> =
        executeAuthed {
            Request.Builder().url("$it/api/snapshot").post("{}".toRequestBody(jsonType)).build()
        }.mapCatching {
            val obj = gson.fromJson(it, JsonObject::class.java)
            obj.get("file")?.asString ?: ""
        }

    suspend fun setRecording(on: Boolean, maxSec: Int = 0): Result<Boolean> =
        executeAuthed {
            val body = """{"on":$on,"maxSec":$maxSec}""".toRequestBody(jsonType)
            Request.Builder().url("$it/api/audio/record").post(body).build()
        }.map { true }

    suspend fun fetchModels(): Result<ModelListResp> =
        executeAuthed { Request.Builder().url("$it/api/models").get().build() }
            .mapCatching { gson.fromJson(it, ModelListResp::class.java) }

    suspend fun uploadModel(fileName: String, bytes: ByteArray): Result<String> =
        executeAuthed {
            val mp = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, bytes.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            Request.Builder().url("$it/api/models/upload").post(mp).build()
        }

    suspend fun switchModel(scene: String, path: String = ""): Result<String> =
        executeAuthed {
            val obj = JsonObject().apply {
                addProperty("scene", scene)
                if (path.isNotBlank()) addProperty("path", path)
            }
            Request.Builder().url("$it/api/models/switch").post(gson.toJson(obj).toRequestBody(jsonType)).build()
        }

    suspend fun fetchConfig(): Result<DeviceConfig> =
        executeAuthed { Request.Builder().url("$it/api/config").get().build() }
            .mapCatching { gson.fromJson(it, DeviceConfig::class.java) }

    suspend fun saveConfig(
        cfg: DeviceConfig,
        newAuthSecret: String = "",
        newBlePasskey: Int? = null
    ): Result<Boolean> = executeAuthed {
        val tree = gson.toJsonTree(cfg).asJsonObject
        if (newAuthSecret.isNotBlank()) tree.addProperty("newAuthSecret", newAuthSecret)
        if (newBlePasskey != null) tree.addProperty("newBlePasskey", newBlePasskey)
        Request.Builder().url("$it/api/config").post(gson.toJson(tree).toRequestBody(jsonType)).build()
    }.map { true }

    suspend fun setPower(mode: String? = null, action: String? = null): Result<Boolean> =
        executeAuthed {
            val obj = JsonObject().apply {
                if (!mode.isNullOrBlank()) addProperty("mode", mode)
                if (!action.isNullOrBlank()) addProperty("action", action)
            }
            Request.Builder().url("$it/api/power").post(gson.toJson(obj).toRequestBody(jsonType)).build()
        }.map { true }

    suspend fun sendTestAlert(withPhoto: Boolean = true): Result<String> =
        executeAuthed {
            Request.Builder().url("$it/api/notify/test")
                .post("""{"withPhoto":$withPhoto}""".toRequestBody(jsonType))
                .build()
        }

    suspend fun tuneCamera(brightness: Int, aeLevel: Int): Result<Boolean> =
        executeAuthed {
            val body = """{"brightness":$brightness,"aeLevel":$aeLevel}""".toRequestBody(jsonType)
            Request.Builder().url("$it/api/camera/tune").post(body).build()
        }.map { true }

    suspend fun uploadOtaFirmware(fileName: String, bytes: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        try {
            // Always ensure a fresh valid token before starting a multi-megabyte OTA upload
            if (prefs.sessionToken.isBlank()) {
                val lg = login()
                if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
            }
            val otaClient = authedHttpClient.newBuilder()
                .writeTimeout(180, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .build()

            fun doUpload(): Pair<Int, String> {
                val mp = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("firmware", fileName, bytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                val tok = prefs.sessionToken
                val url = "${baseUrl()}/api/ota?token=$tok"
                val req = Request.Builder().url(url).post(mp).build()
                return otaClient.newCall(req).execute().use { r ->
                    r.code to (r.body?.string() ?: "")
                }
            }

            var (code, text) = doUpload()
            if (code == 401 || (code == 400 && text.contains("unauthorized", ignoreCase = true))) {
                val lg = login()
                if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                val retry = doUpload()
                code = retry.first
                text = retry.second
            }
            if (code !in 200..299) {
                Result.failure(IOException("OTA 失败 HTTP $code: $text"))
            } else {
                Result.success(text)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadMediaBytes(fullUrl: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            if (prefs.sessionToken.isBlank()) {
                val lg = login()
                if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
            }
            var resp = authedHttpClient.newCall(Request.Builder().url(fullUrl).get().build()).execute()
            if (resp.code == 401) {
                resp.close()
                val lg = login()
                if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                resp = authedHttpClient.newCall(Request.Builder().url(fullUrl).get().build()).execute()
            }
            resp.use { r ->
                if (!r.isSuccessful) Result.failure(IOException("下载失败 HTTP ${r.code}"))
                else Result.success(r.body?.bytes() ?: ByteArray(0))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadMediaBytesWithProgress(
        fullUrl: String,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            if (prefs.sessionToken.isBlank()) {
                val lg = login()
                if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
            }
            val dlClient = authedHttpClient.newBuilder()
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
            var resp = dlClient.newCall(Request.Builder().url(fullUrl).get().build()).execute()
            if (resp.code == 401) {
                resp.close()
                val lg = login()
                if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                resp = dlClient.newCall(Request.Builder().url(fullUrl).get().build()).execute()
            }
            resp.use { r ->
                if (!r.isSuccessful) return@withContext Result.failure(IOException("下载失败 HTTP ${r.code}"))
                val body = r.body ?: return@withContext Result.success(ByteArray(0))
                val total = body.contentLength()
                val out = java.io.ByteArrayOutputStream(if (total > 0) total.toInt().coerceAtMost(20_000_000) else 65536)
                val buf = ByteArray(16384)
                var got = 0L
                val inp = body.byteStream()
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    got += n
                    onProgress(got, total)
                }
                Result.success(out.toByteArray())
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Opens a non-blocking streaming HTTP connection to ESP32 port 81 (never blocks port 80 gallery/API!)
    suspend fun openLiveAudioStream(alsoSaveSd: Boolean): Result<Pair<Response, InputStream>> =
        withContext(Dispatchers.IO) {
            try {
                if (prefs.sessionToken.isBlank()) {
                    val lg = login()
                    if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                }
                val streamClient = authedHttpClient.newBuilder()
                    .readTimeout(0, TimeUnit.SECONDS)
                    .build()
                val rawIp = prefs.deviceIp.trim().removePrefix("http://").removeSuffix("/")
                val url = "http://$rawIp:81/api/audio/stream?record=${if (alsoSaveSd) 1 else 0}"
                val resp = streamClient.newCall(Request.Builder().url(url).get().build()).execute()
                if (!resp.isSuccessful) {
                    val code = resp.code
                    resp.close()
                    return@withContext Result.failure(IOException("音频实时流连接失败 HTTP $code"))
                }
                val stream = resp.body?.byteStream()
                    ?: return@withContext Result.failure(IOException("音频流为空"))
                Result.success(resp to stream)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // Opens a dedicated low-latency MJPEG video stream on ESP32 port 82 (persistent TCP, zero-handshake per frame!)
    suspend fun openLiveVideoStream(): Result<Pair<Response, InputStream>> =
        withContext(Dispatchers.IO) {
            try {
                if (prefs.sessionToken.isBlank()) {
                    val lg = login()
                    if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                }
                val tok = prefs.sessionToken
                val lowLatencyFactory = object : javax.net.SocketFactory() {
                    private val delegate = getDefault()
                    private fun tune(s: java.net.Socket): java.net.Socket {
                        try { s.tcpNoDelay = true } catch (_: Exception) {}
                        try { s.receiveBufferSize = 65536 } catch (_: Exception) {}
                        try { s.trafficClass = 0xA0 } catch (_: Exception) {} // DSCP CS5 / WMM AC_VI
                        return s
                    }
                    override fun createSocket() = tune(delegate.createSocket())
                    override fun createSocket(host: String, port: Int) = tune(delegate.createSocket(host, port))
                    override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int) =
                        tune(delegate.createSocket(host, port, localHost, localPort))
                    override fun createSocket(host: java.net.InetAddress, port: Int) = tune(delegate.createSocket(host, port))
                    override fun createSocket(address: java.net.InetAddress, port: Int, localAddress: java.net.InetAddress, localPort: Int) =
                        tune(delegate.createSocket(address, port, localAddress, localPort))
                }
                val streamClient = OkHttpClient.Builder()
                    .socketFactory(lowLatencyFactory)
                    .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(4, TimeUnit.SECONDS)
                    .build()
                val rawIp = prefs.deviceIp.trim().removePrefix("http://").removeSuffix("/")
                val url = "http://$rawIp:82/stream?token=$tok"
                val req = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $tok")
                    .get()
                    .build()
                var resp = streamClient.newCall(req).execute()
                if (resp.code == 401) {
                    resp.close()
                    val lg = login()
                    if (lg.isFailure) return@withContext Result.failure(lg.exceptionOrNull()!!)
                    val newTok = prefs.sessionToken
                    val req2 = Request.Builder()
                        .url("http://$rawIp:82/stream?token=$newTok")
                        .header("Authorization", "Bearer $newTok")
                        .get()
                        .build()
                    resp = streamClient.newCall(req2).execute()
                }
                if (!resp.isSuccessful) {
                    val code = resp.code
                    resp.close()
                    return@withContext Result.failure(IOException("视频流连接失败 HTTP $code"))
                }
                val stream = resp.body?.byteStream()
                    ?: return@withContext Result.failure(IOException("视频流为空"))
                Result.success(resp to stream)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
}
