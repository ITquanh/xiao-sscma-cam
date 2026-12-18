#pragma once

#include <Arduino.h>
#include <functional>

// Custom BLE Service & Characteristic UUIDs for XIAO-AI-Cam
#define XIAO_BLE_SERVICE_UUID      "4FAFC201-1FB5-459E-8FCC-C5C9C331914B"
#define XIAO_BLE_CHAR_STATUS_UUID  "4FAFC201-1FB5-459E-8FCC-C5C9C331914C"
#define XIAO_BLE_CHAR_ALERT_UUID   "4FAFC201-1FB5-459E-8FCC-C5C9C331914D"
#define XIAO_BLE_CHAR_CMD_UUID     "4FAFC201-1FB5-459E-8FCC-C5C9C331914E"
#define XIAO_BLE_CHAR_AUTH_UUID    "4FAFC201-1FB5-459E-8FCC-C5C9C331914F"

struct BleActionCallbacks {
    std::function<void()> onSnapRequest;
    std::function<void(bool)> onRecordRequest;
    std::function<void(const String&)> onSceneChange;
    std::function<void(const String&)> onPowerModeChange;
    std::function<void()> onTestAlert;
    std::function<void(bool)> onOwnerPresenceChanged;
};

class BleService {
public:
    bool begin(const BleActionCallbacks& cbs);
    void tick();

    bool isConnected() const { return connected_; }
    bool isAuthenticated() const { return connAuthed_; }
    bool isOwnerPresent() const { return ownerPresent_; }

    void updateStatusPayload();
    void notifyAlertJson(const String& json);
    void updatePasskey(uint32_t newPin);
    void setAdvertisingPaused(bool paused);

private:
    void handleCommandJson(const String& payload);
    void runPresenceScanIfDue();

    BleActionCallbacks cbs_;
    bool started_ = false;
    volatile bool connected_ = false;
    volatile bool connAuthed_ = false;
    volatile bool ownerPresent_ = false;
    volatile int advPauseCount_ = 0;
    volatile uint16_t connHandle_ = 0xFFFF;
    uint64_t lastOwnerSeenMs_ = 0;
    uint64_t lastScanMs_ = 0;
    uint64_t lastStatusPushMs_ = 0;
    String pendingCmd_;
    bool hasPendingCmd_ = false;
};

extern BleService g_ble;
