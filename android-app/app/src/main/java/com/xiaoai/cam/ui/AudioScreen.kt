package com.xiaoai.cam.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.xiaoai.cam.data.*
import com.xiaoai.cam.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun AudioScreen(
    prefs: SecurePrefs,
    ble: BleManager,
    api: ApiClient,
    speech: SpeechTranslateService,
    liveRecorder: LiveTranscribeRecorder,
    onRequestMicPermission: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bleAuthed by ble.authed.collectAsState()
    var subTab by remember { mutableStateOf(0) } // 0 = 实时同译工作台, 1 = 设备录音与历史WAV(第二级)
    var deviceRecording by remember { mutableStateOf(false) }
    var deviceRecBusy by remember { mutableStateOf(false) }

    // Live Record + Transcribe + Translate state
    val liveRunning by liveRecorder.running.collectAsState()
    val liveStatus by liveRecorder.status.collectAsState()
    val liveRms by liveRecorder.rmsLevel.collectAsState()
    val liveSegments by liveRecorder.segments.collectAsState()
    val liveLastSaved by liveRecorder.lastSavedFile.collectAsState()
    var liveSource by remember { mutableStateOf(LiveAudioSource.ESP32_MIC) }
    var liveTranslateOn by remember { mutableStateOf(true) }
    var liveSaveOnEsp32 by remember { mutableStateOf(true) }
    var liveSaveToPhone by remember { mutableStateOf(true) }
    var autoSpeakTts by remember { mutableStateOf(true) }
    var ttsSpeed by remember { mutableStateOf(1.1f) } // 0.9f 慢速, 1.1f 标准同传, 1.3f 极速
    var ttsSpeakingNow by remember { mutableStateOf(false) }
    val validLangs = remember { listOf("中文", "English", "日本語", "한국어") }
    var targetLang by remember {
        val saved = prefs.targetLanguage
        val init = if (saved in validLangs) saved else "中文"
        if (init != saved) prefs.targetLanguage = init
        mutableStateOf(init)
    }
    // Live Subtitle Theater display preferences
    var subtitleFontScale by remember { mutableStateOf(1) } // 0=小, 1=中, 2=大
    var subtitleOnlyTrans by remember { mutableStateOf(false) }
    var showFullscreenSubtitle by remember { mutableStateOf(false) }

    // Simultaneous Interpreter TTS (loudspeaker media stream + echo-gate + zero-lag flush)
    var ttsReady by remember { mutableStateOf(false) }
    val tts = remember {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context) { st ->
            ttsReady = (st == TextToSpeech.SUCCESS)
            Log.i("XiaoLive", "TTS init status=$st ready=$ttsReady defaultEngine=${engine?.defaultEngine}")
            if (ttsReady) {
                try {
                    engine?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            ttsSpeakingNow = true
                            liveRecorder.setTtsSpeaking(true)
                        }
                        override fun onDone(utteranceId: String?) {
                            ttsSpeakingNow = false
                            liveRecorder.setTtsSpeaking(false)
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            ttsSpeakingNow = false
                            liveRecorder.setTtsSpeaking(false)
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            ttsSpeakingNow = false
                            liveRecorder.setTtsSpeaking(false)
                        }
                    })
                } catch (_: Exception) {}
            }
        }
        engine
    }

    fun detectTtsLocale(text: String): Locale {
        val hasKana = text.any { it in '\u3040'..'\u30FF' }
        val hasHangul = text.any { it in '\uAC00'..'\uD7AF' || it in '\u1100'..'\u11FF' }
        val hasCjk = text.any { it in '\u4E00'..'\u9FFF' }
        val hasLatin = text.any { it in 'a'..'z' || it in 'A'..'Z' }
        return when {
            hasHangul -> Locale.KOREA
            hasKana -> Locale.JAPAN
            hasCjk -> Locale.CHINA
            hasLatin -> Locale.US
            else -> when (targetLang) {
                "日本語" -> Locale.JAPAN
                "한국어" -> Locale.KOREA
                "中文" -> Locale.CHINA
                else -> Locale.US
            }
        }
    }

    fun speakTranslation(text: String, flush: Boolean = true) {
        if (!autoSpeakTts || !ttsReady || text.isBlank()) {
            Log.w("XiaoLive", "skip TTS: auto=$autoSpeakTts ready=$ttsReady blank=${text.isBlank()}")
            return
        }
        try {
            val loc = detectTtsLocale(text)
            val langRes = tts.setLanguage(loc)
            if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.w("XiaoLive", "TTS lang $loc unavailable ($langRes), fallback to Locale.getDefault()")
                tts.setLanguage(Locale.getDefault())
            }
            tts.setSpeechRate(ttsSpeed)
            val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val rc = tts.speak(text, mode, null, "tr_${System.currentTimeMillis()}")
            Log.i("XiaoLive", "TTS speak(loc=$loc, flush=$flush, rc=$rc): ${text.take(40)}")
        } catch (e: Exception) {
            Log.e("XiaoLive", "TTS speak err: ${e.message}")
        }
    }

    fun stopSpeakingNow() {
        try { tts.stop() } catch (_: Exception) {}
        ttsSpeakingNow = false
        liveRecorder.setTtsSpeaking(false)
    }

    // SD Card WAV list & batch transcript/translation cache
    var audios by remember { mutableStateOf<List<AudioItem>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var statusMsg by remember { mutableStateOf("") }
    var transcripts by remember { mutableStateOf(prefs.getTranscriptMap().toMap()) }
    var busyItem by remember { mutableStateOf("") }
    var showTranscripts by remember { mutableStateOf(false) }
    var multiSelect by remember { mutableStateOf(false) }
    var pickedAudios by remember { mutableStateOf<Set<String>>(emptySet()) }
    var batchBusy by remember { mutableStateOf(false) }

    // Native ExoPlayer using authenticated OkHttpClient (supports Bearer Token + HTTP 206 Range scrubbing)
    val player = remember { ExoPlayer.Builder(context).build() }
    val okFactory = remember { OkHttpDataSource.Factory(api.authedHttpClient) }
    var playingName by remember { mutableStateOf("") }
    var isPlaying by remember { mutableStateOf(false) }
    var posMs by remember { mutableStateOf(0L) }
    var durMs by remember { mutableStateOf(0L) }

    DisposableEffect(Unit) {
        onDispose {
            player.release()
            try { tts.stop(); tts.shutdown() } catch (_: Exception) {}
        }
    }

    // Auto-refresh saved transcripts when a live recording session finishes and archives itself
    var wasLiveRunning by remember { mutableStateOf(false) }
    LaunchedEffect(liveRunning) {
        if (wasLiveRunning && !liveRunning) {
            delay(400)
            transcripts = prefs.getTranscriptMap().toMap()
        }
        wasLiveRunning = liveRunning
    }

    LaunchedEffect(playingName) {
        while (playingName.isNotEmpty()) {
            isPlaying = player.isPlaying
            posMs = player.currentPosition.coerceAtLeast(0L)
            durMs = player.duration.coerceAtLeast(0L)
            delay(350)
        }
    }

    fun playAudio(name: String) {
        scope.launch {
            if (prefs.sessionToken.isBlank()) api.login()
            playingName = name
            val src = ProgressiveMediaSource.Factory(okFactory)
                .createMediaSource(MediaItem.fromUri(api.audioUrl(name)))
            player.setMediaSource(src)
            player.prepare()
            player.playWhenReady = true
        }
    }

    fun loadAudios() {
        scope.launch {
            api.fetchStatus().onSuccess { st ->
                deviceRecording = st.audio.recording
            }
            api.fetchAudios(1, 50)
                .onSuccess {
                    audios = it.items
                    total = it.total
                    statusMsg = "SD 卡共 $total 段 WAV 录音"
                }
                .onFailure { statusMsg = "读取录音列表失败（请先唤醒 Wi-Fi）: ${it.message}" }
        }
    }

    LaunchedEffect(Unit) { loadAudios() }

    fun speakLineNow(text: String) {
        if (!ttsReady || text.isBlank()) return
        try {
            tts.language = detectTtsLocale(text)
            tts.setSpeechRate(ttsSpeed)
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "line_${System.currentTimeMillis()}")
        } catch (_: Exception) {}
    }

    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("subtitle", text))
        statusMsg = "已复制字幕到剪贴板"
    }

    // Full-Screen Live Bilingual Subtitle Teleprompter
    if (showFullscreenSubtitle) {
        FullscreenSubtitleDialog(
            liveRunning = liveRunning,
            liveRms = liveRms,
            targetLang = targetLang,
            segments = liveSegments,
            fontScale = subtitleFontScale,
            onlyTrans = subtitleOnlyTrans,
            autoSpeak = autoSpeakTts,
            ttsSpeaking = ttsSpeakingNow,
            onFontScaleChange = { subtitleFontScale = it },
            onOnlyTransChange = { subtitleOnlyTrans = it },
            onAutoSpeakChange = { on ->
                autoSpeakTts = on
                if (!on) stopSpeakingNow()
            },
            onToggleRun = {
                if (liveRunning) {
                    liveRecorder.stop()
                } else {
                    if (liveSource == LiveAudioSource.PHONE_MIC) onRequestMicPermission()
                    liveRecorder.start(
                        scope = scope,
                        source = liveSource,
                        enableTranslate = liveTranslateOn,
                        targetLang = targetLang,
                        alsoSaveOnEsp32Sd = liveSaveOnEsp32,
                        saveToPhone = liveSaveToPhone,
                        onNewTranslation = { spoken, flush -> speakTranslation(spoken, flush) }
                    )
                }
            },
            onSpeakLine = { speakLineNow(it) },
            onDismiss = { showFullscreenSubtitle = false }
        )
    }

    // ===== Full-screen transcript viewer (shows all saved recordings' text) =====
    if (showTranscripts) {
        TranscriptViewerScreen(
            transcripts = transcripts.values.sortedByDescending { it.updatedAt },
            onDismiss = { showTranscripts = false; loadAudios() },
            onDelete = { name ->
                prefs.deleteTranscript(name)
                transcripts = prefs.getTranscriptMap().toMap()
            },
            onShare = { rec ->
                val text = buildString {
                    append("文件: ${rec.audioName}\n")
                    append("时间: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(rec.updatedAt))}\n\n")
                    append("原文:\n${rec.transcript.ifBlank { "(未识别到语音)" }}\n\n")
                    if (rec.translation.isNotBlank()) append("译文 (${rec.targetLang}):\n${rec.translation}")
                }
                speech.shareText("${rec.audioName} 转写与翻译", text)
            },
            speech = speech
        )
        return
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp)) {
        // ===== 二级分栏切换胶囊：实时同译 | 设备录音 =====
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(ObsidianCard)
                .border(1.dp, HairlineBorder, RoundedCornerShape(16.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf(
                0 to "🎙️ 实时同译",
                1 to "🎧 设备录音 (${if (total > 0) total else audios.size})"
            ).forEach { (idx, label) ->
                val active = subTab == idx
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (active) Brush.horizontalGradient(listOf(NeonCyan.copy(alpha = 0.24f), NeonViolet.copy(alpha = 0.24f)))
                            else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                        )
                        .clickable {
                            subTab = idx
                            if (idx == 1) loadAudios()
                        }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (active) NeonCyan else TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (subTab == 0) {
                // ===== 二级页 1：实时同译控制台 + 文字稿查看器 =====
                item {
                    val savedCount = transcripts.size
                    val translatedCount = transcripts.values.count { it.translation.isNotBlank() }
                    GlowCard(
                        modifier = Modifier.fillMaxWidth(),
                        highlighted = savedCount > 0,
                        onClick = { showTranscripts = true }
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                Icons.Default.Description,
                                contentDescription = null,
                                tint = NeonCyan,
                                modifier = Modifier.size(32.dp)
                            )
                            Column(Modifier.weight(1f)) {
                                Text("📄 文字稿查看器", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                                Text(
                                    if (savedCount > 0) "已归档 $savedCount 段录音文稿（$translatedCount 段含译文），点击查看/搜索/导出"
                                    else "暂无文字稿 · 转写或实时同译结束后自动归档于此",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = NeonCyan)
                        }
                    }
                }

                // 实时「同录 + 同转 + 同译」工作台
                item {
                    GlowCard(
                        modifier = Modifier.fillMaxWidth(),
                        highlighted = true
                    ) {
                        SectionHeader(
                            icon = Icons.Default.GraphicEq,
                            title = "实时同录 · 同转 · 同译工作台",
                            accent = if (liveRunning) NeonCoral else NeonCyan,
                            trailing = {
                                if (liveRunning) {
                                    PulsingDot(NeonCoral, size = 8.dp)
                                }
                            }
                        )
                        Text(liveStatus, style = MaterialTheme.typography.bodySmall, color = if (liveRunning) NeonCyan else TextSecondary)
                        AudioWaveformBars(rms = liveRms, active = liveRunning)

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        LiveAudioSource.values().forEach { src ->
                            FilterChip(
                                selected = liveSource == src,
                                onClick = { if (!liveRunning) liveSource = src },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                label = { Text(if (src == LiveAudioSource.ESP32_MIC) "ESP32 麦克风" else "手机麦克风") },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = liveTranslateOn, onCheckedChange = { liveTranslateOn = it })
                            Spacer(Modifier.width(4.dp))
                            Text("实时翻译", style = MaterialTheme.typography.bodySmall)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = autoSpeakTts,
                                onCheckedChange = { on ->
                                    autoSpeakTts = on
                                    if (!on) stopSpeakingNow()
                                }
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                if (ttsSpeakingNow) "🔊 播报中" else "同声朗读译文",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (ttsSpeakingNow) NeonGreen else if (autoSpeakTts) NeonCyan else TextSecondary,
                                fontWeight = if (autoSpeakTts) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                    if (autoSpeakTts) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("播报语速", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                            listOf(0.9f to "慢速", 1.1f to "标准", 1.3f to "极速").forEach { (spd, lb) ->
                                FilterChip(
                                    selected = ttsSpeed == spd,
                                    onClick = { ttsSpeed = spd },
                                    label = { Text(lb, fontSize = 11.sp) }
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            if (ttsSpeakingNow) {
                                TextButton(
                                    onClick = { stopSpeakingNow() },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) { Text("静音", color = NeonCoral, fontSize = 11.sp) }
                            } else {
                                TextButton(
                                    onClick = {
                                        val sample = when (targetLang) {
                                            "English" -> "Hello, live translation audio is ready."
                                            "日本語" -> "こんにちは、同時通訳の音声テストです。"
                                            "한국어" -> "안녕하세요, 동시통역 음성 테스트입니다."
                                            else -> "你好，同声传译语音播报已就绪。"
                                        }
                                        speakLineNow(sample)
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) { Text("🔊 试音", color = NeonCyan, fontSize = 11.sp) }
                            }
                        }
                    }
                    if (liveSource == LiveAudioSource.ESP32_MIC) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = liveSaveOnEsp32, onCheckedChange = { liveSaveOnEsp32 = it })
                            Spacer(Modifier.width(6.dp))
                            Text("同步在 ESP32 SD 卡保留原音 WAV", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = liveSaveToPhone, onCheckedChange = { liveSaveToPhone = it })
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (liveSource == LiveAudioSource.PHONE_MIC)
                                "保存手机麦克风录音到手机 (Music/XiaoAICam)"
                            else
                                "同步保存录音副本到手机 (Music/XiaoAICam)",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (liveLastSaved.isNotBlank() && !liveRunning) {
                        Text(
                            "💾 已保存手机录音: $liveLastSaved",
                            style = MaterialTheme.typography.bodySmall,
                            color = NeonGreen
                        )
                    }

                    Text(
                        "面对面互译语言（说中文→翻成外语读出 · 说外语→翻成中文读出，运行中可秒切）",
                        style = MaterialTheme.typography.labelSmall,
                        color = NeonCyan
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf("中文", "English", "日本語", "한국어").forEach { lang ->
                            FilterChip(
                                selected = targetLang == lang,
                                onClick = {
                                    targetLang = lang
                                    prefs.targetLanguage = lang
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                label = { Text(lang, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        NeonGradientButton(
                            text = if (liveRunning) "停止并归档文稿" else "开始同录同转同译",
                            icon = if (liveRunning) Icons.Default.Stop else Icons.Default.Mic,
                            colors = if (liveRunning) listOf(NeonCoral, Color(0xFFFF758C)) else listOf(NeonCyan, NeonViolet),
                            onClick = {
                                if (liveRunning) {
                                    liveRecorder.stop()
                                } else {
                                    if (liveSource == LiveAudioSource.PHONE_MIC) onRequestMicPermission()
                                    liveRecorder.start(
                                        scope = scope,
                                        source = liveSource,
                                        enableTranslate = liveTranslateOn,
                                        targetLang = targetLang,
                                        alsoSaveOnEsp32Sd = liveSaveOnEsp32,
                                        saveToPhone = liveSaveToPhone,
                                        onNewTranslation = { spoken, flush -> speakTranslation(spoken, flush) }
                                    )
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        if (liveSegments.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { speech.shareText("实时同译文稿", liveRecorder.formatBilingualReport()) },
                                shape = RoundedCornerShape(14.dp)
                            ) { Text("导出") }
                        }
                    }
                }
            }
        }

                // ===== 影院级实时双语字幕台 =====
                if (liveRunning || liveSegments.isNotEmpty()) {
                    item {
                        val trSize = when (subtitleFontScale) { 0 -> 17.sp; 2 -> 25.sp; else -> 21.sp }
                        val origSize = when (subtitleFontScale) { 0 -> 12.sp; 2 -> 16.sp; else -> 14.sp }
                        val latest = liveSegments.lastOrNull()
                        val history = if (liveSegments.size > 1) liveSegments.dropLast(1).takeLast(12).reversed() else emptyList()

                        GlowCard(highlighted = true, modifier = Modifier.fillMaxWidth()) {
                            // Header bar + Fullscreen Teleprompter trigger
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(Icons.Default.Subtitles, null, tint = NeonCyan, modifier = Modifier.size(18.dp))
                                    Text("实时双语字幕台", fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 15.sp)
                                    if (liveSegments.isNotEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(NeonCyan.copy(alpha = 0.16f))
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text("${liveSegments.size} 句", color = NeonCyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                                FilledTonalButton(
                                    onClick = { showFullscreenSubtitle = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = NeonViolet.copy(alpha = 0.24f),
                                        contentColor = Color(0xFFDCC8FF)
                                    )
                                ) {
                                    Icon(Icons.Default.Fullscreen, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text("全屏字幕", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }

                            // Display controls: Font Size + Bilingual/Trans-only
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                listOf(0 to "小字", 1 to "中字", 2 to "大字").forEach { (sc, lb) ->
                                    FilterChip(
                                        selected = subtitleFontScale == sc,
                                        onClick = { subtitleFontScale = sc },
                                        label = { Text(lb, fontSize = 11.sp) }
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                FilterChip(
                                    selected = subtitleOnlyTrans,
                                    onClick = { subtitleOnlyTrans = !subtitleOnlyTrans },
                                    label = { Text(if (subtitleOnlyTrans) "仅译文" else "双语对照", fontSize = 11.sp) }
                                )
                            }

                            // Featured NOW Spotlight Stage
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color(0xFF070C18), Color(0xFF0E172A))
                                        )
                                    )
                                    .border(
                                        1.2.dp,
                                        Brush.linearGradient(listOf(NeonCyan.copy(alpha = 0.7f), NeonViolet.copy(alpha = 0.7f))),
                                        RoundedCornerShape(14.dp)
                                    )
                                    .padding(14.dp)
                            ) {
                                if (latest == null) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)
                                    ) {
                                        PulsingDot(NeonCyan, size = 10.dp)
                                        Text("🎙️ 正在实时聆听，说话瞬间即逐字出字幕...", color = TextSecondary, fontSize = 13.sp)
                                    }
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .background(NeonCyan.copy(alpha = 0.2f))
                                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                                ) {
                                                    Text(
                                                        if (latest.isPartial) "LIVE · 正在说" else "NOW · ${latest.timestamp}",
                                                        color = if (latest.isPartial) NeonGreen else NeonCyan,
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }
                                                if (latest.asrMs > 0) {
                                                    val latText = if (latest.translateMs > 0) "⚡ 转${latest.asrMs}ms · 译${latest.translateMs}ms" else "⚡ 转${latest.asrMs}ms"
                                                    Text(latText, color = NeonGreen, fontSize = 10.sp)
                                                }
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                                val speakTarget = latest.translation.ifBlank { latest.transcript }
                                                IconButton(onClick = { speakLineNow(speakTarget) }, modifier = Modifier.size(28.dp)) {
                                                    Icon(Icons.Default.VolumeUp, contentDescription = "朗读", tint = NeonCyan, modifier = Modifier.size(16.dp))
                                                }
                                                IconButton(onClick = { copyToClipboard("${latest.transcript}\n${latest.translation}".trim()) }, modifier = Modifier.size(28.dp)) {
                                                    Icon(Icons.Default.ContentCopy, contentDescription = "复制", tint = TextSecondary, modifier = Modifier.size(15.dp))
                                                }
                                            }
                                        }

                                        if (!subtitleOnlyTrans) {
                                            Text(
                                                if (latest.isPartial) "${latest.transcript} ▍" else latest.transcript,
                                                color = if (latest.translation.isNotBlank() || latest.translating) TextSecondary else TextPrimary,
                                                fontSize = origSize,
                                                lineHeight = origSize * 1.35f
                                            )
                                        }
                                        when {
                                            latest.translation.isNotBlank() -> {
                                                Text(
                                                    if (latest.translating) "${latest.translation} ▍" else latest.translation,
                                                    color = Color.White,
                                                    fontSize = trSize,
                                                    fontWeight = FontWeight.Bold,
                                                    lineHeight = trSize * 1.32f
                                                )
                                            }
                                            latest.translating -> {
                                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = NeonCyan)
                                                    Text("正在流式生成${targetLang}译文...", color = NeonCyan, fontSize = 13.sp)
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Scrollable History Dialogue Bubbles (newest first below NOW)
                            if (history.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("历史字幕（点击喇叭可重听）", color = TextSecondary, fontSize = 11.sp)
                                    history.forEach { seg ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(ObsidianCardAlt)
                                                .border(1.dp, HairlineBorder.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.Top,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .width(3.dp)
                                                    .height(34.dp)
                                                    .clip(RoundedCornerShape(2.dp))
                                                    .background(NeonViolet.copy(alpha = 0.8f))
                                            )
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(seg.timestamp, color = TextSecondary, fontSize = 10.sp)
                                                if (!subtitleOnlyTrans) {
                                                    Text(seg.transcript, color = TextSecondary, fontSize = (origSize.value - 1f).coerceAtLeast(11f).sp)
                                                }
                                                if (seg.translation.isNotBlank()) {
                                                    Text(seg.translation, color = TextPrimary, fontSize = (trSize.value - 4f).coerceAtLeast(14f).sp, fontWeight = FontWeight.Medium)
                                                } else if (seg.translating) {
                                                    Text("翻译中...", color = NeonCyan, fontSize = 11.sp)
                                                }
                                            }
                                            IconButton(
                                                onClick = { speakLineNow(seg.translation.ifBlank { seg.transcript }) },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Icon(Icons.Default.VolumeUp, contentDescription = "朗读", tint = NeonCyan.copy(alpha = 0.8f), modifier = Modifier.size(16.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // ===== 二级页 2：ESP32 设备独立录音 + 历史 WAV 列表 =====
                item {
                    GlowCard(highlighted = deviceRecording, modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (deviceRecording) PulsingDot(NeonCoral, size = 8.dp)
                            Text(
                                if (deviceRecording) "ESP32 设备正在录制 WAV..." else "ESP32 设备独立录音",
                                fontWeight = FontWeight.Bold,
                                color = if (deviceRecording) NeonCoral else TextPrimary
                            )
                        }
                        Text(
                            if (deviceRecording) "板载麦克风直存 SD 卡中，点击右侧停止并刷新列表"
                            else "不走实时转写，仅控制板载麦克风直录高清 WAV 存 SD 卡",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    FilledTonalButton(
                        enabled = !deviceRecBusy,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (deviceRecording) NeonCoral.copy(alpha = 0.25f) else NeonCyan.copy(alpha = 0.16f),
                            contentColor = if (deviceRecording) NeonCoral else NeonCyan
                        ),
                        onClick = {
                            scope.launch {
                                deviceRecBusy = true
                                val wantOn = !deviceRecording
                                api.setRecording(wantOn)
                                    .onSuccess {
                                        deviceRecording = wantOn
                                        statusMsg = if (wantOn) "🎙️ 设备已开始独立录音" else "✅ 设备录音已停止并保存至 SD 卡"
                                        if (!wantOn) {
                                            delay(350)
                                            loadAudios()
                                        }
                                    }
                                    .onFailure {
                                        if (bleAuthed) {
                                            ble.setRecording(wantOn)
                                            deviceRecording = wantOn
                                            statusMsg = if (wantOn) "已通过蓝牙开启设备录音" else "已通过蓝牙停止设备录音"
                                        } else {
                                            statusMsg = "控制设备录音失败: ${it.message}"
                                        }
                                    }
                                deviceRecBusy = false
                            }
                        }
                    ) {
                        Icon(if (deviceRecording) Icons.Default.Stop else Icons.Default.Mic, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (deviceRecording) "停止录音" else "开始录音")
                    }
                }
            }
        }

        // ===== 2. 原生 WAV 流式播放器条 (HTTP 206 Range 拖拽) =====
        if (playingName.isNotEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = {
                                if (player.isPlaying) player.pause() else player.play()
                            }) {
                                Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null)
                            }
                            Column(Modifier.weight(1f)) {
                                Text("正在播放: $playingName", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${posMs / 1000}s / ${durMs / 1000}s (支持任意拖拽)",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            IconButton(onClick = { player.stop(); playingName = "" }) {
                                Icon(Icons.Default.Close, null)
                            }
                        }
                        if (durMs > 0) {
                            Slider(
                                value = posMs.toFloat().coerceIn(0f, durMs.toFloat()),
                                onValueChange = { player.seekTo(it.toLong()) },
                                valueRange = 0f..durMs.toFloat()
                            )
                        }
                    }
                }
            }
        }

        // ===== 3. 设备 SD 卡 WAV 录音列表 =====
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(statusMsg.ifBlank { "SD 卡录音列表" }, style = MaterialTheme.typography.titleSmall, color = TextPrimary, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        multiSelect = !multiSelect
                        if (!multiSelect) pickedAudios = emptySet()
                    }) { Text(if (multiSelect) "完成" else "多选") }
                    TextButton(onClick = { loadAudios() }) { Text("刷新") }
                }
                if (multiSelect) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                pickedAudios = if (pickedAudios.size == audios.size) emptySet()
                                else audios.map { it.name }.toSet()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) { Text(if (pickedAudios.size == audios.size && audios.isNotEmpty()) "全不选" else "全选", style = MaterialTheme.typography.labelSmall) }

                        FilledTonalButton(
                            enabled = pickedAudios.isNotEmpty() && !batchBusy,
                            onClick = {
                                scope.launch {
                                    batchBusy = true
                                    var okCnt = 0
                                    pickedAudios.forEach { n ->
                                        api.downloadMediaBytes(api.audioUrl(n)).onSuccess { b ->
                                            if (speech.exportWavToPhone(n, b).isSuccess) okCnt++
                                        }
                                    }
                                    statusMsg = "批量导出完成：$okCnt/${pickedAudios.size} 段 WAV"
                                    pickedAudios = emptySet()
                                    multiSelect = false
                                    batchBusy = false
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) { Text("导出(${pickedAudios.size})", style = MaterialTheme.typography.labelSmall) }

                        Button(
                            enabled = pickedAudios.isNotEmpty() && !batchBusy,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            onClick = {
                                scope.launch {
                                    batchBusy = true
                                    var delCnt = 0
                                    pickedAudios.forEach { n ->
                                        if (api.deleteAudio(n).isSuccess) delCnt++
                                    }
                                    statusMsg = "已批量删除 $delCnt 段录音"
                                    pickedAudios = emptySet()
                                    multiSelect = false
                                    batchBusy = false
                                    loadAudios()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) { Text("删除(${pickedAudios.size})", style = MaterialTheme.typography.labelSmall) }
                    }
                    if (batchBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }

        items(audios, key = { it.name }) { item ->
            val rec = transcripts[item.name]
            val isBusy = busyItem == item.name
            val isPicked = pickedAudios.contains(item.name)
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                border = if (isPicked) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (multiSelect) {
                            Checkbox(
                                checked = isPicked,
                                onCheckedChange = {
                                    pickedAudios = if (it) pickedAudios + item.name else pickedAudios - item.name
                                }
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(item.name, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${item.size / 1024} KB · 约 ${"%.1f".format(item.durationSec)} 秒",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FilledTonalIconButton(onClick = { playAudio(item.name) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "播放")
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    busyItem = item.name
                                    api.downloadMediaBytes(api.audioUrl(item.name))
                                        .onSuccess { bytes ->
                                            speech.exportWavToPhone(item.name, bytes)
                                                .onSuccess { statusMsg = "已导出 WAV: $it" }
                                                .onFailure { statusMsg = "导出失败: ${it.message}" }
                                        }
                                        .onFailure { statusMsg = "下载失败: ${it.message}" }
                                    busyItem = ""
                                }
                            },
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) { Text("导出", style = MaterialTheme.typography.labelSmall) }

                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    busyItem = item.name
                                    api.downloadMediaBytes(api.audioUrl(item.name))
                                        .onSuccess { bytes -> speech.shareFile(item.name, bytes, "audio/wav") }
                                        .onFailure { statusMsg = "下载失败: ${it.message}" }
                                    busyItem = ""
                                }
                            },
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) { Text("分享", style = MaterialTheme.typography.labelSmall) }

                        Button(
                            onClick = {
                                scope.launch {
                                    busyItem = item.name
                                    statusMsg = "正在下载并转写 ${item.name}..."
                                    api.downloadMediaBytes(api.audioUrl(item.name))
                                        .onSuccess { bytes ->
                                            speech.transcribeWav(bytes, item.name)
                                                .onSuccess { text ->
                                                    val updated = TranscriptRecord(
                                                        audioName = item.name,
                                                        transcript = text,
                                                        translation = rec?.translation ?: "",
                                                        targetLang = targetLang
                                                    )
                                                    prefs.saveTranscript(updated)
                                                    transcripts = prefs.getTranscriptMap().toMap()
                                                    statusMsg = if (text.isBlank()) {
                                                        "⚠️ 该录音未识别到语音内容（可能是静音或噪音段）"
                                                    } else {
                                                        "✅ 转写完成，结果已显示在下方卡片内"
                                                    }
                                                }
                                                .onFailure { statusMsg = "转写失败: ${it.message}" }
                                        }
                                        .onFailure { statusMsg = "下载失败: ${it.message}" }
                                    busyItem = ""
                                }
                            },
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) { Text("转文字", style = MaterialTheme.typography.labelSmall) }

                        FilledTonalButton(
                            onClick = {
                                scope.launch {
                                    busyItem = item.name
                                    var srcText = rec?.transcript ?: ""
                                    if (srcText.isBlank()) {
                                        statusMsg = "先转写再翻译 ${item.name}..."
                                        val wav = api.downloadMediaBytes(api.audioUrl(item.name)).getOrNull()
                                        if (wav != null) {
                                            srcText = speech.transcribeWav(wav, item.name).getOrElse {
                                                statusMsg = "转写失败: ${it.message}"
                                                ""
                                            }
                                        }
                                    }
                                    if (srcText.isNotBlank()) {
                                        speech.translateText(srcText, targetLang)
                                            .onSuccess { tr ->
                                                val updated = TranscriptRecord(
                                                    audioName = item.name,
                                                    transcript = srcText,
                                                    translation = tr,
                                                    targetLang = targetLang
                                                )
                                                prefs.saveTranscript(updated)
                                                transcripts = prefs.getTranscriptMap().toMap()
                                                statusMsg = "翻译完成 ($targetLang)"
                                            }
                                            .onFailure { statusMsg = "翻译失败: ${it.message}" }
                                    }
                                    busyItem = ""
                                }
                            },
                            enabled = !isBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) { Text("翻译", style = MaterialTheme.typography.labelSmall) }
                    }

                    if (isBusy) LinearProgressIndicator(Modifier.fillMaxWidth())

                    if (rec != null && (rec.transcript.isNotBlank() || rec.translation.isNotBlank())) {
                        Divider()
                        if (rec.transcript.isNotBlank()) {
                            Text("📝 原文: ${rec.transcript}", style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text("📝 原文: (未识别到语音)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (rec.translation.isNotBlank()) {
                            Text(
                                "🌐 译文 (${rec.targetLang}): ${rec.translation}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = {
                                val text = buildString {
                                    append("文件: ${item.name}\n")
                                    if (rec.transcript.isNotBlank()) append("原文:\n${rec.transcript}\n\n")
                                    else append("原文: (未识别到语音)\n\n")
                                    if (rec.translation.isNotBlank()) append("译文 (${rec.targetLang}):\n${rec.translation}")
                                }
                                speech.shareText("${item.name} 转写与翻译", text)
                            }) { Text("导出/分享文本") }
                        }
                    }
                }
            }
        }
            } // end else (subTab == 1)
        } // end LazyColumn
    } // end Column
}

@Composable
private fun FullscreenSubtitleDialog(
    liveRunning: Boolean,
    liveRms: Float,
    targetLang: String,
    segments: List<LiveSegment>,
    fontScale: Int,
    onlyTrans: Boolean,
    autoSpeak: Boolean,
    ttsSpeaking: Boolean,
    onFontScaleChange: (Int) -> Unit,
    onOnlyTransChange: (Boolean) -> Unit,
    onAutoSpeakChange: (Boolean) -> Unit,
    onToggleRun: () -> Unit,
    onSpeakLine: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val listState = rememberLazyListState()
    LaunchedEffect(segments.size, segments.lastOrNull()?.translation) {
        if (segments.isNotEmpty()) {
            listState.animateScrollToItem(segments.lastIndex)
        }
    }

    val trSize = when (fontScale) { 0 -> 22.sp; 2 -> 32.sp; else -> 27.sp }
    val origSize = when (fontScale) { 0 -> 14.sp; 2 -> 19.sp; else -> 16.sp }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF04070F), Color(0xFF0A1120))))
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Top cinema header bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PulsingDot(if (liveRunning) NeonCoral else NeonCyan, size = 10.dp, animate = liveRunning)
                    Text(
                        if (liveRunning) "实时同传 · $targetLang" else "全屏双语字幕",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.FullscreenExit, contentDescription = "退出全屏", tint = NeonCyan)
                }
            }

            AudioWaveformBars(rms = liveRms, active = liveRunning)

            // Main auto-scrolling high-contrast subtitle list
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xFF060B16))
                    .border(1.dp, NeonCyan.copy(alpha = 0.28f), RoundedCornerShape(18.dp))
                    .padding(14.dp)
            ) {
                if (segments.isEmpty()) {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Default.Subtitles, null, tint = NeonCyan.copy(alpha = 0.5f), modifier = Modifier.size(48.dp))
                        Text(
                            if (liveRunning) "正在极速聆听，说话停顿约 0.5 秒出字幕..." else "点击下方开始实时同传字幕",
                            color = TextSecondary,
                            fontSize = 15.sp
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(segments, key = { it.index }) { seg ->
                            val isLatest = seg.index == segments.lastOrNull()?.index
                            Column(
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (isLatest) Color(0xFF0E1B33) else Color(0xFF0A101F))
                                    .border(
                                        if (isLatest) 1.2.dp else 0.5.dp,
                                        if (isLatest) NeonCyan.copy(alpha = 0.7f) else HairlineBorder.copy(alpha = 0.4f),
                                        RoundedCornerShape(14.dp)
                                    )
                                    .clickable { onSpeakLine(seg.translation.ifBlank { seg.transcript }) }
                                    .padding(14.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        if (isLatest) "NOW · ${seg.timestamp}" else seg.timestamp,
                                        color = if (isLatest) NeonCyan else TextSecondary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    if (seg.asrMs > 0) {
                                        val lat = if (seg.translateMs > 0) "⚡ ${seg.asrMs + seg.translateMs}ms" else "⚡ ${seg.asrMs}ms"
                                        Text(lat, color = NeonGreen, fontSize = 11.sp)
                                    }
                                }
                                if (!onlyTrans) {
                                    Text(
                                        if (seg.isPartial) "${seg.transcript} ▍" else seg.transcript,
                                        color = if (isLatest) Color(0xFFBBD0F0) else TextSecondary,
                                        fontSize = origSize,
                                        lineHeight = origSize * 1.35f
                                    )
                                }
                                when {
                                    seg.translation.isNotBlank() -> Text(
                                        if (seg.translating) "${seg.translation} ▍" else seg.translation,
                                        color = if (isLatest) Color.White else Color(0xFFD6E2F5),
                                        fontSize = trSize,
                                        fontWeight = if (isLatest) FontWeight.Bold else FontWeight.Medium,
                                        lineHeight = trSize * 1.3f
                                    )
                                    seg.translating -> Text("✨ 流式翻译中...", color = NeonCyan, fontSize = (trSize.value * 0.75f).sp)
                                }
                            }
                        }
                    }
                }
            }

            // Bottom quick control dock
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = { onFontScaleChange((fontScale + 1) % 3) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(when (fontScale) { 0 -> "小"; 2 -> "大"; else -> "中" }, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { onOnlyTransChange(!onlyTrans) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (onlyTrans) "仅译" else "双语", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { onAutoSpeakChange(!autoSpeak) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    border = BorderStroke(1.dp, if (autoSpeak) NeonGreen else HairlineBorder),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        if (ttsSpeaking) "🔊播报" else if (autoSpeak) "🔊开" else "🔇关",
                        fontSize = 12.sp,
                        color = if (autoSpeak) NeonGreen else TextSecondary
                    )
                }
                NeonGradientButton(
                    text = if (liveRunning) "停止同传" else "开始同传",
                    icon = if (liveRunning) Icons.Default.Stop else Icons.Default.Mic,
                    colors = if (liveRunning) listOf(NeonCoral, Color(0xFFFF758C)) else listOf(NeonCyan, NeonViolet),
                    onClick = onToggleRun,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
