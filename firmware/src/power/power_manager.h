#pragma once

#include <stdint.h>

#ifndef UNIT_TEST_NATIVE
#include <Arduino.h>
#include "../config/app_config.h"
#endif

// Pure testable state tracker for Mode B idle Wi-Fi timeout & Mode C maintenance window
struct PowerTimerLogic {
    bool wifiRequestedByApp = false;
    bool wifiRequestedByAlert = false;
    bool bleClientConnected = false;
    bool bootHoldStayAwake = false;
    uint64_t lastHttpActivityMs = 0;
    uint64_t bootTimeMs = 0;

    bool shouldAutoDisableWifiModeB(uint64_t nowMs, uint32_t idleTimeoutSec) const {
        // Keep Wi-Fi awake whenever App is connected via BLE or an alert push is active
        if (bleClientConnected || wifiRequestedByAlert) return false;
        if (!wifiRequestedByApp) return true;
        uint64_t timeoutMs = static_cast<uint64_t>(idleTimeoutSec) * 1000ULL;
        return (nowMs > lastHttpActivityMs) && ((nowMs - lastHttpActivityMs) >= timeoutMs);
    }

    bool shouldEnterDeepSleepModeC(uint64_t nowMs,
                                   bool isTimerWakeup,
                                   uint32_t coldBootMaintSec,
                                   bool alertPending) const {
        if (bootHoldStayAwake || bleClientConnected || wifiRequestedByApp || alertPending) {
            return false;
        }
        if (isTimerWakeup) return true;
        uint64_t maintMs = static_cast<uint64_t>(coldBootMaintSec) * 1000ULL;
        return (nowMs - bootTimeMs) >= maintMs;
    }
};

#ifndef UNIT_TEST_NATIVE
class PowerManager {
public:
    void begin();
    void tick();

    bool isWifiActive() const { return wifiActive_; }
    bool isApMode() const { return apMode_; }
    bool isStaConnected() const;
    String currentIp() const;
    int rssi() const;

    // App / Alert / Serial requests
    bool wakeWifiForApp(bool allowApFallback = true);
    bool wakeWifiForAlert(uint32_t timeoutMs = 12000);
    void sleepWifi(bool force = false);
    void touchHttpActivity();
    uint64_t msSinceHttpActivity() const;
    void setBleConnected(bool connected);
    void setAlertBusy(bool busy);
    void setStreamingQoS(bool active);

    bool isTimerWakeup() const { return timerWakeup_; }
    bool isBootHoldAwake() const { return logic_.bootHoldStayAwake; }
    void enterDeepSleepNow(uint32_t sleepSec);
    void applyPowerMode(PowerMode mode);

    const PowerTimerLogic& logic() const { return logic_; }

private:
    bool connectSta(uint32_t timeoutMs);
    void startApPortal();
    void stopWifiRadio();

    PowerTimerLogic logic_;
    bool wifiActive_ = false;
    bool apMode_ = false;
    bool timerWakeup_ = false;
    bool mdnsStarted_ = false;
    bool ntpStarted_ = false;
};

extern PowerManager g_power;
#endif
