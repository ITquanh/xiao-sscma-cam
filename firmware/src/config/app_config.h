#pragma once

#include <Arduino.h>
#include <stdint.h>

enum class PowerMode : uint8_t {
    MODE_A_FULL_SPEED = 0,       // Wi-Fi + AI always on (USB recommended)
    MODE_B_BLE_STANDBY = 1,      // Default: BLE always on + intermittent AI + on-demand Wi-Fi wake
    MODE_C_DEEP_SLEEP = 2        // Deep sleep scheduled wake + 60s cold-boot maintenance window
};

enum class AiScene : uint8_t {
    FACE_PERSON = 0,             // Face / Person detection (/models/face_person.tflite)
    GESTURE = 1,                 // Hand gesture recognition (/models/gesture.tflite)
    DUAL_PATROL = 2,             // Sequential Face/Person + Gesture patrol
    COCO_80 = 3                  // Universal 80-class COCO object detection (/models/coco80.tflite)
};

struct AppConfig {
    // Wi-Fi
    String wifiSsid;
    String wifiPass;

    // BLE
    String bleName;
    bool bleEnabled = true;
    bool presenceDisarmEnabled = false;
    String ownerBleTarget;       // Optional owner BLE MAC or name for auto-disarm
    int8_t ownerRssiThreshold = -75;

    // Power
    PowerMode powerMode = PowerMode::MODE_B_BLE_STANDBY;
    uint32_t patrolIntervalSec = 5;       // Mode B intermittent AI interval
    uint32_t wifiIdleTimeoutSec = 180;    // Mode B Wi-Fi auto-off timeout after App idle
    uint32_t deepSleepIntervalSec = 60;   // Mode C deep sleep timer interval
    uint32_t coldBootMaintSec = 60;       // Mode C cold-boot maintenance window

    // AI
    AiScene aiScene = AiScene::FACE_PERSON;
    String faceModelPath = "/models/face_person.tflite";
    String gestureModelPath = "/models/gesture.tflite";
    String cocoModelPath = "/models/coco80.tflite";
    float scoreThreshold = 0.55f;
    float nmsThreshold = 0.45f;
    uint8_t confirmFrames = 2;            // Consecutive hit frames for debounce
    uint32_t cooldownSec = 30;            // Per-scene alert cooldown
    bool alertRecordAudio = true;         // Record 30s WAV clip on AI/motion event
    uint8_t alertAudioSec = 30;
    bool alertRecordVideo = true;         // Record 30s MJPEG AVI video on AI/motion event
    uint8_t alertVideoSec = 30;
    bool motionPreFilter = true;          // 2-stage power-saving frame-diff before AI
    bool motionDirectTrigger = true;      // Direct trigger photo+video+audio on rapid scene motion
    uint8_t motionThreshold = 14;         // Luma diff threshold (5..50)
    bool scheduleEnabled = false;         // Scheduled arming window (Beijing time)
    uint8_t scheduleStartHour = 22;       // 0..23
    uint8_t scheduleEndHour = 7;          // 0..23 (supports overnight wrap)

    // Camera
    bool camVflip = true;
    bool camHmirror = true;
    uint8_t hdFrameSize = 1;              // 0=VGA(640x480), 1=SVGA(800x600), 2=UXGA(1600x1200)
    uint8_t jpegQuality = 8;
    int8_t camBrightness = 1;             // -2..+2
    int8_t camAeLevel = 2;                // -2..+2 (exposure compensation)
    uint8_t liveStreamMode = 0;           // 0=QVGA(320x240 ultra-fast), 1=HVGA(480x320 balanced), 2=VGA(640x480 crisp)

    // Audio
    uint8_t micGain = 8;                  // 1..12x digital gain

    // Storage (Circular / Loop Overwrite to prevent SD full)
    bool loopOverwrite = true;
    uint32_t minFreeMb = 300;

    // Notifications
    bool wechatWorkEnabled = true;
    String wechatWorkUrl;
    bool wechatSendImage = true;

    bool serverChanEnabled = false;
    String serverChanKey;

    bool pushPlusEnabled = false;
    String pushPlusToken;

    bool customWebhookEnabled = false;
    String customWebhookUrl;

    bool mqttEnabled = false;
    String mqttHost;
    uint16_t mqttPort = 1883;
    String mqttUser;
    String mqttPass;
    String mqttPrefix = "xiao-ai-cam";
};

class ConfigManager {
public:
    bool begin();
    bool save();
    bool loadFromSdIfPresent();
    bool saveToSd();

    AppConfig& get() { return cfg_; }
    const AppConfig& get() const { return cfg_; }

    // Credentials stored exclusively in NVS (never written in plaintext to SD /config.json)
    String getAuthSecret();
    bool setAuthSecret(const String& secret);
    uint32_t getBlePasskey();
    bool setBlePasskey(uint32_t pin);

    static const char* powerModeToStr(PowerMode m);
    static PowerMode strToPowerMode(const String& s);
    static const char* sceneToStr(AiScene s);
    static AiScene strToScene(const String& s);

private:
    AppConfig cfg_;
    void loadFromNvs();
    void saveToNvs();
};

extern ConfigManager g_config;
