#pragma once

#include <Arduino.h>
#include <FS.h>
#include <SD.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#include <vector>

struct MediaFileInfo {
    String name;
    size_t size = 0;
    bool isAiEvent = false;
};

struct SdStats {
    bool mounted = false;
    String cardType = "NONE";
    uint64_t cardMb = 0;
    uint64_t totalMb = 0;
    uint64_t usedMb = 0;
    uint64_t freeMb = 0;
    uint32_t photoCount = 0;
    uint32_t audioCount = 0;
    uint32_t videoCount = 0;
    uint32_t removedCount = 0;
};

class SdStorage {
public:
    bool begin();
    bool isMounted() const { return mounted_; }

    void lock();
    void unlock();

    SdStats getStats();
    uint32_t nextPhotoIndex() const { return nextPhotoIdx_; }
    uint32_t nextAudioIndex() const { return nextAudioIdx_; }

    // Save HD photo to /photos/<prefix>_XXXX.jpg and optionally append AI event jsonl
    String savePhoto(const uint8_t* jpegData,
                     size_t jpegLen,
                     const String& sceneTag = "",
                     const String& label = "",
                     float score = 0.0f);

    // Reserve next WAV path (/audio/YYYYMMDD_HHMMSS_rec.wav or _ai_<tag>.wav; fallback rec_XXXX.wav)
    String allocateNextAudioPath(bool isAiEvent = false, const String& sceneTag = "");

    // Reserve next AVI video path (/videos/YYYYMMDD_HHMMSS_ai_<scene>.avi)
    String allocateNextVideoPath(const String& sceneTag = "ai");

    // Paginated listing (newest first)
    std::vector<MediaFileInfo> listPhotos(size_t page, size_t pageSize, bool aiOnly, size_t* totalOut = nullptr);
    std::vector<MediaFileInfo> listAudios(size_t page, size_t pageSize, size_t* totalOut = nullptr);
    std::vector<MediaFileInfo> listVideos(size_t page, size_t pageSize, size_t* totalOut = nullptr);
    std::vector<MediaFileInfo> listModels();

    bool deleteFile(const String& fullPath);
    bool ensureFreeSpace(uint32_t minFreeMb, const String& protectedPath = "");
    void noteBytesWritten(size_t bytes);

    // Read full file into PSRAM buffer (caller frees with heap_caps_free / free)
    uint8_t* readFileToPsram(const String& fullPath, size_t* outSize, size_t maxBytes = 4 * 1024 * 1024);

    // Safe path validation (prevents directory traversal)
    static bool isSafeFilename(const String& name);

private:
    void scanIndices();
    bool removeOldestMedia(const String& protectedPath = "", bool preferAudio = false);
    void refreshUsageLocked(bool force);

    SemaphoreHandle_t mutex_ = nullptr;
    bool mounted_ = false;
    String cardType_ = "NONE";
    uint32_t nextPhotoIdx_ = 1;
    uint32_t nextAudioIdx_ = 1;
    uint32_t nextVideoIdx_ = 1;
    uint32_t photoCount_ = 0;
    uint32_t audioCount_ = 0;
    uint32_t videoCount_ = 0;
    uint32_t removedCount_ = 0;
    uint64_t cachedCardMb_ = 0;
    uint64_t cachedTotalMb_ = 0;
    uint64_t cachedUsedMb_ = 0;
    uint64_t lastUsageCheckMs_ = 0;
    uint64_t pendingWrittenBytes_ = 0;
};

extern SdStorage g_sd;
