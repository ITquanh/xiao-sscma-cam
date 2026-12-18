#include "avi_recorder.h"

#include <cstring>

#include "../camera/camera_service.h"
#include "../config/app_config.h"
#include "../notify/alert_dispatcher.h"
#include "../storage/sd_storage.h"
#include <esp_heap_caps.h>

AviRecorder g_video;

static constexpr uint32_t kAviHeaderSize = 240;  // Fixed RIFF AVI header before 'movi' list payload

static void putLe16(uint8_t* p, uint16_t v) {
    p[0] = v & 0xFF;
    p[1] = (v >> 8) & 0xFF;
}

static void putLe32(uint8_t* p, uint32_t v) {
    p[0] = v & 0xFF;
    p[1] = (v >> 8) & 0xFF;
    p[2] = (v >> 16) & 0xFF;
    p[3] = (v >> 24) & 0xFF;
}

static void videoTaskEntry(void* arg) {
    static_cast<AviRecorder*>(arg)->taskLoop();
}

// Writes a standard 240-byte RIFF AVI + MJPEG header ending right after "LIST <moviSize> movi"
void AviRecorder::writeAviHeader(File& f,
                                 uint16_t width,
                                 uint16_t height,
                                 uint32_t fps,
                                 uint32_t frameCount,
                                 uint32_t moviDataBytes,
                                 uint32_t idxBytes) {
    if (fps < 1) fps = 5;
    uint32_t usPerFrame = 1000000UL / fps;
    uint32_t moviListSize = 4 + moviDataBytes;  // 'movi' + chunks
    // Total RIFF payload size = (240 - 8) + moviDataBytes + (idxBytes > 0 ? 8 + idxBytes : 0)
    uint32_t riffSize = (kAviHeaderSize - 8) + moviDataBytes + (idxBytes > 0 ? (8 + idxBytes) : 0);

    uint8_t h[kAviHeaderSize];
    memset(h, 0, sizeof(h));

    // RIFF header (12 B: 0..11)
    memcpy(h + 0, "RIFF", 4);
    putLe32(h + 4, riffSize);
    memcpy(h + 8, "AVI ", 4);

    // LIST hdrl (12 B: 12..23) -> size = 204 (24..227)
    memcpy(h + 12, "LIST", 4);
    putLe32(h + 16, 204);
    memcpy(h + 20, "hdrl", 4);

    // avih chunk (64 B: 24..87) -> data size = 56
    memcpy(h + 24, "avih", 4);
    putLe32(h + 28, 56);
    putLe32(h + 32, usPerFrame);          // dwMicroSecPerFrame
    putLe32(h + 36, 300000);              // dwMaxBytesPerSec
    putLe32(h + 40, 0);                   // dwPaddingGranularity
    putLe32(h + 44, 0x10);                // dwFlags = AVIF_HASINDEX
    putLe32(h + 48, frameCount);          // dwTotalFrames
    putLe32(h + 52, 0);                   // dwInitialFrames
    putLe32(h + 56, 1);                   // dwStreams
    putLe32(h + 60, 65536);               // dwSuggestedBufferSize
    putLe32(h + 64, width);               // dwWidth
    putLe32(h + 68, height);              // dwHeight

    // LIST strl (12 B: 88..99) -> size = 128 (100..227)
    memcpy(h + 88, "LIST", 4);
    putLe32(h + 92, 128);
    memcpy(h + 96, "strl", 4);

    // strh chunk (64 B: 100..163) -> data size = 56
    memcpy(h + 100, "strh", 4);
    putLe32(h + 104, 56);
    memcpy(h + 108, "vids", 4);           // fccType
    memcpy(h + 112, "MJPG", 4);           // fccHandler
    putLe32(h + 116, 0);                  // dwFlags
    putLe16(h + 120, 0);                  // wPriority
    putLe16(h + 122, 0);                  // wLanguage
    putLe32(h + 124, 0);                  // dwInitialFrames
    putLe32(h + 128, 1);                  // dwScale
    putLe32(h + 132, fps);                // dwRate
    putLe32(h + 136, 0);                  // dwStart
    putLe32(h + 140, frameCount);         // dwLength
    putLe32(h + 144, 65536);              // dwSuggestedBufferSize
    putLe32(h + 148, 0xFFFFFFFF);         // dwQuality
    putLe32(h + 152, 0);                  // dwSampleSize
    putLe16(h + 156, 0);                  // rcFrame.left
    putLe16(h + 158, 0);                  // rcFrame.top
    putLe16(h + 160, width);              // rcFrame.right
    putLe16(h + 162, height);             // rcFrame.bottom

    // strf chunk (48 B: 164..211) -> BITMAPINFOHEADER (40 B)
    memcpy(h + 164, "strf", 4);
    putLe32(h + 168, 40);
    putLe32(h + 172, 40);                 // biSize
    putLe32(h + 176, width);              // biWidth
    putLe32(h + 180, height);             // biHeight
    putLe16(h + 184, 1);                  // biPlanes
    putLe16(h + 186, 24);                 // biBitCount
    memcpy(h + 188, "MJPG", 4);           // biCompression
    putLe32(h + 192, (uint32_t)width * height * 3); // biSizeImage

    // JUNK pad (16 B: 212..227) -> data size = 8 (fills hdrl cleanly to byte 228)
    memcpy(h + 212, "JUNK", 4);
    putLe32(h + 216, 8);

    // LIST movi (12 B: 228..239)
    memcpy(h + 228, "LIST", 4);
    putLe32(h + 232, moviListSize);
    memcpy(h + 236, "movi", 4);

    f.seek(0);
    f.write(h, sizeof(h));
}

bool AviRecorder::begin() {
    if (!mutex_) {
        mutex_ = xSemaphoreCreateMutex();
    }
    if (!taskHandle_) {
        xTaskCreatePinnedToCore(videoTaskEntry, "video_task", 5120, this, 1, &taskHandle_, 1);
    }
    return true;
}

bool AviRecorder::startRecording(uint32_t durationSec, const String& sceneTag) {
    if (!g_sd.isMounted() || !g_camera.isInitialized()) return false;
    if (!mutex_) begin();

    xSemaphoreTake(mutex_, portMAX_DELAY);
    if (recording_) {
        xSemaphoreGive(mutex_);
        return true;
    }

    if (durationSec < 3) durationSec = 3;
    if (durationSec > 180) durationSec = 180;

    String path = g_sd.allocateNextVideoPath(sceneTag);
    g_sd.lock();
    aviFile_ = SD.open(path, FILE_WRITE);
    if (!aviFile_) {
        g_sd.unlock();
        xSemaphoreGive(mutex_);
        Serial.printf("[VIDEO] Failed to open %s\n", path.c_str());
        return false;
    }
    writeAviHeader(aviFile_, 640, 480, 5, 0, 0, 0);
    g_sd.unlock();

    activePath_ = path;
    width_ = 640;
    height_ = 480;
    frameCount_ = 0;
    moviDataBytes_ = 0;
    index_.clear();
    index_.reserve(durationSec * 8);
    targetSec_ = durationSec;
    startMs_ = millis();
    autoStopAtMs_ = startMs_ + static_cast<uint64_t>(durationSec) * 1000ULL;
    recording_ = true;
    xSemaphoreGive(mutex_);

    Serial.printf("[VIDEO] Started %lus MJPEG AVI recording -> %s\n",
                  (unsigned long)durationSec, path.c_str());
    return true;
}

void AviRecorder::finalizeFileLocked() {
    if (!aviFile_) return;
    uint64_t elapsedMs = (millis() > startMs_) ? (millis() - startMs_) : 1000;
    uint32_t actualFps = (frameCount_ > 0) ? static_cast<uint32_t>((frameCount_ * 1000ULL + elapsedMs / 2) / elapsedMs) : 5;
    if (actualFps < 1) actualFps = 1;
    if (actualFps > 30) actualFps = 30;

    uint32_t idxBytes = static_cast<uint32_t>(index_.size()) * 16;

    g_sd.lock();
    // Append idx1 chunk at end of movi
    if (idxBytes > 0) {
        uint8_t idxHdr[8];
        memcpy(idxHdr, "idx1", 4);
        putLe32(idxHdr + 4, idxBytes);
        aviFile_.write(idxHdr, 8);

        uint8_t entry[16];
        memcpy(entry, "00dc", 4);
        putLe32(entry + 4, 0x10);  // AVIIF_KEYFRAME
        for (const auto& e : index_) {
            putLe32(entry + 8, e.offset);
            putLe32(entry + 12, e.size);
            aviFile_.write(entry, 16);
        }
    }

    // Rewrite finalized RIFF AVI header with exact frame count, FPS, and sizes
    writeAviHeader(aviFile_, width_, height_, actualFps, frameCount_, moviDataBytes_, idxBytes);
    aviFile_.flush();
    aviFile_.close();
    g_sd.unlock();

    g_sd.noteBytesWritten(kAviHeaderSize + moviDataBytes_ + idxBytes + 8);
    Serial.printf("[VIDEO] Saved %s (%lu frames, %lu fps, %lu KB)\n",
                  activePath_.c_str(),
                  (unsigned long)frameCount_,
                  (unsigned long)actualFps,
                  (unsigned long)((kAviHeaderSize + moviDataBytes_ + idxBytes) / 1024));
    std::vector<AviIdxEntry>().swap(index_);
}

void AviRecorder::stopRecording() {
    if (!mutex_) return;
    xSemaphoreTake(mutex_, portMAX_DELAY);
    if (!recording_) {
        xSemaphoreGive(mutex_);
        return;
    }
    recording_ = false;
    finalizeFileLocked();
    xSemaphoreGive(mutex_);
}

VideoStatus AviRecorder::getStatus() {
    VideoStatus st;
    st.recording = recording_;
    st.activeFile = activePath_;
    st.frames = frameCount_;
    st.dataBytes = moviDataBytes_;
    st.targetSec = targetSec_;
    st.elapsedSec = recording_ ? static_cast<uint32_t>((millis() - startMs_) / 1000ULL) : 0;
    return st;
}

void AviRecorder::taskLoop() {
    static constexpr size_t kPsramJpgCap = 96 * 1024;
    uint8_t* psramJpg = static_cast<uint8_t*>(
        heap_caps_malloc(kPsramJpgCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));

    while (true) {
        if (!recording_) {
            vTaskDelay(pdMS_TO_TICKS(100));
            continue;
        }

        if (millis() >= autoStopAtMs_) {
            stopRecording();
            continue;
        }

        // Yield briefly during WeChat HTTPS TLS handshake or low internal SRAM to prevent heap starvation
        if (g_alerts.hasPending() && ESP.getFreeHeap() < 48000) {
            vTaskDelay(pdMS_TO_TICKS(120));
            continue;
        }

        // Periodic SD loop-storage guard during long video recording
        if ((frameCount_ % 30) == 0 && frameCount_ > 0 && !g_alerts.hasPending()) {
            g_sd.ensureFreeSpace(g_config.get().minFreeMb, activePath_);
        }

        uint32_t t0 = millis();
        size_t jpgLen = 0;
        bool captured = false;
        if (psramJpg) {
            captured = g_camera.withLiveJpegFrame([&](const uint8_t* data, size_t len) -> bool {
                if (!data || len == 0 || len > kPsramJpgCap) return false;
                memcpy(psramJpg, data, len);
                jpgLen = len;
                return true;
            });
        }
        if (captured && jpgLen > 0) {
            xSemaphoreTake(mutex_, portMAX_DELAY);
            if (recording_ && aviFile_) {
                uint32_t sz = static_cast<uint32_t>(jpgLen);
                uint32_t pad = sz & 1;  // RIFF chunks must be 2-byte aligned
                uint8_t chunkHdr[8];
                memcpy(chunkHdr, "00dc", 4);
                putLe32(chunkHdr + 4, sz);

                // Offset in idx1 is relative to 'movi' fourcc (starts at +4)
                uint32_t relOffset = 4 + moviDataBytes_;

                g_sd.lock();
                aviFile_.write(chunkHdr, 8);
                aviFile_.write(psramJpg, sz);
                if (pad) {
                    uint8_t zero = 0;
                    aviFile_.write(&zero, 1);
                }
                g_sd.unlock();

                index_.push_back({relOffset, sz});
                moviDataBytes_ += 8 + sz + pad;
                frameCount_++;
            }
            xSemaphoreGive(mutex_);
        }

        // Target ~5-6 FPS so SD bus & Wi-Fi stay smooth while recording audio simultaneously
        uint32_t dt = millis() - t0;
        if (dt < 160) {
            vTaskDelay(pdMS_TO_TICKS(160 - dt));
        } else {
            vTaskDelay(pdMS_TO_TICKS(20));
        }
    }
}
