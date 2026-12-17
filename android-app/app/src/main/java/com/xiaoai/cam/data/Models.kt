package com.xiaoai.cam.data

data class DeviceStatus(
    val version: String = "",
    val hardware: String = "",
    val uptimeSec: Long = 0,
    val powerMode: String = "B",
    val otaSlot: String = "app0",
    val chipTempC: Float = 0f,
    val motionPreFilter: Boolean = true,
    val scheduleEnabled: Boolean = false,
    val wifi: WifiStatus = WifiStatus(),
    val ble: BleStatus = BleStatus(),
    val ai: AiStatus = AiStatus(),
    val sd: SdStatus = SdStatus(),
    val audio: AudioStatus = AudioStatus(),
    val video: VideoRecStatus = VideoRecStatus(),
    val mem: MemStatus = MemStatus(),
    val cam: CamTuneStatus = CamTuneStatus()
)

data class VideoRecStatus(
    val recording: Boolean = false,
    val activeFile: String = "",
    val frames: Int = 0,
    val elapsedSec: Int = 0
)

data class CamTuneStatus(
    val brightness: Int = 1,
    val aeLevel: Int = 2
)

data class WifiStatus(
    val active: Boolean = false,
    val ap: Boolean = false,
    val ip: String = "",
    val ssid: String = "",
    val rssi: Int = 0
)

data class BleStatus(
    val name: String = "XIAO-AI-Cam",
    val connected: Boolean = false,
    val ownerPresent: Boolean = false
)

data class AiStatus(
    val scene: String = "face",
    val loaded: Boolean = false,
    val modelPath: String = "",
    val modelType: String = "NONE",
    val inferenceMs: Long = 0,
    val hits: Int = 0,
    val lastError: String = ""
)

data class SdStatus(
    val mounted: Boolean = false,
    val cardType: String = "",
    val totalMb: Long = 0,
    val usedMb: Long = 0,
    val freeMb: Long = 0,
    val photos: Int = 0,
    val audios: Int = 0,
    val videos: Int = 0,
    val loopOverwrite: Boolean = true,
    val minFreeMb: Int = 300,
    val removedCount: Int = 0
)

data class AudioStatus(
    val recording: Boolean = false,
    val streaming: Boolean = false,
    val activeFile: String = "",
    val dataBytes: Long = 0,
    val rms: Int = 0
)

data class MemStatus(
    val freeHeap: Long = 0,
    val freePsram: Long = 0,
    val totalPsram: Long = 0
)

data class PhotoItem(
    val name: String = "",
    val size: Long = 0,
    val ai: Boolean = false
)

data class PhotoPageResp(
    val page: Int = 1,
    val size: Int = 24,
    val total: Int = 0,
    val items: List<PhotoItem> = emptyList()
)

data class AudioItem(
    val name: String = "",
    val size: Long = 0,
    val durationSec: Float = 0f
)

data class AudioPageResp(
    val page: Int = 1,
    val size: Int = 30,
    val total: Int = 0,
    val items: List<AudioItem> = emptyList()
)

data class VideoItem(
    val name: String = "",
    val size: Long = 0
)

data class VideoPageResp(
    val page: Int = 1,
    val size: Int = 24,
    val total: Int = 0,
    val items: List<VideoItem> = emptyList()
)

data class ModelItem(
    val name: String = "",
    val size: Long = 0
)

data class ModelListResp(
    val loaded: Boolean = false,
    val loadedPath: String = "",
    val modelType: String = "NONE",
    val scene: String = "face",
    val faceModelPath: String = "",
    val gestureModelPath: String = "",
    val items: List<ModelItem> = emptyList()
)

data class DeviceConfig(
    var wifiSsid: String = "",
    var wifiPass: String = "",
    var bleName: String = "XIAO-AI-Cam",
    var presenceDisarmEnabled: Boolean = false,
    var ownerBleTarget: String = "",
    var ownerRssiThreshold: Int = -75,
    var powerMode: String = "B",
    var patrolIntervalSec: Int = 5,
    var wifiIdleTimeoutSec: Int = 180,
    var deepSleepIntervalSec: Int = 60,
    var aiScene: String = "face",
    var scoreThreshold: Float = 0.55f,
    var confirmFrames: Int = 2,
    var cooldownSec: Int = 30,
    var alertRecordAudio: Boolean = true,
    var alertAudioSec: Int = 30,
    var alertRecordVideo: Boolean = true,
    var alertVideoSec: Int = 30,
    var motionPreFilter: Boolean = true,
    var motionDirectTrigger: Boolean = true,
    var motionThreshold: Int = 14,
    var scheduleEnabled: Boolean = false,
    var scheduleStartHour: Int = 22,
    var scheduleEndHour: Int = 7,
    var hdFrameSize: Int = 1,
    var liveStreamMode: Int = 0,
    var micGain: Int = 8,
    var loopOverwrite: Boolean = true,
    var minFreeMb: Int = 300,
    var wechatWorkEnabled: Boolean = true,
    var wechatWorkUrl: String = "",
    var wechatSendImage: Boolean = true,
    var serverChanEnabled: Boolean = false,
    var serverChanKey: String = "",
    var pushPlusEnabled: Boolean = false,
    var pushPlusToken: String = "",
    var customWebhookEnabled: Boolean = false,
    var customWebhookUrl: String = "",
    var mqttEnabled: Boolean = false,
    var mqttHost: String = "",
    var mqttPort: Int = 1883,
    var mqttUser: String = "",
    var mqttPass: String = "",
    var mqttPrefix: String = "xiao-ai-cam"
)

data class BleDeviceFound(
    val name: String,
    val address: String,
    val rssi: Int
)

data class BleAlertEvent(
    val scene: String = "",
    val label: String = "",
    val score: Float = 0f,
    val hits: Int = 0,
    val photo: String = "",
    val audio: String = "",
    val video: String = "",
    val ts: String = ""
)

data class TranscriptRecord(
    val audioName: String,
    val transcript: String = "",
    val translation: String = "",
    val targetLang: String = "中文",
    val updatedAt: Long = System.currentTimeMillis()
)

data class LiveSegment(
    val index: Int,
    val timestamp: String,
    val transcript: String,
    val translation: String,
    val translating: Boolean = false,
    val isPartial: Boolean = false,
    val asrMs: Long = 0L,
    val translateMs: Long = 0L
)

enum class LiveAudioSource(val label: String) {
    ESP32_MIC("ESP32 板载麦克风实时流"),
    PHONE_MIC("手机本机麦克风")
}

enum class SpeechPreset(
    val shortLabel: String,
    val displayName: String,
    val asrUrl: String,
    val asrModel: String,
    val translateUrl: String,
    val translateModel: String
) {
    SILICONFLOW(
        "硅基免费",
        "硅基流动 (免费 · 国内直连)",
        "https://api.siliconflow.cn/v1/audio/transcriptions",
        "FunAudioLLM/SenseVoiceSmall",
        "https://api.siliconflow.cn/v1/chat/completions",
        "Qwen/Qwen2.5-7B-Instruct"
    ),
    GROQ(
        "Groq免费",
        "Groq (免费额度 · 极速 Whisper)",
        "https://api.groq.com/openai/v1/audio/transcriptions",
        "whisper-large-v3-turbo",
        "https://api.groq.com/openai/v1/chat/completions",
        "llama-3.3-70b-versatile"
    ),
    ALIYUN(
        "阿里百炼",
        "阿里云百炼 (国内直连)",
        "https://dashscope.aliyuncs.com/compatible-mode/v1/audio/transcriptions",
        "qwen3-asr-flash",
        "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
        "qwen-turbo"
    ),
    CUSTOM(
        "本地免费",
        "本地自建 (FunASR / Whisper + Ollama)",
        "http://192.168.2.100:8000/v1/audio/transcriptions",
        "sensevoice",
        "http://192.168.2.100:11434/v1/chat/completions",
        "qwen2.5:7b"
    )
}
