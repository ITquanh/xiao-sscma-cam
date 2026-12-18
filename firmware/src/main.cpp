#include <Arduino.h>
#include <WiFi.h>
#include <esp_system.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

#include "app_pins.h"
#include "ai/post_processor.h"
#include "ai/sscma_runner.h"
#include "audio/wav_recorder.h"
#include "auth/auth_manager.h"
#include "ble/ble_service.h"
#include "camera/camera_service.h"
#include "config/app_config.h"
#include "notify/alert_dispatcher.h"
#include "power/power_manager.h"
#include "storage/sd_storage.h"
#include "video/avi_recorder.h"
#include "web/web_portal.h"

SET_LOOP_TASK_STACK_SIZE(16 * 1024);

static PostProcessor g_post;
static uint64_t g_lastPatrolMs = 0;
static bool g_patrolToggleGesture = false;
static uint8_t g_prevLumaGrid[256] = {0};
static bool g_hasPrevLumaGrid = false;
static uint32_t g_motionSkipCounter = 0;
static uint64_t g_lastMotionAlertMs = 0;

static bool isWithinArmSchedule() {
    const auto& cfg = g_config.get();
    if (!cfg.scheduleEnabled) return true;
    time_t now = time(nullptr);
    if (now < 1700000000) return true;  // Clock not yet synced -> stay armed safely
    struct tm tmLocal;
    localtime_r(&now, &tmLocal);
    uint8_t h = static_cast<uint8_t>(tmLocal.tm_hour);
    uint8_t s = cfg.scheduleStartHour % 24;
    uint8_t e = cfg.scheduleEndHour % 24;
    if (s == e) return true;
    if (s < e) return (h >= s && h < e);
    return (h >= s || h < e);  // Overnight window (e.g. 22:00 ~ 07:00)
}

// Fast ~2ms 16x16 luma grid difference pre-filter on RGB565 frame
static bool detectMotionRgb565(const uint8_t* data, uint16_t width, uint16_t height, uint8_t threshold) {
    if (!data || width < 16 || height < 16) return true;
    uint8_t cur[256];
    uint32_t sumDiff = 0;
    uint32_t changedCells = 0;
    const uint16_t* px = reinterpret_cast<const uint16_t*>(data);
    int idx = 0;
    for (int gy = 0; gy < 16; ++gy) {
        uint16_t y = (gy * height) / 16;
        for (int gx = 0; gx < 16; ++gx) {
            uint16_t x = (gx * width) / 16;
            uint16_t c = px[y * width + x];
            uint8_t r = ((c >> 11) & 0x1F) << 3;
            uint8_t g = ((c >> 5) & 0x3F) << 2;
            uint8_t b = (c & 0x1F) << 3;
            uint8_t luma = static_cast<uint8_t>((r * 30 + g * 59 + b * 11) / 100);
            cur[idx] = luma;
            if (g_hasPrevLumaGrid) {
                int d = abs(static_cast<int>(luma) - static_cast<int>(g_prevLumaGrid[idx]));
                sumDiff += d;
                if (d >= threshold) changedCells++;
            }
            idx++;
        }
    }
    memcpy(g_prevLumaGrid, cur, sizeof(cur));
    if (!g_hasPrevLumaGrid) {
        g_hasPrevLumaGrid = true;
        return false;  // First frame only captures baseline — prevents false trigger on boot/resume
    }
    uint32_t meanDiff = sumDiff / 256;
    return (changedCells >= 12) || (meanDiff >= threshold);
}

static String captureAndSaveHdPhoto(const String& sceneTag = "",
                                    const String& label = "",
                                    float score = 0.0f) {
    std::vector<uint8_t> jpg;
    if (!g_camera.captureHighResJpeg(jpg, true)) {
        Serial.println("[MAIN] HD JPEG capture failed.");
        return "";
    }
    return g_sd.savePhoto(jpg.data(), jpg.size(), sceneTag, label, score);
}

static bool loadActiveSceneModel(AiScene scene, const String& overridePath = "") {
    auto& cfg = g_config.get();
    cfg.aiScene = scene;
    String targetPath = overridePath;
    if (targetPath.isEmpty()) {
        if (scene == AiScene::GESTURE) targetPath = cfg.gestureModelPath;
        else if (scene == AiScene::COCO_80) targetPath = cfg.cocoModelPath;
        else targetPath = cfg.faceModelPath;
    } else {
        if (scene == AiScene::GESTURE) cfg.gestureModelPath = targetPath;
        else if (scene == AiScene::COCO_80) cfg.cocoModelPath = targetPath;
        else cfg.faceModelPath = targetPath;
    }
    g_config.save();
    g_post.resetDebounce();
    return g_sscma.loadModelFromSd(targetPath);
}

static void handleAlertDecision(const AlertDecision& dec) {
    if (dec.suppressedByPresence) {
        Serial.printf("[AI] Suppressed %s (%s %.0f%%) due to owner BLE presence.\n",
                      dec.sceneTag.c_str(), dec.label.c_str(), dec.topScore * 100.0f);
        return;
    }
    if (!dec.triggered) return;

    Serial.printf("[AI] HIT! scene=%s label=%s score=%.2f count=%d\n",
                  dec.sceneTag.c_str(), dec.label.c_str(), dec.topScore, dec.hitCount);

    String savedFile = captureAndSaveHdPhoto(String(dec.sceneTag.c_str()),
                                             String(dec.label.c_str()),
                                             dec.topScore);

    String audioBase;
    if (g_config.get().alertRecordAudio) {
        if (!g_audio.getStatus().recording) {
            g_audio.startRecording(g_config.get().alertAudioSec, true, String(dec.sceneTag.c_str()));
        }
        String ap = g_audio.getStatus().activeFile;
        int sl = ap.lastIndexOf('/');
        audioBase = (sl >= 0) ? ap.substring(sl + 1) : ap;
    }

    String videoBase;
    if (g_config.get().alertRecordVideo) {
        if (!g_video.isRecording()) {
            g_video.startRecording(g_config.get().alertVideoSec, String(dec.sceneTag.c_str()));
        }
        String vp = g_video.getStatus().activeFile;
        int sl = vp.lastIndexOf('/');
        videoBase = (sl >= 0) ? vp.substring(sl + 1) : vp;
    }

    AlertEvent ev = {};
    strncpy(ev.scene, dec.sceneTag.c_str(), sizeof(ev.scene) - 1);
    strncpy(ev.label, dec.label.c_str(), sizeof(ev.label) - 1);
    strncpy(ev.photoFile, savedFile.c_str(), sizeof(ev.photoFile) - 1);
    strncpy(ev.audioFile, audioBase.c_str(), sizeof(ev.audioFile) - 1);
    strncpy(ev.videoFile, videoBase.c_str(), sizeof(ev.videoFile) - 1);
    ev.score = dec.topScore;
    ev.hitCount = dec.hitCount;
    ev.isTest = false;
    g_alerts.enqueue(ev);
}

static void runOneAiCycle() {
    const auto& cfg = g_config.get();
    if (!isWithinArmSchedule()) return;
    g_post.configure(cfg.scoreThreshold, cfg.confirmFrames, cfg.cooldownSec);

    AiScene runScene = cfg.aiScene;
    if (cfg.aiScene == AiScene::DUAL_PATROL) {
        runScene = g_patrolToggleGesture ? AiScene::GESTURE : AiScene::FACE_PERSON;
        g_patrolToggleGesture = !g_patrolToggleGesture;
        String wantPath = (runScene == AiScene::GESTURE) ? cfg.gestureModelPath : cfg.faceModelPath;
        if (g_sscma.loadedModelPath() != wantPath) {
            g_sscma.loadModelFromSd(wantPath);
        }
    }

    if (!g_sscma.isModelLoaded()) return;

    AiRgbFrame rgb;
    if (!g_camera.grabAiRgb565(rgb)) return;

    bool moved = false;
    if (cfg.motionDirectTrigger || (cfg.motionPreFilter && cfg.powerMode != PowerMode::MODE_A_FULL_SPEED)) {
        moved = detectMotionRgb565(rgb.data, rgb.width, rgb.height, cfg.motionThreshold);
    }

    // Direct motion trigger: rapid hand/object movement triggers photo + video + audio immediately (<200ms)
    if (cfg.motionDirectTrigger && moved) {
        uint64_t nowMs = millis();
        uint64_t coolMs = static_cast<uint64_t>(cfg.cooldownSec) * 1000ULL;
        bool inCooldown = (g_lastMotionAlertMs != 0 && nowMs >= g_lastMotionAlertMs && (nowMs - g_lastMotionAlertMs) < coolMs);
        if (!inCooldown && !g_ble.isOwnerPresent()) {
            g_camera.releaseAiRgb565();
            g_hasPrevLumaGrid = false;
            g_lastMotionAlertMs = nowMs;
            AlertDecision mdec;
            mdec.triggered = true;
            mdec.sceneTag = "motion";
            mdec.label = "Motion Detected";
            mdec.topScore = 1.0f;
            mdec.hitCount = 1;
            handleAlertDecision(mdec);
            return;
        }
    }

    // 2-stage pre-filter: skip heavy AI on static scenes so motion detection stays responsive (~5 checks/sec)!
    bool skipStaticAi = (cfg.motionPreFilter && cfg.powerMode != PowerMode::MODE_A_FULL_SPEED) ||
                        (cfg.motionDirectTrigger && runScene == AiScene::COCO_80);
    if (skipStaticAi) {
        uint32_t hbEvery = (runScene == AiScene::COCO_80) ? 25 : 6;
        if (!moved && (++g_motionSkipCounter % hbEvery != 0)) {
            g_camera.releaseAiRgb565();
            return;
        }
    }

    // Internal SRAM safety guard: never start heavy TFLite inference if internal SRAM is tight (e.g. during TLS)
    if (ESP.getFreeHeap() < 32768) {
        g_camera.releaseAiRgb565();
        return;
    }

    InferenceSummary sum;
    bool ok = g_sscma.runOnRgb565(rgb.data, rgb.size, rgb.width, rgb.height, sum);
    g_camera.releaseAiRgb565();

    if (!ok) return;

    AlertDecision dec = (runScene == AiScene::GESTURE)
                            ? g_post.evaluateGesture(sum.items, millis())
                            : ((runScene == AiScene::COCO_80)
                                   ? g_post.evaluateCoco80(sum.items, millis())
                                   : g_post.evaluateFacePerson(sum.items, millis()));
    handleAlertDecision(dec);
}

static void aiTaskEntry(void*) {
    while (true) {
        const auto& cfg = g_config.get();
        // Skip AI patrol while recording event video or pushing WeChat HTTPS TLS alerts (protects internal SRAM!)
        if (g_video.isRecording() || g_alerts.hasPending()) {
            g_hasPrevLumaGrid = false;
            vTaskDelay(pdMS_TO_TICKS(300));
            continue;
        }
        // Briefly yield CPU while App is actively loading gallery/audio/live-video over HTTP/UDP
        if (g_power.isWifiActive() && g_power.msSinceHttpActivity() < 4000) {
            g_hasPrevLumaGrid = false;
            vTaskDelay(pdMS_TO_TICKS(250));
            continue;
        }
        if (cfg.powerMode == PowerMode::MODE_A_FULL_SPEED) {
            runOneAiCycle();
            uint32_t gapMs = (cfg.aiScene == AiScene::COCO_80)
                                 ? 1500
                                 : (cfg.motionDirectTrigger ? 180 : 500);
            vTaskDelay(pdMS_TO_TICKS(gapMs));
        } else if (cfg.powerMode == PowerMode::MODE_B_BLE_STANDBY) {
            uint64_t now = millis();
            uint64_t intervalMs = static_cast<uint64_t>(cfg.patrolIntervalSec < 1 ? 1 : cfg.patrolIntervalSec) * 1000ULL;
            if (now - g_lastPatrolMs >= intervalMs) {
                g_lastPatrolMs = now;
                runOneAiCycle();
            }
            vTaskDelay(pdMS_TO_TICKS(150));
        } else {
            // Mode C: run one AI check, then sleep if maintenance window / active connections allow
            runOneAiCycle();
            if (g_power.logic().shouldEnterDeepSleepModeC(
                    millis(),
                    g_power.isTimerWakeup(),
                    cfg.coldBootMaintSec,
                    g_alerts.hasPending())) {
                g_power.enterDeepSleepNow(cfg.deepSleepIntervalSec);
            }
            vTaskDelay(pdMS_TO_TICKS(500));
        }
    }
}

static void handleSerialCli() {
    if (!Serial.available()) return;
    String line = Serial.readStringUntil('\n');
    line.trim();
    if (line.isEmpty()) return;

    if (line == "status") {
        auto sd = g_sd.getStats();
        auto aud = g_audio.getStatus();
        const auto& cfg = g_config.get();
        Serial.printf("FW=%s | Mode=%s | Scene=%s | Model=%s (%s)\n",
                      FW_VERSION,
                      ConfigManager::powerModeToStr(cfg.powerMode),
                      ConfigManager::sceneToStr(cfg.aiScene),
                      g_sscma.isModelLoaded() ? g_sscma.loadedModelPath().c_str() : "NONE",
                      g_sscma.modelTypeName().c_str());
        Serial.printf("WiFi=%s IP=%s RSSI=%d | BLE=%s (conn=%d, authed=%d)\n",
                      g_power.isWifiActive() ? (g_power.isApMode() ? "AP" : "STA") : "OFF",
                      g_power.currentIp().c_str(), g_power.rssi(),
                      cfg.bleName.c_str(), g_ble.isConnected() ? 1 : 0, g_ble.isAuthenticated() ? 1 : 0);
        Serial.printf("SD=%s Free=%llu/%lluMB Photos=%lu Audios=%lu | Rec=%d | FreeHeap=%uKB FreePSRAM=%uKB\n",
                      sd.mounted ? "OK" : "FAIL", sd.freeMb, sd.totalMb,
                      (unsigned long)sd.photoCount, (unsigned long)sd.audioCount,
                      aud.recording ? 1 : 0, (unsigned)(ESP.getFreeHeap() / 1024),
                      (unsigned)(ESP.getFreePsram() / 1024));
    } else if (line == "wifi_on" || line == "ap") {
        g_power.wakeWifiForApp(true);
    } else if (line == "wifi_off") {
        g_power.sleepWifi(true);
    } else if (line.startsWith("wifi ")) {
        // Usage: wifi <ssid> <pass>
        int sp = line.indexOf(' ', 5);
        if (sp > 5) {
            g_config.get().wifiSsid = line.substring(5, sp);
            g_config.get().wifiPass = line.substring(sp + 1);
            g_config.save();
            g_power.sleepWifi(true);
            g_power.wakeWifiForApp(true);
        }
    } else if (line == "snap") {
        String f = captureAndSaveHdPhoto("manual", "SerialSnap", 1.0f);
        Serial.printf("[CLI] Snapshot -> %s\n", f.c_str());
    } else if (line == "rec_on") {
        g_audio.startRecording(0);
    } else if (line == "rec_off") {
        g_audio.stopRecording();
    } else if (line == "testwx") {
        String f = captureAndSaveHdPhoto("test", "SerialTest", 1.0f);
        AlertEvent ev = {};
        strncpy(ev.scene, "test", sizeof(ev.scene) - 1);
        strncpy(ev.label, "Serial WeChat Test", sizeof(ev.label) - 1);
        strncpy(ev.photoFile, f.c_str(), sizeof(ev.photoFile) - 1);
        ev.score = 1.0f;
        ev.hitCount = 1;
        ev.isTest = true;
        String detail;
        bool ok = g_alerts.dispatchNow(ev, &detail);
        Serial.printf("[CLI] testwx ok=%d detail=%s\n", ok ? 1 : 0, detail.c_str());
    } else if (line == "scan") {
        WiFi.mode(WIFI_STA);
        delay(100);
        int n = WiFi.scanNetworks();
        Serial.printf("[SCAN] Found %d 2.4GHz networks:\n", n);
        for (int i = 0; i < n && i < 15; ++i) {
            Serial.printf("  %2d) %-24s RSSI=%d dBm ch=%d auth=%d\n",
                          i + 1, WiFi.SSID(i).c_str(), WiFi.RSSI(i), WiFi.channel(i), (int)WiFi.encryptionType(i));
        }
        WiFi.scanDelete();
    } else if (line == "ai_off") {
        g_sscma.unloadModel();
        Serial.println("[CLI] AI model unloaded.");
    } else if (line == "ai_test") {
        AiRgbFrame rgb;
        if (!g_sscma.isModelLoaded()) {
            Serial.println("[CLI] ai_test: no model loaded.");
        } else if (!g_camera.grabAiRgb565(rgb)) {
            Serial.println("[CLI] ai_test: camera grab failed.");
        } else {
            // Internal SRAM safety guard: never start heavy TFLite inference if internal SRAM is tight (e.g. during TLS)
    if (ESP.getFreeHeap() < 32768) {
        g_camera.releaseAiRgb565();
        return;
    }

    InferenceSummary sum;
            bool ok = g_sscma.runOnRgb565(rgb.data, rgb.size, rgb.width, rgb.height, sum);
            g_camera.releaseAiRgb565();
            Serial.printf("[CLI] ai_test ok=%d infer=%lums hits=%u err=%s\n",
                          ok ? 1 : 0, (unsigned long)sum.inferenceMs,
                          (unsigned)sum.items.size(), sum.lastError.c_str());
        }
    } else if (line == "stream") {
        g_web.printStreamStats();
    } else if (line == "help") {
        Serial.println("Commands: status | stream | wifi_on | wifi_off | wifi <ssid> <pass> | snap | rec_on | rec_off | testwx | ai_off | ai_test");
    }
}

void setup() {
    Serial.begin(115200);
    delay(600);
    Serial.println("\n==========================================");
    Serial.printf("  XIAO-AI-Cam v%s (SSCMA-Micro + NimBLE)\n", FW_VERSION);
    Serial.println("==========================================");
    Serial.printf("[SYS] Chip=%s Rev=%d PSRAM=%u KB Flash=%u MB\n",
                  ESP.getChipModel(), ESP.getChipRevision(),
                  (unsigned)(ESP.getPsramSize() / 1024),
                  (unsigned)(ESP.getFlashChipSize() / (1024 * 1024)));

    g_config.begin();
    g_auth.setSecret(g_config.getAuthSecret().c_str());
    g_sd.begin();
    g_config.loadFromSdIfPresent();

    g_power.begin();
    g_camera.begin();
    g_audio.begin();
    g_video.begin();

    if (g_sscma.begin()) {
        esp_reset_reason_t rst = esp_reset_reason();
        if (rst == ESP_RST_PANIC) {
            Serial.println("[AI] Last boot ended in PANIC -> skipping auto-load of model to prevent boot-loop! Upload a compatible SSCMA INT8 .tflite model.");
        } else {
            loadActiveSceneModel(g_config.get().aiScene);
        }
    }

    BleActionCallbacks bleCbs;
    bleCbs.onSnapRequest = []() { captureAndSaveHdPhoto("ble", "BleSnap", 1.0f); };
    bleCbs.onRecordRequest = [](bool on) {
        if (on) g_audio.startRecording(0);
        else g_audio.stopRecording();
    };
    bleCbs.onSceneChange = [](const String& s) {
        loadActiveSceneModel(ConfigManager::strToScene(s));
    };
    bleCbs.onPowerModeChange = [](const String& m) {
        g_power.applyPowerMode(ConfigManager::strToPowerMode(m));
    };
    bleCbs.onTestAlert = []() {
        String f = captureAndSaveHdPhoto("test", "BleTest", 1.0f);
        g_alerts.enqueueTestAlert(f);
    };
    bleCbs.onOwnerPresenceChanged = [](bool present) { g_post.setOwnerPresent(present); };
    g_ble.begin(bleCbs);

    MqttCommandCallbacks mqttCbs;
    mqttCbs.onSnap = bleCbs.onSnapRequest;
    mqttCbs.onRecord = bleCbs.onRecordRequest;
    mqttCbs.onScene = bleCbs.onSceneChange;
    mqttCbs.onPower = bleCbs.onPowerModeChange;
    g_alerts.begin(mqttCbs);

    WebActionCallbacks webCbs;
    webCbs.onHdSnapshot = []() { return captureAndSaveHdPhoto("web", "ManualSnap", 1.0f); };
    webCbs.onSwitchSceneModel = [](const String& scene, const String& path) {
        return loadActiveSceneModel(ConfigManager::strToScene(scene), path);
    };
    g_web.begin(webCbs);

    // Elevate loopTask (BLE + HTTP HMAC auth) above ai_task so heavy 7.8s COCO inference NEVER starves auth!
    vTaskPrioritySet(nullptr, 2);
    xTaskCreatePinnedToCore(aiTaskEntry, "ai_task", 12288, nullptr, 1, nullptr, 1);
    Serial.println("[SYS] Boot complete! Type 'help' for serial commands.");
}

void loop() {
    handleSerialCli();
    g_ble.tick();
    g_power.tick();
    g_web.loop();
    g_alerts.mqttLoop();
    delay(5);
}
