#include "sd_storage.h"

#include <ArduinoJson.h>
#include <SPI.h>
#include <algorithm>
#include <dirent.h>
#include <esp_heap_caps.h>
#include <sys/stat.h>
#include <time.h>

#include "app_pins.h"
#include "../config/app_config.h"

SdStorage g_sd;

bool SdStorage::begin() {
    if (!mutex_) {
        mutex_ = xSemaphoreCreateRecursiveMutex();
    }
    lock();
    pinMode(PIN_SD_CS, OUTPUT);
    digitalWrite(PIN_SD_CS, HIGH);
    SPI.begin(PIN_SD_SCK, PIN_SD_MISO, PIN_SD_MOSI);
    Serial.printf("[SD] Mounting SPI CS=%d SCK=%d MISO=%d MOSI=%d...\n",
                  PIN_SD_CS, PIN_SD_SCK, PIN_SD_MISO, PIN_SD_MOSI);
    Serial.flush();

    if (!SD.begin(PIN_SD_CS, SPI, 20000000)) {
        Serial.println("[SD] 20MHz mount failed, retrying at 10MHz...");
        Serial.flush();
        if (!SD.begin(PIN_SD_CS, SPI, 10000000)) {
            Serial.println("[SD] Mount failed!");
            Serial.flush();
            mounted_ = false;
            unlock();
            return false;
        }
    }
    Serial.println("[SD] SD.begin OK"); Serial.flush();

    uint8_t ctype = SD.cardType();
    if (ctype == CARD_NONE) {
        Serial.println("[SD] No SD card attached.");
        mounted_ = false;
        unlock();
        return false;
    }

    cardType_ = (ctype == CARD_MMC) ? "MMC" : (ctype == CARD_SD) ? "SDSC" : (ctype == CARD_SDHC) ? "SDHC" : "UNKNOWN";
    mounted_ = true;

    if (!SD.exists("/photos")) SD.mkdir("/photos");
    if (!SD.exists("/audio")) SD.mkdir("/audio");
    if (!SD.exists("/videos")) SD.mkdir("/videos");
    if (!SD.exists("/models")) SD.mkdir("/models");

    cachedCardMb_ = SD.cardSize() / (1024ULL * 1024ULL);
    cachedTotalMb_ = SD.totalBytes() / (1024ULL * 1024ULL);
    Serial.printf("[SD] Card=%lluMB Total=%lluMB, reading usedBytes...\n", cachedCardMb_, cachedTotalMb_); Serial.flush();
    cachedUsedMb_ = SD.usedBytes() / (1024ULL * 1024ULL);
    Serial.printf("[SD] Used=%lluMB, scanning indices...\n", cachedUsedMb_); Serial.flush();

    scanIndices();

    uint64_t freeMb = (cachedTotalMb_ > cachedUsedMb_) ? (cachedTotalMb_ - cachedUsedMb_) : 0;
    Serial.printf("[SD] Mounted! Type=%s, FS=%llu/%llu MB (Free=%llu MB), Photos=%lu, Audio=%lu\n",
                  cardType_.c_str(), cachedUsedMb_, cachedTotalMb_, freeMb,
                  (unsigned long)photoCount_, (unsigned long)audioCount_);
    Serial.flush();
    unlock();
    return true;
}

void SdStorage::lock() {
    if (mutex_) xSemaphoreTakeRecursive(mutex_, portMAX_DELAY);
}

void SdStorage::unlock() {
    if (mutex_) xSemaphoreGiveRecursive(mutex_);
}

bool SdStorage::isSafeFilename(const String& name) {
    if (name.isEmpty() || name.length() > 96) return false;
    if (name.indexOf("..") >= 0 || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) return false;
    return true;
}

static uint32_t extractTrailingNumber(const String& name) {
    int dot = name.lastIndexOf('.');
    int end = (dot > 0) ? dot : name.length();
    int start = end - 1;
    while (start >= 0 && isdigit(name[start])) start--;
    start++;
    if (start >= end) return 0;
    return strtoul(name.substring(start, end).c_str(), nullptr, 10);
}

void SdStorage::scanIndices() {
    uint32_t maxP = 0, maxA = 0;
    photoCount_ = 0;
    audioCount_ = 0;

    File dirP = SD.open("/photos");
    if (dirP && dirP.isDirectory()) {
        bool isDir = false;
        String n = dirP.getNextFileName(&isDir);
        int guard = 0;
        while (!n.isEmpty() && guard++ < 5000) {
            if (!isDir) {
                int slash = n.lastIndexOf('/');
                if (slash >= 0) n = n.substring(slash + 1);
                if (n.endsWith(".jpg") || n.endsWith(".JPG")) {
                    photoCount_++;
                    uint32_t idx = extractTrailingNumber(n);
                    if (idx > maxP) maxP = idx;
                }
            }
            n = dirP.getNextFileName(&isDir);
        }
        dirP.close();
    }

    File dirA = SD.open("/audio");
    if (dirA && dirA.isDirectory()) {
        bool isDir = false;
        String n = dirA.getNextFileName(&isDir);
        int guard = 0;
        while (!n.isEmpty() && guard++ < 5000) {
            if (!isDir) {
                int slash = n.lastIndexOf('/');
                if (slash >= 0) n = n.substring(slash + 1);
                if (n.endsWith(".wav") || n.endsWith(".WAV")) {
                    audioCount_++;
                    uint32_t idx = extractTrailingNumber(n);
                    if (idx > maxA) maxA = idx;
                }
            }
            n = dirA.getNextFileName(&isDir);
        }
        dirA.close();
    }

    nextPhotoIdx_ = maxP + 1;
    nextAudioIdx_ = maxA + 1;

    uint32_t maxV = 0;
    videoCount_ = 0;
    File dirV = SD.open("/videos");
    if (dirV && dirV.isDirectory()) {
        bool isDir = false;
        String n = dirV.getNextFileName(&isDir);
        int guard = 0;
        while (!n.isEmpty() && guard++ < 5000) {
            if (!isDir) {
                int slash = n.lastIndexOf('/');
                if (slash >= 0) n = n.substring(slash + 1);
                if (n.endsWith(".avi") || n.endsWith(".AVI")) {
                    videoCount_++;
                    uint32_t idx = extractTrailingNumber(n);
                    if (idx > maxV) maxV = idx;
                }
            }
            n = dirV.getNextFileName(&isDir);
        }
        dirV.close();
    }
    nextVideoIdx_ = maxV + 1;
}

SdStats SdStorage::getStats() {
    SdStats st;
    lock();
    st.mounted = mounted_;
    st.cardType = cardType_;
    st.removedCount = removedCount_;
    if (mounted_) {
        st.cardMb = cachedCardMb_;
        st.totalMb = cachedTotalMb_;
        st.usedMb = cachedUsedMb_;
        st.freeMb = (st.totalMb > st.usedMb) ? (st.totalMb - st.usedMb) : 0;
        st.photoCount = photoCount_;
        st.audioCount = audioCount_;
        st.videoCount = videoCount_;
    }
    unlock();
    return st;
}

static bool isTimestampNamed(const String& base) {
    return base.length() >= 15 &&
           base[0] == '2' && base[1] == '0' &&
           isdigit(base[2]) && isdigit(base[3]) &&
           base[8] == '_';
}

void SdStorage::refreshUsageLocked(bool force) {
    if (!mounted_) return;
    uint64_t now = millis();
    if (!force && lastUsageCheckMs_ != 0 && (now - lastUsageCheckMs_ < 15000) &&
        pendingWrittenBytes_ < (8ULL * 1024ULL * 1024ULL)) {
        return;
    }
    cachedTotalMb_ = SD.totalBytes() / (1024ULL * 1024ULL);
    cachedUsedMb_ = SD.usedBytes() / (1024ULL * 1024ULL);
    lastUsageCheckMs_ = now;
    pendingWrittenBytes_ = 0;
}

void SdStorage::noteBytesWritten(size_t bytes) {
    lock();
    pendingWrittenBytes_ += bytes;
    if (pendingWrittenBytes_ >= (2ULL * 1024ULL * 1024ULL)) {
        uint64_t addMb = pendingWrittenBytes_ / (1024ULL * 1024ULL);
        cachedUsedMb_ += addMb;
        pendingWrittenBytes_ %= (1024ULL * 1024ULL);
    }
    unlock();
}

bool SdStorage::removeOldestMedia(const String& protectedPath, bool preferAudio) {
    // Fast POSIX oldest-first eviction: supports BOTH legacy numbered files AND YYYYMMDD_HHMMSS files.
    // STRICTLY never touches /models, /config.json, or protectedPath (currently recording WAV).
    struct Candidate {
        bool found = false;
        bool isTs = false;
        uint32_t idx = 0xFFFFFFFF;
        String name;
        String fullPath;
        bool isAudio = false;
    };

    auto isOlder = [](const Candidate& a, const Candidate& b) -> bool {
        if (!b.found) return true;
        // Legacy sequential files are always older than 20xx timestamped files
        if (a.isTs != b.isTs) return !a.isTs;
        if (a.isTs) return a.name < b.name;
        if (a.idx != b.idx) return a.idx < b.idx;
        return a.name < b.name;
    };

    auto findOldestInDir = [&](const char* dirPath, const char* extLower, bool isAudio) -> Candidate {
        Candidate best;
        String vfsDir = String("/sd") + dirPath;
        DIR* dp = opendir(vfsDir.c_str());
        if (!dp) return best;
        struct dirent* ent;
        int guard = 0;
        while ((ent = readdir(dp)) != nullptr && guard++ < 5000) {
            if (ent->d_type == DT_DIR) continue;
            String base(ent->d_name);
            String lower = base;
            lower.toLowerCase();
            if (!lower.endsWith(extLower)) continue;
            String fp = String(dirPath) + "/" + base;
            if (!protectedPath.isEmpty() && fp == protectedPath) continue;

            Candidate c;
            c.found = true;
            c.isTs = isTimestampNamed(base);
            c.idx = c.isTs ? 0 : extractTrailingNumber(base);
            c.name = base;
            c.fullPath = fp;
            c.isAudio = isAudio;
            if (isOlder(c, best)) {
                best = c;
            }
        }
        closedir(dp);
        return best;
    };

    Candidate oldPhoto = findOldestInDir("/photos", ".jpg", false);
    Candidate oldAudio = findOldestInDir("/audio", ".wav", true);
    Candidate oldVideo = findOldestInDir("/videos", ".avi", true);

    Candidate victim;
    if (preferAudio && oldVideo.found && videoCount_ > 1) {
        victim = oldVideo;
    } else if (preferAudio && oldAudio.found && audioCount_ > 2) {
        victim = oldAudio;
    } else {
        if (oldPhoto.found) victim = oldPhoto;
        if (oldAudio.found && (!victim.found || isOlder(oldAudio, victim))) victim = oldAudio;
        if (oldVideo.found && (!victim.found || isOlder(oldVideo, victim))) victim = oldVideo;
    }

    if (!victim.found) return false;

    String vfsVictim = String("/sd") + victim.fullPath;
    struct stat st = {};
    uint64_t fsz = (stat(vfsVictim.c_str(), &st) == 0) ? static_cast<uint64_t>(st.st_size) : 0;

    if (SD.remove(victim.fullPath)) {
        removedCount_++;
        if (victim.fullPath.startsWith("/videos/")) {
            if (videoCount_ > 0) videoCount_--;
        } else if (victim.isAudio) {
            if (audioCount_ > 0) audioCount_--;
        } else {
            if (photoCount_ > 0) photoCount_--;
        }
        uint64_t freedMb = fsz / (1024ULL * 1024ULL);
        if (freedMb > 0 && cachedUsedMb_ >= freedMb) {
            cachedUsedMb_ -= freedMb;
        }
        Serial.printf("[SD] Loop overwrite evicted %s (%llu KB, total evicted=%lu)\n",
                      victim.fullPath.c_str(), (unsigned long long)(fsz / 1024ULL),
                      (unsigned long)removedCount_);
        return true;
    }
    return false;
}

bool SdStorage::ensureFreeSpace(uint32_t minFreeMb, const String& protectedPath) {
    if (!mounted_ || !g_config.get().loopOverwrite) return true;
    if (minFreeMb < 32) minFreeMb = 32;

    lock();
    uint64_t estFreeMb = (cachedTotalMb_ > cachedUsedMb_) ? (cachedTotalMb_ - cachedUsedMb_) : 0;
    // Fast-path skip when plenty of free space remains; refresh exact SD usage periodically or near threshold
    refreshUsageLocked(estFreeMb <= (minFreeMb + 32));
    uint64_t freeMb = (cachedTotalMb_ > cachedUsedMb_) ? (cachedTotalMb_ - cachedUsedMb_) : 0;
    if (freeMb >= minFreeMb) {
        unlock();
        return true;
    }

    // Hysteresis target: free up to minFreeMb + 16 MB so we don't thrash on every single photo
    uint32_t targetFreeMb = minFreeMb + 16;
    int evictedNow = 0;
    while (evictedNow < 64 && freeMb < targetFreeMb) {
        // When critically low (< minFreeMb/2), prefer evicting old large WAVs first to reclaim MBs quickly
        bool preferAudio = (freeMb < (minFreeMb / 2)) || (evictedNow >= 8);
        if (!removeOldestMedia(protectedPath, preferAudio)) break;
        evictedNow++;
        if ((evictedNow % 4) == 0 || preferAudio) {
            refreshUsageLocked(true);
            freeMb = (cachedTotalMb_ > cachedUsedMb_) ? (cachedTotalMb_ - cachedUsedMb_) : 0;
        }
    }
    if (evictedNow > 0) {
        refreshUsageLocked(true);
        freeMb = (cachedTotalMb_ > cachedUsedMb_) ? (cachedTotalMb_ - cachedUsedMb_) : 0;
        Serial.printf("[SD] Loop cleanup done: evicted %d files, free=%llu MB (min=%lu MB)\n",
                      evictedNow, (unsigned long long)freeMb, (unsigned long)minFreeMb);
    }
    unlock();
    return true;
}

static bool formatLocalTimeTag(char* buf, size_t len) {
    time_t now = time(nullptr);
    if (now < 1700000000) return false;
    struct tm tmLocal;
    localtime_r(&now, &tmLocal);
    snprintf(buf, len, "%04d%02d%02d_%02d%02d%02d",
             tmLocal.tm_year + 1900, tmLocal.tm_mon + 1, tmLocal.tm_mday,
             tmLocal.tm_hour, tmLocal.tm_min, tmLocal.tm_sec);
    return true;
}

String SdStorage::savePhoto(const uint8_t* jpegData,
                            size_t jpegLen,
                            const String& sceneTag,
                            const String& label,
                            float score) {
    if (!mounted_ || !jpegData || jpegLen == 0) return "";
    ensureFreeSpace(g_config.get().minFreeMb);

    lock();
    char filename[64];
    char ts[24];
    bool hasTime = formatLocalTimeTag(ts, sizeof(ts));
    String fullPath;
    if (hasTime) {
        if (sceneTag.length() > 0) {
            snprintf(filename, sizeof(filename), "%s_ai_%s.jpg", ts, sceneTag.c_str());
        } else {
            snprintf(filename, sizeof(filename), "%s_photo.jpg", ts);
        }
        fullPath = String("/photos/") + filename;
        int dup = 2;
        while (SD.exists(fullPath) && dup < 20) {
            if (sceneTag.length() > 0) {
                snprintf(filename, sizeof(filename), "%s_ai_%s_%d.jpg", ts, sceneTag.c_str(), dup);
            } else {
                snprintf(filename, sizeof(filename), "%s_photo_%d.jpg", ts, dup);
            }
            fullPath = String("/photos/") + filename;
            dup++;
        }
        nextPhotoIdx_++;
    } else {
        if (sceneTag.length() > 0) {
            snprintf(filename, sizeof(filename), "ai_%s_%04lu.jpg",
                     sceneTag.c_str(), (unsigned long)nextPhotoIdx_++);
        } else {
            snprintf(filename, sizeof(filename), "photo_%04lu.jpg",
                     (unsigned long)nextPhotoIdx_++);
        }
        fullPath = String("/photos/") + filename;
    }
    File f = SD.open(fullPath, FILE_WRITE);
    if (!f) {
        unlock();
        return "";
    }
    size_t written = f.write(jpegData, jpegLen);
    f.close();

    if (written != jpegLen) {
        Serial.printf("[SD] Partial JPEG write %u/%u\n", (unsigned)written, (unsigned)jpegLen);
    }

    if (sceneTag.length() > 0) {
        File ev = SD.open("/photos/events.jsonl", FILE_APPEND);
        if (ev) {
            JsonDocument doc;
            doc["file"] = filename;
            doc["scene"] = sceneTag;
            doc["label"] = label;
            doc["score"] = score;
            doc["ts"] = (uint64_t)time(nullptr);
            serializeJson(doc, ev);
            ev.println();
            ev.close();
        }
    }

    photoCount_++;
    pendingWrittenBytes_ += written;
    unlock();
    Serial.printf("[SD] Saved %s (%u B)\n", fullPath.c_str(), (unsigned)written);
    return String(filename);
}

String SdStorage::allocateNextAudioPath(bool isAiEvent, const String& sceneTag) {
    ensureFreeSpace(g_config.get().minFreeMb);
    lock();
    char path[96];
    char ts[24];
    if (formatLocalTimeTag(ts, sizeof(ts))) {
        if (isAiEvent && sceneTag.length() > 0) {
            snprintf(path, sizeof(path), "/audio/%s_ai_%s.wav", ts, sceneTag.c_str());
        } else {
            const char* suffix = isAiEvent ? "ai" : "rec";
            snprintf(path, sizeof(path), "/audio/%s_%s.wav", ts, suffix);
        }
        int dup = 2;
        while (SD.exists(path) && dup < 20) {
            if (isAiEvent && sceneTag.length() > 0) {
                snprintf(path, sizeof(path), "/audio/%s_ai_%s_%d.wav", ts, sceneTag.c_str(), dup);
            } else {
                const char* suffix = isAiEvent ? "ai" : "rec";
                snprintf(path, sizeof(path), "/audio/%s_%s_%d.wav", ts, suffix, dup);
            }
            dup++;
        }
        nextAudioIdx_++;
    } else {
        if (isAiEvent && sceneTag.length() > 0) {
            snprintf(path, sizeof(path), "/audio/rec_%04lu_ai_%s.wav",
                     (unsigned long)nextAudioIdx_++, sceneTag.c_str());
        } else {
            snprintf(path, sizeof(path), isAiEvent ? "/audio/rec_%04lu_ai.wav" : "/audio/rec_%04lu.wav",
                     (unsigned long)nextAudioIdx_++);
        }
    }
    audioCount_++;
    unlock();
    return String(path);
}

static std::vector<MediaFileInfo> listDirSortedDesc(const char* dirPath,
                                                    const char* extLower,
                                                    bool aiOnly,
                                                    size_t page,
                                                    size_t pageSize,
                                                    size_t* totalOut) {
    struct EntryStub {
        String name;
        uint32_t idx;
        bool isTs;
        bool isAi;
    };
    std::vector<EntryStub> all;
    String vfsDir = String("/sd") + dirPath;
    DIR* dp = opendir(vfsDir.c_str());
    if (dp) {
        struct dirent* ent;
        int guard = 0;
        while ((ent = readdir(dp)) != nullptr && guard++ < 5000) {
            if (ent->d_type == DT_DIR) continue;
            String base(ent->d_name);
            String lower = base;
            lower.toLowerCase();
            if (lower.endsWith(extLower)) {
                bool isAi = lower.startsWith("ai_") || lower.indexOf("_ai_") >= 0 || lower.endsWith("_ai.wav");
                if (!aiOnly || isAi) {
                    all.push_back({base, extractTrailingNumber(base), isTimestampNamed(base), isAi});
                }
            }
        }
        closedir(dp);
    }

    std::sort(all.begin(), all.end(), [](const EntryStub& a, const EntryStub& b) {
        if (a.isTs != b.isTs) return a.isTs;  // Timestamp-named files always sort newest first
        if (a.isTs) return a.name > b.name;
        if (a.idx != b.idx) return a.idx > b.idx;
        return a.name > b.name;
    });

    if (totalOut) *totalOut = all.size();
    size_t start = (pageSize == 0) ? 0 : ((page > 0 ? (page - 1) : 0) * pageSize);
    if (start >= all.size()) return {};
    size_t end = (pageSize == 0) ? all.size() : std::min(all.size(), start + pageSize);

    std::vector<MediaFileInfo> out;
    out.reserve(end - start);
    for (size_t i = start; i < end; ++i) {
        String vfsPath = vfsDir + "/" + all[i].name;
        struct stat st = {};
        size_t fsz = (stat(vfsPath.c_str(), &st) == 0) ? static_cast<size_t>(st.st_size) : 0;
        out.push_back({all[i].name, fsz, all[i].isAi});
    }
    return out;
}

std::vector<MediaFileInfo> SdStorage::listPhotos(size_t page, size_t pageSize, bool aiOnly, size_t* totalOut) {
    if (!mounted_) {
        if (totalOut) *totalOut = 0;
        return {};
    }
    lock();
    auto res = listDirSortedDesc("/photos", ".jpg", aiOnly, page, pageSize, totalOut);
    unlock();
    return res;
}

String SdStorage::allocateNextVideoPath(const String& sceneTag) {
    ensureFreeSpace(g_config.get().minFreeMb);
    lock();
    char path[80];
    char ts[24];
    if (formatLocalTimeTag(ts, sizeof(ts))) {
        if (sceneTag.length() > 0) {
            snprintf(path, sizeof(path), "/videos/%s_ai_%s.avi", ts, sceneTag.c_str());
        } else {
            snprintf(path, sizeof(path), "/videos/%s_vid.avi", ts);
        }
        int dup = 2;
        while (SD.exists(path) && dup < 20) {
            if (sceneTag.length() > 0) {
                snprintf(path, sizeof(path), "/videos/%s_ai_%s_%d.avi", ts, sceneTag.c_str(), dup);
            } else {
                snprintf(path, sizeof(path), "/videos/%s_vid_%d.avi", ts, dup);
            }
            dup++;
        }
        nextVideoIdx_++;
    } else {
        snprintf(path, sizeof(path), "/videos/vid_%04lu.avi", (unsigned long)nextVideoIdx_++);
    }
    videoCount_++;
    unlock();
    return String(path);
}

std::vector<MediaFileInfo> SdStorage::listAudios(size_t page, size_t pageSize, size_t* totalOut) {
    if (!mounted_) {
        if (totalOut) *totalOut = 0;
        return {};
    }
    lock();
    auto res = listDirSortedDesc("/audio", ".wav", false, page, pageSize, totalOut);
    unlock();
    return res;
}

std::vector<MediaFileInfo> SdStorage::listVideos(size_t page, size_t pageSize, size_t* totalOut) {
    if (!mounted_) {
        if (totalOut) *totalOut = 0;
        return {};
    }
    lock();
    auto res = listDirSortedDesc("/videos", ".avi", false, page, pageSize, totalOut);
    unlock();
    return res;
}

std::vector<MediaFileInfo> SdStorage::listModels() {
    if (!mounted_) return {};
    lock();
    auto res = listDirSortedDesc("/models", ".tflite", false, 1, 0, nullptr);
    unlock();
    return res;
}

bool SdStorage::deleteFile(const String& fullPath) {
    if (!mounted_) return false;
    lock();
    bool ok = SD.remove(fullPath);
    if (ok) {
        if (fullPath.startsWith("/photos/") && photoCount_ > 0) photoCount_--;
        else if (fullPath.startsWith("/audio/") && audioCount_ > 0) audioCount_--;
        else if (fullPath.startsWith("/videos/") && videoCount_ > 0) videoCount_--;
    }
    unlock();
    return ok;
}

uint8_t* SdStorage::readFileToPsram(const String& fullPath, size_t* outSize, size_t maxBytes) {
    if (!mounted_) return nullptr;
    lock();
    File f = SD.open(fullPath, FILE_READ);
    if (!f || f.isDirectory()) {
        if (f) f.close();
        unlock();
        return nullptr;
    }
    size_t sz = f.size();
    if (sz == 0 || sz > maxBytes) {
        f.close();
        unlock();
        return nullptr;
    }
    uint8_t* buf = static_cast<uint8_t*>(
        heap_caps_aligned_alloc(16, sz, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!buf) {
        f.close();
        unlock();
        return nullptr;
    }
    size_t rd = f.read(buf, sz);
    f.close();
    unlock();
    if (rd != sz) {
        heap_caps_free(buf);
        return nullptr;
    }
    if (outSize) *outSize = sz;
    return buf;
}
