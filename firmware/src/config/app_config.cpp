#include "app_config.h"

#include <ArduinoJson.h>
#include <Preferences.h>
#include <SD.h>

#include "app_pins.h"
#if __has_include("local_secrets.h")
#include "local_secrets.h"
#else
#include "local_secrets.example.h"
#endif

ConfigManager g_config;

static const char* kNvsNamespace = "xiao_cfg";
static const char* kAuthNamespace = "xiao_auth";
static const char* kSdConfigPath = "/config.json";

const char* ConfigManager::powerModeToStr(PowerMode m) {
    switch (m) {
        case PowerMode::MODE_A_FULL_SPEED:  return "A";
        case PowerMode::MODE_B_BLE_STANDBY: return "B";
        case PowerMode::MODE_C_DEEP_SLEEP:  return "C";
        default: return "B";
    }
}

PowerMode ConfigManager::strToPowerMode(const String& s) {
    if (s == "A" || s == "a" || s == "full") return PowerMode::MODE_A_FULL_SPEED;
    if (s == "C" || s == "c" || s == "sleep" || s == "deep_sleep") return PowerMode::MODE_C_DEEP_SLEEP;
    return PowerMode::MODE_B_BLE_STANDBY;
}

const char* ConfigManager::sceneToStr(AiScene s) {
    switch (s) {
        case AiScene::FACE_PERSON: return "face";
        case AiScene::GESTURE:     return "gesture";
        case AiScene::DUAL_PATROL: return "dual";
        case AiScene::COCO_80:     return "coco";
        default: return "face";
    }
}

AiScene ConfigManager::strToScene(const String& s) {
    if (s == "gesture") return AiScene::GESTURE;
    if (s == "dual" || s == "patrol") return AiScene::DUAL_PATROL;
    if (s == "coco" || s == "coco80" || s == "object") return AiScene::COCO_80;
    return AiScene::FACE_PERSON;
}

bool ConfigManager::begin() {
    cfg_.bleName = DEFAULT_BLE_NAME;
    cfg_.wifiSsid = INITIAL_WIFI_SSID;
    cfg_.wifiPass = INITIAL_WIFI_PASS;
    cfg_.wechatWorkUrl = INITIAL_WECHAT_WORK_URL;
    cfg_.wechatWorkEnabled = (cfg_.wechatWorkUrl.length() > 10);

    // Seed initial auth secret & BLE passkey into NVS if not present
    Preferences authPref;
    if (authPref.begin(kAuthNamespace, false)) {
        if (!authPref.isKey("secret")) {
            authPref.putString("secret", INITIAL_AUTH_PIN);
        }
        if (!authPref.isKey("passkey")) {
            uint32_t pin = strtoul(INITIAL_AUTH_PIN, nullptr, 10);
            if (pin > 999999) pin = 123456;
            authPref.putUInt("passkey", pin);
        }
        authPref.end();
    }

    loadFromNvs();
    return true;
}

void ConfigManager::loadFromNvs() {
    Preferences pref;
    if (!pref.begin(kNvsNamespace, false)) return;

    if (pref.isKey("wifi_ssid")) cfg_.wifiSsid = pref.getString("wifi_ssid", cfg_.wifiSsid);
    if (pref.isKey("wifi_pass")) cfg_.wifiPass = pref.getString("wifi_pass", cfg_.wifiPass);
    cfg_.bleName = pref.getString("ble_name", cfg_.bleName);
    cfg_.bleEnabled = pref.getBool("ble_en", cfg_.bleEnabled);
    cfg_.presenceDisarmEnabled = pref.getBool("pres_en", cfg_.presenceDisarmEnabled);
    cfg_.ownerBleTarget = pref.getString("owner_ble", cfg_.ownerBleTarget);
    cfg_.ownerRssiThreshold = pref.getChar("owner_rssi", cfg_.ownerRssiThreshold);

    cfg_.powerMode = static_cast<PowerMode>(pref.getUChar("pwr_mode", static_cast<uint8_t>(cfg_.powerMode)));
    cfg_.patrolIntervalSec = pref.getUInt("patrol_s", cfg_.patrolIntervalSec);
    cfg_.wifiIdleTimeoutSec = pref.getUInt("wifi_idle", cfg_.wifiIdleTimeoutSec);
    cfg_.deepSleepIntervalSec = pref.getUInt("ds_sec", cfg_.deepSleepIntervalSec);
    cfg_.coldBootMaintSec = pref.getUInt("maint_s", cfg_.coldBootMaintSec);

    cfg_.aiScene = static_cast<AiScene>(pref.getUChar("ai_scene", static_cast<uint8_t>(cfg_.aiScene)));
    cfg_.faceModelPath = pref.getString("face_mdl", cfg_.faceModelPath);
    cfg_.gestureModelPath = pref.getString("gest_mdl", cfg_.gestureModelPath);
    cfg_.cocoModelPath = pref.getString("coco_mdl", cfg_.cocoModelPath);
    cfg_.scoreThreshold = pref.getFloat("score_th", cfg_.scoreThreshold);
    cfg_.nmsThreshold = pref.getFloat("nms_th", cfg_.nmsThreshold);
    cfg_.confirmFrames = pref.getUChar("cfm_frm", cfg_.confirmFrames);
    cfg_.cooldownSec = pref.getUInt("cool_s", cfg_.cooldownSec);
    cfg_.alertRecordAudio = pref.getBool("alrt_rec", cfg_.alertRecordAudio);
    cfg_.alertAudioSec = pref.getUChar("alrt_sec", cfg_.alertAudioSec);
    cfg_.alertRecordVideo = pref.getBool("alrt_vid", cfg_.alertRecordVideo);
    cfg_.alertVideoSec = pref.getUChar("alrt_vsec", cfg_.alertVideoSec);
    cfg_.motionPreFilter = pref.getBool("mot_en", cfg_.motionPreFilter);
    cfg_.motionDirectTrigger = pref.getBool("mot_dir", cfg_.motionDirectTrigger);
    cfg_.motionThreshold = pref.getUChar("mot_th", cfg_.motionThreshold);
    cfg_.scheduleEnabled = pref.getBool("sch_en", cfg_.scheduleEnabled);
    cfg_.scheduleStartHour = pref.getUChar("sch_s", cfg_.scheduleStartHour);
    cfg_.scheduleEndHour = pref.getUChar("sch_e", cfg_.scheduleEndHour);

    // One-time migration: trigger 30s video + 30s audio + HD photo on detection
    if (!pref.getBool("cfg_v4_vid30", false)) {
        cfg_.alertRecordAudio = true;
        cfg_.alertAudioSec = 30;
        cfg_.alertRecordVideo = true;
        cfg_.alertVideoSec = 30;
        pref.putBool("alrt_rec", true);
        pref.putUChar("alrt_sec", 30);
        pref.putBool("alrt_vid", true);
        pref.putUChar("alrt_vsec", 30);
        pref.putBool("cfg_v4_vid30", true);
    }

    cfg_.camVflip = pref.getBool("cam_vf", cfg_.camVflip);
    cfg_.camHmirror = pref.getBool("cam_hm", cfg_.camHmirror);
    cfg_.hdFrameSize = pref.getUChar("hd_sz", cfg_.hdFrameSize);
    cfg_.jpegQuality = pref.getUChar("jpg_q", cfg_.jpegQuality);
    cfg_.camBrightness = pref.getChar("cam_bri", cfg_.camBrightness);
    cfg_.camAeLevel = pref.getChar("cam_ae", cfg_.camAeLevel);
    cfg_.liveStreamMode = pref.getUChar("live_md", cfg_.liveStreamMode);
    cfg_.micGain = pref.getUChar("mic_gain", cfg_.micGain);
    cfg_.loopOverwrite = pref.getBool("loop_ov", cfg_.loopOverwrite);
    cfg_.minFreeMb = pref.getUInt("min_free", cfg_.minFreeMb);
    if (!pref.getBool("cfg_v3_loop", false)) {
        cfg_.loopOverwrite = true;
        if (cfg_.minFreeMb < 256) cfg_.minFreeMb = 300;
        pref.putBool("loop_ov", cfg_.loopOverwrite);
        pref.putUInt("min_free", cfg_.minFreeMb);
        pref.putBool("cfg_v3_loop", true);
    }

    if (pref.isKey("wx_en")) cfg_.wechatWorkEnabled = pref.getBool("wx_en", cfg_.wechatWorkEnabled);
    if (pref.isKey("wx_url")) cfg_.wechatWorkUrl = pref.getString("wx_url", cfg_.wechatWorkUrl);
    cfg_.wechatSendImage = pref.getBool("wx_img", cfg_.wechatSendImage);

    cfg_.serverChanEnabled = pref.getBool("sc_en", cfg_.serverChanEnabled);
    cfg_.serverChanKey = pref.getString("sc_key", cfg_.serverChanKey);
    cfg_.pushPlusEnabled = pref.getBool("pp_en", cfg_.pushPlusEnabled);
    cfg_.pushPlusToken = pref.getString("pp_tok", cfg_.pushPlusToken);
    cfg_.customWebhookEnabled = pref.getBool("cw_en", cfg_.customWebhookEnabled);
    cfg_.customWebhookUrl = pref.getString("cw_url", cfg_.customWebhookUrl);

    cfg_.mqttEnabled = pref.getBool("mq_en", cfg_.mqttEnabled);
    cfg_.mqttHost = pref.getString("mq_host", cfg_.mqttHost);
    cfg_.mqttPort = pref.getUShort("mq_port", cfg_.mqttPort);
    cfg_.mqttUser = pref.getString("mq_user", cfg_.mqttUser);
    cfg_.mqttPass = pref.getString("mq_pass", cfg_.mqttPass);
    cfg_.mqttPrefix = pref.getString("mq_pfx", cfg_.mqttPrefix);

    pref.end();
}

void ConfigManager::saveToNvs() {
    Preferences pref;
    if (!pref.begin(kNvsNamespace, false)) return;

    pref.putString("wifi_ssid", cfg_.wifiSsid);
    pref.putString("wifi_pass", cfg_.wifiPass);
    pref.putString("ble_name", cfg_.bleName);
    pref.putBool("ble_en", cfg_.bleEnabled);
    pref.putBool("pres_en", cfg_.presenceDisarmEnabled);
    pref.putString("owner_ble", cfg_.ownerBleTarget);
    pref.putChar("owner_rssi", cfg_.ownerRssiThreshold);

    pref.putUChar("pwr_mode", static_cast<uint8_t>(cfg_.powerMode));
    pref.putUInt("patrol_s", cfg_.patrolIntervalSec);
    pref.putUInt("wifi_idle", cfg_.wifiIdleTimeoutSec);
    pref.putUInt("ds_sec", cfg_.deepSleepIntervalSec);
    pref.putUInt("maint_s", cfg_.coldBootMaintSec);

    pref.putUChar("ai_scene", static_cast<uint8_t>(cfg_.aiScene));
    pref.putString("face_mdl", cfg_.faceModelPath);
    pref.putString("gest_mdl", cfg_.gestureModelPath);
    pref.putString("coco_mdl", cfg_.cocoModelPath);
    pref.putFloat("score_th", cfg_.scoreThreshold);
    pref.putFloat("nms_th", cfg_.nmsThreshold);
    pref.putUChar("cfm_frm", cfg_.confirmFrames);
    pref.putUInt("cool_s", cfg_.cooldownSec);
    pref.putBool("alrt_rec", cfg_.alertRecordAudio);
    pref.putUChar("alrt_sec", cfg_.alertAudioSec);
    pref.putBool("alrt_vid", cfg_.alertRecordVideo);
    pref.putUChar("alrt_vsec", cfg_.alertVideoSec);
    pref.putBool("mot_en", cfg_.motionPreFilter);
    pref.putBool("mot_dir", cfg_.motionDirectTrigger);
    pref.putUChar("mot_th", cfg_.motionThreshold);
    pref.putBool("sch_en", cfg_.scheduleEnabled);
    pref.putUChar("sch_s", cfg_.scheduleStartHour);
    pref.putUChar("sch_e", cfg_.scheduleEndHour);

    pref.putBool("cam_vf", cfg_.camVflip);
    pref.putBool("cam_hm", cfg_.camHmirror);
    pref.putUChar("hd_sz", cfg_.hdFrameSize);
    pref.putUChar("jpg_q", cfg_.jpegQuality);
    pref.putChar("cam_bri", cfg_.camBrightness);
    pref.putChar("cam_ae", cfg_.camAeLevel);
    pref.putUChar("live_md", cfg_.liveStreamMode);
    pref.putUChar("mic_gain", cfg_.micGain);
    pref.putBool("loop_ov", cfg_.loopOverwrite);
    pref.putUInt("min_free", cfg_.minFreeMb);

    pref.putBool("wx_en", cfg_.wechatWorkEnabled);
    pref.putString("wx_url", cfg_.wechatWorkUrl);
    pref.putBool("wx_img", cfg_.wechatSendImage);

    pref.putBool("sc_en", cfg_.serverChanEnabled);
    pref.putString("sc_key", cfg_.serverChanKey);
    pref.putBool("pp_en", cfg_.pushPlusEnabled);
    pref.putString("pp_tok", cfg_.pushPlusToken);
    pref.putBool("cw_en", cfg_.customWebhookEnabled);
    pref.putString("cw_url", cfg_.customWebhookUrl);

    pref.putBool("mq_en", cfg_.mqttEnabled);
    pref.putString("mq_host", cfg_.mqttHost);
    pref.putUShort("mq_port", cfg_.mqttPort);
    pref.putString("mq_user", cfg_.mqttUser);
    pref.putString("mq_pass", cfg_.mqttPass);
    pref.putString("mq_pfx", cfg_.mqttPrefix);

    pref.end();
}

bool ConfigManager::save() {
    saveToNvs();
    saveToSd();
    return true;
}

bool ConfigManager::loadFromSdIfPresent() {
    if (!SD.exists(kSdConfigPath)) return false;
    File f = SD.open(kSdConfigPath, FILE_READ);
    if (!f) return false;

    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, f);
    f.close();
    if (err) return false;

    // Only fill non-secret convenience settings if present on SD
    if (doc["bleName"].is<const char*>()) cfg_.bleName = doc["bleName"].as<String>();
    if (doc["powerMode"].is<const char*>()) cfg_.powerMode = strToPowerMode(doc["powerMode"].as<String>());
    if (doc["aiScene"].is<const char*>()) cfg_.aiScene = strToScene(doc["aiScene"].as<String>());
    if (doc["scoreThreshold"].is<float>()) cfg_.scoreThreshold = doc["scoreThreshold"].as<float>();
    if (doc["cooldownSec"].is<uint32_t>()) cfg_.cooldownSec = doc["cooldownSec"].as<uint32_t>();
    return true;
}

bool ConfigManager::saveToSd() {
    // Non-secret config mirror for easy inspection/backup (no Wi-Fi password, no auth secret, no webhook keys)
    File f = SD.open(kSdConfigPath, FILE_WRITE);
    if (!f) return false;

    JsonDocument doc;
    doc["bleName"] = cfg_.bleName;
    doc["powerMode"] = powerModeToStr(cfg_.powerMode);
    doc["patrolIntervalSec"] = cfg_.patrolIntervalSec;
    doc["wifiIdleTimeoutSec"] = cfg_.wifiIdleTimeoutSec;
    doc["deepSleepIntervalSec"] = cfg_.deepSleepIntervalSec;
    doc["aiScene"] = sceneToStr(cfg_.aiScene);
    doc["faceModelPath"] = cfg_.faceModelPath;
    doc["gestureModelPath"] = cfg_.gestureModelPath;
    doc["scoreThreshold"] = cfg_.scoreThreshold;
    doc["cooldownSec"] = cfg_.cooldownSec;
    doc["alertRecordAudio"] = cfg_.alertRecordAudio;
    doc["hdFrameSize"] = cfg_.hdFrameSize;
    doc["micGain"] = cfg_.micGain;
    serializeJsonPretty(doc, f);
    f.close();
    return true;
}

String ConfigManager::getAuthSecret() {
    Preferences pref;
    String val = INITIAL_AUTH_PIN;
    if (pref.begin(kAuthNamespace, true)) {
        val = pref.getString("secret", INITIAL_AUTH_PIN);
        pref.end();
    }
    return val;
}

bool ConfigManager::setAuthSecret(const String& secret) {
    if (secret.length() < 4 || secret.length() > 64) return false;
    Preferences pref;
    if (!pref.begin(kAuthNamespace, false)) return false;
    pref.putString("secret", secret);
    pref.end();
    return true;
}

uint32_t ConfigManager::getBlePasskey() {
    Preferences pref;
    uint32_t pin = 123456;
    if (pref.begin(kAuthNamespace, true)) {
        pin = pref.getUInt("passkey", 123456);
        pref.end();
    }
    return pin;
}

bool ConfigManager::setBlePasskey(uint32_t pin) {
    if (pin > 999999) return false;
    Preferences pref;
    if (!pref.begin(kAuthNamespace, false)) return false;
    pref.putUInt("passkey", pin);
    pref.end();
    return true;
}
