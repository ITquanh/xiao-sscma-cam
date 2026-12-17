package com.xiaoai.cam.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoai.cam.data.ApiClient
import com.xiaoai.cam.data.ModelListResp
import com.xiaoai.cam.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class BuiltinModelPreset(
    val scene: String,
    val fileName: String,
    val title: String,
    val subtitle: String,
    val specs: String,
    val usageGuide: List<String>
)

private val BUILTIN_PRESETS = listOf(
    BuiltinModelPreset(
        scene = "face",
        fileName = "face_person.tflite",
        title = "高精度人形 / 人脸检测（192×192）",
        subtitle = "识别到人形/人脸后，自动高清抓拍 + 录视频 + 同步录音 + 企业微信原图告警",
        specs = "Swift-YOLO · 192×192 · INT8 · mAP 91.6% · ~0.9s",
        usageGuide = listOf(
            "适用场景：门口看家、室内防盗、人员经过自动留证。",
            "识别距离：2~4 米内半身/正面/侧脸均可精准检出，抗暗光噪点能力强。",
            "搭配建议：不想被窗帘飘动/开关灯误报时，可在「设置」关闭“移动侦测直接触发”；支持与「手势识别」同时开启。"
        )
    ),
    BuiltinModelPreset(
        scene = "gesture",
        fileName = "gesture.tflite",
        title = "高精度手势识别：布 / 石头 / 剪刀（192×192）",
        subtitle = "对着镜头做手势即可隔空触发抓拍、录像、录音与微信告警",
        specs = "Swift-YOLO · 192×192 · INT8 · mAP 93.0% · ~1.0s",
        usageGuide = listOf(
            "支持手势：张开手掌（布）、握拳（石头）、比耶（剪刀）三种标准手势。",
            "最佳距离：手掌正对镜头 30~100 cm，保持约 1 秒即可稳定触发。",
            "搭配建议：可与「高精度人形」同时开启，兼顾“来人自动看护 + 手势主动抓拍”。"
        )
    ),
    BuiltinModelPreset(
        scene = "coco",
        fileName = "coco80.tflite",
        title = "通用 80 类物体检测（COCO · 320×320）",
        subtitle = "同时识别人、猫、狗、车、手机、杯子、背包、电脑、椅子等 80 种常见物体",
        specs = "Swift-YOLO · 320×320 · INT8 · 80 Classes · ~7.8s",
        usageGuide = listOf(
            "自动备注：识别到目标时，自动将物体名写入照片/视频/录音文件名（如 _ai_cat.jpg），并在企业微信告警中备注具体物体。",
            "覆盖范围：人、猫、狗、鸟、汽车、自行车、手机、杯子、瓶子、背包、笔记本电脑、键盘、鼠标、椅子、电视、书本等 80 类。",
            "算力说明：本模型计算量较大，开启时自动单独运行；如需对快速划过的物体即时抓拍，建议同时保持「设置 → 移动侦测直接触发」开启。"
        )
    )
)

@Composable
fun ModelScreen(api: ApiClient) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var resp by remember { mutableStateOf<ModelListResp?>(null) }
    var statusMsg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun loadModels() {
        scope.launch {
            busy = true
            api.fetchModels()
                .onSuccess {
                    resp = it
                    val sceneLabel = when (it.scene) {
                        "gesture" -> "手势识别"
                        "dual" -> "双模交替巡检"
                        "coco" -> "通用 80 类物体检测"
                        else -> "人脸/人形检测"
                    }
                    statusMsg = if (it.loaded) {
                        "正在运行：$sceneLabel · ${it.loadedPath.substringAfterLast('/')} (${it.modelType})"
                    } else {
                        "设备暂未激活模型，点击下方内置模型一键启用"
                    }
                }
                .onFailure { statusMsg = "读取模型状态失败: ${it.message}" }
            busy = false
        }
    }

    fun ensureOnSd(preset: BuiltinModelPreset): Boolean =
        resp?.items?.any { it.name.equals(preset.fileName, ignoreCase = true) } == true

    fun toggleBuiltin(preset: BuiltinModelPreset, turnOn: Boolean) {
        scope.launch {
            busy = true
            val curScene = resp?.scene ?: "face"
            val curEnabled = when (curScene) {
                "dual" -> setOf("face", "gesture")
                "gesture" -> setOf("gesture")
                "coco" -> setOf("coco")
                else -> setOf("face")
            }

            val nextSet = if (turnOn) {
                if (preset.scene == "coco") {
                    // COCO 320x320 consumes full ESP32-S3 compute budget (~7.8s/frame) -> run solo
                    setOf("coco")
                } else {
                    // Lightweight 192x192 models (face + gesture) can run together (max 2)
                    (curEnabled - "coco") + preset.scene
                }
            } else {
                val rem = curEnabled - preset.scene
                if (rem.isEmpty()) {
                    statusMsg = "请至少保留 1 个启用的 AI 模型"
                    busy = false
                    return@launch
                }
                rem
            }

            // Ensure all newly enabled models exist on SD card
            for (sc in nextSet) {
                val p = BUILTIN_PRESETS.firstOrNull { it.scene == sc } ?: continue
                if (!ensureOnSd(p)) {
                    statusMsg = "SD 卡缺少内置模型 ${p.fileName}，正在自动写入..."
                    val bytes = withContext(Dispatchers.IO) {
                        runCatching { context.assets.open("models/${p.fileName}").use { it.readBytes() } }.getOrNull()
                    }
                    if (bytes == null || bytes.size < 16) {
                        statusMsg = "写入内置模型失败: ${p.fileName}"
                        busy = false
                        return@launch
                    }
                    val up = api.uploadModel(p.fileName, bytes)
                    if (up.isFailure) {
                        statusMsg = "上传模型失败: ${up.exceptionOrNull()?.message}"
                        busy = false
                        return@launch
                    }
                }
            }

            val targetScene = when {
                nextSet.contains("coco") -> "coco"
                nextSet.contains("face") && nextSet.contains("gesture") -> "dual"
                nextSet.contains("gesture") -> "gesture"
                else -> "face"
            }
            val targetPath = when (targetScene) {
                "coco" -> "/models/coco80.tflite"
                "gesture" -> "/models/gesture.tflite"
                "face" -> "/models/face_person.tflite"
                else -> ""
            }
            statusMsg = when (targetScene) {
                "dual" -> "正在同时启用「人形 + 手势」双模型..."
                "coco" -> "正在切换至「COCO 80类」（高算力，已自动单独运行）..."
                else -> "正在启用：${preset.title}..."
            }
            api.switchModel(targetScene, targetPath)
                .onSuccess {
                    statusMsg = when (targetScene) {
                        "dual" -> "✅ 已同时启用：高精度人形 + 高精度手势（2/2 轻量算力）"
                        "coco" -> "✅ 已启用：通用 80 类物体检测（COCO 高算力独占模式）"
                        "gesture" -> "✅ 已启用：高精度手势识别"
                        else -> "✅ 已启用：高精度人形 / 人脸检测"
                    }
                    loadModels()
                }
                .onFailure { statusMsg = "切换失败: ${it.message}" }
            busy = false
        }
    }

    fun resolveFileName(uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return "custom_model.tflite"
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val rawName = resolveFileName(uri)
            val finalName = if (rawName.endsWith(".tflite", true)) rawName else "$rawName.tflite"
            statusMsg = "正在导入自定义模型 $finalName..."
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }
            if (bytes == null || bytes.size < 16) {
                statusMsg = "读取文件失败"
                busy = false
                return@launch
            }
            api.uploadModel(finalName, bytes)
                .onSuccess {
                    statusMsg = "✅ 导入成功: /models/$finalName"
                    loadModels()
                }
                .onFailure { statusMsg = "导入失败: ${it.message}" }
            busy = false
        }
    }

    LaunchedEffect(Unit) { loadModels() }

    val activeScene = resp?.scene ?: "face"
    val sdItems = resp?.items.orEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            GlowCard(highlighted = true, modifier = Modifier.fillMaxWidth()) {
                SectionHeader(
                    icon = Icons.Default.Memory,
                    title = "SSCMA-Micro AI 神经引擎",
                    accent = NeonCyan,
                    trailing = {
                        IconButton(onClick = { loadModels() }, enabled = !busy) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = NeonCyan)
                        }
                    }
                )
                Text(
                    statusMsg.ifBlank { "ESP32-S3 算力智能调度：轻量模型可同时开启 2 个（人形+手势），COCO 80类为高算力独占" },
                    style = MaterialTheme.typography.bodySmall,
                    color = NeonCyan
                )
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = NeonCyan)
            }
        }

        items(BUILTIN_PRESETS, key = { it.fileName }) { preset ->
            val onSd = sdItems.firstOrNull { it.name.equals(preset.fileName, ignoreCase = true) }
            val isActive = (resp?.loaded == true) && when (activeScene) {
                "dual" -> preset.scene == "face" || preset.scene == "gesture"
                else -> activeScene == preset.scene
            }
            val loadTag = if (preset.scene == "coco") "高算力 · 单选" else "轻量 · 可双开"
            GlowCard(highlighted = isActive, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(preset.title, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 15.sp)
                        Spacer(Modifier.height(2.dp))
                        Text("${preset.specs} · $loadTag", color = if (isActive) NeonCyan else NeonViolet, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    }
                    Switch(
                        checked = isActive,
                        enabled = !busy,
                        onCheckedChange = { checked -> toggleBuiltin(preset, checked) }
                    )
                }
                Text(preset.subtitle, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ObsidianCardAlt)
                        .border(1.dp, HairlineBorder.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    preset.usageGuide.forEach { tip ->
                        Text("• $tip", color = TextSecondary, fontSize = 11.sp, lineHeight = 16.sp)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (onSd != null) "${preset.fileName} · ${onSd.size / 1024} KB" else "${preset.fileName} · 自动写入 SD",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background((if (isActive) NeonGreen else NeonCyan).copy(alpha = 0.14f))
                            .border(1.dp, (if (isActive) NeonGreen else HairlineBorder).copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        if (isActive) PulsingDot(NeonGreen, size = 6.dp)
                        Text(
                            if (isActive) "已启用" else if (onSd != null) "未启用" else "内置待写入",
                            color = if (isActive) NeonGreen else TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        item {
            OutlinedButton(
                onClick = { filePicker.launch("*/*") },
                enabled = !busy,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
            ) {
                Icon(Icons.Default.UploadFile, null, Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text("导入其他自定义 .tflite 模型（可选）")
            }
        }
    }
}
