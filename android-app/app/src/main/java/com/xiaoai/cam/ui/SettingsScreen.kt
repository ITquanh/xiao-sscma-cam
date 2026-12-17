package com.xiaoai.cam.ui

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaoai.cam.data.*
import com.xiaoai.cam.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    prefs: SecurePrefs,
    ble: BleManager,
    api: ApiClient
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bleAuthed by ble.authed.collectAsState()
    val bleStatusJson by ble.bleStatusJson.collectAsState()
    var waitingBleWifi by remember { mutableStateOf(false) }
    var otaBusy by remember { mutableStateOf(false) }

    var localSecret by remember { mutableStateOf(prefs.authSecret) }
    var newDeviceSecret by remember { mutableStateOf("") }
    var newBlePin by remember { mutableStateOf("") }

    var wifiSsid by remember { mutableStateOf("") }
    var wifiPass by remember { mutableStateOf("") }
    var wxEnabled by remember { mutableStateOf(true) }
    var wxUrl by remember { mutableStateOf("") }
    var wxSendImg by remember { mutableStateOf(true) }
    var scEnabled by remember { mutableStateOf(false) }
    var scKey by remember { mutableStateOf("") }
    var mqttEnabled by remember { mutableStateOf(false) }
    var mqttHost by remember { mutableStateOf("") }
    var mqttPort by remember { mutableStateOf("1883") }
    var presenceEnabled by remember { mutableStateOf(false) }
    var ownerTarget by remember { mutableStateOf("") }
    var patrolSec by remember { mutableStateOf("5") }
    var cooldownSec by remember { mutableStateOf("30") }
    var alertRecAudio by remember { mutableStateOf(true) }
    var alertAudioSec by remember { mutableStateOf("30") }
    var alertRecVideo by remember { mutableStateOf(true) }
    var alertVideoSec by remember { mutableStateOf("30") }
    var loopOverwrite by remember { mutableStateOf(true) }
    var minFreeMb by remember { mutableStateOf("300") }
    var motionPreFilter by remember { mutableStateOf(true) }
    var motionDirectTrigger by remember { mutableStateOf(true) }
    var motionThreshold by remember { mutableStateOf("14") }
    var liveStreamMode by remember { mutableStateOf(0) }
    var scheduleEnabled by remember { mutableStateOf(false) }
    var scheduleStartHour by remember { mutableStateOf("22") }
    var scheduleEndHour by remember { mutableStateOf("7") }

    // Speech-to-Text & Translation settings (stored securely on phone)
    var useWsAsr by remember { mutableStateOf(prefs.useRealtimeWsAsr) }
    var useDashFastTr by remember { mutableStateOf(prefs.useDashScopeFastTranslate) }
    var dashKey by remember { mutableStateOf(prefs.dashScopeApiKey) }
    var dashModel by remember { mutableStateOf(prefs.dashScopeAsrModel) }
    var dashTrModel by remember { mutableStateOf(prefs.dashScopeTranslateModel) }
    var asrUrl by remember { mutableStateOf(prefs.asrUrl) }
    var asrKey by remember { mutableStateOf(prefs.asrApiKey) }
    var asrModel by remember { mutableStateOf(prefs.asrModel) }
    var trUrl by remember { mutableStateOf(prefs.translateUrl) }
    var trKey by remember { mutableStateOf(prefs.translateApiKey) }
    var trModel by remember { mutableStateOf(prefs.translateModel) }

    var msg by remember { mutableStateOf("") }
    var loadedCfg by remember { mutableStateOf<DeviceConfig?>(null) }

    fun pullDeviceConfig() {
        scope.launch {
            api.fetchConfig()
                .onSuccess { c ->
                    loadedCfg = c
                    wifiSsid = c.wifiSsid
                    wxEnabled = c.wechatWorkEnabled
                    wxUrl = c.wechatWorkUrl
                    wxSendImg = c.wechatSendImage
                    scEnabled = c.serverChanEnabled
                    scKey = c.serverChanKey
                    mqttEnabled = c.mqttEnabled
                    mqttHost = c.mqttHost
                    mqttPort = c.mqttPort.toString()
                    presenceEnabled = c.presenceDisarmEnabled
                    ownerTarget = c.ownerBleTarget
                    patrolSec = c.patrolIntervalSec.toString()
                    cooldownSec = c.cooldownSec.toString()
                    alertRecAudio = c.alertRecordAudio
                    alertAudioSec = c.alertAudioSec.toString()
                    alertRecVideo = c.alertRecordVideo
                    alertVideoSec = c.alertVideoSec.toString()
                    loopOverwrite = c.loopOverwrite
                    minFreeMb = c.minFreeMb.toString()
                    motionPreFilter = c.motionPreFilter
                    motionDirectTrigger = c.motionDirectTrigger
                    motionThreshold = c.motionThreshold.toString()
                    liveStreamMode = c.liveStreamMode.coerceIn(0, 2)
                    scheduleEnabled = c.scheduleEnabled
                    scheduleStartHour = c.scheduleStartHour.toString()
                    scheduleEndHour = c.scheduleEndHour.toString()
                    msg = "已同步设备端配置"
                }
                .onFailure { msg = "读取设备配置失败（可先在首页唤醒 Wi-Fi）: ${it.message}" }
        }
    }

    LaunchedEffect(Unit) { pullDeviceConfig() }
    LaunchedEffect(bleStatusJson) {
        val obj = bleStatusJson ?: return@LaunchedEffect
        if (!waitingBleWifi) return@LaunchedEffect
        val wifiOn = obj.get("wifi")?.asBoolean ?: false
        val isAp = obj.get("ap")?.asBoolean ?: false
        val ip = obj.get("ip")?.asString ?: ""
        if (wifiOn && !isAp && ip.isNotBlank()) {
            waitingBleWifi = false
            prefs.deviceIp = ip
            msg = "✅ 蓝牙配网成功！设备已连入路由器，IP: $ip（已自动同步到首页）"
        } else if (wifiOn && isAp) {
            waitingBleWifi = false
            msg = "⚠️ 连接路由器超时（请确认是 2.4GHz Wi-Fi、密码无误且已扣好外置小天线），已回退 AP 热点 192.168.4.1"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (msg.isNotBlank()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Text(msg, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        // 1. 认证与安全设置
        GlowCard(modifier = Modifier.fillMaxWidth()) {
            SectionHeader(icon = Icons.Default.Security, title = "安全认证设置（默认 123456）", accent = NeonCyan)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = localSecret,
                    onValueChange = { localSecret = it },
                    label = { Text("本机连接认证口令 (HMAC-SHA256)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(onClick = {
                    prefs.authSecret = localSecret
                    prefs.sessionToken = ""
                    msg = "已更新手机端连接口令（下次连接生效）"
                }) { Text("保存本机口令") }

                Divider()
                OutlinedTextField(
                    value = newDeviceSecret,
                    onValueChange = { newDeviceSecret = it },
                    label = { Text("修改设备端新管理口令（选填）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = newBlePin,
                    onValueChange = { newBlePin = it.filter { ch -> ch.isDigit() }.take(6) },
                    label = { Text("修改设备端新 6 位蓝牙配对码（选填）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // 2. 蓝牙无感配网 & 微信/MQTT 告警配置
        GlowCard(modifier = Modifier.fillMaxWidth()) {
            SectionHeader(
                icon = Icons.Default.Wifi,
                title = "设备配网 · 布防 · 微信/MQTT告警",
                accent = NeonGreen,
                trailing = { TextButton(onClick = { pullDeviceConfig() }) { Text("拉取", color = NeonCyan) } }
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = wifiSsid, onValueChange = { wifiSsid = it }, label = { Text("家庭/办公 Wi-Fi 名称 (SSID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = wifiPass, onValueChange = { wifiPass = it }, label = { Text("Wi-Fi 密码（留空则不修改）") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                if (bleAuthed) {
                    OutlinedButton(onClick = {
                        waitingBleWifi = true
                        ble.provisionWifi(wifiSsid, wifiPass)
                        msg = "已通过蓝牙加密下发 Wi-Fi 凭据，正在等待设备回传联网结果（约 3~12 秒）..."
                    }, modifier = Modifier.fillMaxWidth()) { Text("通过蓝牙直接配网 (无需切热点)") }
                }

                Divider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = wxEnabled, onCheckedChange = { wxEnabled = it })
                    Spacer(Modifier.width(8.dp))
                    Text("启用企业微信机器人告警")
                }
                OutlinedTextField(value = wxUrl, onValueChange = { wxUrl = it }, label = { Text("企业微信 Webhook URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = wxSendImg, onCheckedChange = { wxSendImg = it })
                    Spacer(Modifier.width(8.dp))
                    Text("推送高清抓拍原图到微信")
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = scEnabled, onCheckedChange = { scEnabled = it })
                    Spacer(Modifier.width(8.dp))
                    Text("启用 Server酱（个人微信）")
                }
                if (scEnabled) {
                    OutlinedTextField(value = scKey, onValueChange = { scKey = it }, label = { Text("Server酱 SendKey") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = mqttEnabled, onCheckedChange = { mqttEnabled = it })
                    Spacer(Modifier.width(8.dp))
                    Text("启用 MQTT 告警与远程控制")
                }
                if (mqttEnabled) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = mqttHost, onValueChange = { mqttHost = it }, label = { Text("MQTT 主机") }, singleLine = true, modifier = Modifier.weight(2f))
                        OutlinedTextField(value = mqttPort, onValueChange = { mqttPort = it }, label = { Text("端口") }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                }

                Divider()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = patrolSec, onValueChange = { patrolSec = it }, label = { Text("模式B巡检间隔(秒)") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = cooldownSec, onValueChange = { cooldownSec = it }, label = { Text("告警冷却(秒)") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = alertRecVideo, onCheckedChange = { alertRecVideo = it })
                    Spacer(Modifier.width(8.dp))
                    Text("检测到变化/目标时自动录视频")
                }
                if (alertRecVideo) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf("10", "15", "30", "60", "90").forEach { sec ->
                            FilterChip(
                                selected = alertVideoSec == sec,
                                onClick = { alertVideoSec = sec },
                                label = { Text("${sec}s", fontSize = 12.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    OutlinedTextField(
                        value = alertVideoSec,
                        onValueChange = { alertVideoSec = it.filter { ch -> ch.isDigit() }.take(3) },
                        label = { Text("自定义自动录视频时长（秒，5~180，默认 30）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = alertRecAudio, onCheckedChange = { alertRecAudio = it })
                    Spacer(Modifier.width(8.dp))
                    Text("检测到变化/目标时同步自动录音")
                }
                if (alertRecAudio) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf("15", "30", "60", "90", "120").forEach { sec ->
                            FilterChip(
                                selected = alertAudioSec == sec,
                                onClick = { alertAudioSec = sec },
                                label = { Text("${sec}s", fontSize = 12.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    OutlinedTextField(
                        value = alertAudioSec,
                        onValueChange = { alertAudioSec = it.filter { ch -> ch.isDigit() }.take(3) },
                        label = { Text("自定义自动录音时长（秒，5~300，默认 30）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = loopOverwrite, onCheckedChange = { loopOverwrite = it })
                    Spacer(Modifier.width(8.dp))
                    Text("SD 卡循环存储（剩余空间不足自动覆盖最旧照片/录音，绝不删模型）")
                }
                if (loopOverwrite) {
                    OutlinedTextField(
                        value = minFreeMb,
                        onValueChange = { minFreeMb = it.filter { ch -> ch.isDigit() }.take(4) },
                        label = { Text("最低保留剩余空间 (MB，默认 300 MB)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Text("实时视频清晰度与流畅度档位（即时生效，不影响高清抓拍）", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf(
                        0 to "⚡ 极速 320P",
                        1 to "⚖️ 均衡 480P",
                        2 to "✨ 超清 640P"
                    ).forEach { (m, label) ->
                        FilterChip(
                            selected = liveStreamMode == m,
                            onClick = { liveStreamMode = m },
                            label = { Text(label, fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = motionDirectTrigger, onCheckedChange = { motionDirectTrigger = it })
                    Spacer(Modifier.width(8.dp))
                    Text("移动侦测直接触发（手掌/物体快速划过立即拍照+录像+录音）")
                }
                if (motionDirectTrigger) {
                    OutlinedTextField(
                        value = motionThreshold,
                        onValueChange = { motionThreshold = it.filter { ch -> ch.isDigit() }.take(2) },
                        label = { Text("移动灵敏度阈值（5~50，越小越灵敏，默认 14）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = motionPreFilter, onCheckedChange = { motionPreFilter = it })
                    Spacer(Modifier.width(8.dp))
                    Text("两级省电移动侦测预过滤（画面有变化才跑 AI，更省电少误报）")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = scheduleEnabled, onCheckedChange = { scheduleEnabled = it })
                    Spacer(Modifier.width(8.dp))
                    Text("定时布防时段（仅在设定时段内检测与告警）")
                }
                if (scheduleEnabled) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = scheduleStartHour,
                            onValueChange = { scheduleStartHour = it.filter { ch -> ch.isDigit() }.take(2) },
                            label = { Text("开始小时 (0~23)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = scheduleEndHour,
                            onValueChange = { scheduleEndHour = it.filter { ch -> ch.isDigit() }.take(2) },
                            label = { Text("结束小时 (0~23)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = presenceEnabled, onCheckedChange = { presenceEnabled = it })
                    Spacer(Modifier.width(8.dp))
                    Text("主人蓝牙在场自动撤防（防误报）")
                }
                if (presenceEnabled) {
                    OutlinedTextField(value = ownerTarget, onValueChange = { ownerTarget = it }, label = { Text("绑定蓝牙 MAC 或设备名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }

                Button(
                    onClick = {
                        scope.launch {
                            val cfg = (loadedCfg ?: DeviceConfig()).apply {
                                this.wifiSsid = wifiSsid
                                this.wifiPass = wifiPass
                                this.wechatWorkEnabled = wxEnabled
                                this.wechatWorkUrl = wxUrl
                                this.wechatSendImage = wxSendImg
                                this.serverChanEnabled = scEnabled
                                this.serverChanKey = scKey
                                this.mqttEnabled = mqttEnabled
                                this.mqttHost = mqttHost
                                this.mqttPort = mqttPort.toIntOrNull() ?: 1883
                                this.presenceDisarmEnabled = presenceEnabled
                                this.ownerBleTarget = ownerTarget
                                this.patrolIntervalSec = patrolSec.toIntOrNull() ?: 5
                                this.cooldownSec = cooldownSec.toIntOrNull() ?: 30
                                this.alertRecordAudio = alertRecAudio
                                this.alertAudioSec = (alertAudioSec.toIntOrNull() ?: 30).coerceIn(5, 250)
                                this.alertRecordVideo = alertRecVideo
                                this.alertVideoSec = (alertVideoSec.toIntOrNull() ?: 30).coerceIn(5, 180)
                                this.loopOverwrite = loopOverwrite
                                this.minFreeMb = (minFreeMb.toIntOrNull() ?: 300).coerceIn(64, 2048)
                                this.motionPreFilter = motionPreFilter
                                this.motionDirectTrigger = motionDirectTrigger
                                this.motionThreshold = (motionThreshold.toIntOrNull() ?: 14).coerceIn(5, 50)
                                this.liveStreamMode = liveStreamMode.coerceIn(0, 2)
                                this.scheduleEnabled = scheduleEnabled
                                this.scheduleStartHour = (scheduleStartHour.toIntOrNull() ?: 22).coerceIn(0, 23)
                                this.scheduleEndHour = (scheduleEndHour.toIntOrNull() ?: 7).coerceIn(0, 23)
                            }
                            val pinInt = if (newBlePin.length == 6) newBlePin.toIntOrNull() else null
                            api.saveConfig(cfg, newDeviceSecret, pinInt)
                                .onSuccess {
                                    if (newDeviceSecret.isNotBlank()) {
                                        prefs.authSecret = newDeviceSecret
                                        localSecret = newDeviceSecret
                                        newDeviceSecret = ""
                                    }
                                    newBlePin = ""
                                    msg = "设备端配置已保存生效！"
                                }
                                .onFailure { msg = "保存失败: ${it.message}" }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("保存全部设备端配置") }
            }
        }

        // 3. 语音转写 & 翻译引擎设置（手机端调用，支持国内直连硅基流动/OpenAI/局域网自建）
        GlowCard(modifier = Modifier.fillMaxWidth()) {
            SectionHeader(icon = Icons.Default.Translate, title = "语音转写 (ASR) 与翻译 API", accent = NeonViolet)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "选择预设厂商并填入 API Key，即可在「同译」页一键转写既有 WAV、翻译及开启实时同录同转同译。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // Ultra-low-latency DashScope WebSocket Streaming ASR toggle
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "⚡ 阿里云百炼 WebSocket 极速流式识别",
                            style = MaterialTheme.typography.labelLarge,
                            color = NeonCyan
                        )
                        Text(
                            "paraformer-realtime-v2，边说边逐字出字幕（~250ms），译文自动走 SSE 流式吐字",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = useWsAsr, onCheckedChange = { useWsAsr = it })
                }
                if (useWsAsr) {
                    OutlinedTextField(
                        value = dashKey,
                        onValueChange = { dashKey = it },
                        label = { Text("阿里云百炼 API Key (sk-...)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf(
                            "fun-asr-realtime" to "Fun-ASR(免费)",
                            "qwen-audio-3.1-asr-flash-streaming" to "Qwen3.1(免费)",
                            "paraformer-realtime-v2" to "Paraformer"
                        ).forEach { (id, label) ->
                            FilterChip(
                                selected = dashModel == id,
                                onClick = { dashModel = id },
                                label = { Text(label, fontSize = 10.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    OutlinedTextField(
                        value = dashModel,
                        onValueChange = { dashModel = it },
                        label = { Text("百炼流式模型 ID (默认 fun-asr-realtime)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "🚀 百炼免费极速翻译（关闭思考直出）",
                                style = MaterialTheme.typography.labelLarge,
                                color = NeonGreen
                            )
                            Text(
                                "默认使用你账户内 100 万免费额度的极速模型 + 边说边同步预翻译",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = useDashFastTr, onCheckedChange = { useDashFastTr = it })
                    }
                    if (useDashFastTr) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(
                                "deepseek-v4.1-flash-1017" to "DS-1017(最快)",
                                "deepseek-v4.1-flash-1214" to "DS-1214(3月)",
                                "qwen4-35b-a3b" to "Qwen4-35B"
                            ).forEach { (id, label) ->
                                FilterChip(
                                    selected = dashTrModel == id,
                                    onClick = { dashTrModel = id },
                                    label = { Text(label, fontSize = 10.sp) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        OutlinedTextField(
                            value = dashTrModel,
                            onValueChange = { dashTrModel = it },
                            label = { Text("百炼翻译模型 ID（免费额度内）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    SpeechPreset.values().forEach { p ->
                        FilledTonalButton(
                            onClick = {
                                asrUrl = p.asrUrl
                                asrModel = p.asrModel
                                trUrl = p.translateUrl
                                trModel = p.translateModel
                                msg = "已套用预设: ${p.displayName}"
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) { Text(p.shortLabel, style = MaterialTheme.typography.labelSmall) }
                    }
                }
                OutlinedTextField(value = asrUrl, onValueChange = { asrUrl = it }, label = { Text("转写 API 地址 (/audio/transcriptions)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = asrModel, onValueChange = { asrModel = it }, label = { Text("转写模型名 (如 FunAudioLLM/SenseVoiceSmall)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = asrKey, onValueChange = { asrKey = it }, label = { Text("API Key（硅基流动/OpenAI 共用）") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = trUrl, onValueChange = { trUrl = it }, label = { Text("翻译 API 地址 (/chat/completions)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = trModel, onValueChange = { trModel = it }, label = { Text("翻译模型名 (如 Qwen/Qwen2.5-7B-Instruct)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = trKey, onValueChange = { trKey = it }, label = { Text("独立翻译 API Key（留空则复用上方 Key）") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())

                Button(
                    onClick = {
                        prefs.useRealtimeWsAsr = useWsAsr
                        prefs.useDashScopeFastTranslate = useDashFastTr
                        prefs.dashScopeApiKey = dashKey
                        prefs.dashScopeAsrModel = dashModel.ifBlank { "paraformer-realtime-v2" }
                        prefs.dashScopeTranslateModel = dashTrModel.ifBlank { "deepseek-v4.1-flash-1017" }
                        prefs.asrUrl = asrUrl
                        prefs.asrModel = asrModel
                        prefs.asrApiKey = asrKey
                        prefs.translateUrl = trUrl
                        prefs.translateModel = trModel
                        prefs.translateApiKey = trKey
                        msg = "语音转写与翻译 API 已加密保存！"
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("保存转写与翻译配置") }
            }
        }

        // 4. Wi-Fi OTA 无线升级固件（双 3.19MB 分区热更新，免插 USB）
        val otaPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                otaBusy = true
                var fname = "firmware.bin"
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) fname = c.getString(idx)
                }
                msg = "正在通过 Wi-Fi OTA 无线刷入 $fname（请勿断电）..."
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }
                if (bytes == null || bytes.size < 4096) {
                    msg = "固件文件读取失败或体积异常"
                    otaBusy = false
                    return@launch
                }
                api.uploadOtaFirmware(fname, bytes)
                    .onSuccess { msg = "✅ OTA 升级成功！设备正在自动重启切换到新固件分区..." }
                    .onFailure { msg = "OTA 失败: ${it.message}" }
                otaBusy = false
            }
        }
        GlowCard(highlighted = true, modifier = Modifier.fillMaxWidth()) {
            SectionHeader(icon = Icons.Default.SystemUpdate, title = "Wi-Fi OTA 无线升级固件", accent = NeonAmber)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "8 MB 双分区（app0 / app1）已就绪。选择编译好的 firmware.bin 即可局域网无线升级并自动重启，彻底免插 USB 线。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (otaBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedButton(
                    onClick = { otaPicker.launch("*/*") },
                    enabled = !otaBusy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (otaBusy) "正在无线刷写固件..." else "选择 firmware.bin 进行无线 OTA 升级") }
            }
        }
    }
}
