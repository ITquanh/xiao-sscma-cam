#include "ble_service.h"

#include <ArduinoJson.h>
#include <NimBLEDevice.h>
#include <sys/time.h>

#include "app_pins.h"
#include "../ai/sscma_runner.h"
#include "../audio/wav_recorder.h"
#include "../auth/auth_manager.h"
#include "../config/app_config.h"
#include "../power/power_manager.h"
#include "../storage/sd_storage.h"

BleService g_ble;

static NimBLEServer* s_server = nullptr;
static NimBLECharacteristic* s_charStatus = nullptr;
static NimBLECharacteristic* s_charAlert = nullptr;
static NimBLECharacteristic* s_charCmd = nullptr;
static NimBLECharacteristic* s_charAuth = nullptr;

static String s_bleSessionToken;

class XiaoServerCallbacks : public NimBLEServerCallbacks {
public:
    XiaoServerCallbacks(volatile bool* connFlag, volatile bool* authedFlag, volatile uint16_t* connHandle, volatile int* advPauseCount)
        : connFlag_(connFlag), authedFlag_(authedFlag), connHandle_(connHandle), advPauseCount_(advPauseCount) {}

    void onConnect(NimBLEServer* pServer, ble_gap_conn_desc* desc) override {
        *connFlag_ = true;
        *authedFlag_ = false;
        if (desc) {
            *connHandle_ = desc->conn_handle;
            if (*advPauseCount_ > 0 && pServer) {
                pServer->updateConnParams(desc->conn_handle, 160, 320, 4, 600);
            }
        }
        g_power.setBleConnected(true);
        Serial.println("[BLE] Client connected (awaiting Secure Connections + HMAC auth).");
    }

    void onDisconnect(NimBLEServer* pServer, ble_gap_conn_desc* desc) override {
        (void)pServer;
        (void)desc;
        *connFlag_ = false;
        *authedFlag_ = false;
        *connHandle_ = 0xFFFF;
        g_power.setBleConnected(false);
        Serial.println("[BLE] Client disconnected.");
        if (!g_ble.isConnected()) {
            g_ble.setAdvertisingPaused(false);
        }
    }

    uint32_t onPassKeyRequest() override {
        uint32_t pin = g_config.getBlePasskey();
        Serial.printf("[BLE] Passkey requested -> %06lu\n", (unsigned long)pin);
        return pin;
    }

    bool onConfirmPIN(uint32_t pass_key) override {
        return pass_key == g_config.getBlePasskey();
    }

    void onAuthenticationComplete(ble_gap_conn_desc* desc) override {
        if (desc && desc->sec_state.encrypted) {
            Serial.println("[BLE] Link encrypted & bonded successfully.");
        } else {
            Serial.println("[BLE] Link encryption failed!");
        }
    }

private:
    volatile bool* connFlag_;
    volatile bool* authedFlag_;
    volatile uint16_t* connHandle_;
    volatile int* advPauseCount_;
};

class XiaoCmdCallbacks : public NimBLECharacteristicCallbacks {
public:
    explicit XiaoCmdCallbacks(String* pending, bool* hasPending)
        : pending_(pending), hasPending_(hasPending) {}

    void onWrite(NimBLECharacteristic* pChar) override {
        std::string v = pChar->getValue();
        if (!v.empty()) {
            *pending_ = String(v.c_str());
            *hasPending_ = true;
            g_power.touchHttpActivity();  // Immediately yield AI task so BLE HMAC auth responds in <50ms
        }
    }

private:
    String* pending_;
    bool* hasPending_;
};

class XiaoAuthCallbacks : public NimBLECharacteristicCallbacks {
public:
    void onRead(NimBLECharacteristic* pChar) override {
        // Every read of Auth characteristic returns a fresh challenge nonce JSON
        std::string nonce = g_auth.issueChallenge(millis());
        JsonDocument doc;
        doc["nonce"] = nonce;
        doc["locked"] = g_auth.isLockedOut(millis());
        String out;
        serializeJson(doc, out);
        pChar->setValue(reinterpret_cast<const uint8_t*>(out.c_str()), out.length());
    }
};

bool BleService::begin(const BleActionCallbacks& cbs) {
    cbs_ = cbs;
    const auto& cfg = g_config.get();
    if (!cfg.bleEnabled) {
        Serial.println("[BLE] Disabled by config.");
        return true;
    }

    uint32_t pin = g_config.getBlePasskey();
    NimBLEDevice::init(cfg.bleName.c_str());
    NimBLEDevice::setMTU(247);
    NimBLEDevice::setPower(ESP_PWR_LVL_P3);

    // Enable Secure Connections + Passkey PIN + Bonding + MITM protection
    NimBLEDevice::setSecurityAuth(true /*bonding*/, true /*mitm*/, true /*sc*/);
    NimBLEDevice::setSecurityPasskey(pin);
    NimBLEDevice::setSecurityIOCap(BLE_HS_IO_DISPLAY_ONLY);

    s_server = NimBLEDevice::createServer();
    s_server->setCallbacks(new XiaoServerCallbacks(&connected_, &connAuthed_, &connHandle_, &advPauseCount_));

    // Standard Device Information Service (0x180A)
    NimBLEService* dis = s_server->createService(NimBLEUUID((uint16_t)0x180A));
    dis->createCharacteristic(NimBLEUUID((uint16_t)0x2A24), NIMBLE_PROPERTY::READ)->setValue(std::string(HW_MODEL));
    dis->createCharacteristic(NimBLEUUID((uint16_t)0x2A26), NIMBLE_PROPERTY::READ)->setValue(std::string(FW_VERSION));
    dis->start();

    // Custom XIAO-AI-Cam Service
    NimBLEService* svc = s_server->createService(XIAO_BLE_SERVICE_UUID);

    s_charStatus = svc->createCharacteristic(
        XIAO_BLE_CHAR_STATUS_UUID,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::READ_ENC | NIMBLE_PROPERTY::NOTIFY);

    s_charAlert = svc->createCharacteristic(
        XIAO_BLE_CHAR_ALERT_UUID,
        NIMBLE_PROPERTY::NOTIFY);

    s_charCmd = svc->createCharacteristic(
        XIAO_BLE_CHAR_CMD_UUID,
        NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_ENC);
    s_charCmd->setCallbacks(new XiaoCmdCallbacks(&pendingCmd_, &hasPendingCmd_));

    s_charAuth = svc->createCharacteristic(
        XIAO_BLE_CHAR_AUTH_UUID,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::READ_ENC | NIMBLE_PROPERTY::NOTIFY);
    s_charAuth->setCallbacks(new XiaoAuthCallbacks());

    svc->start();

    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    adv->addServiceUUID(XIAO_BLE_SERVICE_UUID);
    adv->setScanResponse(true);
    adv->setMinInterval(160);  // 100 ms advertising interval (power friendly)
    adv->setMaxInterval(320);  // 200 ms
    adv->start();

    started_ = true;
    updateStatusPayload();
    Serial.printf("[BLE] NimBLE started: Name='%s', Passkey=%06lu, Addr=%s\n",
                  cfg.bleName.c_str(), (unsigned long)pin,
                  NimBLEDevice::getAddress().toString().c_str());
    return true;
}

void BleService::updatePasskey(uint32_t newPin) {
    if (started_) {
        NimBLEDevice::setSecurityPasskey(newPin);
        NimBLEDevice::deleteAllBonds();
        Serial.printf("[BLE] Updated Passkey -> %06lu (cleared old bonds)\n", (unsigned long)newPin);
    }
}

void BleService::updateStatusPayload() {
    if (!started_ || !s_charStatus) return;
    auto sd = g_sd.getStats();
    auto aud = g_audio.getStatus();
    const auto& cfg = g_config.get();

    JsonDocument doc;
    doc["ver"] = FW_VERSION;
    doc["authed"] = connAuthed_;
    doc["wifi"] = g_power.isWifiActive();
    doc["ap"] = g_power.isApMode();
    doc["ip"] = connAuthed_ ? g_power.currentIp() : String("");
    doc["rssi"] = g_power.rssi();
    doc["pwr"] = ConfigManager::powerModeToStr(cfg.powerMode);
    doc["scene"] = ConfigManager::sceneToStr(cfg.aiScene);
    doc["mdl"] = g_sscma.isModelLoaded();
    doc["rec"] = aud.recording;
    doc["sdFreeMb"] = sd.freeMb;
    doc["photos"] = sd.photoCount;
    doc["audios"] = sd.audioCount;
    doc["disarmed"] = ownerPresent_;

    String out;
    serializeJson(doc, out);
    s_charStatus->setValue(reinterpret_cast<const uint8_t*>(out.c_str()), out.length());
    if (connected_) {
        s_charStatus->notify();
    }
}

void BleService::notifyAlertJson(const String& json) {
    if (!started_ || !s_charAlert || !connected_) return;
    s_charAlert->setValue(reinterpret_cast<const uint8_t*>(json.c_str()), json.length());
    s_charAlert->notify();
}

void BleService::handleCommandJson(const String& payload) {
    JsonDocument doc;
    if (deserializeJson(doc, payload)) {
        Serial.println("[BLE] Invalid JSON command.");
        return;
    }

    String cmd = doc["cmd"] | "";
    Serial.printf("[BLE] CMD='%s' (authed=%d)\n", cmd.c_str(), connAuthed_ ? 1 : 0);

    // 1. Auth login command is always allowed before connAuthed_
    if (cmd == "auth_login") {
        String nonce = doc["nonce"] | "";
        String hmac = doc["hmac"] | "";
        std::string tok = g_auth.loginWithHmac(nonce.c_str(), hmac.c_str(), millis());
        JsonDocument resp;
        if (!tok.empty()) {
            connAuthed_ = true;
            s_bleSessionToken = String(tok.c_str());
            uint64_t ep = doc["epoch"] | 0ULL;
            if (ep >= 1700000000ULL) {
                struct timeval tv = { static_cast<time_t>(ep), 0 };
                settimeofday(&tv, nullptr);
                Serial.printf("[BLE] RTC time synced via auth_login -> epoch=%llu\n", (unsigned long long)ep);
            }
            resp["ok"] = true;
            resp["token"] = s_bleSessionToken;
            resp["ip"] = g_power.currentIp();
            resp["wifi"] = g_power.isWifiActive();
        } else {
            connAuthed_ = false;
            resp["ok"] = false;
            resp["lockedSec"] = g_auth.lockoutRemainingSec(millis());
        }
        String out;
        serializeJson(resp, out);
        if (s_charAuth) {
            s_charAuth->setValue(reinterpret_cast<const uint8_t*>(out.c_str()), out.length());
            s_charAuth->notify();
        }
        updateStatusPayload();
        return;
    }

    // All other commands require active HMAC authentication
    if (!connAuthed_) {
        JsonDocument resp;
        resp["ok"] = false;
        resp["err"] = "unauthorized";
        String out;
        serializeJson(resp, out);
        if (s_charAuth) {
            s_charAuth->setValue(reinterpret_cast<const uint8_t*>(out.c_str()), out.length());
            s_charAuth->notify();
        }
        return;
    }

    if (cmd == "wifi_set") {
        String ssid = doc["ssid"] | "";
        String pass = doc["pass"] | "";
        if (!ssid.isEmpty()) {
            g_config.get().wifiSsid = ssid;
            g_config.get().wifiPass = pass;
            g_config.save();
            g_power.sleepWifi(true);
            g_power.wakeWifiForApp(true);
            updateStatusPayload();
        }
    } else if (cmd == "wifi_wake") {
        bool apFallback = doc["ap"] | true;
        g_power.wakeWifiForApp(apFallback);
        updateStatusPayload();
    } else if (cmd == "wifi_sleep") {
        g_power.sleepWifi(true);
        updateStatusPayload();
    } else if (cmd == "scene") {
        String val = doc["val"] | "face";
        if (cbs_.onSceneChange) cbs_.onSceneChange(val);
        updateStatusPayload();
    } else if (cmd == "power") {
        String val = doc["val"] | "B";
        if (cbs_.onPowerModeChange) cbs_.onPowerModeChange(val);
        updateStatusPayload();
    } else if (cmd == "snap") {
        if (cbs_.onSnapRequest) cbs_.onSnapRequest();
    } else if (cmd == "rec") {
        bool on = doc["on"] | false;
        if (cbs_.onRecordRequest) cbs_.onRecordRequest(on);
        updateStatusPayload();
    } else if (cmd == "test_alert") {
        if (cbs_.onTestAlert) cbs_.onTestAlert();
    } else if (cmd == "sync_time") {
        uint64_t ep = doc["epoch"] | 0ULL;
        if (ep >= 1700000000ULL) {
            struct timeval tv = { static_cast<time_t>(ep), 0 };
            settimeofday(&tv, nullptr);
            Serial.printf("[BLE] RTC time synced -> epoch=%llu\n", (unsigned long long)ep);
        }
    } else if (cmd == "sleep_now") {
        uint32_t sec = doc["sec"] | g_config.get().deepSleepIntervalSec;
        g_power.enterDeepSleepNow(sec);
    }
}

void BleService::runPresenceScanIfDue() {
    const auto& cfg = g_config.get();
    if (!cfg.presenceDisarmEnabled || cfg.ownerBleTarget.isEmpty() || connected_ || advPauseCount_ > 0) {
        return;
    }
    uint64_t now = millis();
    if (now - lastScanMs_ < 20000) return;
    lastScanMs_ = now;

    NimBLEScan* scan = NimBLEDevice::getScan();
    if (!scan || scan->isScanning()) return;
    scan->setActiveScan(false);
    scan->setInterval(100);
    scan->setWindow(50);

    NimBLEScanResults results = scan->start(1, false);
    String targetLower = cfg.ownerBleTarget;
    targetLower.toLowerCase();

    bool found = false;
    for (int i = 0; i < results.getCount(); ++i) {
        NimBLEAdvertisedDevice dev = results.getDevice(i);
        String addr = String(dev.getAddress().toString().c_str());
        addr.toLowerCase();
        String name = String(dev.getName().c_str());
        name.toLowerCase();
        if ((addr == targetLower || (!name.isEmpty() && name == targetLower)) &&
            dev.getRSSI() >= cfg.ownerRssiThreshold) {
            found = true;
            lastOwnerSeenMs_ = now;
            break;
        }
    }
    scan->clearResults();

    bool newPresent = found || (lastOwnerSeenMs_ != 0 && (now - lastOwnerSeenMs_ < 90000));
    if (newPresent != ownerPresent_) {
        ownerPresent_ = newPresent;
        Serial.printf("[BLE] Owner presence -> %s\n", ownerPresent_ ? "PRESENT (disarmed)" : "AWAY (armed)");
        if (cbs_.onOwnerPresenceChanged) cbs_.onOwnerPresenceChanged(ownerPresent_);
    }
}

void BleService::tick() {
    if (!started_) return;
    if (hasPendingCmd_) {
        String cmdCopy = pendingCmd_;
        hasPendingCmd_ = false;
        handleCommandJson(cmdCopy);
    }

    uint64_t now = millis();
    // Skip periodic 5s BLE status push while Wi-Fi live video/download is active so 2.4GHz radio stays glitch-free
    if (connected_ && advPauseCount_ == 0 && (now - lastStatusPushMs_ > 5000)) {
        lastStatusPushMs_ = now;
        updateStatusPayload();
    }

    runPresenceScanIfDue();
}

void BleService::setAdvertisingPaused(bool paused) {
    if (!started_) return;
    if (paused) {
        int prev = advPauseCount_;
        advPauseCount_ = prev + 1;
        if (prev == 0) {
            if (!connected_) {
                NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
                if (adv && adv->isAdvertising()) {
                    adv->stop();
                }
            } else if (s_server && connHandle_ != 0xFFFF) {
                // Stretch BLE conn interval to 200-400ms with slave latency 4 (~1-2s between RF steals)
                // so 2.4GHz antenna stays dedicated to Wi-Fi video/download streaming!
                s_server->updateConnParams(connHandle_, 160, 320, 4, 600);
            }
        }
    } else {
        if (advPauseCount_ > 0) advPauseCount_--;
        if (advPauseCount_ == 0) {
            if (!connected_) {
                NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
                if (adv && !adv->isAdvertising()) {
                    adv->start();
                }
            } else if (s_server && connHandle_ != 0xFFFF) {
                // Restore responsive 30-60ms BLE control interval after streaming ends
                s_server->updateConnParams(connHandle_, 24, 48, 0, 400);
            }
        }
    }
}
