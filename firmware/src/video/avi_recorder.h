#pragma once

#include <Arduino.h>
#include <FS.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#include <freertos/task.h>
#include <vector>

struct VideoStatus {
    bool recording = false;
    String activeFile;
    uint32_t frames = 0;
    uint32_t dataBytes = 0;
    uint32_t elapsedSec = 0;
    uint32_t targetSec = 0;
};

class AviRecorder {
public:
    bool begin();
    bool startRecording(uint32_t durationSec = 30, const String& sceneTag = "ai");
    void stopRecording();

    bool isRecording() const { return recording_; }
    VideoStatus getStatus();
    void taskLoop();

private:
    struct AviIdxEntry {
        uint32_t offset;
        uint32_t size;
    };

    static void writeAviHeader(File& f,
                               uint16_t width,
                               uint16_t height,
                               uint32_t fps,
                               uint32_t frameCount,
                               uint32_t moviDataBytes,
                               uint32_t idxBytes);
    void finalizeFileLocked();

    SemaphoreHandle_t mutex_ = nullptr;
    TaskHandle_t taskHandle_ = nullptr;

    volatile bool recording_ = false;
    uint64_t startMs_ = 0;
    uint64_t autoStopAtMs_ = 0;
    uint32_t targetSec_ = 30;

    String activePath_;
    File aviFile_;
    uint16_t width_ = 640;
    uint16_t height_ = 480;
    uint32_t frameCount_ = 0;
    uint32_t moviDataBytes_ = 0;
    std::vector<AviIdxEntry> index_;
};

extern AviRecorder g_video;
