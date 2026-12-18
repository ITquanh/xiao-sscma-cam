#include "power_manager.h"

#ifndef UNIT_TEST_NATIVE
#include <ESPmDNS.h>
#include <WiFi.h>
#include <esp_coexist.h>
#include <esp_sleep.h>
#include <esp_wifi.h>
#include <time.h>

#include "app_pins.h"

PowerManager g_power;

void PowerManager::begin() {
    // Configure Beijing Time (UTC+8) immediately so both BLE time-sync and NTP format local timestamps
    setenv("TZ", "CST-8", 1);
    tzset();

    logic_.bootTimeMs = millis();
    logic_.lastHttpActivityMs = millis();

    esp_sleep_wakeup_cause_t cause = esp_sleep_get_wakeup_cause();
    timerWakeup_ = (cause == ESP_SLEEP_WAKEUP_TIMER);

    // BOOT button hold >2s forces stay-awake for safe debugging/recovery
    pinMode(PIN_BOOT_BTN, INPUT_PULLUP);
    if (digitalRead(PIN_BOOT_BTN) == LOW) {
        uint32_t t0 = millis();
        while (digitalRead(PIN_BOOT_BTN) == LOW && (millis() - t0 < 2100)) {
            delay(20);
        }
        if (millis() - t0 >= 2000) {
            logic_.bootHoldStayAwake = true;
            Serial.println("[PWR] BOOT held >2s: Force STAY-AWAKE enabled!");
        }
    }

    auto mode = g_config.get().powerMode;
    Serial.printf("[PWR] Mode=%s, TimerWakeup=%d, StayAwake=%d\n",
                  ConfigManager::powerModeToStr(mode),
                  timerWakeup_ ? 1 : 0,
                  logic_.bootHoldStayAwake ? 1 : 0);

    if (mode == PowerMode::MODE_A_FULL_SPEED || logic_.bootHoldStayAwake) {
        wakeWifiForApp(true);
    } else if (mode == PowerMode::MODE_B_BLE_STANDBY) {
        // Default Mode B: If Wi-Fi has NEVER been configured yet, start temporary AP/Wi-Fi
        // on cold boot so user can immediately reach it via either BLE or AP; otherwise keep Wi-Fi OFF!
        if (g_config.get().wifiSsid.isEmpty()) {
            Serial.println("[PWR] Mode B: No Wi-Fi configured yet; keeping BLE ready (Wi-Fi idle until BLE wake or AP cmd).");
        }
        stopWifiRadio();
    } else {
        // Mode C: Deep sleep — keep Wi-Fi off unless alert or App BLE wakes it
        stopWifiRadio();
    }
}

bool PowerManager::connectSta(uint32_t timeoutMs) {
    const auto& cfg = g_config.get();
    if (cfg.wifiSsid.isEmpty()) return false;

    static bool evtRegistered = false;
    if (!evtRegistered) {
        evtRegistered = true;
        WiFi.onEvent([](WiFiEvent_t event, WiFiEventInfo_t info) {
            if (event == ARDUINO_EVENT_WIFI_STA_DISCONNECTED) {
                Serial.printf("[WIFI] Disconnected reason=%d\n", info.wifi_sta_disconnected.reason);
            }
        });
    }

    WiFi.mode(WIFI_STA);
    delay(150);
    WiFi.setTxPower(WIFI_POWER_19_5dBm);
    WiFi.setSleep(true);  // Mandatory for ESP32-S3 Wi-Fi + NimBLE coexistence!
    WiFi.begin(cfg.wifiSsid.c_str(), cfg.wifiPass.c_str());

    Serial.printf("[WIFI] Connecting to '%s' (passLen=%u)...\n",
                  cfg.wifiSsid.c_str(), (unsigned)cfg.wifiPass.length());
    uint32_t t0 = millis();
    while (WiFi.status() != WL_CONNECTED && (millis() - t0 < timeoutMs)) {
        delay(250);
    }

    if (WiFi.status() == WL_CONNECTED) {
        esp_wifi_set_ps(WIFI_PS_MIN_MODEM);  // Low-latency LAN HTTP while keeping BLE coexistence legal
        esp_coex_preference_set(ESP_COEX_PREFER_WIFI);  // Prioritize 2.4GHz radio for Wi-Fi throughput & low latency
        wifiActive_ = true;
        apMode_ = false;
        Serial.printf("[WIFI] Connected! IP=%s, RSSI=%d dBm\n",
                      WiFi.localIP().toString().c_str(), WiFi.RSSI());
        if (!mdnsStarted_) {
            if (MDNS.begin(DEFAULT_MDNS_NAME)) {
                MDNS.addService("http", "tcp", 80);
                mdnsStarted_ = true;
            }
        }
        if (!ntpStarted_) {
            configTime(8 * 3600, 0, "ntp.aliyun.com", "pool.ntp.org");
            ntpStarted_ = true;
        }
        return true;
    }
    Serial.printf("[WIFI] STA connection timeout (status=%d).\n", (int)WiFi.status());
    return false;
}

void PowerManager::startApPortal() {
    WiFi.mode(WIFI_AP);
    String pass = g_config.getAuthSecret();
    if (pass.length() < 8) {
        pass = pass + "00";  // WPA2-PSK minimum 8 chars (e.g. 12345600)
    }
    bool ok = WiFi.softAP(DEFAULT_AP_SSID, pass.c_str());
    if (ok) esp_coex_preference_set(ESP_COEX_PREFER_WIFI);
    wifiActive_ = ok;
    apMode_ = ok;
    Serial.printf("[WIFI] AP Portal started: SSID=%s, IP=%s (pass=%s)\n",
                  DEFAULT_AP_SSID, WiFi.softAPIP().toString().c_str(),
                  pass.length() >= 8 ? "configured" : "open");
}

void PowerManager::stopWifiRadio() {
    if (mdnsStarted_) {
        MDNS.end();
        mdnsStarted_ = false;
    }
    WiFi.disconnect(true, false);
    WiFi.softAPdisconnect(true);
    WiFi.mode(WIFI_OFF);
    esp_coex_preference_set(ESP_COEX_PREFER_BT);
    wifiActive_ = false;
    apMode_ = false;
    logic_.wifiRequestedByApp = false;
    logic_.wifiRequestedByAlert = false;
    Serial.println("[WIFI] Radio OFF (low-power BLE standby).");
}

bool PowerManager::wakeWifiForApp(bool allowApFallback) {
    logic_.wifiRequestedByApp = true;
    logic_.lastHttpActivityMs = millis();

    if (wifiActive_ && (isStaConnected() || apMode_)) {
        return true;
    }

    if (connectSta(12000)) {
        return true;
    }
    if (allowApFallback) {
        startApPortal();
        return wifiActive_;
    }
    return false;
}

bool PowerManager::wakeWifiForAlert(uint32_t timeoutMs) {
    logic_.wifiRequestedByAlert = true;
    if (isStaConnected()) return true;
    bool ok = connectSta(timeoutMs);
    if (!ok) {
        logic_.wifiRequestedByAlert = false;
    }
    return ok;
}

void PowerManager::sleepWifi(bool force) {
    if (!force && g_config.get().powerMode == PowerMode::MODE_A_FULL_SPEED) {
        return;
    }
    stopWifiRadio();
}

void PowerManager::touchHttpActivity() {
    logic_.lastHttpActivityMs = millis();
}

uint64_t PowerManager::msSinceHttpActivity() const {
    uint64_t now = millis();
    return (now >= logic_.lastHttpActivityMs) ? (now - logic_.lastHttpActivityMs) : 0;
}

void PowerManager::setBleConnected(bool connected) {
    logic_.bleClientConnected = connected;
    logic_.lastHttpActivityMs = millis();  // Reset idle grace period on both connect and disconnect
}

void PowerManager::setAlertBusy(bool busy) {
    logic_.wifiRequestedByAlert = busy;
    if (!busy &&
        g_config.get().powerMode == PowerMode::MODE_B_BLE_STANDBY &&
        !logic_.wifiRequestedByApp &&
        !logic_.bleClientConnected &&
        wifiActive_) {
        stopWifiRadio();
    }
}

void PowerManager::setStreamingQoS(bool active) {
    if (!wifiActive_) return;
    esp_coex_preference_set(ESP_COEX_PREFER_WIFI);
    // When BLE is disabled, disabling Wi-Fi modem sleep eliminates DTIM 100ms sawtooth latency completely;
    // when BLE is enabled, ESP-IDF coexistence mandates WIFI_PS_MIN_MODEM so keep it legal.
    if (active && !g_config.get().bleEnabled) {
        esp_wifi_set_ps(WIFI_PS_NONE);
    } else {
        esp_wifi_set_ps(WIFI_PS_MIN_MODEM);
    }
}

bool PowerManager::isStaConnected() const {
    return wifiActive_ && !apMode_ && (WiFi.status() == WL_CONNECTED);
}

String PowerManager::currentIp() const {
    if (!wifiActive_) return "";
    if (apMode_) return WiFi.softAPIP().toString();
    if (WiFi.status() == WL_CONNECTED) return WiFi.localIP().toString();
    return "";
}

int PowerManager::rssi() const {
    if (!isStaConnected()) return 0;
    return WiFi.RSSI();
}

void PowerManager::applyPowerMode(PowerMode mode) {
    g_config.get().powerMode = mode;
    g_config.save();
    Serial.printf("[PWR] Switched power mode -> %s\n", ConfigManager::powerModeToStr(mode));
    if (mode == PowerMode::MODE_A_FULL_SPEED) {
        wakeWifiForApp(true);
    } else if (mode == PowerMode::MODE_B_BLE_STANDBY) {
        logic_.lastHttpActivityMs = millis();
    }
}

void PowerManager::enterDeepSleepNow(uint32_t sleepSec) {
    if (sleepSec < 5) sleepSec = 5;
    Serial.printf("[PWR] Entering Deep Sleep for %lu s...\n", (unsigned long)sleepSec);
    Serial.flush();
    stopWifiRadio();
    esp_sleep_enable_timer_wakeup(static_cast<uint64_t>(sleepSec) * 1000000ULL);
    esp_deep_sleep_start();
}

void PowerManager::tick() {
    auto mode = g_config.get().powerMode;
    uint64_t now = millis();

    if (mode == PowerMode::MODE_B_BLE_STANDBY) {
        if (wifiActive_ &&
            logic_.shouldAutoDisableWifiModeB(now, g_config.get().wifiIdleTimeoutSec)) {
            Serial.println("[PWR] Mode B Wi-Fi idle timeout -> turning Wi-Fi OFF.");
            stopWifiRadio();
        }
    } else if (mode == PowerMode::MODE_A_FULL_SPEED) {
        // Auto-reconnect STA periodically if dropped
        static uint64_t lastRetry = 0;
        if (!wifiActive_ && (now - lastRetry > 30000)) {
            lastRetry = now;
            wakeWifiForApp(true);
        }
    }
}
#endif
