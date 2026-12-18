#include "web_portal.h"

#include <ArduinoJson.h>
#include <SD.h>
#include <Update.h>
#include <WebServer.h>
#include <WiFi.h>
#include <WiFiUdp.h>
#include <esp_ota_ops.h>
#include <sys/time.h>

#include "app_pins.h"
#include "../ai/sscma_runner.h"
#include "../audio/wav_recorder.h"
#include "../auth/auth_manager.h"
#include "../ble/ble_service.h"
#include "../camera/camera_service.h"
#include "../config/app_config.h"
#include "../notify/alert_dispatcher.h"
#include "../power/power_manager.h"
#include "../storage/sd_storage.h"
#include "../video/avi_recorder.h"
#include "http_range.h"
#include "web_ui_html.h"

WebPortal g_web;

static WebServer s_server(80);
static WiFiServer s_audioStreamServer(81);
static bool s_audioServerStarted = false;
static WiFiServer s_videoStreamServer(82);
static bool s_videoServerStarted = false;
static WiFiUDP s_videoUdp;
static bool s_udpBound = false;
static volatile bool s_udpActive = false;
static IPAddress s_udpTargetIp;
static volatile uint16_t s_udpTargetPort = 0;
static volatile uint64_t s_udpLeaseUntilMs = 0;
static constexpr uint16_t kUdpControlPort = 50081;
static constexpr size_t kUdpChunkPayload = 1380;
static uint8_t* s_mediaChunkBuf = nullptr;
static constexpr size_t kMediaChunkSize = 16384;
static File s_uploadFile;
static String s_uploadPath;
static bool s_uploadOk = false;
static bool s_otaOk = false;
static String s_otaErr;
static size_t s_otaBytes = 0;
static bool s_otaRebootPending = false;
static uint64_t s_otaRebootAtMs = 0;

static void audioStreamTaskEntry(void*) {
    uint8_t chunk[1280];
    while (true) {
        if (!g_power.isWifiActive()) {
            if (s_audioServerStarted) {
                s_audioStreamServer.stop();
                s_audioServerStarted = false;
            }
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }
        if (!s_audioServerStarted) {
            s_audioStreamServer.begin();
            s_audioServerStarted = true;
            Serial.println("[WEB] Non-blocking audio stream server listening on port 81.");
        }
        WiFiClient client = s_audioStreamServer.available();
        if (!client) {
            vTaskDelay(pdMS_TO_TICKS(40));
            continue;
        }
        client.setNoDelay(true);
        // Parse HTTP request line & Authorization header
        String reqLine = client.readStringUntil('\n');
        reqLine.trim();
        String token;
        bool alsoSaveSd = (reqLine.indexOf("record=1") >= 0 || reqLine.indexOf("record=true") >= 0);
        int qTok = reqLine.indexOf("token=");
        if (qTok >= 0) {
            int end = reqLine.indexOf('&', qTok + 6);
            int sp = reqLine.indexOf(' ', qTok + 6);
            int cut = (end > 0 && end < sp) ? end : sp;
            token = (cut > 0) ? reqLine.substring(qTok + 6, cut) : reqLine.substring(qTok + 6);
        }
        uint32_t t0 = millis();
        while (client.connected() && (millis() - t0 < 1500)) {
            if (!client.available()) { delay(5); continue; }
            String hdr = client.readStringUntil('\n');
            hdr.trim();
            if (hdr.isEmpty()) break;
            if (hdr.startsWith("Authorization:") || hdr.startsWith("authorization:")) {
                int bi = hdr.indexOf("Bearer ");
                if (bi < 0) bi = hdr.indexOf("bearer ");
                if (bi >= 0) token = hdr.substring(bi + 7);
            }
        }
        token.trim();
        if (!g_auth.verifyToken(token.c_str(), millis())) {
            client.print("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            client.stop();
            continue;
        }
        if (!g_audio.acquireStreamConsumer()) {
            client.print("HTTP/1.1 409 Conflict\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            client.stop();
            continue;
        }

        bool startedSdHere = false;
        if (alsoSaveSd && !g_audio.getStatus().recording) {
            startedSdHere = g_audio.startRecording(0);
        }
        client.print("HTTP/1.1 200 OK\r\n"
                     "Content-Type: audio/L16; rate=16000; channels=1\r\n"
                     "Cache-Control: no-cache\r\n"
                     "Access-Control-Allow-Origin: *\r\n"
                     "Connection: close\r\n\r\n");
        while (client.connected()) {
            size_t n = g_audio.readStreamPcm(chunk, sizeof(chunk), 250);
            if (n > 0) {
                if (client.write(chunk, n) == 0) break;
                g_power.touchHttpActivity();
            }
            vTaskDelay(pdMS_TO_TICKS(2));
        }
        client.stop();
        if (startedSdHere) g_audio.stopRecording();
        g_audio.releaseStreamConsumer();
    }
}

static void videoStreamTaskEntry(void*) {
    char partHdr[128];
    while (true) {
        if (!g_power.isWifiActive()) {
            if (s_videoServerStarted) {
                s_videoStreamServer.stop();
                s_videoServerStarted = false;
            }
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }
        if (!s_videoServerStarted) {
            s_videoStreamServer.begin();
            s_videoServerStarted = true;
            Serial.println("[WEB] Low-latency MJPEG video stream server listening on port 82.");
        }
        WiFiClient client = s_videoStreamServer.available();
        if (!client) {
            vTaskDelay(pdMS_TO_TICKS(25));
            continue;
        }
        client.setNoDelay(true);
        client.setTimeout(3000);

        String reqLine = client.readStringUntil('\n');
        reqLine.trim();
        String token;
        int qTok = reqLine.indexOf("token=");
        if (qTok >= 0) {
            int end = reqLine.indexOf('&', qTok + 6);
            int sp = reqLine.indexOf(' ', qTok + 6);
            int cut = (end > 0 && end < sp) ? end : sp;
            token = (cut > 0) ? reqLine.substring(qTok + 6, cut) : reqLine.substring(qTok + 6);
        }
        uint32_t t0 = millis();
        while (client.connected() && (millis() - t0 < 1500)) {
            if (!client.available()) { delay(2); continue; }
            String hdr = client.readStringUntil('\n');
            hdr.trim();
            if (hdr.isEmpty()) break;
            if (hdr.startsWith("Authorization:") || hdr.startsWith("authorization:")) {
                int bi = hdr.indexOf("Bearer ");
                if (bi < 0) bi = hdr.indexOf("bearer ");
                if (bi >= 0) token = hdr.substring(bi + 7);
            }
        }
        token.trim();
        if (!g_auth.verifyToken(token.c_str(), millis())) {
            client.print("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            client.stop();
            continue;
        }

        client.print("HTTP/1.1 200 OK\r\n"
                     "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                     "Cache-Control: no-store, no-cache\r\n"
                     "Access-Control-Allow-Origin: *\r\n"
                     "Connection: close\r\n\r\n");

        g_ble.setAdvertisingPaused(true);
        while (client.connected() && g_power.isWifiActive()) {
            g_power.touchHttpActivity();
            bool sentOk = g_camera.withLiveJpegFrame([&](const uint8_t* data, size_t len) -> bool {
                int hlen = snprintf(partHdr, sizeof(partHdr),
                                    "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %u\r\n\r\n",
                                    (unsigned)len);
                if (hlen <= 0) return false;
                if (client.write(reinterpret_cast<const uint8_t*>(partHdr), hlen) != (size_t)hlen) return false;
                size_t written = 0;
                while (written < len && client.connected()) {
                    size_t chunk = len - written;
                    if (chunk > 8192) chunk = 8192;
                    size_t w = client.write(data + written, chunk);
                    if (w == 0) return false;
                    written += w;
                }
                if (written != len) return false;
                return client.write(reinterpret_cast<const uint8_t*>("\r\n"), 2) == 2;
            });
            if (!sentOk) break;
            vTaskDelay(pdMS_TO_TICKS(5));
        }
        g_ble.setAdvertisingPaused(false);
        client.stop();
    }
}

static void udpVideoTaskEntry(void*) {
    uint8_t pkt[12 + kUdpChunkPayload];
    char ctrlBuf[32];
    uint16_t frameId = 0;
    bool pausedBleHere = false;
    // PSRAM staging buffer: copy JPEG in <0.1ms and release camera fb IMMEDIATELY so DMA captures next frame in parallel!
    static constexpr size_t kUdpFrameCap = 96 * 1024;
    uint8_t* frameBuf = static_cast<uint8_t*>(
        heap_caps_malloc(kUdpFrameCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));

    while (true) {
        if (!g_power.isWifiActive()) {
            if (s_udpBound) {
                s_videoUdp.stop();
                s_udpBound = false;
            }
            s_udpActive = false;
            if (pausedBleHere) {
                g_ble.setAdvertisingPaused(false);
                pausedBleHere = false;
            }
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }
        if (!s_udpBound) {
            if (s_videoUdp.begin(kUdpControlPort)) {
                s_udpBound = true;
                Serial.printf("[WEB] UDP MJPEG control/sender ready on port %u.\n", kUdpControlPort);
            } else {
                vTaskDelay(pdMS_TO_TICKS(500));
                continue;
            }
        }

        // Drain all queued UDP control packets ("PING" extends lease 15s, "STOP" stops immediately)
        while (s_videoUdp.parsePacket() > 0) {
            int n = s_videoUdp.read(ctrlBuf, sizeof(ctrlBuf) - 1);
            if (n > 0) {
                ctrlBuf[n] = '\0';
                if (strncmp(ctrlBuf, "PING", 4) == 0 && s_udpActive) {
                    s_udpLeaseUntilMs = millis() + 15000ULL;
                } else if (strncmp(ctrlBuf, "STOP", 4) == 0) {
                    s_udpActive = false;
                }
            }
        }

        if (!s_udpActive || millis() > s_udpLeaseUntilMs) {
            s_udpActive = false;
            if (pausedBleHere) {
                g_ble.setAdvertisingPaused(false);
                pausedBleHere = false;
                Serial.println("[UDP] Stream ended; BLE advertising resumed.");
            }
            vTaskDelay(pdMS_TO_TICKS(25));
            continue;
        }

        if (!pausedBleHere) {
            g_ble.setAdvertisingPaused(true);
            pausedBleHere = true;
            Serial.printf("[UDP] Streaming HVGA MJPEG -> %s:%u\n",
                          s_udpTargetIp.toString().c_str(), (unsigned)s_udpTargetPort);
        }

        g_power.touchHttpActivity();
        IPAddress dstIp = s_udpTargetIp;
        uint16_t dstPort = s_udpTargetPort;
        uint16_t fid = ++frameId;

        size_t len = 0;
        bool copied = false;
        if (frameBuf) {
            copied = g_camera.withLiveJpegFrame([&](const uint8_t* data, size_t flen) -> bool {
                if (!data || flen == 0 || flen > kUdpFrameCap) return false;
                memcpy(frameBuf, data, flen);
                len = flen;
                return true;
            });
        }
        if (copied && len > 0) {
            uint32_t totalChunks = (len + kUdpChunkPayload - 1) / kUdpChunkPayload;
            if (totalChunks > 0 && totalChunks <= 255) {
                for (uint32_t ci = 0; ci < totalChunks; ++ci) {
                    if (!s_udpActive) break;
                    size_t offset = ci * kUdpChunkPayload;
                    size_t clen = len - offset;
                    if (clen > kUdpChunkPayload) clen = kUdpChunkPayload;

                    // 12-byte big-endian 'XV' header
                    pkt[0] = 'X';
                    pkt[1] = 'V';
                    pkt[2] = static_cast<uint8_t>((fid >> 8) & 0xFF);
                    pkt[3] = static_cast<uint8_t>(fid & 0xFF);
                    pkt[4] = static_cast<uint8_t>(ci);
                    pkt[5] = static_cast<uint8_t>(totalChunks);
                    pkt[6] = static_cast<uint8_t>((clen >> 8) & 0xFF);
                    pkt[7] = static_cast<uint8_t>(clen & 0xFF);
                    pkt[8] = static_cast<uint8_t>((len >> 24) & 0xFF);
                    pkt[9] = static_cast<uint8_t>((len >> 16) & 0xFF);
                    pkt[10] = static_cast<uint8_t>((len >> 8) & 0xFF);
                    pkt[11] = static_cast<uint8_t>(len & 0xFF);
                    memcpy(pkt + 12, frameBuf + offset, clen);

                    s_videoUdp.beginPacket(dstIp, dstPort);
                    s_videoUdp.write(pkt, 12 + clen);
                    s_videoUdp.endPacket();
                    // Pace lightly every 3 packets so lwIP TX queue stays fed without 1ms/pkt stall
                    if ((ci % 3) == 2) {
                        vTaskDelay(pdMS_TO_TICKS(1));
                    }
                }
            }
        }
        vTaskDelay(pdMS_TO_TICKS(1));
    }
}

static void addCorsHeaders() {
    s_server.sendHeader("Access-Control-Allow-Origin", "*");
    s_server.sendHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, Range");
    s_server.sendHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
}

String WebPortal::extractToken() {
    if (s_server.hasHeader("Authorization")) {
        String h = s_server.header("Authorization");
        if (h.startsWith("Bearer ") || h.startsWith("bearer ")) {
            return h.substring(7);
        }
    }
    if (s_server.hasArg("token")) {
        return s_server.arg("token");
    }
    return "";
}

bool WebPortal::requireAuth() {
    s_server.client().setNoDelay(true);
    addCorsHeaders();
    String tok = extractToken();
    if (!g_auth.verifyToken(tok.c_str(), millis())) {
        s_server.send(401, "application/json", "{\"ok\":false,\"err\":\"unauthorized\"}");
        return false;
    }
    g_power.touchHttpActivity();
    return true;
}

bool WebPortal::begin(const WebActionCallbacks& cbs) {
    cbs_ = cbs;
    const char* headerKeys[] = {"Authorization", "Range"};
    s_server.collectHeaders(headerKeys, 2);

    s_server.on("/", HTTP_GET, [this]() { handleRoot(); });
    s_server.on("/api/auth/challenge", HTTP_GET, [this]() { handleAuthChallenge(); });
    s_server.on("/api/auth/login", HTTP_POST, [this]() { handleAuthLogin(); });
    s_server.on("/api/auth/revoke", HTTP_POST, [this]() { handleAuthRevoke(); });

    s_server.on("/api/status", HTTP_GET, [this]() { handleStatus(); });
    s_server.on("/api/preview", HTTP_GET, [this]() { handlePreview(); });
    s_server.on("/api/snapshot", HTTP_POST, [this]() { handleSnapshot(); });

    s_server.on("/api/photos", HTTP_GET, [this]() { handleListPhotos(); });
    s_server.on("/api/audio", HTTP_GET, [this]() { handleListAudios(); });
    s_server.on("/api/videos", HTTP_GET, [this]() { handleListVideos(); });
    s_server.on("/api/video/record", HTTP_POST, [this]() { handleVideoRecord(); });
    s_server.on("/api/video/udp", HTTP_POST, [this]() { handleVideoUdp(); });
    s_server.on("/api/audio/record", HTTP_POST, [this]() { handleAudioRecord(); });
    s_server.on("/api/audio/stream", HTTP_GET, [this]() { handleAudioLiveStream(); });

    s_server.on("/api/models", HTTP_GET, [this]() { handleListModels(); });
    s_server.on("/api/models/upload", HTTP_POST,
                [this]() { handleModelUploadDone(); },
                [this]() { handleModelUploadData(); });
    s_server.on("/api/models/switch", HTTP_POST, [this]() { handleModelSwitch(); });

    s_server.on("/api/config", HTTP_GET, [this]() { handleGetConfig(); });
    s_server.on("/api/config", HTTP_POST, [this]() { handlePostConfig(); });
    s_server.on("/api/power", HTTP_POST, [this]() { handlePower(); });
    s_server.on("/api/notify/test", HTTP_POST, [this]() { handleNotifyTest(); });
    s_server.on("/api/ota", HTTP_POST,
                [this]() { handleOtaUploadDone(); },
                [this]() { handleOtaUploadData(); });
    s_server.on("/api/camera/tune", HTTP_POST, [this]() { handleCameraTune(); });

    s_server.onNotFound([this]() {
        if (s_server.method() == HTTP_OPTIONS) {
            addCorsHeaders();
            s_server.send(204);
            return;
        }
        handleMediaRoutes();
    });

    started_ = true;
    listening_ = false;
    xTaskCreatePinnedToCore(audioStreamTaskEntry, "audio_stream_srv", 6144, nullptr, 1, nullptr, 0);
    xTaskCreatePinnedToCore(videoStreamTaskEntry, "video_stream_srv", 6144, nullptr, 2, nullptr, 0);
    xTaskCreatePinnedToCore(udpVideoTaskEntry, "udp_video_srv", 6144, nullptr, 2, nullptr, 0);
    if (g_power.isWifiActive()) {
        s_server.begin();
        listening_ = true;
        Serial.println("[WEB] HTTP server listening on port 80.");
    } else {
        Serial.println("[WEB] HTTP routes ready (deferred until Wi-Fi wakes).");
    }
    return true;
}

void WebPortal::loop() {
    if (!started_) return;
    if (!g_power.isWifiActive()) {
        if (listening_) {
            s_server.stop();
            listening_ = false;
        }
        return;
    }
    if (!listening_) {
        s_server.begin();
        listening_ = true;
        Serial.println("[WEB] HTTP server listening on port 80.");
    }
    s_server.handleClient();
    if (s_otaRebootPending && millis() >= s_otaRebootAtMs) {
        s_otaRebootPending = false;
        Serial.println("[OTA] Rebooting into new firmware partition...");
        Serial.flush();
        ESP.restart();
    }
}

void WebPortal::handleRoot() {
    s_server.send_P(200, "text/html; charset=utf-8", kWebUiHtml);
}

void WebPortal::handleAuthChallenge() {
    addCorsHeaders();
    uint64_t now = millis();
    JsonDocument doc;
    doc["nonce"] = g_auth.issueChallenge(now);
    doc["locked"] = g_auth.isLockedOut(now);
    doc["lockedSec"] = g_auth.lockoutRemainingSec(now);
    String out;
    serializeJson(doc, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handleAuthLogin() {
    addCorsHeaders();
    uint64_t now = millis();
    if (g_auth.isLockedOut(now)) {
        JsonDocument doc;
        doc["ok"] = false;
        doc["lockedSec"] = g_auth.lockoutRemainingSec(now);
        String out;
        serializeJson(doc, out);
        s_server.send(429, "application/json", out);
        return;
    }

    JsonDocument body;
    if (deserializeJson(body, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false,\"err\":\"bad_json\"}");
        return;
    }

    String nonce = body["nonce"] | "";
    String hmac = body["hmac"] | "";
    std::string tok = g_auth.loginWithHmac(nonce.c_str(), hmac.c_str(), now);
    JsonDocument resp;
    if (!tok.empty()) {
        g_power.touchHttpActivity();
        uint64_t ep = body["epoch"] | 0ULL;
        if (ep >= 1700000000ULL) {
            struct timeval tv = { static_cast<time_t>(ep), 0 };
            settimeofday(&tv, nullptr);
        }
        resp["ok"] = true;
        resp["token"] = tok;
        String out;
        serializeJson(resp, out);
        s_server.send(200, "application/json", out);
    } else {
        resp["ok"] = false;
        resp["lockedSec"] = g_auth.lockoutRemainingSec(now);
        String out;
        serializeJson(resp, out);
        s_server.send(401, "application/json", out);
    }
}

void WebPortal::handleAuthRevoke() {
    if (!requireAuth()) return;
    g_auth.revokeAll();
    s_server.send(200, "application/json", "{\"ok\":true}");
}

void WebPortal::handleStatus() {
    if (!requireAuth()) return;
    const auto& cfg = g_config.get();
    auto sd = g_sd.getStats();
    auto aud = g_audio.getStatus();
    auto ai = g_sscma.getLastSummary();

    JsonDocument doc;
    const esp_partition_t* runPart = esp_ota_get_running_partition();
    doc["version"] = FW_VERSION;
    doc["hardware"] = HW_MODEL;
    doc["uptimeSec"] = millis() / 1000;
    doc["powerMode"] = ConfigManager::powerModeToStr(cfg.powerMode);
    doc["otaSlot"] = runPart ? runPart->label : "app0";
    doc["chipTempC"] = roundf(temperatureRead() * 10.0f) / 10.0f;
    doc["motionPreFilter"] = cfg.motionPreFilter;
    doc["scheduleEnabled"] = cfg.scheduleEnabled;

    doc["wifi"]["active"] = g_power.isWifiActive();
    doc["wifi"]["ap"] = g_power.isApMode();
    doc["wifi"]["ip"] = g_power.currentIp();
    doc["wifi"]["ssid"] = cfg.wifiSsid;
    doc["wifi"]["rssi"] = g_power.rssi();

    doc["ble"]["name"] = cfg.bleName;
    doc["ble"]["connected"] = g_ble.isConnected();
    doc["ble"]["ownerPresent"] = g_ble.isOwnerPresent();

    doc["ai"]["scene"] = ConfigManager::sceneToStr(cfg.aiScene);
    doc["ai"]["loaded"] = g_sscma.isModelLoaded();
    doc["ai"]["modelPath"] = g_sscma.loadedModelPath();
    doc["ai"]["modelType"] = g_sscma.modelTypeName();
    doc["ai"]["inferenceMs"] = ai.inferenceMs;
    doc["ai"]["hits"] = ai.items.size();
    doc["ai"]["lastError"] = g_sscma.lastError();

    doc["sd"]["mounted"] = sd.mounted;
    doc["sd"]["cardType"] = sd.cardType;
    doc["sd"]["totalMb"] = sd.totalMb;
    doc["sd"]["usedMb"] = sd.usedMb;
    doc["sd"]["freeMb"] = sd.freeMb;
    doc["sd"]["photos"] = sd.photoCount;
    doc["sd"]["audios"] = sd.audioCount;
    doc["sd"]["videos"] = sd.videoCount;
    doc["sd"]["loopOverwrite"] = cfg.loopOverwrite;
    doc["sd"]["minFreeMb"] = cfg.minFreeMb;
    doc["sd"]["removedCount"] = sd.removedCount;

    auto vid = g_video.getStatus();
    doc["video"]["recording"] = vid.recording;
    doc["video"]["activeFile"] = vid.activeFile;
    doc["video"]["frames"] = vid.frames;
    doc["video"]["elapsedSec"] = vid.elapsedSec;

    doc["audio"]["recording"] = aud.recording;
    doc["audio"]["streaming"] = aud.streaming;
    doc["audio"]["activeFile"] = aud.activeFile;
    doc["audio"]["dataBytes"] = aud.dataBytes;
    doc["audio"]["rms"] = aud.rms;

    doc["mem"]["freeHeap"] = ESP.getFreeHeap();
    doc["mem"]["freePsram"] = ESP.getFreePsram();
    doc["mem"]["totalPsram"] = ESP.getPsramSize();

    doc["cam"]["brightness"] = cfg.camBrightness;
    doc["cam"]["aeLevel"] = cfg.camAeLevel;

    String out;
    serializeJson(doc, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handlePreview() {
    if (!requireAuth()) return;
    std::vector<uint8_t> jpg;
    if (!g_camera.capturePreviewJpeg(jpg)) {
        s_server.send(503, "application/json", "{\"ok\":false,\"err\":\"cam_busy\"}");
        return;
    }
    s_server.sendHeader("Cache-Control", "no-store");
    s_server.send_P(200, "image/jpeg", reinterpret_cast<const char*>(jpg.data()), jpg.size());
}

void WebPortal::handleSnapshot() {
    if (!requireAuth()) return;
    String file = cbs_.onHdSnapshot ? cbs_.onHdSnapshot() : "";
    JsonDocument doc;
    doc["ok"] = !file.isEmpty();
    doc["file"] = file;
    String out;
    serializeJson(doc, out);
    s_server.send(file.isEmpty() ? 500 : 200, "application/json", out);
}

void WebPortal::handleListPhotos() {
    if (!requireAuth()) return;
    size_t page = s_server.hasArg("page") ? s_server.arg("page").toInt() : 1;
    size_t size = s_server.hasArg("size") ? s_server.arg("size").toInt() : 24;
    if (size > 60) size = 60;
    bool aiOnly = (s_server.arg("filter") == "ai");

    size_t total = 0;
    auto items = g_sd.listPhotos(page, size, aiOnly, &total);

    JsonDocument doc;
    doc["page"] = page;
    doc["size"] = size;
    doc["total"] = total;
    JsonArray arr = doc["items"].to<JsonArray>();
    for (const auto& it : items) {
        JsonObject o = arr.add<JsonObject>();
        o["name"] = it.name;
        o["size"] = it.size;
        o["ai"] = it.isAiEvent;
    }
    String out;
    serializeJson(doc, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handleListAudios() {
    if (!requireAuth()) return;
    size_t page = s_server.hasArg("page") ? s_server.arg("page").toInt() : 1;
    size_t size = s_server.hasArg("size") ? s_server.arg("size").toInt() : 30;
    if (size > 60) size = 60;

    size_t total = 0;
    auto items = g_sd.listAudios(page, size, &total);

    JsonDocument doc;
    doc["page"] = page;
    doc["size"] = size;
    doc["total"] = total;
    JsonArray arr = doc["items"].to<JsonArray>();
    for (const auto& it : items) {
        JsonObject o = arr.add<JsonObject>();
        o["name"] = it.name;
        o["size"] = it.size;
        float durSec = (it.size > 44) ? ((float)(it.size - 44) / 32000.0f) : 0.0f;
        o["durationSec"] = durSec;
    }
    String out;
    serializeJson(doc, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handleListVideos() {
    if (!requireAuth()) return;
    size_t page = s_server.hasArg("page") ? s_server.arg("page").toInt() : 1;
    size_t size = s_server.hasArg("size") ? s_server.arg("size").toInt() : 24;
    if (size > 60) size = 60;

    size_t total = 0;
    auto items = g_sd.listVideos(page, size, &total);

    JsonDocument doc;
    doc["page"] = page;
    doc["size"] = size;
    doc["total"] = total;
    JsonArray arr = doc["items"].to<JsonArray>();
    for (const auto& it : items) {
        JsonObject o = arr.add<JsonObject>();
        o["name"] = it.name;
        o["size"] = it.size;
    }
    String out;
    serializeJson(doc, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handleVideoRecord() {
    if (!requireAuth()) return;
    JsonDocument body;
    if (deserializeJson(body, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false}");
        return;
    }
    bool on = body["on"] | false;
    uint32_t maxSec = body["maxSec"] | g_config.get().alertVideoSec;
    bool ok = true;
    if (on) ok = g_video.startRecording(maxSec, "manual");
    else g_video.stopRecording();

    auto st = g_video.getStatus();
    JsonDocument resp;
    resp["ok"] = ok;
    resp["recording"] = st.recording;
    resp["file"] = st.activeFile;
    String out;
    serializeJson(resp, out);
    s_server.send(ok ? 200 : 500, "application/json", out);
}

void WebPortal::handleVideoUdp() {
    if (!requireAuth()) return;
    JsonDocument body;
    if (deserializeJson(body, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false}");
        return;
    }
    bool on = body["on"] | false;
    uint16_t port = body["port"] | 0;
    if (on && port >= 1024) {
        s_udpTargetIp = s_server.client().remoteIP();
        s_udpTargetPort = port;
        s_udpLeaseUntilMs = millis() + 15000ULL;
        s_udpActive = true;
    } else {
        s_udpActive = false;
    }
    JsonDocument resp;
    resp["ok"] = true;
    resp["active"] = (bool)s_udpActive;
    resp["ip"] = s_udpTargetIp.toString();
    resp["port"] = (uint16_t)s_udpTargetPort;
    resp["ctrlPort"] = kUdpControlPort;
    String out;
    serializeJson(resp, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handleMediaRoutes() {
    String uri = s_server.uri();
    bool isPhoto = uri.startsWith("/media/photos/");
    bool isAudio = uri.startsWith("/media/audio/");
    bool isVideo = uri.startsWith("/media/videos/");
    if (!isPhoto && !isAudio && !isVideo) {
        s_server.send(404, "application/json", "{\"ok\":false,\"err\":\"not_found\"}");
        return;
    }

    if (!requireAuth()) return;

    String base = uri.substring(isPhoto ? 14 : (isAudio ? 13 : 14));
    if (!SdStorage::isSafeFilename(base)) {
        s_server.send(400, "application/json", "{\"ok\":false,\"err\":\"bad_name\"}");
        return;
    }
    String fullPath = (isPhoto ? "/photos/" : (isAudio ? "/audio/" : "/videos/")) + base;

    if (s_server.method() == HTTP_DELETE) {
        bool ok = g_sd.deleteFile(fullPath);
        s_server.send(ok ? 200 : 404, "application/json", ok ? "{\"ok\":true}" : "{\"ok\":false}");
        return;
    }

    if (s_server.method() != HTTP_GET) {
        s_server.send(405, "application/json", "{\"ok\":false,\"err\":\"method_not_allowed\"}");
        return;
    }

    g_sd.lock();
    File f = SD.open(fullPath, FILE_READ);
    if (!f || f.isDirectory()) {
        if (f) f.close();
        g_sd.unlock();
        s_server.send(404, "application/json", "{\"ok\":false,\"err\":\"file_not_found\"}");
        return;
    }
    size_t totalSize = f.size();
    String rangeHdr = s_server.hasHeader("Range") ? s_server.header("Range") : "";
    ByteRangeResult br = parseHttpByteRange(rangeHdr.c_str(), totalSize);

    if (!br.valid) {
        f.close();
        g_sd.unlock();
        s_server.sendHeader("Content-Range", "bytes */" + String(totalSize));
        s_server.send(416, "text/plain", "Range Not Satisfiable");
        return;
    }

    size_t sendLen = (totalSize == 0) ? 0 : (br.end - br.start + 1);
    const char* mime = isPhoto ? "image/jpeg" : (isAudio ? "audio/wav" : "video/x-msvideo");

    WiFiClient client = s_server.client();
    client.setNoDelay(true);
    String hdr;
    if (br.hasRange) {
        hdr = "HTTP/1.1 206 Partial Content\r\n";
        hdr += "Content-Range: bytes " + String(br.start) + "-" + String(br.end) + "/" + String(totalSize) + "\r\n";
    } else {
        hdr = "HTTP/1.1 200 OK\r\n";
    }
    hdr += "Content-Type: " + String(mime) + "\r\n";
    hdr += "Accept-Ranges: bytes\r\n";
    hdr += "Access-Control-Allow-Origin: *\r\n";
    hdr += "Content-Length: " + String(sendLen) + "\r\n";
    hdr += "Connection: close\r\n\r\n";
    client.print(hdr);

    if (sendLen > 0) {
        g_ble.setAdvertisingPaused(true);
        if (!s_mediaChunkBuf) {
            s_mediaChunkBuf = static_cast<uint8_t*>(
                heap_caps_malloc(kMediaChunkSize, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        }
        uint8_t stackFallback[4096];
        uint8_t* buf = s_mediaChunkBuf ? s_mediaChunkBuf : stackFallback;
        size_t bufCap = s_mediaChunkBuf ? kMediaChunkSize : sizeof(stackFallback);

        f.seek(br.start);
        size_t remaining = sendLen;
        size_t sinceYield = 0;
        while (remaining > 0 && client.connected()) {
            size_t toRead = (remaining < bufCap) ? remaining : bufCap;
            size_t n = f.read(buf, toRead);
            if (n == 0) break;
            size_t sent = 0;
            while (sent < n && client.connected()) {
                size_t w = client.write(buf + sent, n - sent);
                if (w == 0) {
                    delay(1);
                    if (!client.connected()) break;
                    continue;
                }
                sent += w;
            }
            if (sent < n) break;
            remaining -= n;
            sinceYield += n;
            if (sinceYield >= 65536) {
                sinceYield = 0;
                yield();
            }
        }
        g_ble.setAdvertisingPaused(false);
    }

    client.flush();
    f.close();
    g_sd.unlock();
}

void WebPortal::handleAudioRecord() {
    if (!requireAuth()) return;
    JsonDocument body;
    if (deserializeJson(body, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false}");
        return;
    }
    bool on = body["on"] | false;
    uint32_t maxSec = body["maxSec"] | 0;
    bool ok = true;
    if (on) ok = g_audio.startRecording(maxSec);
    else g_audio.stopRecording();

    auto st = g_audio.getStatus();
    JsonDocument resp;
    resp["ok"] = ok;
    resp["recording"] = st.recording;
    resp["file"] = st.activeFile;
    String out;
    serializeJson(resp, out);
    s_server.send(ok ? 200 : 500, "application/json", out);
}

void WebPortal::handleAudioLiveStream() {
    if (!requireAuth()) return;
    if (!g_audio.acquireStreamConsumer()) {
        s_server.send(409, "application/json", "{\"ok\":false,\"err\":\"stream_busy\"}");
        return;
    }

    bool alsoSaveSd = (s_server.arg("record") == "1" || s_server.arg("record") == "true");
    bool startedSdHere = false;
    if (alsoSaveSd && !g_audio.getStatus().recording) {
        startedSdHere = g_audio.startRecording(0);
    }

    WiFiClient client = s_server.client();
    client.print("HTTP/1.1 200 OK\r\n"
                 "Content-Type: audio/L16; rate=16000; channels=1\r\n"
                 "Cache-Control: no-cache\r\n"
                 "Access-Control-Allow-Origin: *\r\n"
                 "Connection: close\r\n\r\n");

    uint8_t chunk[1280];  // 40 ms @ 16kHz 16-bit mono
    while (client.connected()) {
        size_t n = g_audio.readStreamPcm(chunk, sizeof(chunk), 250);
        if (n > 0) {
            size_t written = client.write(chunk, n);
            if (written == 0) break;
            g_power.touchHttpActivity();
        }
        yield();
    }

    if (startedSdHere) {
        g_audio.stopRecording();
    }
    g_audio.releaseStreamConsumer();
}

void WebPortal::handleListModels() {
    if (!requireAuth()) return;
    auto list = g_sd.listModels();
    JsonDocument doc;
    doc["loaded"] = g_sscma.isModelLoaded();
    doc["loadedPath"] = g_sscma.loadedModelPath();
    doc["modelType"] = g_sscma.modelTypeName();
    doc["scene"] = ConfigManager::sceneToStr(g_config.get().aiScene);
    doc["faceModelPath"] = g_config.get().faceModelPath;
    doc["gestureModelPath"] = g_config.get().gestureModelPath;
    JsonArray arr = doc["items"].to<JsonArray>();
    for (const auto& m : list) {
        JsonObject o = arr.add<JsonObject>();
        o["name"] = m.name;
        o["size"] = m.size;
    }
    String out;
    serializeJson(doc, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handleModelUploadData() {
    HTTPUpload& up = s_server.upload();
    if (up.status == UPLOAD_FILE_START) {
        s_uploadOk = false;
        String tok = extractToken();
        if (!g_auth.verifyToken(tok.c_str(), millis())) return;
        String fname = up.filename;
        int slash = fname.lastIndexOf('/');
        if (slash >= 0) fname = fname.substring(slash + 1);
        if (!SdStorage::isSafeFilename(fname) || !fname.endsWith(".tflite")) return;
        s_uploadPath = "/models/" + fname;
        g_sd.lock();
        s_uploadFile = SD.open(s_uploadPath, FILE_WRITE);
        if (s_uploadFile) s_uploadOk = true;
        else g_sd.unlock();
    } else if (up.status == UPLOAD_FILE_WRITE) {
        if (s_uploadOk && s_uploadFile) {
            s_uploadFile.write(up.buf, up.currentSize);
            g_power.touchHttpActivity();
        }
    } else if (up.status == UPLOAD_FILE_END) {
        if (s_uploadFile) {
            s_uploadFile.flush();
            s_uploadFile.close();
            g_sd.unlock();
            Serial.printf("[WEB] Uploaded model %s (%u B)\n", s_uploadPath.c_str(), (unsigned)up.totalSize);
        }
    } else if (up.status == UPLOAD_FILE_ABORTED) {
        if (s_uploadFile) {
            s_uploadFile.close();
            SD.remove(s_uploadPath);
            g_sd.unlock();
        }
        s_uploadOk = false;
    }
}

void WebPortal::handleModelUploadDone() {
    if (!requireAuth()) return;
    JsonDocument doc;
    doc["ok"] = s_uploadOk;
    doc["path"] = s_uploadPath;
    String out;
    serializeJson(doc, out);
    s_server.send(s_uploadOk ? 200 : 400, "application/json", out);
}

void WebPortal::handleModelSwitch() {
    if (!requireAuth()) return;
    JsonDocument body;
    if (deserializeJson(body, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false}");
        return;
    }
    String scene = body["scene"] | ConfigManager::sceneToStr(g_config.get().aiScene);
    String path = body["path"] | "";
    bool ok = cbs_.onSwitchSceneModel ? cbs_.onSwitchSceneModel(scene, path) : false;

    JsonDocument resp;
    resp["ok"] = ok;
    resp["scene"] = ConfigManager::sceneToStr(g_config.get().aiScene);
    resp["loadedPath"] = g_sscma.loadedModelPath();
    resp["modelType"] = g_sscma.modelTypeName();
    resp["err"] = g_sscma.lastError();
    String out;
    serializeJson(resp, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handleGetConfig() {
    if (!requireAuth()) return;
    const auto& c = g_config.get();
    JsonDocument doc;
    doc["wifiSsid"] = c.wifiSsid;
    doc["bleName"] = c.bleName;
    doc["bleEnabled"] = c.bleEnabled;
    doc["presenceDisarmEnabled"] = c.presenceDisarmEnabled;
    doc["ownerBleTarget"] = c.ownerBleTarget;
    doc["ownerRssiThreshold"] = c.ownerRssiThreshold;

    doc["powerMode"] = ConfigManager::powerModeToStr(c.powerMode);
    doc["patrolIntervalSec"] = c.patrolIntervalSec;
    doc["wifiIdleTimeoutSec"] = c.wifiIdleTimeoutSec;
    doc["deepSleepIntervalSec"] = c.deepSleepIntervalSec;

    doc["aiScene"] = ConfigManager::sceneToStr(c.aiScene);
    doc["faceModelPath"] = c.faceModelPath;
    doc["gestureModelPath"] = c.gestureModelPath;
    doc["cocoModelPath"] = c.cocoModelPath;
    doc["scoreThreshold"] = c.scoreThreshold;
    doc["confirmFrames"] = c.confirmFrames;
    doc["cooldownSec"] = c.cooldownSec;
    doc["alertRecordAudio"] = c.alertRecordAudio;
    doc["alertAudioSec"] = c.alertAudioSec;
    doc["alertRecordVideo"] = c.alertRecordVideo;
    doc["alertVideoSec"] = c.alertVideoSec;
    doc["motionPreFilter"] = c.motionPreFilter;
    doc["motionDirectTrigger"] = c.motionDirectTrigger;
    doc["motionThreshold"] = c.motionThreshold;
    doc["scheduleEnabled"] = c.scheduleEnabled;
    doc["scheduleStartHour"] = c.scheduleStartHour;
    doc["scheduleEndHour"] = c.scheduleEndHour;

    doc["hdFrameSize"] = c.hdFrameSize;
    doc["jpegQuality"] = c.jpegQuality;
    doc["liveStreamMode"] = c.liveStreamMode;
    doc["micGain"] = c.micGain;
    doc["camVflip"] = c.camVflip;
    doc["camHmirror"] = c.camHmirror;
    doc["loopOverwrite"] = c.loopOverwrite;
    doc["minFreeMb"] = c.minFreeMb;

    doc["wechatWorkEnabled"] = c.wechatWorkEnabled;
    doc["wechatWorkUrl"] = c.wechatWorkUrl;
    doc["wechatSendImage"] = c.wechatSendImage;
    doc["serverChanEnabled"] = c.serverChanEnabled;
    doc["serverChanKey"] = c.serverChanKey;
    doc["pushPlusEnabled"] = c.pushPlusEnabled;
    doc["pushPlusToken"] = c.pushPlusToken;
    doc["customWebhookEnabled"] = c.customWebhookEnabled;
    doc["customWebhookUrl"] = c.customWebhookUrl;
    doc["mqttEnabled"] = c.mqttEnabled;
    doc["mqttHost"] = c.mqttHost;
    doc["mqttPort"] = c.mqttPort;
    doc["mqttUser"] = c.mqttUser;
    doc["mqttPrefix"] = c.mqttPrefix;

    String out;
    serializeJson(doc, out);
    s_server.send(200, "application/json", out);
}

void WebPortal::handlePostConfig() {
    if (!requireAuth()) return;
    JsonDocument doc;
    if (deserializeJson(doc, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false}");
        return;
    }

    auto& c = g_config.get();
    if (doc["wifiSsid"].is<const char*>()) c.wifiSsid = doc["wifiSsid"].as<String>();
    if (doc["wifiPass"].is<const char*>() && strlen(doc["wifiPass"].as<const char*>()) > 0)
        c.wifiPass = doc["wifiPass"].as<String>();
    if (doc["bleName"].is<const char*>()) c.bleName = doc["bleName"].as<String>();
    if (doc["presenceDisarmEnabled"].is<bool>()) c.presenceDisarmEnabled = doc["presenceDisarmEnabled"].as<bool>();
    if (doc["ownerBleTarget"].is<const char*>()) c.ownerBleTarget = doc["ownerBleTarget"].as<String>();
    if (doc["ownerRssiThreshold"].is<int>()) c.ownerRssiThreshold = doc["ownerRssiThreshold"].as<int>();

    if (doc["powerMode"].is<const char*>()) c.powerMode = ConfigManager::strToPowerMode(doc["powerMode"].as<String>());
    if (doc["patrolIntervalSec"].is<uint32_t>()) c.patrolIntervalSec = doc["patrolIntervalSec"].as<uint32_t>();
    if (doc["wifiIdleTimeoutSec"].is<uint32_t>()) c.wifiIdleTimeoutSec = doc["wifiIdleTimeoutSec"].as<uint32_t>();
    if (doc["deepSleepIntervalSec"].is<uint32_t>()) c.deepSleepIntervalSec = doc["deepSleepIntervalSec"].as<uint32_t>();

    if (doc["aiScene"].is<const char*>()) c.aiScene = ConfigManager::strToScene(doc["aiScene"].as<String>());
    if (doc["faceModelPath"].is<const char*>()) c.faceModelPath = doc["faceModelPath"].as<String>();
    if (doc["gestureModelPath"].is<const char*>()) c.gestureModelPath = doc["gestureModelPath"].as<String>();
    if (doc["cocoModelPath"].is<const char*>()) c.cocoModelPath = doc["cocoModelPath"].as<String>();
    if (doc["scoreThreshold"].is<float>()) c.scoreThreshold = doc["scoreThreshold"].as<float>();
    if (doc["confirmFrames"].is<uint8_t>()) c.confirmFrames = doc["confirmFrames"].as<uint8_t>();
    if (doc["cooldownSec"].is<uint32_t>()) c.cooldownSec = doc["cooldownSec"].as<uint32_t>();
    if (doc["alertRecordAudio"].is<bool>()) c.alertRecordAudio = doc["alertRecordAudio"].as<bool>();
    if (doc["alertAudioSec"].is<uint8_t>()) c.alertAudioSec = doc["alertAudioSec"].as<uint8_t>();
    if (doc["alertRecordVideo"].is<bool>()) c.alertRecordVideo = doc["alertRecordVideo"].as<bool>();
    if (doc["alertVideoSec"].is<uint8_t>()) c.alertVideoSec = doc["alertVideoSec"].as<uint8_t>();
    if (doc["motionPreFilter"].is<bool>()) c.motionPreFilter = doc["motionPreFilter"].as<bool>();
    if (doc["motionDirectTrigger"].is<bool>()) c.motionDirectTrigger = doc["motionDirectTrigger"].as<bool>();
    if (doc["motionThreshold"].is<uint8_t>()) c.motionThreshold = doc["motionThreshold"].as<uint8_t>();
    if (doc["scheduleEnabled"].is<bool>()) c.scheduleEnabled = doc["scheduleEnabled"].as<bool>();
    if (doc["scheduleStartHour"].is<uint8_t>()) c.scheduleStartHour = doc["scheduleStartHour"].as<uint8_t>() % 24;
    if (doc["scheduleEndHour"].is<uint8_t>()) c.scheduleEndHour = doc["scheduleEndHour"].as<uint8_t>() % 24;

    if (doc["hdFrameSize"].is<uint8_t>()) c.hdFrameSize = doc["hdFrameSize"].as<uint8_t>();
    if (doc["jpegQuality"].is<uint8_t>()) c.jpegQuality = doc["jpegQuality"].as<uint8_t>();
    if (doc["liveStreamMode"].is<uint8_t>()) {
        uint8_t lm = doc["liveStreamMode"].as<uint8_t>();
        c.liveStreamMode = (lm > 2) ? 2 : lm;
    }
    if (doc["micGain"].is<uint8_t>()) c.micGain = doc["micGain"].as<uint8_t>();
    if (doc["loopOverwrite"].is<bool>()) c.loopOverwrite = doc["loopOverwrite"].as<bool>();
    if (doc["minFreeMb"].is<uint32_t>()) {
        uint32_t mb = doc["minFreeMb"].as<uint32_t>();
        if (mb < 64) mb = 64;
        if (mb > 2048) mb = 2048;
        c.minFreeMb = mb;
    }
    if (doc["camVflip"].is<bool>() || doc["camHmirror"].is<bool>()) {
        if (doc["camVflip"].is<bool>()) c.camVflip = doc["camVflip"].as<bool>();
        if (doc["camHmirror"].is<bool>()) c.camHmirror = doc["camHmirror"].as<bool>();
        g_camera.applyOrientation(c.camVflip, c.camHmirror);
    }

    if (doc["wechatWorkEnabled"].is<bool>()) c.wechatWorkEnabled = doc["wechatWorkEnabled"].as<bool>();
    if (doc["wechatWorkUrl"].is<const char*>()) c.wechatWorkUrl = doc["wechatWorkUrl"].as<String>();
    if (doc["wechatSendImage"].is<bool>()) c.wechatSendImage = doc["wechatSendImage"].as<bool>();
    if (doc["serverChanEnabled"].is<bool>()) c.serverChanEnabled = doc["serverChanEnabled"].as<bool>();
    if (doc["serverChanKey"].is<const char*>()) c.serverChanKey = doc["serverChanKey"].as<String>();
    if (doc["pushPlusEnabled"].is<bool>()) c.pushPlusEnabled = doc["pushPlusEnabled"].as<bool>();
    if (doc["pushPlusToken"].is<const char*>()) c.pushPlusToken = doc["pushPlusToken"].as<String>();
    if (doc["customWebhookEnabled"].is<bool>()) c.customWebhookEnabled = doc["customWebhookEnabled"].as<bool>();
    if (doc["customWebhookUrl"].is<const char*>()) c.customWebhookUrl = doc["customWebhookUrl"].as<String>();

    if (doc["mqttEnabled"].is<bool>()) c.mqttEnabled = doc["mqttEnabled"].as<bool>();
    if (doc["mqttHost"].is<const char*>()) c.mqttHost = doc["mqttHost"].as<String>();
    if (doc["mqttPort"].is<uint16_t>()) c.mqttPort = doc["mqttPort"].as<uint16_t>();
    if (doc["mqttUser"].is<const char*>()) c.mqttUser = doc["mqttUser"].as<String>();
    if (doc["mqttPass"].is<const char*>() && strlen(doc["mqttPass"].as<const char*>()) > 0)
        c.mqttPass = doc["mqttPass"].as<String>();
    if (doc["mqttPrefix"].is<const char*>()) c.mqttPrefix = doc["mqttPrefix"].as<String>();

    // Optional credential rotation
    if (doc["newAuthSecret"].is<const char*>()) {
        String s = doc["newAuthSecret"].as<String>();
        if (g_config.setAuthSecret(s)) {
            g_auth.setSecret(s.c_str());
        }
    }
    if (doc["newBlePasskey"].is<uint32_t>()) {
        uint32_t pin = doc["newBlePasskey"].as<uint32_t>();
        if (g_config.setBlePasskey(pin)) {
            g_ble.updatePasskey(pin);
        }
    }

    g_config.save();
    s_server.send(200, "application/json", "{\"ok\":true}");
}

void WebPortal::handlePower() {
    if (!requireAuth()) return;
    JsonDocument doc;
    if (deserializeJson(doc, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false}");
        return;
    }
    if (doc["mode"].is<const char*>()) {
        g_power.applyPowerMode(ConfigManager::strToPowerMode(doc["mode"].as<String>()));
    }
    String action = doc["action"] | "";
    s_server.send(200, "application/json", "{\"ok\":true}");
    delay(150);
    if (action == "wifi_sleep") {
        g_power.sleepWifi(true);
    } else if (action == "deep_sleep") {
        g_power.enterDeepSleepNow(g_config.get().deepSleepIntervalSec);
    }
}

void WebPortal::handleNotifyTest() {
    if (!requireAuth()) return;
    bool withPhoto = true;
    if (s_server.hasArg("plain")) {
        JsonDocument body;
        if (!deserializeJson(body, s_server.arg("plain")) && body["withPhoto"].is<bool>()) {
            withPhoto = body["withPhoto"].as<bool>();
        }
    }
    String file;
    if (withPhoto && cbs_.onHdSnapshot) {
        file = cbs_.onHdSnapshot();
    }
    AlertEvent ev = {};
    strncpy(ev.scene, "test", sizeof(ev.scene) - 1);
    strncpy(ev.label, "Manual Test Alert", sizeof(ev.label) - 1);
    strncpy(ev.photoFile, file.c_str(), sizeof(ev.photoFile) - 1);
    ev.score = 0.99f;
    ev.hitCount = 1;
    ev.isTest = true;

    bool queued = g_alerts.enqueue(ev);
    JsonDocument resp;
    resp["ok"] = queued;
    resp["queued"] = queued;
    resp["photo"] = file;
    String out;
    serializeJson(resp, out);
    s_server.send(queued ? 200 : 503, "application/json", out);
}

void WebPortal::handleOtaUploadData() {
    HTTPUpload& up = s_server.upload();
    if (up.status == UPLOAD_FILE_START) {
        s_otaOk = false;
        s_otaErr = "";
        s_otaBytes = 0;
        String tok = extractToken();
        if (!g_auth.verifyToken(tok.c_str(), millis())) {
            s_otaErr = "unauthorized";
            return;
        }
        g_video.stopRecording();
        s_udpActive = false;
        g_audio.stopRecording();
        g_sscma.unloadModel();  // Free CPU & PSRAM during OTA flash write
        g_ble.setAdvertisingPaused(true);
        if (!Update.begin(UPDATE_SIZE_UNKNOWN, U_FLASH)) {
            s_otaErr = Update.errorString();
            g_ble.setAdvertisingPaused(false);
            Serial.printf("[OTA] Update.begin failed: %s\n", s_otaErr.c_str());
            return;
        }
        s_otaOk = true;
        Serial.printf("[OTA] Receiving firmware '%s'...\n", up.filename.c_str());
    } else if (up.status == UPLOAD_FILE_WRITE) {
        if (!s_otaOk) return;
        if (s_otaBytes == 0 && up.currentSize > 0 && up.buf[0] != 0xE9) {
            s_otaOk = false;
            s_otaErr = "invalid_esp32_bin_magic";
            Update.abort();
            return;
        }
        if (Update.write(up.buf, up.currentSize) != up.currentSize) {
            s_otaOk = false;
            s_otaErr = Update.errorString();
            Update.abort();
            return;
        }
        s_otaBytes += up.currentSize;
        g_power.touchHttpActivity();
    } else if (up.status == UPLOAD_FILE_END) {
        if (s_otaOk) {
            if (Update.end(true)) {
                Serial.printf("[OTA] Success! Written %u bytes.\n", (unsigned)s_otaBytes);
            } else {
                s_otaOk = false;
                s_otaErr = Update.errorString();
                Serial.printf("[OTA] Update.end failed: %s\n", s_otaErr.c_str());
            }
        }
    } else if (up.status == UPLOAD_FILE_ABORTED) {
        Update.abort();
        g_ble.setAdvertisingPaused(false);
        s_otaOk = false;
        s_otaErr = "aborted";
    }
}

void WebPortal::handleOtaUploadDone() {
    if (!requireAuth()) return;
    JsonDocument resp;
    resp["ok"] = s_otaOk;
    resp["bytes"] = s_otaBytes;
    resp["rebooting"] = s_otaOk;
    if (!s_otaErr.isEmpty()) resp["err"] = s_otaErr;
    String out;
    serializeJson(resp, out);
    s_server.send(s_otaOk ? 200 : 400, "application/json", out);
    if (s_otaOk) {
        s_otaRebootPending = true;
        s_otaRebootAtMs = millis() + 800;
    }
}

void WebPortal::handleCameraTune() {
    if (!requireAuth()) return;
    JsonDocument body;
    if (deserializeJson(body, s_server.arg("plain"))) {
        s_server.send(400, "application/json", "{\"ok\":false}");
        return;
    }
    auto& c = g_config.get();
    if (body["brightness"].is<int>()) {
        int b = body["brightness"].as<int>();
        if (b < -2) b = -2;
        if (b > 2) b = 2;
        c.camBrightness = static_cast<int8_t>(b);
    }
    if (body["aeLevel"].is<int>()) {
        int ae = body["aeLevel"].as<int>();
        if (ae < -2) ae = -2;
        if (ae > 2) ae = 2;
        c.camAeLevel = static_cast<int8_t>(ae);
    }
    g_camera.applyImageTuning(c.camBrightness, c.camAeLevel);
    g_config.save();

    JsonDocument resp;
    resp["ok"] = true;
    resp["brightness"] = c.camBrightness;
    resp["aeLevel"] = c.camAeLevel;
    String out;
    serializeJson(resp, out);
    s_server.send(200, "application/json", out);
}
