package com.xiaoai.cam.data

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

// Simultaneous Record + Real-Time Transcribe + Real-Time Translate Engine
// Supports:
//  1) Ultra-low-latency Alibaba DashScope WebSocket ASR (paraformer-realtime-v2, ~250ms) + SSE streaming translation
//  2) Fallback REST chunked ASR (SiliconFlow / Groq / Local) + SSE streaming translation
// Supports BOTH ESP32 onboard PDM microphone live stream AND phone microphone!
class LiveTranscribeRecorder(
    private val api: ApiClient,
    private val speech: SpeechTranslateService,
    private val prefs: SecurePrefs
) {
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private val _status = MutableStateFlow("待机")
    val status: StateFlow<String> = _status

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel

    private val _segments = MutableStateFlow<List<LiveSegment>>(emptyList())
    val segments: StateFlow<List<LiveSegment>> = _segments

    private val _lastSavedFile = MutableStateFlow("")
    val lastSavedFile: StateFlow<String> = _lastSavedFile

    private var recordJob: Job? = null
    private var fullPcm = ByteArrayOutputStream()
    private val segCounter = AtomicInteger(0)

    // Echo-gate: while phone speaker is reading translated speech aloud, suppress phone mic pickup
    @Volatile
    private var ttsSpeaking: Boolean = false
    @Volatile
    private var ttsEndedAtMs: Long = 0L

    fun setTtsSpeaking(speaking: Boolean) {
        ttsSpeaking = speaking
        if (!speaking) {
            ttsEndedAtMs = System.currentTimeMillis()
        }
    }

    fun clearSegments() {
        _segments.value = emptyList()
        segCounter.set(0)
    }

    private fun upsertSegment(seg: LiveSegment) {
        synchronized(this) {
            _segments.value = (_segments.value.filterNot { it.index == seg.index } + seg).sortedBy { it.index }
        }
    }

    private fun updateSegment(index: Int, transform: (LiveSegment) -> LiveSegment) {
        synchronized(this) {
            _segments.value = _segments.value.map { if (it.index == index) transform(it) else it }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        source: LiveAudioSource,
        enableTranslate: Boolean,
        targetLang: String,
        alsoSaveOnEsp32Sd: Boolean,
        saveToPhone: Boolean = true,
        onNewTranslation: ((text: String, flush: Boolean) -> Unit)? = null
    ) {
        if (_running.value) return
        _running.value = true
        _segments.value = emptyList()
        _lastSavedFile.value = ""
        fullPcm = ByteArrayOutputStream()
        segCounter.set(0)

        recordJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 16000
            val bytesPerSec = sampleRate * 2  // 16-bit mono = 32,000 B/s
            val sttDispatcher = CoroutineScope(Dispatchers.IO + SupervisorJob())

            // Track real-time incremental stable-clause translation + TTS per segment!
            // Even if a speaker talks non-stop for 15+ seconds, each completed clause is translated
            // and spoken aloud IMMEDIATELY (~0.8s behind speaker) instead of waiting for end=true!
            val clauseQueue = kotlinx.coroutines.channels.Channel<Triple<Int, String, Boolean>>(
                capacity = kotlinx.coroutines.channels.Channel.UNLIMITED
            )
            val committedSrcLenMap = java.util.concurrent.ConcurrentHashMap<Int, Int>()
            val committedTransMap = java.util.concurrent.ConcurrentHashMap<Int, String>()
            val previewTrJobs = java.util.concurrent.ConcurrentHashMap<Int, Job>()
            val lastPreviewText = java.util.concurrent.ConcurrentHashMap<Int, String>()
            val lastPreviewMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()

            // Dedicated ordered consumer: translates each committed clause in order and speaks it immediately!
            val clauseConsumerJob = sttDispatcher.launch {
                for ((segId, clauseSrc, isFinalTail) in clauseQueue) {
                    val currentLang = prefs.targetLanguage.ifBlank { targetLang }
                    val clean = clauseSrc.trim()
                    if (clean.isEmpty()) {
                        if (isFinalTail) {
                            updateSegment(segId) { it.copy(translating = false) }
                        }
                        continue
                    }
                    val tTr0 = System.currentTimeMillis()
                    val baseCommitted = committedTransMap[segId] ?: ""
                    val sep = if (baseCommitted.isNotEmpty() && baseCommitted.last() in 'A'..'z') " " else ""
                    val res = speech.translateTextStreaming(clean, currentLang) { partialTrans ->
                        if (!isActive) return@translateTextStreaming
                        updateSegment(segId) {
                            it.copy(
                                translation = (baseCommitted + sep + partialTrans).trim(),
                                translating = true,
                                translateMs = System.currentTimeMillis() - tTr0
                            )
                        }
                    }
                    if (!isActive) break
                    val trMs = System.currentTimeMillis() - tTr0
                    val translatedClause = res.getOrElse {
                        Log.e("XiaoLive", "Clause translate failed: ${it.message}")
                        ""
                    }
                    if (translatedClause.isNotBlank()) {
                        val merged = (baseCommitted + sep + translatedClause).trim()
                        committedTransMap[segId] = merged
                        Log.i("XiaoLive", "CLAUSE-TR [tail=$isFinalTail, ${trMs}ms]: $translatedClause")
                        updateSegment(segId) {
                            it.copy(
                                translation = merged,
                                translating = !isFinalTail,
                                translateMs = trMs
                            )
                        }
                        // Speak this clause IMMEDIATELY while the speaker is still talking!
                        // Always queue smoothly (flush=false) so clauses never cut each other off mid-word
                        onNewTranslation?.invoke(translatedClause, false)
                    } else if (isFinalTail) {
                        updateSegment(segId) { it.copy(translating = false) }
                    }
                    if (isFinalTail) {
                        committedSrcLenMap.remove(segId)
                        committedTransMap.remove(segId)
                        previewTrJobs.remove(segId)?.cancel()
                        lastPreviewText.remove(segId)
                        lastPreviewMs.remove(segId)
                    }
                }
            }

            // Live subtitle preview for the uncommitted tail (text only, never duplicates TTS)
            fun launchTailPreview(myIdx: Int, tailSrc: String) {
                if (!enableTranslate || tailSrc.isBlank()) return
                val currentLang = prefs.targetLanguage.ifBlank { targetLang }
                val clean = tailSrc.trim()
                val prev = lastPreviewText[myIdx] ?: ""
                val prevMs = lastPreviewMs[myIdx] ?: 0L
                val now = System.currentTimeMillis()
                if ("$currentLang|$clean" == prev) return
                if (clean.length < 4) return
                if (now - prevMs < 450L && (clean.length - prev.substringAfter("|", prev).length) < 6) return

                previewTrJobs[myIdx]?.cancel()
                lastPreviewText[myIdx] = "$currentLang|$clean"
                lastPreviewMs[myIdx] = now

                previewTrJobs[myIdx] = sttDispatcher.launch previewJob@{
                    val tTr0 = System.currentTimeMillis()
                    val res = speech.translateTextStreaming(clean, currentLang) { partialTrans ->
                        if (!isActive) return@translateTextStreaming
                        val base = committedTransMap[myIdx] ?: ""
                        val sep = if (base.isNotEmpty() && base.last() in 'A'..'z') " " else ""
                        updateSegment(myIdx) {
                            it.copy(
                                translation = (base + sep + partialTrans).trim(),
                                translating = true,
                                translateMs = System.currentTimeMillis() - tTr0
                            )
                        }
                    }
                    if (!isActive) return@previewJob
                    val fullPreview = res.getOrNull()?.trim().orEmpty()
                    if (fullPreview.isNotEmpty()) {
                        val base = committedTransMap[myIdx] ?: ""
                        val sep = if (base.isNotEmpty() && base.last() in 'A'..'z') " " else ""
                        updateSegment(myIdx) {
                            it.copy(
                                translation = (base + sep + fullPreview).trim(),
                                translateMs = System.currentTimeMillis() - tTr0
                            )
                        }
                    }
                }
            }

            // Extract stable completed clauses from streaming partial ASR text so TTS speaks LIVE!
            fun processIncrementalClauses(myIdx: Int, fullText: String, isFinal: Boolean) {
                if (!enableTranslate) return
                val committed = (committedSrcLenMap[myIdx] ?: 0).coerceAtMost(fullText.length)
                if (isFinal) {
                    previewTrJobs.remove(myIdx)?.cancel()
                    val tail = fullText.substring(committed).trim()
                    committedSrcLenMap[myIdx] = fullText.length
                    clauseQueue.trySend(Triple(myIdx, tail, true))
                    return
                }

                var cursor = committed
                val puncts = charArrayOf(',', '.', '?', '!', ';', '，', '。', '？', '！', '；', '、')
                while (cursor < fullText.length) {
                    val rem = fullText.substring(cursor)
                    val isLatin = rem.any { it in 'a'..'z' || it in 'A'..'Z' }
                    val minClauseLen = if (isLatin) 14 else 5
                    val stableTailMargin = if (isLatin) 10 else 4

                    var cut = -1
                    for (i in rem.indices) {
                        if (rem[i] in puncts && i >= minClauseLen && (rem.length - (i + 1)) >= stableTailMargin) {
                            cut = i + 1
                            break
                        }
                    }
                    if (cut < 0) {
                        val maxUnpunct = if (isLatin) 52 else 18
                        if (rem.length >= maxUnpunct) {
                            if (isLatin) {
                                val sp = rem.lastIndexOf(' ', rem.length - stableTailMargin)
                                if (sp >= minClauseLen) cut = sp + 1
                            } else {
                                cut = rem.length - stableTailMargin
                            }
                        }
                    }
                    if (cut > 0) {
                        val stableClause = rem.substring(0, cut).trim()
                        cursor += cut
                        committedSrcLenMap[myIdx] = cursor
                        if (stableClause.isNotEmpty()) {
                            previewTrJobs.remove(myIdx)?.cancel()
                            clauseQueue.trySend(Triple(myIdx, stableClause, false))
                        }
                    } else {
                        break
                    }
                }

                // Preview remaining uncommitted tail on screen
                val remainingTail = fullText.substring(cursor).trim()
                if (remainingTail.isNotEmpty()) {
                    launchTailPreview(myIdx, remainingTail)
                }
            }

            // Legacy/REST chunk helper
            fun launchStreamingTranslation(myIdx: Int, text: String, isFinal: Boolean) {
                processIncrementalClauses(myIdx, text, isFinal)
            }

            // Decide whether to use DashScope WebSocket real-time streaming ASR
            var wsClient: DashScopeRealtimeAsrClient? = null
            val wsActiveSegIdx = AtomicInteger(0)
            var wsActiveTs = ""

            if (prefs.useRealtimeWsAsr && prefs.dashScopeApiKey.isNotBlank()) {
                val primary = prefs.dashScopeAsrModel.ifBlank { "fun-asr-realtime" }
                val candidates = linkedSetOf(
                    primary,
                    "fun-asr-realtime",
                    "qwen-audio-3.1-asr-flash-streaming"
                ).toList()
                var lastErr = ""
                for (candModel in candidates) {
                    _status.value = "⚡ 正在连接百炼流式语音 ($candModel)..."
                    val client = DashScopeRealtimeAsrClient(
                        apiKey = prefs.dashScopeApiKey,
                        model = candModel,
                        sampleRate = sampleRate,
                        onResult = { text, sentenceEnd, latMs ->
                            var curIdx = wsActiveSegIdx.get()
                            if (curIdx == 0) {
                                curIdx = segCounter.incrementAndGet()
                                wsActiveSegIdx.set(curIdx)
                                wsActiveTs = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                            }
                            val prevTrans = _segments.value.firstOrNull { it.index == curIdx }?.translation ?: ""
                            val prevTrMs = _segments.value.firstOrNull { it.index == curIdx }?.translateMs ?: 0L
                            val seg = LiveSegment(
                                index = curIdx,
                                timestamp = wsActiveTs,
                                transcript = text,
                                translation = prevTrans,
                                translating = enableTranslate && (sentenceEnd || prevTrans.isBlank()),
                                isPartial = !sentenceEnd,
                                asrMs = latMs,
                                translateMs = prevTrMs
                            )
                            upsertSegment(seg)
                            if (sentenceEnd) {
                                wsActiveSegIdx.set(0)
                                launchStreamingTranslation(curIdx, text, isFinal = true)
                            } else {
                                launchStreamingTranslation(curIdx, text, isFinal = false)
                            }
                        },
                        onError = { errMsg ->
                            _status.value = "百炼流式提示: $errMsg"
                        }
                    )
                    val connRes = client.connectAndStart(timeoutSec = 6)
                    if (connRes.isSuccess) {
                        Log.i("XiaoLive", "DashScope WS connected! model=$candModel, source=$source, trModel=${prefs.dashScopeTranslateModel}")
                        wsClient = client
                        if (candModel != prefs.dashScopeAsrModel) {
                            prefs.dashScopeAsrModel = candModel
                        }
                        break
                    } else {
                        lastErr = connRes.exceptionOrNull()?.message ?: "连接失败"
                        Log.w("XiaoLive", "DashScope model $candModel failed: $lastErr")
                    }
                }
                if (wsClient == null) {
                    _status.value = "百炼连接失败($lastErr)，已自动切换分段模式"
                }
            }

            val chunkBuf = ByteArrayOutputStream()
            val wsSendBuf = ByteArrayOutputStream()
            val wsPacketBytes = 3200 // 100 ms @ 16kHz 16-bit mono
            val minChunkBytes = (bytesPerSec * 1.0).toInt()
            val maxChunkBytes = (bytesPerSec * 3.0).toInt()
            val silenceRmsThreshold = 240.0
            var silentMs = 0

            fun dispatchRestChunkIfReady(force: Boolean = false) {
                if (wsClient != null) return
                val data = chunkBuf.toByteArray()
                chunkBuf.reset()
                silentMs = 0
                if (data.size < bytesPerSec / 3) return
                if (!force && CryptoUtils.computePcm16Rms(data) < 110.0) return

                val myIdx = segCounter.incrementAndGet()
                val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                val wav = CryptoUtils.wrapPcmAsWav(data, sampleRate)
                if (prefs.asrApiKey.isBlank() && prefs.asrUrl.contains("siliconflow|openai|groq".toRegex())) {
                    _status.value = "录音中（未配转写 Key，停止后会保存 WAV；到「设置」填 Key 可实时转文字/翻译）"
                    return
                }
                sttDispatcher.launch {
                    val tAsr0 = System.currentTimeMillis()
                    val trRes = speech.transcribeWav(wav, "chunk_$myIdx.wav")
                    val asrMs = System.currentTimeMillis() - tAsr0
                    val text = trRes.getOrNull()?.trim().orEmpty()
                    if (text.isEmpty()) return@launch

                    val initialSeg = LiveSegment(
                        index = myIdx,
                        timestamp = ts,
                        transcript = text,
                        translation = "",
                        translating = enableTranslate,
                        isPartial = false,
                        asrMs = asrMs
                    )
                    upsertSegment(initialSeg)
                    launchStreamingTranslation(myIdx, text, isFinal = true)
                }
            }

            val silenceZeros = ByteArray(1280)
            fun feedAudioFrame(buf: ByteArray, n: Int, isPhoneMic: Boolean) {
                // Echo suppression for face-to-face simultaneous interpretation:
                // When phone speaker is speaking TTS (plus 250ms tail), send silence to ASR so it never translates itself!
                val suppressEcho = isPhoneMic && (ttsSpeaking || (System.currentTimeMillis() - ttsEndedAtMs < 250L))
                val effectiveBuf = if (suppressEcho) silenceZeros else buf
                val effectiveN = if (suppressEcho) n.coerceAtMost(silenceZeros.size) else n

                fullPcm.write(effectiveBuf, 0, effectiveN)
                val rms = if (suppressEcho) 0.0 else CryptoUtils.computePcm16Rms(buf, n)
                _rmsLevel.value = (rms / 6000.0).coerceIn(0.0, 1.0).toFloat()

                val ws = wsClient
                if (ws != null && ws.isAlive()) {
                    wsSendBuf.write(effectiveBuf, 0, effectiveN)
                    if (wsSendBuf.size() >= wsPacketBytes) {
                        val pkt = wsSendBuf.toByteArray()
                        wsSendBuf.reset()
                        ws.sendPcm(pkt, pkt.size)
                    }
                } else {
                    if (ws != null && !ws.isAlive()) {
                        wsClient = null
                    }
                    chunkBuf.write(effectiveBuf, 0, effectiveN)
                    if (rms < silenceRmsThreshold) silentMs += 40 else silentMs = 0
                    if ((chunkBuf.size() >= minChunkBytes && silentMs >= 360) ||
                        chunkBuf.size() >= maxChunkBytes
                    ) {
                        dispatchRestChunkIfReady()
                    }
                }
            }

            val modeBadge = if (wsClient != null) "⚡ 百炼实时流式" else "分段转写"

            try {
                if (source == LiveAudioSource.ESP32_MIC) {
                    _status.value = "正在连接 ESP32 实时麦克风流..."
                    val conn = api.openLiveAudioStream(alsoSaveOnEsp32Sd)
                    if (conn.isFailure) {
                        _status.value = "连接失败: ${conn.exceptionOrNull()?.message}"
                        _running.value = false
                        return@launch
                    }
                    val (resp, stream) = conn.getOrThrow()
                    _status.value = "$modeBadge · 同录同译中 (ESP32 麦克风)"
                    val readBuf = ByteArray(1280) // 40ms
                    resp.use {
                        while (isActive && _running.value) {
                            val n = stream.read(readBuf)
                            if (n <= 0) break
                            feedAudioFrame(readBuf, n, isPhoneMic = false)
                        }
                    }
                } else {
                    _status.value = "$modeBadge · 同录同译中 (手机麦克风)"
                    val minBuf = AudioRecord.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(3200)
                    val recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    )
                    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                        _status.value = "手机麦克风初始化失败（请授予录音权限）"
                        _running.value = false
                        return@launch
                    }
                    val readBuf = ByteArray(1280)
                    recorder.startRecording()
                    try {
                        while (isActive && _running.value) {
                            val n = recorder.read(readBuf, 0, readBuf.size)
                            if (n > 0) {
                                feedAudioFrame(readBuf, n, isPhoneMic = true)
                            }
                        }
                    } finally {
                        try {
                            recorder.stop()
                            recorder.release()
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    _status.value = "中断: ${e.message}"
                }
            } finally {
                // Wrap ALL post-stop suspend work in NonCancellable so stop() cancellation NEVER aborts WAV saving!
                withContext(NonCancellable) {
                    val ws = wsClient
                    if (ws != null) {
                        if (wsSendBuf.size() > 0) {
                            val rem = wsSendBuf.toByteArray()
                            wsSendBuf.reset()
                            ws.sendPcm(rem, rem.size)
                        }
                        ws.finishAndClose(1200L)
                    } else {
                        dispatchRestChunkIfReady(force = true)
                    }
                    delay(1200)
                    clauseQueue.close()
                    clauseConsumerJob.cancel()
                    sttDispatcher.cancel()
                    val pcmAll = fullPcm.toByteArray()
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                    val prefix = if (source == LiveAudioSource.PHONE_MIC) "phone_mic" else "esp32_live"
                    val fname = "${prefix}_$stamp.wav"
                    var savedDesc = ""
                    if (saveToPhone && pcmAll.isNotEmpty()) {
                        val wavAll = CryptoUtils.wrapPcmAsWav(pcmAll, sampleRate)
                        val exp = speech.exportWavToPhone(fname, wavAll)
                        savedDesc = exp.getOrElse { "保存失败: ${it.message}" }
                        _lastSavedFile.value = savedDesc
                    }
                    val segs = _segments.value
                    if (segs.isNotEmpty()) {
                        val origAll = segs.joinToString("\n") { "[${it.timestamp}] ${it.transcript}" }
                        val trAll = segs.filter { it.translation.isNotBlank() }
                            .joinToString("\n") { "[${it.timestamp}] ${it.translation}" }
                        prefs.saveTranscript(
                            TranscriptRecord(
                                audioName = fname,
                                transcript = origAll,
                                translation = trAll,
                                targetLang = targetLang
                            )
                        )
                        _status.value = if (savedDesc.isNotBlank()) {
                            "✅ 已保存录音 ($savedDesc) 并归档文稿"
                        } else {
                            "✅ 已归档文稿至「文字稿查看器」: $fname"
                        }
                    } else if (savedDesc.isNotBlank()) {
                        _status.value = "✅ 录音已保存到手机: $savedDesc"
                    } else {
                        _status.value = "已停止"
                    }
                    _rmsLevel.value = 0f
                    _running.value = false
                }
            }
        }
    }

    fun stop() {
        _running.value = false
        recordJob?.cancel()
    }

    fun formatBilingualReport(): String {
        return _segments.value.joinToString("\n\n") { seg ->
            buildString {
                append("[${seg.timestamp}] ${seg.transcript}")
                if (seg.translation.isNotBlank()) {
                    append("\n译文: ${seg.translation}")
                }
            }
        }
    }
}
