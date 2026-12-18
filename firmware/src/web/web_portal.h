#pragma once

#include <Arduino.h>
#include <functional>

struct WebActionCallbacks {
    std::function<String()> onHdSnapshot;
    std::function<bool(const String&, const String&)> onSwitchSceneModel;
};

class WebPortal {
public:
    bool begin(const WebActionCallbacks& cbs);
    void loop();
    void printStreamStats();
    bool isLiveStreaming() const;

private:
    bool requireAuth();
    String extractToken();

    void handleRoot();
    void handleAuthChallenge();
    void handleAuthLogin();
    void handleAuthRevoke();
    void handleStatus();
    void handlePreview();
    void handleSnapshot();
    void handleListPhotos();
    void handleListAudios();
    void handleListVideos();
    void handleVideoRecord();
    void handleVideoUdp();
    void handleMediaRoutes();
    void handleAudioRecord();
    void handleAudioLiveStream();
    void handleListModels();
    void handleModelUploadData();
    void handleModelUploadDone();
    void handleModelSwitch();
    void handleGetConfig();
    void handlePostConfig();
    void handlePower();
    void handleNotifyTest();
    void handleOtaUploadData();
    void handleOtaUploadDone();
    void handleCameraTune();

    WebActionCallbacks cbs_;
    bool started_ = false;
    bool listening_ = false;
};

extern WebPortal g_web;
