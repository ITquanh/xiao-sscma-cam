#include "wav_recorder.h"

#include <cmath>
#include <cstring>
#include <driver/i2s.h>
#include <esp_heap_caps.h>

#include "app_pins.h"
#include "../config/app_config.h"
#include "../storage/sd_storage.h"

WavRecorder g_audio;

static constexpr i2s_port_t kI2sPort = I2S_NUM_0;

static void audioTaskEntry(void* arg) {
    static_cast<WavRecorder*>(arg)->taskLoop();
}

void WavRecorder::writeWavHeader(File& f, uint32_t dataBytes) {
    uint8_t hdr[44] = {0};
    uint32_t riffSize = 36 + dataBytes;
    uint32_t sampleRate = AUDIO_SAMPLE_RATE;
    uint16_t channels = AUDIO_CHANNELS;
    uint16_t bitsPerSample = AUDIO_BITS;
    uint32_t byteRate = sampleRate * channels * (bitsPerSample / 8);
    uint16_t blockAlign = channels * (bitsPerSample / 8);
    uint32_t fmtSize = 16;
    uint16_t audioFormat = 1;  // PCM

    memcpy(hdr + 0, "RIFF", 4);
    memcpy(hdr + 4, &riffSize, 4);
    memcpy(hdr + 8, "WAVE", 4);
    memcpy(hdr + 12, "fmt ", 4);
    memcpy(hdr + 16, &fmtSize, 4);
    memcpy(hdr + 20, &audioFormat, 2);
    memcpy(hdr + 22, &channels, 2);
    memcpy(hdr + 24, &sampleRate, 4);
    memcpy(hdr + 28, &byteRate, 4);
    memcpy(hdr + 32, &blockAlign, 2);
    memcpy(hdr + 34, &bitsPerSample, 2);
    memcpy(hdr + 36, "data", 4);
    memcpy(hdr + 40, &dataBytes, 4);

    f.seek(0);
    f.write(hdr, sizeof(hdr));
}

bool WavRecorder::begin() {
    if (initialized_) return true;
    mutex_ = xSemaphoreCreateMutex();

    sdRing_ = static_cast<uint8_t*>(heap_caps_malloc(kSdRingSize, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    streamRing_ = static_cast<uint8_t*>(heap_caps_malloc(kStreamRingSize, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    sdWriteBuf_ = static_cast<uint8_t*>(heap_caps_malloc(kWriteChunkSize, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!sdRing_ || !streamRing_ || !sdWriteBuf_) {
        Serial.println("[AUDIO] Failed to allocate PSRAM ring buffers!");
        return false;
    }

    i2s_config_t i2sCfg = {};
    i2sCfg.mode = static_cast<i2s_mode_t>(I2S_MODE_MASTER | I2S_MODE_RX | I2S_MODE_PDM);
    i2sCfg.sample_rate = AUDIO_SAMPLE_RATE;
    i2sCfg.bits_per_sample = I2S_BITS_PER_SAMPLE_16BIT;
    i2sCfg.channel_format = I2S_CHANNEL_FMT_ONLY_LEFT;
    i2sCfg.communication_format = I2S_COMM_FORMAT_STAND_I2S;
    i2sCfg.intr_alloc_flags = ESP_INTR_FLAG_LEVEL1;
    i2sCfg.dma_buf_count = 6;
    i2sCfg.dma_buf_len = 320;
    i2sCfg.use_apll = false;

    esp_err_t err = i2s_driver_install(kI2sPort, &i2sCfg, 0, nullptr);
    if (err != ESP_OK) {
        Serial.printf("[AUDIO] i2s_driver_install failed: 0x%x\n", err);
        return false;
    }

    i2s_pin_config_t pins = {};
    pins.bck_io_num = I2S_PIN_NO_CHANGE;
    pins.ws_io_num = PIN_MIC_CLK;
    pins.data_out_num = I2S_PIN_NO_CHANGE;
    pins.data_in_num = PIN_MIC_DATA;
    err = i2s_set_pin(kI2sPort, &pins);
    if (err != ESP_OK) {
        Serial.printf("[AUDIO] i2s_set_pin failed: 0x%x\n", err);
        i2s_driver_uninstall(kI2sPort);
        return false;
    }

    initialized_ = true;
    xTaskCreatePinnedToCore(audioTaskEntry, "audio_task", 8192, this, 2, &taskHandle_, 1);
    Serial.printf("[AUDIO] PDM mic ready (CLK=GPIO%d DATA=GPIO%d 16kHz 16-bit)\n", PIN_MIC_CLK, PIN_MIC_DATA);
    return true;
}

void WavRecorder::end() {
    stopRecording();
    if (taskHandle_) {
        vTaskDelete(taskHandle_);
        taskHandle_ = nullptr;
    }
    if (initialized_) {
        i2s_driver_uninstall(kI2sPort);
        initialized_ = false;
    }
}

bool WavRecorder::startRecording(uint32_t maxDurationSec, bool isAiEvent, const String& sceneTag) {
    if (!initialized_ || !g_sd.isMounted()) return false;
    xSemaphoreTake(mutex_, portMAX_DELAY);
    if (recording_) {
        xSemaphoreGive(mutex_);
        return true;
    }

    String path = g_sd.allocateNextAudioPath(isAiEvent, sceneTag);
    g_sd.lock();
    wavFile_ = SD.open(path, FILE_WRITE);
    if (!wavFile_) {
        g_sd.unlock();
        xSemaphoreGive(mutex_);
        Serial.printf("[AUDIO] Failed to open %s\n", path.c_str());
        return false;
    }
    writeWavHeader(wavFile_, 0);
    g_sd.unlock();

    activePath_ = path;
    dataBytes_ = 0;
    droppedBytes_ = 0;
    sdHead_ = sdTail_ = 0;
    autoStopAtMs_ = (maxDurationSec > 0) ? (millis() + static_cast<uint64_t>(maxDurationSec) * 1000ULL) : 0;
    recording_ = true;
    xSemaphoreGive(mutex_);

    Serial.printf("[AUDIO] Started WAV recording -> %s\n", path.c_str());
    return true;
}

void WavRecorder::stopRecording() {
    if (!mutex_) return;
    xSemaphoreTake(mutex_, portMAX_DELAY);
    if (!recording_) {
        xSemaphoreGive(mutex_);
        return;
    }
    recording_ = false;

    // Drain remaining ring bytes
    uint8_t drain[1024];
    g_sd.lock();
    while (true) {
        size_t n = popRing(sdRing_, kSdRingSize, sdHead_, sdTail_, drain, sizeof(drain));
        if (n == 0) break;
        dataBytes_ += wavFile_.write(drain, n);
    }
    writeWavHeader(wavFile_, dataBytes_);
    wavFile_.flush();
    wavFile_.close();
    g_sd.unlock();
    g_sd.noteBytesWritten(dataBytes_ + 44);

    Serial.printf("[AUDIO] Closed %s (%lu bytes, dropped=%lu B)\n",
                  activePath_.c_str(), (unsigned long)dataBytes_, (unsigned long)droppedBytes_);
    xSemaphoreGive(mutex_);
}

bool WavRecorder::acquireStreamConsumer() {
    if (!initialized_) return false;
    if (streaming_) return false;  // single active stream consumer
    streamHead_ = streamTail_ = 0;
    streaming_ = true;
    Serial.println("[AUDIO] Live PCM stream consumer attached.");
    return true;
}

void WavRecorder::releaseStreamConsumer() {
    streaming_ = false;
    streamHead_ = streamTail_ = 0;
    Serial.println("[AUDIO] Live PCM stream consumer detached.");
}

size_t WavRecorder::readStreamPcm(uint8_t* dst, size_t maxBytes, uint32_t timeoutMs) {
    uint32_t t0 = millis();
    while (streaming_) {
        size_t n = popRing(streamRing_, kStreamRingSize, streamHead_, streamTail_, dst, maxBytes);
        if (n > 0) return n;
        if (millis() - t0 >= timeoutMs) break;
        delay(5);
    }
    return 0;
}

AudioStatus WavRecorder::getStatus() {
    AudioStatus st;
    st.initialized = initialized_;
    st.recording = recording_;
    st.streaming = streaming_;
    st.activeFile = activePath_;
    st.dataBytes = dataBytes_;
    st.droppedBytes = droppedBytes_;
    st.rms = lastRms_;
    st.peak = lastPeak_;
    return st;
}

void WavRecorder::pushRing(uint8_t* ring, size_t cap, volatile size_t& head, volatile size_t& tail,
                           const uint8_t* src, size_t len, uint32_t* droppedCounter) {
    size_t h = head;
    size_t t = tail;
    size_t used = (h >= t) ? (h - t) : (cap - t + h);
    size_t avail = cap - 1 - used;
    if (len > avail) {
        if (droppedCounter) *droppedCounter += (len - avail);
        len = avail;
    }
    size_t first = std::min(len, cap - h);
    memcpy(ring + h, src, first);
    if (len > first) memcpy(ring, src + first, len - first);
    head = (h + len) % cap;
}

size_t WavRecorder::popRing(uint8_t* ring, size_t cap, volatile size_t& head, volatile size_t& tail,
                            uint8_t* dst, size_t maxLen) {
    size_t h = head;
    size_t t = tail;
    size_t avail = (h >= t) ? (h - t) : (cap - t + h);
    size_t n = std::min(avail, maxLen);
    if (n == 0) return 0;
    size_t first = std::min(n, cap - t);
    memcpy(dst, ring + t, first);
    if (n > first) memcpy(dst + first, ring, n - first);
    tail = (t + n) % cap;
    return n;
}

void WavRecorder::taskLoop() {
    int16_t pcmBuf[320];  // 20 ms @ 16 kHz

    while (true) {
        if (!recording_ && !streaming_) {
            vTaskDelay(pdMS_TO_TICKS(50));
            continue;
        }

        size_t bytesRead = 0;
        if (i2s_read(kI2sPort, pcmBuf, sizeof(pcmBuf), &bytesRead, pdMS_TO_TICKS(100)) == ESP_OK && bytesRead > 0) {
            size_t samples = bytesRead / 2;
            int32_t gain = g_config.get().micGain;
            if (gain < 1) gain = 1;
            if (gain > 12) gain = 12;

            uint64_t sumSq = 0;
            uint16_t peak = 0;
            for (size_t i = 0; i < samples; ++i) {
                int32_t x = pcmBuf[i];
                // DC-blocking 1st-order high-pass filter: y[n] = x[n] - x[n-1] + 0.995 * y[n-1]
                int32_t y = x - hpfPrevX_ + ((hpfPrevY_ * 254) >> 8);
                hpfPrevX_ = x;
                hpfPrevY_ = y;

                int32_t s = y * gain;
                if (s > 32767) s = 32767;
                if (s < -32768) s = -32768;
                pcmBuf[i] = static_cast<int16_t>(s);

                uint16_t mag = static_cast<uint16_t>(s < 0 ? -s : s);
                if (mag > peak) peak = mag;
                sumSq += static_cast<uint64_t>(mag) * mag;
            }
            lastPeak_ = peak;
            lastRms_ = static_cast<uint16_t>(sqrt(static_cast<double>(sumSq) / (samples > 0 ? samples : 1)));

            if (recording_) {
                pushRing(sdRing_, kSdRingSize, sdHead_, sdTail_,
                         reinterpret_cast<const uint8_t*>(pcmBuf), bytesRead, &droppedBytes_);
            }
            if (streaming_) {
                pushRing(streamRing_, kStreamRingSize, streamHead_, streamTail_,
                         reinterpret_cast<const uint8_t*>(pcmBuf), bytesRead, nullptr);
            }
        }

        if (recording_) {
            // Periodic loop-storage guard during long recordings (never touches activePath_)
            static uint64_t lastLoopGuardMs = 0;
            uint64_t nowMs = millis();
            if (nowMs - lastLoopGuardMs >= 15000) {
                lastLoopGuardMs = nowMs;
                g_sd.ensureFreeSpace(g_config.get().minFreeMb, activePath_);
            }
            // Flush in 2KB chunks to SD card using PSRAM staging buffer
            size_t h = sdHead_, t = sdTail_;
            size_t avail = (h >= t) ? (h - t) : (kSdRingSize - t + h);
            if (avail >= kWriteChunkSize && sdWriteBuf_) {
                size_t n = popRing(sdRing_, kSdRingSize, sdHead_, sdTail_, sdWriteBuf_, kWriteChunkSize);
                if (n > 0) {
                    xSemaphoreTake(mutex_, portMAX_DELAY);
                    if (recording_ && wavFile_) {
                        g_sd.lock();
                        size_t written = wavFile_.write(sdWriteBuf_, n);
                        g_sd.unlock();
                        dataBytes_ += written;
                        if (written == 0) {
                            Serial.println("[AUDIO] SD write returned 0; stopping recording safely.");
                            recording_ = false;
                            g_sd.lock();
                            wavFile_.close();
                            g_sd.unlock();
                        }
                    }
                    xSemaphoreGive(mutex_);
                }
            }
            if (autoStopAtMs_ > 0 && millis() >= autoStopAtMs_) {
                stopRecording();
            }
        }
    }
}
