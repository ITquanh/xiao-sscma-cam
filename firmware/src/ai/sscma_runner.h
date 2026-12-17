#pragma once

#include <Arduino.h>
#include <esp_camera.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#include <vector>

#include "../config/app_config.h"
#include "post_processor.h"

struct InferenceSummary {
    bool modelLoaded = false;
    String loadedModelPath;
    String modelTypeName = "NONE";
    uint32_t preprocessMs = 0;
    uint32_t inferenceMs = 0;
    uint32_t postprocessMs = 0;
    std::vector<DetectionItem> items;
    String lastError;
};

class SscmaRunner {
public:
    bool begin();
    bool loadModelFromSd(const String& sdPath);
    void unloadModel();

    bool isModelLoaded() const { return modelLoaded_; }
    String loadedModelPath() const { return loadedPath_; }
    String modelTypeName() const { return modelTypeName_; }
    String lastError() const { return lastError_; }

    // Run inference on an RGB565 buffer
    bool runOnRgb565(const uint8_t* data, size_t size, uint16_t width, uint16_t height, InferenceSummary& out);

    InferenceSummary getLastSummary();

private:
    SemaphoreHandle_t mutex_ = nullptr;
    bool engineReady_ = false;
    bool modelLoaded_ = false;
    String loadedPath_;
    String modelTypeName_ = "NONE";
    String lastError_;

    uint8_t* modelBuf_ = nullptr;
    size_t modelSize_ = 0;

    InferenceSummary lastSummary_;
};

extern SscmaRunner g_sscma;
