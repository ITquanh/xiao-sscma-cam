package com.xiaoai.cam.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import com.xiaoai.cam.data.ApiClient
import com.xiaoai.cam.data.PhotoItem
import com.xiaoai.cam.data.SpeechTranslateService
import com.xiaoai.cam.data.VideoItem
import com.xiaoai.cam.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun GalleryScreen(
    api: ApiClient,
    speech: SpeechTranslateService,
    imageLoader: ImageLoader
) {
    val scope = rememberCoroutineScope()
    // 0 = 全部照片, 1 = AI 抓拍, 2 = 30s 视频
    var mode by remember { mutableStateOf(0) }
    var page by remember { mutableStateOf(1) }
    var total by remember { mutableStateOf(0) }
    var photos by remember { mutableStateOf<List<PhotoItem>>(emptyList()) }
    var videos by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var selectedPhoto by remember { mutableStateOf<PhotoItem?>(null) }
    var selectedVideo by remember { mutableStateOf<VideoItem?>(null) }
    var multiSelect by remember { mutableStateOf(false) }
    var pickedNames by remember { mutableStateOf<Set<String>>(emptySet()) }
    var msg by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var videoRecording by remember { mutableStateOf(false) }
    var videoRecElapsed by remember { mutableStateOf(0) }
    var videoRecBusy by remember { mutableStateOf(false) }
    var showJumpPageDialog by remember { mutableStateOf(false) }
    var jumpPageInput by remember { mutableStateOf("") }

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
                msg = "✅ 已达 3 分钟安全上限，录像已自动保存"
            }
        }
    }

    fun load(p: Int = 1, m: Int = mode) {
        scope.launch {
            loading = true
            if (m == 2) {
                api.fetchStatus().onSuccess { st ->
                    videoRecording = st.video.recording
                    if (st.video.recording && st.video.elapsedSec > videoRecElapsed) {
                        videoRecElapsed = st.video.elapsedSec
                    }
                }
                api.fetchVideos(page = p, size = 24)
                    .onSuccess {
                        page = p
                        total = it.total
                        videos = it.items
                        msg = "SD 卡共 $total 段 30s 告警视频 · 第 $page 页"
                    }
                    .onFailure { msg = "加载视频失败: ${it.message}" }
            } else {
                api.fetchPhotos(page = p, size = 12, aiOnly = (m == 1))
                    .onSuccess {
                        page = p
                        total = it.total
                        photos = it.items
                        msg = "SD 卡共 $total 张高清照片 · 第 $page 页"
                    }
                    .onFailure { msg = "加载失败（请先连接设备 Wi-Fi）: ${it.message}" }
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) { load(1, 0) }

    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp)) {
        GlowCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                FilterChip(
                    selected = mode == 0,
                    onClick = { mode = 0; multiSelect = false; pickedNames = emptySet(); load(1, 0) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = NeonCyan.copy(alpha = 0.22f), selectedLabelColor = NeonCyan),
                    label = { Text("照片", fontSize = 12.sp) }
                )
                FilterChip(
                    selected = mode == 1,
                    onClick = { mode = 1; multiSelect = false; pickedNames = emptySet(); load(1, 1) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = NeonCoral.copy(alpha = 0.22f), selectedLabelColor = NeonCoral),
                    label = { Text("AI抓拍", fontSize = 12.sp) }
                )
                FilterChip(
                    selected = mode == 2,
                    onClick = { mode = 2; multiSelect = false; pickedNames = emptySet(); load(1, 2) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = NeonViolet.copy(alpha = 0.28f), selectedLabelColor = Color(0xFFDCC8FF)),
                    label = { Text("🎬 视频", fontSize = 12.sp) }
                )
                Spacer(Modifier.weight(1f))
                if (mode != 2) {
                    TextButton(
                        onClick = {
                            multiSelect = !multiSelect
                            if (!multiSelect) pickedNames = emptySet()
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) { Text(if (multiSelect) "完成" else "多选", color = NeonViolet, fontSize = 12.sp) }
                }
                IconButton(onClick = { load(page, mode) }, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = NeonCyan, modifier = Modifier.size(20.dp))
                }
            }
            if (msg.isNotBlank()) {
                Text(msg, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = NeonCyan)

            if (mode == 2) {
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
                                        msg = "🔴 正在手动录视频（随时点停止即可保存，最长 3 分钟）"
                                    }
                                    .onFailure { msg = "启动录像失败: ${it.message}" }
                            } else {
                                api.setVideoRecording(false, 0)
                                    .onSuccess {
                                        val dur = videoRecElapsed
                                        videoRecording = false
                                        msg = "✅ 已保存 ${dur}s 视频，正在刷新列表..."
                                        delay(400)
                                        load(1, 2)
                                    }
                                    .onFailure { msg = "停止录像失败: ${it.message}" }
                            }
                            videoRecBusy = false
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (videoRecording) NeonCoral.copy(alpha = 0.28f) else NeonViolet.copy(alpha = 0.22f),
                        contentColor = if (videoRecording) NeonCoral else Color(0xFFDCC8FF)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (videoRecording) {
                        PulsingDot(NeonCoral, size = 8.dp)
                        Spacer(Modifier.width(8.dp))
                        val mm = videoRecElapsed / 60
                        val ss = videoRecElapsed % 60
                        Text("停止录像并保存 · REC %02d:%02d".format(mm, ss), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    } else {
                        Icon(Icons.Default.FiberManualRecord, null, Modifier.size(16.dp), tint = NeonCoral)
                        Spacer(Modifier.width(6.dp))
                        Text("开始手动录视频（自由启停）", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (multiSelect && mode != 2) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = {
                            pickedNames = if (pickedNames.size == photos.size) emptySet()
                            else photos.map { it.name }.toSet()
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text(if (pickedNames.size == photos.size && photos.isNotEmpty()) "全不选" else "全选本页", fontSize = 12.sp) }

                    FilledTonalButton(
                        enabled = pickedNames.isNotEmpty() && !loading,
                        onClick = {
                            scope.launch {
                                loading = true
                                var okCount = 0
                                pickedNames.forEach { name ->
                                    api.downloadMediaBytes(api.photoUrl(name)).onSuccess { bytes ->
                                        if (speech.exportPhotoToGallery(name, bytes).isSuccess) okCount++
                                    }
                                }
                                msg = "✅ 已批量导出 $okCount/${pickedNames.size} 张到手机相册"
                                pickedNames = emptySet()
                                multiSelect = false
                                loading = false
                            }
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = NeonCyan.copy(alpha = 0.2f), contentColor = NeonCyan),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("导出(${pickedNames.size})", fontSize = 12.sp) }

                    Button(
                        enabled = pickedNames.isNotEmpty() && !loading,
                        colors = ButtonDefaults.buttonColors(containerColor = NeonCoral),
                        onClick = {
                            scope.launch {
                                loading = true
                                var delCount = 0
                                pickedNames.forEach { name ->
                                    if (api.deletePhoto(name).isSuccess) delCount++
                                }
                                msg = "已批量删除 $delCount 张照片"
                                pickedNames = emptySet()
                                multiSelect = false
                                load(page, mode)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("删除(${pickedNames.size})", fontSize = 12.sp) }
                }
            }
        }

        if (mode == 2) {
            // ===== 30s AVI Video List =====
            if (videos.isEmpty() && !loading) {
                GlowCard(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Text("SD 卡 /videos/ 暂无视频。当检测到画面变化/人脸/手势时会自动录制 30 秒视频（也可点上方「手动录 30 秒视频」立即测试）。", color = TextSecondary, fontSize = 13.sp)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(videos, key = { it.name }) { v ->
                        GlowCard(modifier = Modifier.fillMaxWidth(), onClick = { selectedVideo = v }) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(NeonViolet.copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = "播放", tint = NeonCyan, modifier = Modifier.size(28.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(v.name, fontWeight = FontWeight.SemiBold, color = TextPrimary, fontSize = 14.sp)
                                    Text(
                                        if (v.size == 0L) "录制中或未完整写入 · 点击可删除"
                                        else "${"%.2f".format(v.size / (1024f * 1024f))} MB · MJPEG AVI",
                                        color = if (v.size == 0L) NeonAmber else TextSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                                Icon(Icons.Default.ChevronRight, null, tint = NeonCyan)
                            }
                        }
                    }
                }
            }
        } else {
            // ===== Photo Grid =====
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f).padding(top = 10.dp)
            ) {
                items(photos, key = { it.name }) { item ->
                    val isPicked = pickedNames.contains(item.name)
                    val cardShape = RoundedCornerShape(14.dp)
                    Box(
                        modifier = Modifier
                            .clip(cardShape)
                            .background(ObsidianCard)
                            .border(
                                width = if (isPicked) 2.dp else 1.dp,
                                color = if (isPicked) NeonCyan else HairlineBorder,
                                shape = cardShape
                            )
                            .clickable {
                                if (multiSelect) {
                                    pickedNames = if (isPicked) pickedNames - item.name else pickedNames + item.name
                                } else {
                                    selectedPhoto = item
                                }
                            }
                    ) {
                        AsyncImage(
                            model = api.photoUrl(item.name),
                            imageLoader = imageLoader,
                            contentDescription = item.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().height(126.dp)
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD070B14))))
                                .padding(horizontal = 6.dp, vertical = 5.dp)
                        ) {
                            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = TextPrimary, fontSize = 10.sp)
                        }
                        if (item.ai) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(5.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(NeonCoral.copy(alpha = 0.85f))
                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                            ) {
                                Text("AI", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (multiSelect && isPicked) {
                            Icon(
                                Icons.Default.CheckCircle,
                                contentDescription = "已选",
                                tint = NeonCyan,
                                modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(22.dp)
                            )
                        }
                    }
                }
            }
        }

        val pageSize = if (mode == 2) 24 else 12
        val totalPages = ((total + pageSize - 1) / pageSize).coerceAtLeast(1)
        if (totalPages > 1) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            ) {
                OutlinedButton(onClick = { if (page > 1) load(page - 1, mode) }, enabled = page > 1, shape = RoundedCornerShape(12.dp)) {
                    Text("上一页")
                }
                FilledTonalButton(
                    onClick = {
                        jumpPageInput = page.toString()
                        showJumpPageDialog = true
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = NeonCyan.copy(alpha = 0.14f),
                        contentColor = NeonCyan
                    )
                ) {
                    Text("第 $page / $totalPages 页 · 跳页", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = { if (page < totalPages) load(page + 1, mode) },
                    enabled = page < totalPages,
                    shape = RoundedCornerShape(12.dp)
                ) { Text("下一页") }
            }
        }
    }

    if (showJumpPageDialog) {
        val pageSize = if (mode == 2) 24 else 12
        val totalPages = ((total + pageSize - 1) / pageSize).coerceAtLeast(1)
        AlertDialog(
            containerColor = ObsidianSurface,
            onDismissRequest = { showJumpPageDialog = false },
            title = { Text("跳转到指定页（共 $totalPages 页）", color = TextPrimary, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = jumpPageInput,
                        onValueChange = { jumpPageInput = it.filter { ch -> ch.isDigit() }.take(4) },
                        label = { Text("输入页码 (1 ~ $totalPages)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                showJumpPageDialog = false
                                load(1, mode)
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("第 1 页") }
                        OutlinedButton(
                            onClick = {
                                showJumpPageDialog = false
                                load(totalPages, mode)
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("末页 ($totalPages)") }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val target = (jumpPageInput.toIntOrNull() ?: page).coerceIn(1, totalPages)
                    showJumpPageDialog = false
                    load(target, mode)
                }) { Text("跳转") }
            },
            dismissButton = {
                TextButton(onClick = { showJumpPageDialog = false }) { Text("取消") }
            }
        )
    }

    // Zoomable Photo Viewer
    selectedPhoto?.let { item ->
        var scale by remember { mutableStateOf(1f) }
        AlertDialog(
            containerColor = ObsidianSurface,
            onDismissRequest = { selectedPhoto = null },
            title = { Text("${item.name} (${item.size / 1024} KB)", fontSize = 15.sp, color = TextPrimary) },
            text = {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black)
                        .pointerInput(Unit) {
                            detectTransformGestures { _, _, zoom, _ -> scale = (scale * zoom).coerceIn(1f, 4f) }
                        }
                ) {
                    AsyncImage(
                        model = api.photoUrl(item.name),
                        imageLoader = imageLoader,
                        contentDescription = item.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().graphicsLayer(scaleX = scale, scaleY = scale)
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        scope.launch {
                            api.downloadMediaBytes(api.photoUrl(item.name)).onSuccess { bytes ->
                                speech.exportPhotoToGallery(item.name, bytes)
                                    .onSuccess { msg = "✅ 已保存到手机相册: $it" }
                                    .onFailure { msg = "保存失败: ${it.message}" }
                            }
                        }
                    }) { Text("存手机", color = NeonCyan) }
                    TextButton(onClick = {
                        scope.launch {
                            api.deletePhoto(item.name).onSuccess {
                                selectedPhoto = null
                                load(page, mode)
                            }
                        }
                    }) { Text("删除", color = NeonCoral) }
                    TextButton(onClick = { selectedPhoto = null }) { Text("关闭") }
                }
            }
        )
    }

    // Built-in Zero-Dependency MJPEG AVI Video Player Dialog
    selectedVideo?.let { vid ->
        AviMjpegPlayerDialog(
            video = vid,
            api = api,
            speech = speech,
            onDismiss = { selectedVideo = null },
            onDeleted = {
                selectedVideo = null
                load(page, 2)
            },
            onStatusMsg = { msg = it }
        )
    }
}

private data class ParsedAvi(val fps: Int, val frames: List<ByteArray>)

// Parses standard RIFF MJPEG AVI '00dc' JPEG frames cleanly without external codecs
private fun parseMjpegAvi(bytes: ByteArray): ParsedAvi {
    var fps = 5
    if (bytes.size > 140) {
        val usPerFrame = (bytes[32].toInt() and 0xFF) or
            ((bytes[33].toInt() and 0xFF) shl 8) or
            ((bytes[34].toInt() and 0xFF) shl 16) or
            ((bytes[35].toInt() and 0xFF) shl 24)
        if (usPerFrame in 10000..1000000) {
            fps = (1000000 / usPerFrame).coerceIn(1, 30)
        }
    }
    val frames = ArrayList<ByteArray>()
    var i = 12
    val limit = bytes.size - 8
    while (i < limit) {
        if (bytes[i] == '0'.code.toByte() &&
            bytes[i + 1] == '0'.code.toByte() &&
            bytes[i + 2] == 'd'.code.toByte() &&
            bytes[i + 3] == 'c'.code.toByte()
        ) {
            val sz = (bytes[i + 4].toInt() and 0xFF) or
                ((bytes[i + 5].toInt() and 0xFF) shl 8) or
                ((bytes[i + 6].toInt() and 0xFF) shl 16) or
                ((bytes[i + 7].toInt() and 0xFF) shl 24)
            val start = i + 8
            if (sz > 100 && start + sz <= bytes.size) {
                frames.add(bytes.copyOfRange(start, start + sz))
                i = start + sz + (sz and 1)
                continue
            }
        }
        i++
    }
    return ParsedAvi(fps, frames)
}

@Composable
private fun AviMjpegPlayerDialog(
    video: VideoItem,
    api: ApiClient,
    speech: SpeechTranslateService,
    onDismiss: () -> Unit,
    onDeleted: () -> Unit,
    onStatusMsg: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var rawBytes by remember { mutableStateOf<ByteArray?>(null) }
    var parsed by remember { mutableStateOf<ParsedAvi?>(null) }
    var currentIdx by remember { mutableStateOf(0) }
    var currentBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    var playing by remember { mutableStateOf(true) }
    var loadErr by remember { mutableStateOf("") }
    var dlBytes by remember { mutableStateOf(0L) }
    var dlTotal by remember { mutableStateOf(video.size) }

    LaunchedEffect(video.name) {
        if (video.size == 0L) {
            loadErr = "该视频正在录制中或上次重启中断（0 B），请稍后刷新或点击下方「删除」清理。"
            return@LaunchedEffect
        }
        api.downloadMediaBytesWithProgress(api.videoUrl(video.name)) { got, total ->
            dlBytes = got
            if (total > 0) dlTotal = total
        }
            .onSuccess { bytes ->
                rawBytes = bytes
                val avi = withContext(Dispatchers.Default) { parseMjpegAvi(bytes) }
                parsed = avi
                if (avi.frames.isEmpty()) loadErr = "视频为空或尚未写入完成"
            }
            .onFailure { loadErr = "下载视频失败: ${it.message}" }
    }

    LaunchedEffect(parsed, currentIdx) {
        val avi = parsed ?: return@LaunchedEffect
        val jpg = avi.frames.getOrNull(currentIdx) ?: return@LaunchedEffect
        val bmp = withContext(Dispatchers.Default) {
            BitmapFactory.decodeByteArray(jpg, 0, jpg.size)?.asImageBitmap()
        }
        if (bmp != null) currentBmp = bmp
    }

    LaunchedEffect(parsed, playing) {
        val avi = parsed ?: return@LaunchedEffect
        if (avi.frames.isEmpty()) return@LaunchedEffect
        val frameDelayMs = (1000L / avi.fps.coerceAtLeast(1)).coerceIn(33L, 500L)
        while (isActive && playing) {
            delay(frameDelayMs)
            currentIdx = (currentIdx + 1) % avi.frames.size
        }
    }

    AlertDialog(
        containerColor = ObsidianSurface,
        onDismissRequest = onDismiss,
        title = { Text("🎬 ${video.name}", fontSize = 14.sp, color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(230.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = currentBmp
                    when {
                        loadErr.isNotBlank() -> Text(loadErr, color = NeonCoral, fontSize = 12.sp)
                        bmp != null -> Image(bitmap = bmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                        else -> Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 20.dp)
                        ) {
                            CircularProgressIndicator(color = NeonCyan)
                            val pct = if (dlTotal > 0) ((dlBytes * 100) / dlTotal).coerceIn(0, 100) else 0
                            Text(
                                if (dlTotal > 0) "正在加载视频 $pct% (${"%.1f".format(dlBytes / 1048576f)} / ${"%.1f".format(dlTotal / 1048576f)} MB)"
                                else "正在加载视频...",
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                            if (dlTotal > 0) {
                                LinearProgressIndicator(
                                    progress = { (dlBytes.toFloat() / dlTotal.toFloat()).coerceIn(0f, 1f) },
                                    color = NeonCyan,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
                parsed?.let { avi ->
                    if (avi.frames.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            IconButton(onClick = { playing = !playing }, modifier = Modifier.size(34.dp)) {
                                Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, null, tint = NeonCyan)
                            }
                            Slider(
                                value = currentIdx.toFloat(),
                                onValueChange = { playing = false; currentIdx = it.toInt().coerceIn(0, avi.frames.lastIndex) },
                                valueRange = 0f..avi.frames.lastIndex.coerceAtLeast(1).toFloat(),
                                modifier = Modifier.weight(1f)
                            )
                            Text("${currentIdx + 1}/${avi.frames.size}", color = TextSecondary, fontSize = 11.sp)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(
                    enabled = rawBytes != null,
                    onClick = {
                        scope.launch {
                            rawBytes?.let { b ->
                                speech.exportVideoToPhone(video.name, b)
                                    .onSuccess { onStatusMsg("✅ 视频已保存到手机: $it") }
                                    .onFailure { onStatusMsg("导出失败: ${it.message}") }
                            }
                        }
                    }
                ) { Text("存手机", color = NeonCyan) }
                TextButton(onClick = {
                    scope.launch {
                        api.deleteVideo(video.name).onSuccess { onDeleted() }
                    }
                }) { Text("删除", color = NeonCoral) }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        }
    )
}
