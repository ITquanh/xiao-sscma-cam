#pragma once

#include <Arduino.h>
#include <esp_camera.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#include <functional>
#include <vector>

struct AiRgbFrame {
    uint8_t* data = nullptr;
    size_t size = 0;
    uint16_t width = 0;
    uint16_t height = 0;
};

class CameraService {
public:
    bool begin();
    void end();
    bool isInitialized() const { return initialized_; }

    // Grab an RGB565 frame (decoded from fast 240x240 JPEG in PSRAM; no esp_camera_deinit!)
    bool grabAiRgb565(AiRgbFrame& out);
    void releaseAiRgb565();

    // Capture a high-resolution JPEG (SVGA/UXGA) into vector — instant, no deinit!
    bool captureHighResJpeg(std::vector<uint8_t>& outJpeg, bool restoreAiSize = true);

    // Capture a fast preview JPEG (VGA) for App live view
    bool capturePreviewJpeg(std::vector<uint8_t>& outJpeg);

    // Zero-copy live JPEG frame callback for ultra-low-latency Port 81 MJPEG stream
    bool withLiveJpegFrame(const std::function<bool(const uint8_t* data, size_t len)>& fn);

    void applyOrientation(bool vflip, bool hmirror);
    void applyImageTuning(int8_t brightness, int8_t aeLevel);
    void setLiveQualityBias(int8_t bias);
    int8_t liveQualityBias() const { return liveQualityBias_; }

private:
    SemaphoreHandle_t mutex_ = nullptr;
    bool initialized_ = false;
    framesize_t currentSize_ = FRAMESIZE_SVGA;
    int currentQuality_ = -1;
    volatile int8_t liveQualityBias_ = 0;
    uint8_t* rgbPsramBuf_ = nullptr;
    static constexpr size_t kRgbBufBytes = 320 * 240 * 2;  // enough for 240x240 or 320x240 RGB565
};

extern CameraService g_camera;
