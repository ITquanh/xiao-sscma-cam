#include "alert_dispatcher.h"

#include <ArduinoJson.h>
#include <HTTPClient.h>
#include <PubSubClient.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <esp_heap_caps.h>
#include <mbedtls/base64.h>
#include <mbedtls/md5.h>
#include <time.h>

#include "app_pins.h"
#include "../ble/ble_service.h"
#include "../config/app_config.h"
#include "../power/power_manager.h"
#include "../storage/sd_storage.h"
#include "../web/web_portal.h"

AlertDispatcher g_alerts;

static WiFiClient s_mqttNet;
static PubSubClient s_mqtt(s_mqttNet);
static MqttCommandCallbacks s_mqttCbs;

static void alertTaskEntry(void* arg) {
    static_cast<AlertDispatcher*>(arg)->workerLoop();
}

static String formatNowTime() {
    time_t now = time(nullptr);
    if (now < 1700000000) {
        return "uptime " + String(millis() / 1000) + "s";
    }
    struct tm tmInfo;
    localtime_r(&now, &tmInfo);
    char buf[32];
    strftime(buf, sizeof(buf), "%Y-%m-%d %H:%M:%S", &tmInfo);
    return String(buf);
}

static String md5Hex(const uint8_t* data, size_t len) {
    uint8_t digest[16] = {0};
    mbedtls_md5_ret(data, len, digest);
    static const char kHex[] = "0123456789abcdef";
    String out;
    out.reserve(32);
    for (int i = 0; i < 16; ++i) {
        out += kHex[(digest[i] >> 4) & 0xF];
        out += kHex[digest[i] & 0xF];
    }
    return out;
}

static void onMqttMessage(char* topic, byte* payload, unsigned int length) {
    String body;
    body.reserve(length + 1);
    for (unsigned int i = 0; i < length; ++i) body += static_cast<char>(payload[i]);
    Serial.printf("[MQTT] RX %s: %s\n", topic, body.c_str());

    JsonDocument doc;
    if (deserializeJson(doc, body)) return;
    String cmd = doc["cmd"] | "";
    if (cmd == "snap" && s_mqttCbs.onSnap) s_mqttCbs.onSnap();
    else if (cmd == "rec" && s_mqttCbs.onRecord) s_mqttCbs.onRecord(doc["on"] | false);
    else if (cmd == "scene" && s_mqttCbs.onScene) s_mqttCbs.onScene(doc["val"] | "face");
    else if (cmd == "power" && s_mqttCbs.onPower) s_mqttCbs.onPower(doc["val"] | "B");
}

bool AlertDispatcher::begin(const MqttCommandCallbacks& cbs) {
    cbs_ = cbs;
    s_mqttCbs = cbs;
    s_mqtt.setCallback(onMqttMessage);
    s_mqtt.setBufferSize(1024);

    queue_ = xQueueCreate(8, sizeof(AlertEvent));
    if (!queue_) return false;
    xTaskCreatePinnedToCore(alertTaskEntry, "alert_task", 10240, this, 1, nullptr, 0);
    return true;
}

bool AlertDispatcher::enqueue(const AlertEvent& ev) {
    if (!queue_) return false;
    return xQueueSend(queue_, &ev, 0) == pdTRUE;
}

bool AlertDispatcher::enqueueTestAlert(const String& photoFile) {
    AlertEvent ev = {};
    strncpy(ev.scene, "test", sizeof(ev.scene) - 1);
    strncpy(ev.label, "Test Alert (XIAO-AI-Cam)", sizeof(ev.label) - 1);
    strncpy(ev.photoFile, photoFile.c_str(), sizeof(ev.photoFile) - 1);
    ev.score = 0.99f;
    ev.hitCount = 1;
    ev.isTest = true;
    return enqueue(ev);
}

bool AlertDispatcher::hasPending() const {
    if (!queue_) return busy_;
    return busy_ || (uxQueueMessagesWaiting(queue_) > 0);
}

void AlertDispatcher::workerLoop() {
    AlertEvent ev;
    while (true) {
        if (xQueueReceive(queue_, &ev, pdMS_TO_TICKS(500)) == pdTRUE) {
            busy_ = true;
            String detail;
            dispatchNow(ev, &detail);
            Serial.printf("[ALERT] Dispatched (%s/%s): %s\n", ev.scene, ev.label, detail.c_str());
            busy_ = false;
        }
    }
}

bool AlertDispatcher::dispatchNow(const AlertEvent& ev, String* detailOut) {
    const auto& cfg = g_config.get();
    String detail;

    // 1. Always push immediately over BLE (works completely offline!)
    {
        JsonDocument bdoc;
        bdoc["scene"] = ev.scene;
        bdoc["label"] = ev.label;
        bdoc["score"] = ev.score;
        bdoc["hits"] = ev.hitCount;
        bdoc["photo"] = ev.photoFile;
        if (strlen(ev.audioFile) > 0) bdoc["audio"] = ev.audioFile;
        if (strlen(ev.videoFile) > 0) bdoc["video"] = ev.videoFile;
        bdoc["ts"] = formatNowTime();
        String bstr;
        serializeJson(bdoc, bstr);
        g_ble.notifyAlertJson(bstr);
        detail += "BLE:notified; ";
    }

    bool needNetwork = cfg.wechatWorkEnabled || cfg.serverChanEnabled ||
                       cfg.pushPlusEnabled || cfg.customWebhookEnabled || cfg.mqttEnabled;
    if (!needNetwork) {
        if (detailOut) *detailOut = detail;
        return true;
    }

    // Defer heavy background TLS/HTTPS alert uploads while user is actively viewing live video
    // so mbedTLS (~40KB SRAM + upstream Wi-Fi burst) never stalls live streaming.
    if (!ev.isTest && g_web.isLiveStreaming()) {
        uint32_t waitStart = millis();
        while (g_web.isLiveStreaming() && (millis() - waitStart < 30000)) {
            delay(150);
        }
    }

    bool wifiWokenByUs = false;
    if (!g_power.isStaConnected()) {
        if (g_power.wakeWifiForAlert(12000)) {
            wifiWokenByUs = true;
        } else {
            detail += "WiFi:unavailable";
            if (detailOut) *detailOut = detail;
            return false;
        }
    }

    bool anyOk = false;
    if (cfg.wechatWorkEnabled && !cfg.wechatWorkUrl.isEmpty()) {
        String d;
        if (sendWeChatWork(ev, d)) anyOk = true;
        detail += "WeChatWork:" + d + "; ";
    }
    if (cfg.serverChanEnabled && !cfg.serverChanKey.isEmpty()) {
        String d;
        if (sendServerChan(ev, d)) anyOk = true;
        detail += "ServerChan:" + d + "; ";
    }
    if (cfg.pushPlusEnabled && !cfg.pushPlusToken.isEmpty()) {
        String d;
        if (sendPushPlus(ev, d)) anyOk = true;
        detail += "PushPlus:" + d + "; ";
    }
    if (cfg.customWebhookEnabled && !cfg.customWebhookUrl.isEmpty()) {
        String d;
        if (sendCustomWebhook(ev, d)) anyOk = true;
        detail += "Webhook:" + d + "; ";
    }
    if (cfg.mqttEnabled && !cfg.mqttHost.isEmpty()) {
        if (publishMqttAlert(ev)) {
            anyOk = true;
            detail += "MQTT:ok; ";
        } else {
            detail += "MQTT:fail; ";
        }
    }

    if (wifiWokenByUs) {
        g_power.setAlertBusy(false);
    }

    if (detailOut) *detailOut = detail;
    return anyOk;
}

bool AlertDispatcher::sendWeChatWork(const AlertEvent& ev, String& detail) {
    const auto& cfg = g_config.get();
    // Wait briefly if internal SRAM is low so in-flight HTTP/AI/video frees heap before opening mbedTLS (~40KB)
    uint32_t tHeap = millis();
    while (ESP.getFreeHeap() < 50000 && (millis() - tHeap < 4000)) {
        delay(80);
    }
    Serial.printf("[WX] Starting WeChat Work push (freeHeap=%u, freePsram=%u)...\n",
                  (unsigned)ESP.getFreeHeap(), (unsigned)ESP.getFreePsram());
    if (ESP.getFreeHeap() < 40000) {
        Serial.println("[WX] Aborted push: internal SRAM too low for TLS.");
        detail = "low_sram";
        return false;
    }

    bool ok = false;
    int code = -1;
    {
        // Scoped block so the first WiFiClientSecure frees its ~40KB internal SRAM TLS buffer
        // BEFORE sendWeChatWorkImage() opens the image upload TLS connection!
        WiFiClientSecure client;
        client.setInsecure();
        client.setTimeout(12);

        HTTPClient http;
        if (!http.begin(client, cfg.wechatWorkUrl)) {
            detail = "begin_fail";
            return false;
        }
        http.setTimeout(12000);
        http.addHeader("Content-Type", "application/json");

        String md;
        md += ev.isTest ? "## ✅ XIAO-AI-Cam 实机微信告警测试\n" : "## 🚨 XIAO-AI-Cam 智能视觉告警\n";
        md += "> **识别物体**：<font color=\"warning\">" + String(ev.label) + "</font> (" + String((int)(ev.score * 100)) + "%)\n";
        md += "> **标签/场景**：`" + String(ev.scene) + "` · 命中数量：" + String(ev.hitCount) + "\n";
        md += "> **时间**：" + formatNowTime() + "\n";
        if (strlen(ev.photoFile) > 0) {
            md += "> **高清抓拍**：`" + String(ev.photoFile) + "`\n";
        }
        if (strlen(ev.audioFile) > 0) {
            md += "> **联动录音**：`" + String(ev.audioFile) + "` (" + String(cfg.alertAudioSec) + "秒)\n";
        }
        if (strlen(ev.videoFile) > 0) {
            md += "> **联动视频**：`" + String(ev.videoFile) + "` (" + String(cfg.alertVideoSec) + "秒)\n";
        }
        String ip = g_power.currentIp();
        if (!ip.isEmpty()) {
            md += "> **局域网相册**：`http://" + ip + "/`\n";
        }

        JsonDocument doc;
        doc["msgtype"] = "markdown";
        doc["markdown"]["content"] = md;
        String body;
        serializeJson(doc, body);

        code = http.POST(body);
        String resp = http.getString();
        http.end();
        client.stop();
        Serial.printf("[WX] Markdown POST code=%d resp=%s\n", code, resp.c_str());
        ok = (code >= 200 && code < 300);
    }
    detail = "md=" + String(code);

    // Send HD JPEG photo directly to WeChat Work group!
    if (ok && cfg.wechatSendImage && strlen(ev.photoFile) > 0) {
        delay(250);  // Allow lwIP/mbedTLS to fully reclaim previous TLS internal SRAM buffer
        String imgDetail;
        String fullPath = String("/photos/") + ev.photoFile;
        sendWeChatWorkImage(cfg.wechatWorkUrl, fullPath, imgDetail);
        detail += ",img=" + imgDetail;
    }
    return ok;
}

bool AlertDispatcher::sendWeChatWorkImage(const String& url, const String& photoFullPath, String& detail) {
    size_t jpgLen = 0;
    uint8_t* jpg = g_sd.readFileToPsram(photoFullPath, &jpgLen, 1500 * 1024);
    if (!jpg || jpgLen == 0) {
        detail = "read_fail";
        return false;
    }

    String md5 = md5Hex(jpg, jpgLen);

    size_t b64Need = ((jpgLen + 2) / 3) * 4 + 4;
    size_t jsonCap = b64Need + 160;
    uint8_t* jsonBuf = static_cast<uint8_t*>(heap_caps_malloc(jsonCap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (!jsonBuf) {
        heap_caps_free(jpg);
        detail = "oom";
        return false;
    }

    const char* prefix = "{\"msgtype\":\"image\",\"image\":{\"base64\":\"";
    size_t pLen = strlen(prefix);
    memcpy(jsonBuf, prefix, pLen);

    size_t b64OutLen = 0;
    int rc = mbedtls_base64_encode(jsonBuf + pLen, b64Need, &b64OutLen, jpg, jpgLen);
    heap_caps_free(jpg);
    if (rc != 0) {
        heap_caps_free(jsonBuf);
        detail = "b64_fail";
        return false;
    }

    String suffix = "\",\"md5\":\"" + md5 + "\"}}";
    memcpy(jsonBuf + pLen + b64OutLen, suffix.c_str(), suffix.length());
    size_t totalLen = pLen + b64OutLen + suffix.length();

    // Send HTTPS POST in 4KB chunks directly over WiFiClientSecure so >16KB base64 JPEGs
    // never fail with HTTPClient HTTPC_ERROR_SEND_PAYLOAD_FAILED (code=-3) at mbedTLS record boundary!
    String host = "qyapi.weixin.qq.com";
    String path = "/";
    int schemeEnd = url.indexOf("://");
    int hostStart = (schemeEnd >= 0) ? (schemeEnd + 3) : 0;
    int pathStart = url.indexOf('/', hostStart);
    if (pathStart > hostStart) {
        host = url.substring(hostStart, pathStart);
        path = url.substring(pathStart);
    } else if (hostStart < (int)url.length()) {
        host = url.substring(hostStart);
    }

    // Guard internal SRAM before opening second TLS connection for HD image upload
    uint32_t tImgHeap = millis();
    while (ESP.getFreeHeap() < 46000 && (millis() - tImgHeap < 3000)) {
        delay(80);
    }
    if (ESP.getFreeHeap() < 40000) {
        Serial.printf("[WX] Skip image push: internal SRAM low (%u B)\n", (unsigned)ESP.getFreeHeap());
        heap_caps_free(jsonBuf);
        detail = "low_sram";
        return false;
    }

    WiFiClientSecure client;
    client.setInsecure();
    client.setTimeout(15);
    bool ok = false;
    int code = -1;
    String resp;

    if (client.connect(host.c_str(), 443)) {
        client.setNoDelay(true);
        String hdr = "POST " + path + " HTTP/1.1\r\n"
                     "Host: " + host + "\r\n"
                     "Content-Type: application/json\r\n"
                     "Content-Length: " + String(totalLen) + "\r\n"
                     "Connection: close\r\n\r\n";
        client.print(hdr);

        size_t sent = 0;
        bool writeOk = true;
        uint32_t tStart = millis();
        while (sent < totalLen && client.connected() && (millis() - tStart < 15000)) {
            size_t chunk = totalLen - sent;
            if (chunk > 4096) chunk = 4096;
            size_t w = client.write(jsonBuf + sent, chunk);
            if (w == 0) {
                delay(10);
                continue;
            }
            sent += w;
            delay(2);
        }
        writeOk = (sent == totalLen);

        if (writeOk) {
            uint32_t tWait = millis();
            while (client.connected() && !client.available() && (millis() - tWait < 10000)) {
                delay(10);
            }
            String statusLine = client.readStringUntil('\n');
            statusLine.trim();
            int sp1 = statusLine.indexOf(' ');
            if (sp1 > 0) {
                code = statusLine.substring(sp1 + 1).toInt();
            }
            // Skip response headers
            while (client.connected() || client.available()) {
                String line = client.readStringUntil('\n');
                if (line == "\r" || line.isEmpty()) break;
            }
            while (client.available()) {
                resp += static_cast<char>(client.read());
                if (resp.length() > 256) break;
            }
            resp.trim();
            ok = (code >= 200 && code < 300) && (resp.indexOf("\"errcode\":0") >= 0 || resp.isEmpty());
        } else {
            code = -3;
        }
        client.stop();
        Serial.printf("[WX] Image POST (%u B, sent=%u) code=%d resp=%s\n",
                      (unsigned)totalLen, (unsigned)sent, code, resp.c_str());
        detail = String(code);
    } else {
        Serial.println("[WX] Image TLS connect failed.");
        detail = "connect_fail";
    }

    heap_caps_free(jsonBuf);
    return ok;
}

bool AlertDispatcher::sendServerChan(const AlertEvent& ev, String& detail) {
    const auto& cfg = g_config.get();
    WiFiClientSecure client;
    client.setInsecure();
    HTTPClient http;
    String url = "https://sctapi.ftqq.com/" + cfg.serverChanKey + ".send";
    if (!http.begin(client, url)) {
        detail = "begin_fail";
        return false;
    }
    http.setTimeout(10000);
    http.addHeader("Content-Type", "application/json");

    JsonDocument doc;
    doc["title"] = String("XIAO-AI 告警: ") + ev.label;
    doc["desp"] = "场景: " + String(ev.scene) + "\n置信度: " + String((int)(ev.score * 100)) +
                  "%\n文件: " + String(ev.photoFile) + "\n时间: " + formatNowTime();
    String body;
    serializeJson(doc, body);
    int code = http.POST(body);
    http.end();
    detail = String(code);
    return (code >= 200 && code < 300);
}

bool AlertDispatcher::sendPushPlus(const AlertEvent& ev, String& detail) {
    const auto& cfg = g_config.get();
    WiFiClientSecure client;
    client.setInsecure();
    HTTPClient http;
    if (!http.begin(client, "https://www.pushplus.plus/send")) {
        detail = "begin_fail";
        return false;
    }
    http.setTimeout(10000);
    http.addHeader("Content-Type", "application/json");

    JsonDocument doc;
    doc["token"] = cfg.pushPlusToken;
    doc["title"] = String("XIAO-AI 告警: ") + ev.label;
    doc["content"] = "<b>场景:</b> " + String(ev.scene) + "<br><b>目标:</b> " + String(ev.label) +
                     " (" + String((int)(ev.score * 100)) + "%)<br><b>照片:</b> " + String(ev.photoFile) +
                     "<br><b>时间:</b> " + formatNowTime();
    doc["template"] = "html";
    String body;
    serializeJson(doc, body);
    int code = http.POST(body);
    http.end();
    detail = String(code);
    return (code >= 200 && code < 300);
}

bool AlertDispatcher::sendCustomWebhook(const AlertEvent& ev, String& detail) {
    const auto& cfg = g_config.get();
    WiFiClientSecure secClient;
    WiFiClient plainClient;
    HTTPClient http;
    bool started = false;
    if (cfg.customWebhookUrl.startsWith("https://")) {
        secClient.setInsecure();
        started = http.begin(secClient, cfg.customWebhookUrl);
    } else {
        started = http.begin(plainClient, cfg.customWebhookUrl);
    }
    if (!started) {
        detail = "begin_fail";
        return false;
    }
    http.setTimeout(10000);
    http.addHeader("Content-Type", "application/json");

    JsonDocument doc;
    doc["device"] = cfg.bleName;
    doc["scene"] = ev.scene;
    doc["label"] = ev.label;
    doc["score"] = ev.score;
    doc["hits"] = ev.hitCount;
    doc["photo"] = ev.photoFile;
    doc["ip"] = g_power.currentIp();
    doc["time"] = formatNowTime();
    String body;
    serializeJson(doc, body);
    int code = http.POST(body);
    http.end();
    detail = String(code);
    return (code >= 200 && code < 300);
}

void AlertDispatcher::ensureMqttConnected() {
    const auto& cfg = g_config.get();
    if (!cfg.mqttEnabled || cfg.mqttHost.isEmpty() || !g_power.isStaConnected()) return;
    if (s_mqtt.connected()) return;
    if (millis() - lastMqttRetryMs_ < 10000) return;
    lastMqttRetryMs_ = millis();

    s_mqtt.setServer(cfg.mqttHost.c_str(), cfg.mqttPort);
    String cid = cfg.bleName + "-" + String((uint32_t)ESP.getEfuseMac(), HEX);
    bool ok = cfg.mqttUser.isEmpty()
                  ? s_mqtt.connect(cid.c_str())
                  : s_mqtt.connect(cid.c_str(), cfg.mqttUser.c_str(), cfg.mqttPass.c_str());
    if (ok) {
        String cmdTopic = cfg.mqttPrefix + "/cmd";
        s_mqtt.subscribe(cmdTopic.c_str());
        Serial.printf("[MQTT] Connected to %s:%u, subscribed %s\n",
                      cfg.mqttHost.c_str(), cfg.mqttPort, cmdTopic.c_str());
    }
}

bool AlertDispatcher::publishMqttAlert(const AlertEvent& ev) {
    ensureMqttConnected();
    if (!s_mqtt.connected()) return false;
    const auto& cfg = g_config.get();
    JsonDocument doc;
    doc["scene"] = ev.scene;
    doc["label"] = ev.label;
    doc["score"] = ev.score;
    doc["hits"] = ev.hitCount;
    doc["photo"] = ev.photoFile;
    doc["ip"] = g_power.currentIp();
    doc["time"] = formatNowTime();
    String out;
    serializeJson(doc, out);
    String topic = cfg.mqttPrefix + "/event";
    return s_mqtt.publish(topic.c_str(), out.c_str());
}

void AlertDispatcher::mqttLoop() {
    const auto& cfg = g_config.get();
    if (!cfg.mqttEnabled || !g_power.isStaConnected()) return;
    ensureMqttConnected();
    if (s_mqtt.connected()) {
        s_mqtt.loop();
        if (millis() - lastMqttHeartbeatMs_ > 60000) {
            lastMqttHeartbeatMs_ = millis();
            auto sd = g_sd.getStats();
            JsonDocument doc;
            doc["online"] = true;
            doc["ip"] = g_power.currentIp();
            doc["rssi"] = g_power.rssi();
            doc["scene"] = ConfigManager::sceneToStr(cfg.aiScene);
            doc["power"] = ConfigManager::powerModeToStr(cfg.powerMode);
            doc["sdFreeMb"] = sd.freeMb;
            String out;
            serializeJson(doc, out);
            s_mqtt.publish((cfg.mqttPrefix + "/status").c_str(), out.c_str(), true);
        }
    }
}
