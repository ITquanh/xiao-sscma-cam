package com.xiaoai.cam

import android.Manifest
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.xiaoai.cam.data.*
import com.xiaoai.cam.ui.*
import com.xiaoai.cam.ui.theme.*
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var prefs: SecurePrefs
    private lateinit var ble: BleManager
    private lateinit var api: ApiClient
    private lateinit var speech: SpeechTranslateService
    private lateinit var liveRecorder: LiveTranscribeRecorder
    private lateinit var imageLoader: ImageLoader

    private var pendingAfterPerm: (() -> Unit)? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            pendingAfterPerm?.invoke()
        }
        pendingAfterPerm = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Immersive obsidian system bars
        window.statusBarColor = AndroidColor.parseColor("#070B14")
        window.navigationBarColor = AndroidColor.parseColor("#070B14")

        prefs = SecurePrefs(applicationContext)
        ble = BleManager(applicationContext, prefs)
        api = ApiClient(prefs)
        speech = SpeechTranslateService(applicationContext, prefs)
        liveRecorder = LiveTranscribeRecorder(api, speech, prefs)
        imageLoader = ImageLoader.Builder(applicationContext)
            .okHttpClient(api.authedHttpClient)
            .respectCacheHeaders(false)
            .memoryCache {
                MemoryCache.Builder(applicationContext)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "photo_cache"))
                    .maxSizeBytes(100L * 1024L * 1024L)
                    .build()
            }
            .build()

        // Auto-reconnect last paired BLE device silently on launch (if permissions already granted)
        tryAutoConnectBle()

        setContent {
            XiaoAppTheme {
                var selectedTab by remember { mutableStateOf(0) }
                val bleAuthed by ble.authed.collectAsState()
                val bleConnected by ble.connected.collectAsState()
                val bleStatusJson by ble.bleStatusJson.collectAsState()
                val liveRunning by liveRecorder.running.collectAsState()

                val tabs = listOf(
                    "控制" to Icons.Default.Radar,
                    "相册" to Icons.Default.PhotoLibrary,
                    "同译" to Icons.Default.GraphicEq,
                    "模型" to Icons.Default.Memory,
                    "设置" to Icons.Default.Tune
                )

                val statusPillColor = when {
                    liveRunning -> NeonCoral
                    bleAuthed -> NeonGreen
                    bleConnected -> NeonAmber
                    else -> NeonCyan
                }
                val liveIp = bleStatusJson?.get("ip")?.asString?.ifBlank { prefs.deviceIp } ?: prefs.deviceIp
                val statusPillText = when {
                    liveRunning -> "同译录音中"
                    bleAuthed -> "BLE · $liveIp"
                    bleConnected -> "BLE 认证中"
                    else -> liveIp.ifBlank { "待连接" }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF0A1224), ObsidianBg, Color(0xFF050810))
                            )
                        )
                ) {
                    Scaffold(
                        containerColor = Color.Transparent,
                        topBar = {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // Glowing Camera Aperture Brand Mark
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Brush.linearGradient(listOf(NeonCyan, NeonViolet)))
                                        .padding(2.dp)
                                        .clip(CircleShape)
                                        .background(ObsidianBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Camera,
                                        contentDescription = null,
                                        tint = NeonCyan,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "XIAO AI CAM",
                                        color = TextPrimary,
                                        fontWeight = FontWeight.ExtraBold,
                                        fontSize = 16.sp,
                                        letterSpacing = 1.2.sp
                                    )
                                    Text(
                                        text = "SENSECRAFT · ESP32-S3",
                                        color = TextSecondary,
                                        fontSize = 10.sp,
                                        letterSpacing = 1.sp
                                    )
                                }
                                // Live HUD Status Pill
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(20.dp))
                                        .background(statusPillColor.copy(alpha = 0.12f))
                                        .border(1.dp, statusPillColor.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    PulsingDot(color = statusPillColor, size = 7.dp, animate = bleAuthed || liveRunning)
                                    Text(
                                        text = statusPillText,
                                        color = statusPillColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
                        },
                        bottomBar = {
                            // Floating Glass Pill Navigation Dock
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(26.dp))
                                        .background(Color(0xEE10192D))
                                        .border(
                                            1.dp,
                                            Brush.horizontalGradient(
                                                listOf(
                                                    NeonCyan.copy(alpha = 0.35f),
                                                    HairlineBorder,
                                                    NeonViolet.copy(alpha = 0.35f)
                                                )
                                            ),
                                            RoundedCornerShape(26.dp)
                                        )
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    tabs.forEachIndexed { idx, (label, icon) ->
                                        val isSelected = selectedTab == idx
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(20.dp))
                                                .background(
                                                    if (isSelected) Brush.horizontalGradient(
                                                        listOf(NeonCyan.copy(alpha = 0.22f), NeonViolet.copy(alpha = 0.22f))
                                                    ) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                                                )
                                                .clickable { selectedTab = idx }
                                                .padding(vertical = 8.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(2.dp)
                                            ) {
                                                Icon(
                                                    imageVector = icon,
                                                    contentDescription = label,
                                                    tint = if (isSelected) NeonCyan else TextSecondary,
                                                    modifier = Modifier.size(21.dp)
                                                )
                                                Text(
                                                    text = label,
                                                    fontSize = 10.sp,
                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                    color = if (isSelected) NeonCyan else TextSecondary
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    ) { padding ->
                        Box(Modifier.padding(padding).fillMaxSize()) {
                            when (selectedTab) {
                                0 -> HomeScreen(
                                    prefs = prefs,
                                    ble = ble,
                                    api = api,
                                    imageLoader = imageLoader,
                                    onRequestBlePermissions = { requestBlePermissionsAndRun { ble.startScan() } }
                                )
                                1 -> GalleryScreen(api = api, speech = speech, imageLoader = imageLoader)
                                2 -> AudioScreen(
                                    prefs = prefs,
                                    ble = ble,
                                    api = api,
                                    speech = speech,
                                    liveRecorder = liveRecorder,
                                    onRequestMicPermission = {
                                        permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                    }
                                )
                                3 -> ModelScreen(api = api)
                                4 -> SettingsScreen(prefs = prefs, ble = ble, api = api)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun tryAutoConnectBle() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val allOk = perms.all {
            androidx.core.content.ContextCompat.checkSelfPermission(this, it) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (allOk) {
            ble.autoReconnectIfKnown()
        }
    }

    private fun requestBlePermissionsAndRun(onGranted: () -> Unit) {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val allOk = perms.all {
            androidx.core.content.ContextCompat.checkSelfPermission(this, it) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (allOk) {
            onGranted()
        } else {
            pendingAfterPerm = onGranted
            permLauncher.launch(perms)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        liveRecorder.stop()
        ble.disconnect()
    }
}
