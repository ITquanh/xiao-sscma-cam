#pragma once

#include <Arduino.h>
#include <FS.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#include <freertos/task.h>

struct AudioStatus {
    bool initialized = false;
    bool recording = false;
    bool streaming = false;
    String activeFile;
    uint32_t dataBytes = 0;
    uint32_t droppedBytes = 0;
    uint16_t rms = 0;
    uint16_t peak = 0;
};

class WavRecorder {
public:
    bool begin();
    void end();

    bool startRecording(uint32_t maxDurationSec = 0, bool isAiEvent = false, const String& sceneTag = "");  // 0 = continuous until stopRecording()
    void stopRecording();

    // Live PCM stream tap for Android App real-time "record + transcribe + translate"
    bool acquireStreamConsumer();
    void releaseStreamConsumer();
    size_t readStreamPcm(uint8_t* dst, size_t maxBytes, uint32_t timeoutMs = 200);

    AudioStatus getStatus();
    void taskLoop();

private:
    static void writeWavHeader(File& f, uint32_t dataBytes);
    void pushRing(uint8_t* ring, size_t cap, volatile size_t& head, volatile size_t& tail,
                  const uint8_t* src, size_t len, uint32_t* droppedCounter);
    size_t popRing(uint8_t* ring, size_t cap, volatile size_t& head, volatile size_t& tail,
                   uint8_t* dst, size_t maxLen);

    SemaphoreHandle_t mutex_ = nullptr;
    TaskHandle_t taskHandle_ = nullptr;

    bool initialized_ = false;
    volatile bool recording_ = false;
    volatile bool streaming_ = false;
    uint64_t autoStopAtMs_ = 0;

    String activePath_;
    File wavFile_;
    uint32_t dataBytes_ = 0;
    uint32_t droppedBytes_ = 0;
    uint16_t lastRms_ = 0;
    uint16_t lastPeak_ = 0;

    // 256 KB PSRAM ring buffer for SD recording
    static constexpr size_t kSdRingSize = 256 * 1024;
    uint8_t* sdRing_ = nullptr;
    volatile size_t sdHead_ = 0;
    volatile size_t sdTail_ = 0;

    // 64 KB PSRAM ring buffer for live HTTP PCM stream
    static constexpr size_t kStreamRingSize = 64 * 1024;
    uint8_t* streamRing_ = nullptr;
    volatile size_t streamHead_ = 0;
    volatile size_t streamTail_ = 0;

    // 2 KB PSRAM write staging buffer (keeps audio_task stack light for FatFS)
    static constexpr size_t kWriteChunkSize = 2048;
    uint8_t* sdWriteBuf_ = nullptr;

    // Simple 1st-order DC blocking HPF state
    int32_t hpfPrevX_ = 0;
    int32_t hpfPrevY_ = 0;
};

extern WavRecorder g_audio;
