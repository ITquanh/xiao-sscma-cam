#pragma once

#include <Arduino.h>
#include <functional>

struct AlertEvent {
    char scene[16];
    char label[48];
    char photoFile[64];
    char audioFile[64];
    char videoFile[64];
    float score;
    int hitCount;
    bool isTest;
};

struct MqttCommandCallbacks {
    std::function<void()> onSnap;
    std::function<void(bool)> onRecord;
    std::function<void(const String&)> onScene;
    std::function<void(const String&)> onPower;
};

class AlertDispatcher {
public:
    bool begin(const MqttCommandCallbacks& cbs);
    bool enqueue(const AlertEvent& ev);
    bool enqueueTestAlert(const String& photoFile = "");
    bool hasPending() const;

    void mqttLoop();
    void workerLoop();

    // Direct synchronous test for diagnostics / HTTP /api/notify/test
    bool dispatchNow(const AlertEvent& ev, String* detailOut = nullptr);

private:
    bool sendWeChatWork(const AlertEvent& ev, String& detail);
    bool sendWeChatWorkImage(const String& url, const String& photoFullPath, String& detail);
    bool sendServerChan(const AlertEvent& ev, String& detail);
    bool sendPushPlus(const AlertEvent& ev, String& detail);
    bool sendCustomWebhook(const AlertEvent& ev, String& detail);
    bool publishMqttAlert(const AlertEvent& ev);
    void ensureMqttConnected();

    MqttCommandCallbacks cbs_;
    QueueHandle_t queue_ = nullptr;
    volatile bool busy_ = false;
    uint64_t lastMqttRetryMs_ = 0;
    uint64_t lastMqttHeartbeatMs_ = 0;
};

extern AlertDispatcher g_alerts;
