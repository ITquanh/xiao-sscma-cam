package com.xiaoai.cam.data

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Alibaba Cloud DashScope Real-Time Streaming ASR WebSocket Client
 * Model: paraformer-realtime-v2 (16kHz PCM, ~200-300ms partial emission latency)
 */
class DashScopeRealtimeAsrClient(
    private val apiKey: String,
    private val model: String = "paraformer-realtime-v2",
    private val sampleRate: Int = 16000,
    private val onResult: (text: String, sentenceEnd: Boolean, latencyMs: Long) -> Unit,
    private val onError: (String) -> Unit
) {
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Required for persistent WebSocket
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val taskId = UUID.randomUUID().toString().replace("-", "")
    private val startedLatch = CountDownLatch(1)
    private val finishedLatch = CountDownLatch(1)
    private val ready = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var startError: String? = null
    @Volatile
    private var lastAudioSendMs: Long = 0L

    fun connectAndStart(timeoutSec: Long = 8): Result<Unit> {
        val req = Request.Builder()
            .url("wss://dashscope.aliyuncs.com/api-ws/v1/inference/")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("X-DashScope-DataInspection", "enable")
            .build()

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val runTask = JsonObject().apply {
                    add("header", JsonObject().apply {
                        addProperty("action", "run-task")
                        addProperty("task_id", taskId)
                        addProperty("streaming", "duplex")
                    })
                    add("payload", JsonObject().apply {
                        addProperty("task_group", "audio")
                        addProperty("task", "asr")
                        addProperty("function", "recognition")
                        addProperty("model", model.ifBlank { "paraformer-realtime-v2" })
                        add("input", JsonObject())
                        add("parameters", JsonObject().apply {
                            addProperty("format", "pcm")
                            addProperty("sample_rate", sampleRate)
                            addProperty("punctuation_prediction_enabled", true)
                            addProperty("inverse_text_normalization_enabled", true)
                            addProperty("semantic_punctuation_enabled", false)
                            addProperty("max_sentence_silence", 450) // Fast 450ms VAD endpointing (default 800ms)
                            add("language_hints", com.google.gson.JsonArray().apply {
                                add("zh"); add("en"); add("ja"); add("ko")
                            })
                        })
                    })
                }
                ws.send(gson.toJson(runTask))
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val root = gson.fromJson(text, JsonObject::class.java)
                    val header = root.getAsJsonObject("header")
                    val event = header?.get("event")?.asString ?: ""
                    when (event) {
                        "task-started" -> {
                            Log.i("XiaoLive", "DashScope task-started ($model)")
                            ready.set(true)
                            startedLatch.countDown()
                        }
                        "result-generated" -> {
                            val sentence = root.getAsJsonObject("payload")
                                ?.getAsJsonObject("output")
                                ?.getAsJsonObject("sentence")
                            val sentenceText = sentence?.get("text")?.asString?.trim().orEmpty()
                            val sentenceEnd = sentence?.get("sentence_end")?.asBoolean ?: false
                            if (sentenceText.isNotEmpty()) {
                                val now = System.currentTimeMillis()
                                val lat = if (lastAudioSendMs > 0L) (now - lastAudioSendMs).coerceIn(40L, 5000L) else 180L
                                Log.i("XiaoLive", "ASR [end=$sentenceEnd, ${lat}ms]: $sentenceText")
                                onResult(sentenceText, sentenceEnd, lat)
                            }
                        }
                        "task-finished" -> {
                            Log.i("XiaoLive", "DashScope task-finished")
                            finishedLatch.countDown()
                        }
                        "task-failed" -> {
                            val errCode = header?.get("error_code")?.asString ?: ""
                            val errMsg = header?.get("error_message")?.asString ?: "DashScope task-failed"
                            val msg = if (errCode.isNotBlank()) "$errCode: $errMsg" else errMsg
                            Log.e("XiaoLive", "DashScope task-failed: $msg")
                            startError = msg
                            ready.set(false)
                            startedLatch.countDown()
                            if (errCode != "NO_VALID_AUDIO_ERROR") {
                                onError(msg)
                            }
                            finishedLatch.countDown()
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val msg = t.message ?: "WebSocket 连接失败 (HTTP ${response?.code ?: 0})"
                if (!ready.get()) {
                    startError = msg
                    startedLatch.countDown()
                } else if (!closed.get()) {
                    onError(msg)
                }
                finishedLatch.countDown()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                finishedLatch.countDown()
            }
        })

        val ok = startedLatch.await(timeoutSec, TimeUnit.SECONDS)
        if (ok && ready.get()) {
            // Wait 180ms to catch immediate post-start quota errors (e.g., AllocationQuota.FreeTierOnly)
            try { Thread.sleep(180) } catch (_: InterruptedException) {}
        }
        if (!ok || !ready.get() || startError != null) {
            closeNow()
            return Result.failure(IllegalStateException(startError ?: "连接阿里云百炼超时"))
        }
        return Result.success(Unit)
    }

    fun isAlive(): Boolean = ready.get() && !closed.get()

    fun sendPcm(pcm: ByteArray, len: Int = pcm.size): Boolean {
        if (!ready.get() || closed.get() || len <= 0) return false
        lastAudioSendMs = System.currentTimeMillis()
        return webSocket?.send(pcm.toByteString(0, len)) ?: false
    }

    fun finishAndClose(waitMs: Long = 1200L) {
        if (closed.getAndSet(true)) return
        try {
            if (ready.get()) {
                val finishReq = JsonObject().apply {
                    add("header", JsonObject().apply {
                        addProperty("action", "finish-task")
                        addProperty("task_id", taskId)
                        addProperty("streaming", "duplex")
                    })
                    add("payload", JsonObject().apply {
                        add("input", JsonObject())
                    })
                }
                webSocket?.send(gson.toJson(finishReq))
                finishedLatch.await(waitMs, TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) {
        } finally {
            closeNow()
        }
    }

    fun closeNow() {
        closed.set(true)
        ready.set(false)
        try {
            webSocket?.close(1000, "bye")
        } catch (_: Exception) {}
        webSocket = null
        try {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        } catch (_: Exception) {}
    }
}
