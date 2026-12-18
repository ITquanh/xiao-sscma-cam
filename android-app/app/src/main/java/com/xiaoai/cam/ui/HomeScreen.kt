package com.xiaoai.cam.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.WifiManager
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import com.xiaoai.cam.data.*
import com.xiaoai.cam.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun decodeLiveFrame(bytes: ByteArray): ImageBitmap? {
    val opts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
}

@Composable
fun HomeScreen(
    prefs: SecurePrefs,
    ble: BleManager,
    api: ApiClient,
    imageLoader: ImageLoader,
    onRequestBlePermissions: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bleConnected by ble.connected.collectAsState()
    val bleAuthed by ble.authed.collectAsState()
    val bleScanning by ble.scanning.collectAsState()
    val bleStatusText by ble.statusText.collectAsState()
    val bleStatusJson by ble.bleStatusJson.collectAsState()
    val bleDevices by ble.devices.collectAsState()
    val bleAlerts by ble.alerts.collectAsState()

    var ipInput by remember { mutableStateOf(prefs.deviceIp) }
    var status by remember { mutableStateOf<DeviceStatus?>(null) }
    var previewUrl by remember { mutableStateOf<String?>(null) }
    var liveVideoOn by remember { mutableStateOf(false) }
    var liveFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var liveFps by remember { mutableStateOf(0f) }
    var liveTransport by remember { mutableStateOf("UDP+FEC") }
    var liveTransportMode by remember { mutableStateOf(prefs.liveTransportMode) }
    var liveFecRecovered by remember { mutableStateOf(0) }
    var videoRecording by remember { mutableStateOf(false) }
    var videoRecElapsed by remember { mutableStateOf(0) }
    var videoRecBusy by remember { mutableStateOf(false) }
    var showCamTune by remember { mutableStateOf(false) }
    var camBrightness by remember { mutableStateOf(1f) }
    var camAeLevel by remember { mutableStateOf(2f) }
    var feedback by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun refreshPreviewNow(showMsg: Boolean = true) {
        scope.launch {
            prefs.deviceIp = ipInput
            val res = api.downloadMediaBytes(api.previewUrl())
            res.onSuccess { bytes ->
                if (bytes.size > 200) {
                    val bmp = withContext(Dispatchers.Default) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                    }
                    if (bmp != null) {
                        liveFrame = bmp
                        if (showMsg) feedback = "✅ 预览已刷新（${bytes.size / 1024} KB）"
                    }
                }
            }.onFailure {
                if (showMsg) feedback = "刷新预览失败: ${it.message}"
            }
        }
    }

    fun applyCamTune(bri: Int, ae: Int) {
        scope.launch {
            api.tuneCamera(bri, ae)
                .onSuccess {
                    feedback = "✅ 画面已更新：亮度 ${if (bri > 0) "+$bri" else "$bri"} / 曝光 ${if (ae > 0) "+$ae" else "$ae"}"
                    if (!liveVideoOn) {
                        refreshPreviewNow(showMsg = false)
                    }
                }
                .onFailure { feedback = "调校失败: ${it.message}" }
        }
    }

    // Ultra-low-latency Live Video:
    //   - Acquires Android WIFI_MODE_FULL_LOW_LATENCY lock + BLE LOW_POWER connection priority
    //   - UDP+FEC (2-slot reorder window + 1-packet XOR-FEC zero-RTT recovery)
    //   - Auto-promotes to decoupled Port 82 TCP MJPEG if burst packet loss > 25% or UDP is blocked
    LaunchedEffect(liveVideoOn, liveTransportMode) {
        if (!liveVideoOn) {
            liveFps = 0f
            liveFecRecovered = 0
            return@LaunchedEffect
        }
        prefs.deviceIp = ipInput
        var frameCount = 0
        var windowStart = System.currentTimeMillis()
        var useUdp = (liveTransportMode != "TCP")
        val allowAutoSwitchToTcp = (liveTransportMode == "AUTO")
        var autoPromotedTcp = false

        val wifiLock = try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm?.createWifiLock(mode, "XiaoCam:LiveVideo")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
        ble.setStreamingLowPower(true)

        try {
            while (isActive && liveVideoOn) {
                if (useUdp) {
                    var sock: java.net.DatagramSocket? = null
                    var switchToTcp = false
                    try {
                        val rawIp = ipInput.trim().removePrefix("http://").removeSuffix("/")
                        val espAddr = withContext(Dispatchers.IO) { java.net.InetAddress.getByName(rawIp) }
                        val udpSock = java.net.DatagramSocket(0).apply {
                            receiveBufferSize = 512 * 1024
                            soTimeout = 350
                            try { trafficClass = 0xA0 } catch (_: Exception) {}
                        }
                        sock = udpSock
                        val startRes = api.setUdpVideoStream(true, udpSock.localPort)
                        if (startRes.isFailure) {
                            if (allowAutoSwitchToTcp) {
                                switchToTcp = true
                            } else {
                                delay(300)
                            }
                        } else {
                            withContext(Dispatchers.Main) {
                                liveTransport = "UDP+FEC"
                                liveFecRecovered = 0
                            }
                            val outcome = withContext(Dispatchers.IO) {
                                val frameChannel = kotlinx.coroutines.channels.Channel<Pair<ByteArray, Int>>(
                                    capacity = kotlinx.coroutines.channels.Channel.CONFLATED
                                )
                                var anyDecoded = false
                                val startedAt = System.currentTimeMillis()
                                var lastFrameAt = startedAt

                                val decoderJob = launch(Dispatchers.Default) {
                                    for ((jpgBytes, fecCount) in frameChannel) {
                                        val bmp = decodeLiveFrame(jpgBytes)
                                        if (bmp != null) {
                                            anyDecoded = true
                                            lastFrameAt = System.currentTimeMillis()
                                            frameCount++
                                            val now = System.currentTimeMillis()
                                            val elapsed = now - windowStart
                                            val newFps = if (elapsed >= 800L) {
                                                val f = frameCount * 1000f / elapsed
                                                frameCount = 0
                                                windowStart = now
                                                f
                                            } else null
                                            withContext(Dispatchers.Main) {
                                                liveFrame = bmp
                                                liveFecRecovered = fecCount
                                                if (newFps != null) liveFps = newFps
                                            }
                                        }
                                    }
                                }

                                try {
                                    val rxBuf = ByteArray(1536)
                                    val dp = java.net.DatagramPacket(rxBuf, rxBuf.size)
                                    val pingBytes = "PING".toByteArray()
                                    val pingDp = java.net.DatagramPacket(pingBytes, pingBytes.size, espAddr, 50081)
                                    // Prime LAN return path immediately
                                    try { udpSock.send(pingDp) } catch (_: Exception) {}

                                    val assembler = UdpFrameAssembler()
                                    var lastPingAt = startedAt
                                    var lossWinStart = startedAt
                                    var winStartCompleted = 0L
                                    var winStartDropped = 0L

                                    while (isActive && liveVideoOn) {
                                        val nowLoop = System.currentTimeMillis()
                                        if (nowLoop - lastPingAt >= 2000L) {
                                            lastPingAt = nowLoop
                                            try { udpSock.send(pingDp) } catch (_: Exception) {}
                                        }
                                        // Evaluate rolling 3s burst loss rate in AUTO mode
                                        if (allowAutoSwitchToTcp && nowLoop - lossWinStart >= 3000L) {
                                            val dComp = assembler.completedFrames - winStartCompleted
                                            val dDrop = assembler.droppedFrames - winStartDropped
                                            val total = dComp + dDrop
                                            if (total >= 8L && dDrop * 4L > total) {
                                                return@withContext "SWITCH_TCP"
                                            }
                                            lossWinStart = nowLoop
                                            winStartCompleted = assembler.completedFrames
                                            winStartDropped = assembler.droppedFrames
                                        }

                                        try {
                                            udpSock.receive(dp)
                                        } catch (_: java.net.SocketTimeoutException) {
                                            val nowTo = System.currentTimeMillis()
                                            if (!anyDecoded && nowTo - startedAt >= 2200L) {
                                                return@withContext if (allowAutoSwitchToTcp) "SWITCH_TCP" else "RETRY_UDP"
                                            }
                                            if (anyDecoded && nowTo - lastFrameAt >= 2800L) {
                                                return@withContext if (allowAutoSwitchToTcp) "SWITCH_TCP" else "RETRY_UDP"
                                            }
                                            continue
                                        }

                                        val completed = assembler.feedPacket(rxBuf, dp.length)
                                        if (completed != null) {
                                            frameChannel.trySend(completed.bytes to assembler.fecRecoveredFrames.toInt())
                                        }
                                    }
                                    "STOPPED"
                                } finally {
                                    frameChannel.close()
                                    decoderJob.cancel()
                                }
                            }
                            if (outcome == "SWITCH_TCP" && isActive && liveVideoOn) {
                                switchToTcp = true
                            }
                        }
                    } catch (_: Exception) {
                        if (allowAutoSwitchToTcp) switchToTcp = true else delay(300)
                    } finally {
                        withContext(NonCancellable) {
                            try {
                                val rawIp = ipInput.trim().removePrefix("http://").removeSuffix("/")
                                val espAddr = java.net.InetAddress.getByName(rawIp)
                                val stopBytes = "STOP".toByteArray()
                                sock?.send(java.net.DatagramPacket(stopBytes, stopBytes.size, espAddr, 50081))
                            } catch (_: Exception) {}
                            try { sock?.close() } catch (_: Exception) {}
                            try { api.setUdpVideoStream(false, 0) } catch (_: Exception) {}
                        }
                    }
                    if (switchToTcp) {
                        useUdp = false
                        autoPromotedTcp = true
                    } else {
                        continue
                    }
                }

                // Decoupled Low-Latency Port 82 TCP MJPEG stream (IO read never stalls on JPEG decode/UI!)
                withContext(Dispatchers.Main) {
                    liveTransport = if (autoPromotedTcp) "TCP(自动)" else "TCP"
                }
                val streamRes = api.openLiveVideoStream()
                if (streamRes.isSuccess) {
                    val (resp, rawStream) = streamRes.getOrThrow()
                    try {
                        withContext(Dispatchers.IO) {
                            val frameChannel = kotlinx.coroutines.channels.Channel<ByteArray>(
                                capacity = kotlinx.coroutines.channels.Channel.CONFLATED
                            )
                            val decoderJob = launch(Dispatchers.Default) {
                                for (jpgBytes in frameChannel) {
                                    val bmp = decodeLiveFrame(jpgBytes)
                                    if (bmp != null) {
                                        frameCount++
                                        val now = System.currentTimeMillis()
                                        val elapsed = now - windowStart
                                        val newFps = if (elapsed >= 800L) {
                                            val f = frameCount * 1000f / elapsed
                                            frameCount = 0
                                            windowStart = now
                                            f
                                        } else null
                                        withContext(Dispatchers.Main) {
                                            liveFrame = bmp
                                            if (newFps != null) liveFps = newFps
                                        }
                                    }
                                }
                            }
                            try {
                                resp.use {
                                    val bis = java.io.BufferedInputStream(rawStream, 65536)
                                    fun readHeaderLine(): String? {
                                        val sb = StringBuilder(64)
                                        while (true) {
                                            val b = bis.read()
                                            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                                            if (b == '\n'.code) break
                                            if (b != '\r'.code) sb.append(b.toChar())
                                        }
                                        return sb.toString()
                                    }
                                    while (isActive && liveVideoOn) {
                                        var contentLen = -1
                                        while (true) {
                                            val line = readHeaderLine() ?: return@withContext
                                            if (line.isEmpty()) {
                                                if (contentLen > 0) break
                                            } else if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                                contentLen = line.substringAfter(':').trim().toIntOrNull() ?: -1
                                            }
                                        }
                                        if (contentLen !in 200..400_000) continue
                                        val jpgBytes = ByteArray(contentLen)
                                        var offset = 0
                                        while (offset < contentLen) {
                                            val n = bis.read(jpgBytes, offset, contentLen - offset)
                                            if (n <= 0) return@withContext
                                            offset += n
                                        }
                                        frameChannel.trySend(jpgBytes)
                                    }
                                }
                            } finally {
                                frameChannel.close()
                                decoderJob.cancel()
                            }
                        }
                    } catch (_: Exception) {
                        delay(200)
                    }
                } else {
                    val res = api.downloadMediaBytes(api.previewUrl())
                    res.onSuccess { bytes ->
                        if (bytes.size > 200) {
                            val bmp = withContext(Dispatchers.Default) { decodeLiveFrame(bytes) }
                            if (bmp != null) {
                                liveFrame = bmp
                                frameCount++
                                val now = System.currentTimeMillis()
                                val elapsed = now - windowStart
                                if (elapsed >= 1000L) {
                                    liveFps = frameCount * 1000f / elapsed
                                    frameCount = 0
                                    windowStart = now
                                }
                            }
                        }
                    }.onFailure {
                        delay(300)
                    }
                    delay(30)
                }
            }
        } finally {
            withContext(NonCancellable) {
                ble.setStreamingLowPower(false)
                try {
                    if (wifiLock?.isHeld == true) wifiLock.release()
                } catch (_: Exception) {}
            }
        }
    }

    // Live stopwatch while manually recording video on ESP32-S3
    LaunchedEffect(videoRecording) {
        if (!videoRecording) {
            videoRecElapsed = 0
            return@LaunchedEffect
        }
        while (isActive && videoRecording) {
            delay(1000)
            videoRecElapsed++
            if (videoRecElapsed >= 180) {
                videoRecording = false
                feedback = "✅ 已达 3 分钟安全上限，录像已自动保存至 SD 卡"
            }
        }
    }

    // Automatically stop live video when leaving Home tab so Wi-Fi stays free for Gallery/Audio
    DisposableEffect(Unit) {
        onDispose { liveVideoOn = false }
    }

    fun refreshHttp(alsoLoadPreview: Boolean = false) {
        scope.launch {
            busy = true
            prefs.deviceIp = ipInput
            val res = api.fetchStatus()
            res.onSuccess {
                status = it
                videoRecording = it.video.recording
                if (it.video.recording && it.video.elapsedSec > videoRecElapsed) {
                    videoRecElapsed = it.video.elapsedSec
                }
                camBrightness = it.cam.brightness.coerceIn(-2, 2).toFloat()
                camAeLevel = it.cam.aeLevel.coerceIn(-2, 2).toFloat()
                feedback = "已同步 · v${it.version} (${it.otaSlot}) · AI ${it.ai.inferenceMs}ms"
                if (alsoLoadPreview && liveFrame == null && !liveVideoOn) {
                    refreshPreviewNow(showMsg = false)
                }
            }.onFailure {
                feedback = "HTTP 未就绪: ${it.message}"
            }
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        if (ipInput.isNotBlank()) refreshHttp(alsoLoadPreview = true)
    }
    LaunchedEffect(bleStatusJson) {
        val newIp = bleStatusJson?.get("ip")?.asString ?: ""
        val wifiOn = bleStatusJson?.get("wifi")?.asBoolean ?: false
        if (newIp.isNotBlank()) {
            val changed = (newIp != ipInput)
            ipInput = newIp
            prefs.deviceIp = newIp
            if (wifiOn && (status == null || changed)) refreshHttp(alsoLoadPreview = true)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ===== 1. HERO CAMERA HUD VIEWFINDER & QUICK TACTICAL ACTIONS =====
        GlowCard(highlighted = true, modifier = Modifier.fillMaxWidth()) {
            SectionHeader(
                icon = Icons.Default.Videocam,
                title = "实时视觉哨兵 · 监视台",
                accent = NeonCyan,
                trailing = {
                    val badgeColor = when {
                        liveVideoOn -> NeonCoral
                        status != null -> NeonCyan
                        else -> TextSecondary
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(badgeColor.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        PulsingDot(badgeColor, size = 6.dp, animate = liveVideoOn || status != null)
                        Text(
                            when {
                                liveVideoOn -> {
                                    val base = "$liveTransport ${"%.1f".format(liveFps)}FPS"
                                    if (liveFecRecovered > 0 && liveTransport.startsWith("UDP")) {
                                        "$base · 纠错$liveFecRecovered"
                                    } else {
                                        base
                                    }
                                }
                                status != null -> "LIVE"
                                else -> "STANDBY"
                            },
                            color = badgeColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            )

            // Viewfinder Box (renders flicker-free liveFrame when streaming, or AsyncImage snapshot)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(198.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF060A12))
                    .border(
                        1.2.dp,
                        if (liveVideoOn) NeonCoral.copy(alpha = 0.65f) else NeonCyan.copy(alpha = 0.35f),
                        RoundedCornerShape(14.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                val frame = liveFrame
                if (frame != null) {
                    Image(
                        bitmap = frame,
                        contentDescription = "实时视频画面",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (previewUrl != null) {
                    AsyncImage(
                        model = previewUrl,
                        imageLoader = imageLoader,
                        contentDescription = "实时预览",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.PhotoCamera, null, tint = NeonCyan.copy(alpha = 0.5f), modifier = Modifier.size(36.dp))
                        Text("点击「实时视频」或「刷新预览」查看画面", color = TextSecondary, fontSize = 12.sp)
                    }
                }

                // Top-left HUD telemetry overlay
                if (frame != null || previewUrl != null) {
                    status?.let { s ->
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xAA070B14))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                "${s.ai.scene.uppercase()} · ${if (s.ai.loaded) "${s.ai.inferenceMs}ms" else "NO MODEL"} · ${s.chipTempC}℃",
                                color = if (liveVideoOn) NeonCoral else NeonCyan,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // 2x2 Tactical Quick Action Buttons
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        if (liveVideoOn) liveVideoOn = false
                        refreshPreviewNow(showMsg = true)
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Refresh, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("刷新预览", fontSize = 13.sp)
                }
                NeonGradientButton(
                    text = "高清抓拍",
                    icon = Icons.Default.CameraAlt,
                    onClick = {
                        scope.launch {
                            api.triggerSnapshot()
                                .onSuccess { feedback = "✅ 已拍高清图存 SD: $it"; refreshHttp() }
                                .onFailure {
                                    if (bleAuthed) {
                                        ble.triggerSnap()
                                        feedback = "已通过蓝牙触发高清抓拍"
                                    } else {
                                        feedback = "抓拍失败: ${it.message}"
                                    }
                                }
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(
                    onClick = {
                        liveVideoOn = !liveVideoOn
                        feedback = if (liveVideoOn) "实时视频已开启（流畅拉流中）" else "已停止实时视频"
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (liveVideoOn) NeonCoral.copy(alpha = 0.25f) else NeonCyan.copy(alpha = 0.16f),
                        contentColor = if (liveVideoOn) NeonCoral else NeonCyan
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(if (liveVideoOn) Icons.Default.VideocamOff else Icons.Default.Videocam, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (liveVideoOn) "停止视频" else "实时视频", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            feedback = "正在抓拍并推送企业微信测试告警..."
                            api.sendTestAlert(true)
                                .onSuccess { feedback = "✅ 企业微信告警测试已发出" }
                                .onFailure { feedback = "测试失败: ${it.message}" }
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = ObsidianCardAlt,
                        contentColor = NeonGreen
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.NotificationsActive, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("微信测试", fontSize = 13.sp)
                }
            }

            // Manual Free Start/Stop Video Recording Bar (with live REC timer)
            FilledTonalButton(
                enabled = !videoRecBusy,
                onClick = {
                    scope.launch {
                        videoRecBusy = true
                        if (!videoRecording) {
                            api.setVideoRecording(true, 180)
                                .onSuccess {
                                    videoRecElapsed = 0
                                    videoRecording = true
                                    feedback = "🔴 已开始手动录视频（随时可点停止，最长 3 分钟）"
                                }
                                .onFailure { feedback = "启动录像失败: ${it.message}" }
                        } else {
                            api.setVideoRecording(false, 0)
                                .onSuccess {
                                    val dur = videoRecElapsed
                                    videoRecording = false
                                    feedback = "✅ 已停止并保存 ${dur}s 视频至 SD 卡（相册 → 🎬 视频 可播）"
                                    refreshHttp()
                                }
                                .onFailure { feedback = "停止录像失败: ${it.message}" }
                        }
                        videoRecBusy = false
                    }
                },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (videoRecording) NeonCoral.copy(alpha = 0.28f) else NeonViolet.copy(alpha = 0.20f),
                    contentColor = if (videoRecording) NeonCoral else Color(0xFFDCC8FF)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (videoRecording) {
                    PulsingDot(NeonCoral, size = 8.dp)
                    Spacer(Modifier.width(8.dp))
                    val mm = videoRecElapsed / 60
                    val ss = videoRecElapsed % 60
                    Text(
                        "停止手动录像 · REC %02d:%02d".format(mm, ss),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                } else {
                    Icon(Icons.Default.FiberManualRecord, null, Modifier.size(16.dp), tint = NeonCoral)
                    Spacer(Modifier.width(6.dp))
                    Text("手动录视频（点击开始 · 随时停止）", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            // Live Transport Mode Selector (AUTO UDP+FEC / Low-Latency TCP / Pure UDP+FEC)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("线路", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                listOf("AUTO" to "智能抗卡顿", "TCP" to "TCP稳流", "UDP" to "UDP+FEC").forEach { (mode, label) ->
                    val selected = liveTransportMode == mode
                    FilterChip(
                        selected = selected,
                        onClick = {
                            if (liveTransportMode != mode) {
                                liveTransportMode = mode
                                prefs.liveTransportMode = mode
                                feedback = "已切换直播线路：$label"
                            }
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = NeonCyan.copy(alpha = 0.22f),
                            selectedLabelColor = NeonCyan
                        ),
                        label = { Text(label, fontSize = 11.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Collapsible Real-Time Brightness / Exposure Tuning Drawer
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF0B1220))
                    .border(1.dp, HairlineBorder, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    "🎚️ 画面调校 · 亮度 ${if (camBrightness.toInt() > 0) "+${camBrightness.toInt()}" else "${camBrightness.toInt()}"} / 曝光 ${if (camAeLevel.toInt() > 0) "+${camAeLevel.toInt()}" else "${camAeLevel.toInt()}"}",
                    color = NeonCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(onClick = { showCamTune = !showCamTune }) {
                    Text(if (showCamTune) "收起" else "调节", color = NeonViolet, fontSize = 12.sp)
                }
            }

            if (showCamTune) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF0A101D))
                        .border(1.dp, NeonCyan.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("亮度 (Brightness)", color = TextPrimary, fontSize = 12.sp)
                        Text(
                            if (camBrightness.toInt() > 0) "+${camBrightness.toInt()}" else "${camBrightness.toInt()}",
                            color = NeonCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Slider(
                        value = camBrightness,
                        onValueChange = { camBrightness = kotlin.math.round(it) },
                        onValueChangeFinished = { applyCamTune(camBrightness.toInt(), camAeLevel.toInt()) },
                        valueRange = -2f..2f,
                        steps = 3,
                        colors = SliderDefaults.colors(thumbColor = NeonCyan, activeTrackColor = NeonCyan)
                    )

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("曝光补偿 (EV)", color = TextPrimary, fontSize = 12.sp)
                        Text(
                            if (camAeLevel.toInt() > 0) "+${camAeLevel.toInt()}" else "${camAeLevel.toInt()}",
                            color = NeonViolet,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Slider(
                        value = camAeLevel,
                        onValueChange = { camAeLevel = kotlin.math.round(it) },
                        onValueChangeFinished = { applyCamTune(camBrightness.toInt(), camAeLevel.toInt()) },
                        valueRange = -2f..2f,
                        steps = 3,
                        colors = SliderDefaults.colors(thumbColor = NeonViolet, activeTrackColor = NeonViolet)
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                camBrightness = 0f
                                camAeLevel = 0f
                                applyCamTune(0, 0)
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1f)
                        ) { Text("☀️ 白天 (0/0)", fontSize = 11.sp) }
                        FilledTonalButton(
                            onClick = {
                                camBrightness = 1f
                                camAeLevel = 2f
                                applyCamTune(1, 2)
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.weight(1f)
                        ) { Text("🌙 夜视推荐 (+1/+2)", fontSize = 11.sp) }
                    }
                }
            }
        }

        // ===== 2. 4-TILE LIVE TELEMETRY STRIP =====
        status?.let { s ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                MetricTile("芯片温度", "${s.chipTempC}℃", if (s.chipTempC > 68f) NeonCoral else NeonCyan, Modifier.weight(1f))
                MetricTile("剩余存储", "${"%.1f".format(s.sd.freeMb / 1024f)}G", NeonGreen, Modifier.weight(1f))
                MetricTile("照片数", "${s.sd.photos}", NeonViolet, Modifier.weight(1f))
                MetricTile("录音数", "${s.sd.audios}", NeonAmber, Modifier.weight(1f))
            }
        }

        // ===== 3. AI SCENE & POWER MODE SWITCHER =====
        GlowCard(modifier = Modifier.fillMaxWidth()) {
            SectionHeader(icon = Icons.Default.AutoAwesome, title = "AI 引擎与电源档位", accent = NeonViolet)
            val curScene = status?.ai?.scene ?: "face"
            val enabledModels = when (curScene) {
                "dual" -> setOf("face", "gesture")
                "gesture" -> setOf("gesture")
                "coco" -> setOf("coco")
                else -> setOf("face")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                listOf("face" to "人形", "gesture" to "手势", "coco" to "COCO 80类").forEach { (k, label) ->
                    val active = enabledModels.contains(k)
                    FilterChip(
                        selected = active,
                        onClick = {
                            val nextSet = if (k == "coco") {
                                setOf("coco")
                            } else if (active) {
                                val rem = enabledModels - k
                                if (rem.isEmpty()) enabledModels else rem
                            } else {
                                (enabledModels - "coco") + k
                            }
                            val nextScene = when {
                                nextSet.contains("coco") -> "coco"
                                nextSet.contains("face") && nextSet.contains("gesture") -> "dual"
                                nextSet.contains("gesture") -> "gesture"
                                else -> "face"
                            }
                            val nextPath = when (nextScene) {
                                "coco" -> "/models/coco80.tflite"
                                "gesture" -> "/models/gesture.tflite"
                                "face" -> "/models/face_person.tflite"
                                else -> ""
                            }
                            if (bleAuthed) ble.setScene(nextScene)
                            scope.launch {
                                api.switchModel(nextScene, nextPath).onSuccess {
                                    feedback = when (nextScene) {
                                        "dual" -> "✅ 已同时启用：人形 + 手势"
                                        "coco" -> "✅ 已切换：COCO 80类（高算力单选）"
                                        "gesture" -> "✅ 已切换：手势识别"
                                        else -> "✅ 已切换：高精度人形"
                                    }
                                    refreshHttp()
                                }
                            }
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = NeonCyan.copy(alpha = 0.22f),
                            selectedLabelColor = NeonCyan
                        ),
                        label = { Text(label, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Text(
                "轻量模型（人形/手势）可同时多选 · COCO 80类为高算力单选",
                color = TextSecondary,
                fontSize = 10.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                listOf("A" to "A·全速", "B" to "B·值守", "C" to "C·深睡").forEach { (m, label) ->
                    val active = status?.powerMode == m
                    FilterChip(
                        selected = active,
                        onClick = {
                            if (bleAuthed) ble.setPowerMode(m)
                            scope.launch { api.setPower(mode = m).onSuccess { refreshHttp() } }
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = NeonViolet.copy(alpha = 0.28f),
                            selectedLabelColor = Color(0xFFD8C4FF)
                        ),
                        label = { Text(label, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            status?.let { s ->
                Text(
                    "循环存储: ${if (s.sd.loopOverwrite) "开(保底${s.sd.minFreeMb}MB)" else "关"} · 省电预过滤: ${if (s.motionPreFilter) "开" else "关"} · 定时布防: ${if (s.scheduleEnabled) "开" else "全天"} · 运行 ${s.uptimeSec / 60}m",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }

        // ===== 4. BLE GUARD & LAN CONNECTION CONSOLE =====
        GlowCard(modifier = Modifier.fillMaxWidth()) {
            SectionHeader(icon = Icons.Default.Bluetooth, title = "蓝牙值守与局域网连接", accent = NeonCyan)
            Text(bleStatusText, style = MaterialTheme.typography.bodySmall, color = TextSecondary)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(
                    onClick = { if (bleScanning) ble.stopScan() else onRequestBlePermissions() },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) { Text(if (bleScanning) "停止扫描" else "扫描蓝牙") }

                if (bleConnected) {
                    if (!bleAuthed) {
                        FilledTonalButton(onClick = { ble.retryAuth() }, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)) {
                            Text("重试认证")
                        }
                    }
                    OutlinedButton(onClick = { ble.disconnect() }, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)) {
                        Text("断开蓝牙")
                    }
                }
            }

            if (bleDevices.isNotEmpty() && !bleConnected) {
                bleDevices.forEach { d ->
                    FilledTonalButton(
                        onClick = { ble.connect(d.address) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("${d.name} (${d.address})  ${d.rssi} dBm")
                    }
                }
            }

            if (bleAuthed) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilledTonalButton(
                        onClick = {
                            ble.wakeWifi(true)
                            feedback = "已发送蓝牙指令：唤醒设备 Wi-Fi"
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = NeonGreen.copy(alpha = 0.16f), contentColor = NeonGreen),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Wifi, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("唤醒 Wi-Fi")
                    }
                    OutlinedButton(
                        onClick = {
                            ble.sleepWifi()
                            feedback = "已关闭设备 Wi-Fi，回到蓝牙低温值守"
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.WifiOff, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("关 Wi-Fi 省电")
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = ipInput,
                    onValueChange = { ipInput = it },
                    label = { Text("设备 IP") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { refreshHttp(alsoLoadPreview = true) },
                    enabled = !busy,
                    shape = RoundedCornerShape(12.dp)
                ) { Text("同步") }
            }
            if (feedback.isNotBlank()) {
                Text(feedback, style = MaterialTheme.typography.bodySmall, color = NeonCyan)
            }
        }

        // ===== 5. RECENT BLE OFFLINE AI ALERTS =====
        if (bleAlerts.isNotEmpty()) {
            GlowCard(modifier = Modifier.fillMaxWidth()) {
                SectionHeader(icon = Icons.Default.Warning, title = "最近蓝牙实时告警", accent = NeonCoral)
                bleAlerts.take(6).forEach { a ->
                    val audTag = if (a.audio.isNotBlank()) " · 🎙️${a.audio}" else ""
                    Text(
                        "[${a.ts}] ${a.scene} · ${a.label} (${(a.score * 100).toInt()}%) ${a.photo}$audTag",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPrimary
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}
