#include "camera_service.h"

#include <esp_heap_caps.h>
#include <img_converters.h>

#include "app_pins.h"
#include "../config/app_config.h"
#include "../video/avi_recorder.h"

CameraService g_camera;

static framesize_t resolveHdFrameSize(uint8_t setting) {
    switch (setting) {
        case 0: return FRAMESIZE_VGA;    // 640x480
        case 2: return FRAMESIZE_UXGA;   // 1600x1200
        case 1:
        default: return FRAMESIZE_SVGA;  // 800x600
    }
}

static void applyLowLightIsp(sensor_t* s) {
    if (!s) return;
    Serial.printf("[CAM] Sensor PID=0x%04x, applying low-light + denoise ISP tuning...\n", s->id.PID);

    // Auto White Balance (eliminates indoor green tint)
    s->set_whitebal(s, 1);
    s->set_awb_gain(s, 1);
    s->set_wb_mode(s, 0);  // Auto

    // Auto Exposure + DSP Night Mode (AEC2) + configurable EV lift
    s->set_exposure_ctrl(s, 1);
    s->set_aec2(s, 1);
    int8_t ae = g_config.get().camAeLevel;
    if (ae < -2) ae = -2;
    if (ae > 2) ae = 2;
    s->set_ae_level(s, ae);

    // Auto Gain capped at 16x (keeps 15+ FPS in indoor night lighting without slow-shutter blur)
    s->set_gain_ctrl(s, 1);
    s->set_gainceiling(s, GAINCEILING_16X);

    // Hardware defect-pixel cancellation (BPC/WPC), gamma lift, and lens shading correction
    s->set_bpc(s, 1);
    s->set_wpc(s, 1);
    s->set_raw_gma(s, 1);
    s->set_lenc(s, 1);
    s->set_dcw(s, 1);

    // Configurable brightness lift & clean shadow tone without over-sharpening noise
    int8_t bri = g_config.get().camBrightness;
    if (bri < -2) bri = -2;
    if (bri > 2) bri = 2;
    s->set_brightness(s, bri);
    s->set_contrast(s, 0);
    s->set_saturation(s, 0);
    if (s->id.PID == OV3660_PID) {
        s->set_denoise(s, 4);  // OV3660 hardware 2D denoiser
        s->set_sharpness(s, 0);
    }
    s->set_quality(s, 8);
}

bool CameraService::begin() {
    if (!mutex_) {
        mutex_ = xSemaphoreCreateMutex();
    }
    xSemaphoreTake(mutex_, portMAX_DELAY);
    if (initialized_) {
        xSemaphoreGive(mutex_);
        return true;
    }

    if (!rgbPsramBuf_) {
        rgbPsramBuf_ = static_cast<uint8_t*>(heap_caps_malloc(kRgbBufBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    }

    // Initialize ONCE in persistent PIXFORMAT_JPEG with max frame size UXGA buffer allocated in PSRAM.
    // Subsequent resolution changes use sensor->set_framesize() cleanly with ZERO esp_camera_deinit()!
    camera_config_t config = {};
    config.ledc_channel = LEDC_CHANNEL_0;
    config.ledc_timer = LEDC_TIMER_0;
    config.pin_d0 = PIN_CAM_Y2;
    config.pin_d1 = PIN_CAM_Y3;
    config.pin_d2 = PIN_CAM_Y4;
    config.pin_d3 = PIN_CAM_Y5;
    config.pin_d4 = PIN_CAM_Y6;
    config.pin_d5 = PIN_CAM_Y7;
    config.pin_d6 = PIN_CAM_Y8;
    config.pin_d7 = PIN_CAM_Y9;
    config.pin_xclk = PIN_CAM_XCLK;
    config.pin_pclk = PIN_CAM_PCLK;
    config.pin_vsync = PIN_CAM_VSYNC;
    config.pin_href = PIN_CAM_HREF;
    config.pin_sccb_sda = PIN_CAM_SIOD;
    config.pin_sccb_scl = PIN_CAM_SIOC;
    config.pin_pwdn = PIN_CAM_PWDN;
    config.pin_reset = PIN_CAM_RESET;
    config.xclk_freq_hz = 20000000;  // 20MHz XCLK: fast sensor readout (10-15 FPS live video) with ISP low-light tuning
    config.pixel_format = PIXFORMAT_JPEG;
    config.frame_size = FRAMESIZE_SVGA;  // 800x600 buffer in PSRAM
    config.jpeg_quality = 10;
    config.fb_count = 1;  // Mandatory on ESP32-S3 for deadlock-free dynamic set_framesize() switching!
    config.fb_location = CAMERA_FB_IN_PSRAM;
    config.grab_mode = CAMERA_GRAB_LATEST;

    esp_err_t err = esp_camera_init(&config);
    if (err != ESP_OK) {
        Serial.printf("[CAM] Init failed: 0x%x\n", err);
        xSemaphoreGive(mutex_);
        return false;
    }

    sensor_t* s = esp_camera_sensor_get();
    if (s) {
        s->set_vflip(s, g_config.get().camVflip ? 1 : 0);
        s->set_hmirror(s, g_config.get().camHmirror ? 1 : 0);
        applyLowLightIsp(s);
        s->set_framesize(s, FRAMESIZE_VGA);
        currentSize_ = FRAMESIZE_VGA;
        currentQuality_ = 8;
        // Let AEC/AWB converge on initial boot frames
        for (int i = 0; i < 3; ++i) {
            camera_fb_t* warm = esp_camera_fb_get();
            if (warm) esp_camera_fb_return(warm);
            delay(50);
        }
    }

    initialized_ = true;
    Serial.println("[CAM] Persistent JPEG camera initialized cleanly.");
    xSemaphoreGive(mutex_);
    return true;
}

void CameraService::end() {
    // Intentionally keep persistent GDMA channel initialized to avoid ESP32-S3 gdma_disconnect issues
}

void CameraService::applyOrientation(bool vflip, bool hmirror) {
    if (!mutex_ || !initialized_) return;
    xSemaphoreTake(mutex_, portMAX_DELAY);
    sensor_t* s = esp_camera_sensor_get();
    if (s) {
        s->set_vflip(s, vflip ? 1 : 0);
        s->set_hmirror(s, hmirror ? 1 : 0);
    }
    xSemaphoreGive(mutex_);
}

void CameraService::applyImageTuning(int8_t brightness, int8_t aeLevel) {
    if (brightness < -2) brightness = -2;
    if (brightness > 2) brightness = 2;
    if (aeLevel < -2) aeLevel = -2;
    if (aeLevel > 2) aeLevel = 2;
    if (!mutex_ || !initialized_) return;
    xSemaphoreTake(mutex_, portMAX_DELAY);
    sensor_t* s = esp_camera_sensor_get();
    if (s) {
        s->set_brightness(s, brightness);
        s->set_ae_level(s, aeLevel);
        // Drop 1 frame so next preview reflects updated ISP settings cleanly
        camera_fb_t* drop = esp_camera_fb_get();
        if (drop) esp_camera_fb_return(drop);
    }
    xSemaphoreGive(mutex_);
    Serial.printf("[CAM] Applied live tuning: brightness=%d, aeLevel=%d\n", (int)brightness, (int)aeLevel);
}

bool CameraService::grabAiRgb565(AiRgbFrame& out) {
    out = {};
    if (!initialized_ || !rgbPsramBuf_ || !mutex_) return false;
    if (xSemaphoreTake(mutex_, pdMS_TO_TICKS(1500)) != pdTRUE) return false;

    sensor_t* s = esp_camera_sensor_get();
    if (s && currentSize_ != FRAMESIZE_240X240) {
        s->set_framesize(s, FRAMESIZE_240X240);
        currentSize_ = FRAMESIZE_240X240;
        camera_fb_t* drop = esp_camera_fb_get();
        if (drop) esp_camera_fb_return(drop);
    }

    camera_fb_t* fb = esp_camera_fb_get();
    if (!fb || fb->len == 0) {
        if (fb) esp_camera_fb_return(fb);
        xSemaphoreGive(mutex_);
        return false;
    }

    bool ok = jpg2rgb565(fb->buf, fb->len, rgbPsramBuf_, JPG_SCALE_NONE);
    uint16_t w = fb->width;
    uint16_t h = fb->height;
    esp_camera_fb_return(fb);

    if (!ok) {
        xSemaphoreGive(mutex_);
        return false;
    }

    out.data = rgbPsramBuf_;
    out.width = w;
    out.height = h;
    out.size = static_cast<size_t>(w) * h * 2;
    // Release camera mutex IMMEDIATELY after RGB565 decode (~15ms)!
    // rgbPsramBuf_ is exclusively used by ai_task, so holding mutex_ during 7.8s COCO inference
    // would unnecessarily starve live video / preview / snapshot!
    xSemaphoreGive(mutex_);
    return true;
}

void CameraService::releaseAiRgb565() {
    // Mutex already released in grabAiRgb565() for non-blocking live video during AI inference
}

bool CameraService::captureHighResJpeg(std::vector<uint8_t>& outJpeg, bool restoreAiSize) {
    outJpeg.clear();
    if (!initialized_ || !mutex_) return false;
    if (xSemaphoreTake(mutex_, pdMS_TO_TICKS(3000)) != pdTRUE) return false;

    const auto& cfg = g_config.get();
    framesize_t want = resolveHdFrameSize(cfg.hdFrameSize);
    if (want > FRAMESIZE_SVGA) want = FRAMESIZE_SVGA;  // bounded by PSRAM init buffer

    sensor_t* s = esp_camera_sensor_get();
    if (s) {
        int hdQ = cfg.jpegQuality > 0 ? cfg.jpegQuality : 8;
        if (currentQuality_ != hdQ) {
            s->set_quality(s, hdQ);
            currentQuality_ = hdQ;
        }
        if (currentSize_ != want) {
            s->set_framesize(s, want);
            currentSize_ = want;
            // Drop 2 warm-up frames so AEC/AWB converges cleanly after resolution switch
            for (int i = 0; i < 2; ++i) {
                camera_fb_t* warm = esp_camera_fb_get();
                if (warm) esp_camera_fb_return(warm);
                delay(60);
            }
        }
    }

    camera_fb_t* fb = esp_camera_fb_get();
    bool ok = false;
    if (fb && fb->format == PIXFORMAT_JPEG && fb->len > 0) {
        outJpeg.assign(fb->buf, fb->buf + fb->len);
        ok = true;
    }
    if (fb) esp_camera_fb_return(fb);

    if (restoreAiSize && s && currentSize_ != FRAMESIZE_240X240) {
        s->set_framesize(s, FRAMESIZE_240X240);
        currentSize_ = FRAMESIZE_240X240;
    }

    xSemaphoreGive(mutex_);
    return ok && !outJpeg.empty();
}

bool CameraService::capturePreviewJpeg(std::vector<uint8_t>& outJpeg) {
    outJpeg.clear();
    if (!initialized_ || !mutex_) return false;
    if (xSemaphoreTake(mutex_, pdMS_TO_TICKS(2500)) != pdTRUE) return false;

    sensor_t* s = esp_camera_sensor_get();
    if (s && currentSize_ != FRAMESIZE_VGA) {
        s->set_framesize(s, FRAMESIZE_VGA);
        currentSize_ = FRAMESIZE_VGA;
        // Warm up 2 frames once when entering VGA preview/live-video mode
        for (int i = 0; i < 2; ++i) {
            camera_fb_t* warm = esp_camera_fb_get();
            if (warm) esp_camera_fb_return(warm);
            delay(60);
        }
    }

    camera_fb_t* fb = esp_camera_fb_get();
    bool ok = false;
    if (fb && fb->format == PIXFORMAT_JPEG && fb->len > 0) {
        outJpeg.assign(fb->buf, fb->buf + fb->len);
        ok = true;
    }
    if (fb) esp_camera_fb_return(fb);
    // Keep VGA active during continuous Live Video so AEC/AWB never resets between frames!
    xSemaphoreGive(mutex_);
    return ok && !outJpeg.empty();
}

void CameraService::setLiveQualityBias(int8_t bias) {
    if (bias < -4) bias = -4;
    if (bias > 12) bias = 12;
    liveQualityBias_ = bias;
}

bool CameraService::withLiveJpegFrame(const std::function<bool(const uint8_t* data, size_t len)>& fn) {
    if (!initialized_ || !mutex_ || !fn) return false;
    if (xSemaphoreTake(mutex_, pdMS_TO_TICKS(350)) != pdTRUE) return false;

    sensor_t* s = esp_camera_sensor_get();
    if (s) {
        int wantQ = 18;
        if (!g_video.isRecording()) {
            uint8_t mode = g_config.get().liveStreamMode;
            framesize_t wantSz = (mode == 2) ? FRAMESIZE_VGA : ((mode == 1) ? FRAMESIZE_HVGA : FRAMESIZE_QVGA);
            // Compact JPEG quality keeps QVGA 3-5KB, HVGA 6-10KB, VGA 10-16KB for fast Wi-Fi TX
            wantQ = (mode == 2) ? 16 : ((mode == 1) ? 19 : 21);
            wantQ += static_cast<int>(liveQualityBias_);
            if (wantQ < 12) wantQ = 12;
            if (wantQ > 32) wantQ = 32;
            if (currentSize_ != wantSz) {
                s->set_framesize(s, wantSz);
                currentSize_ = wantSz;
                for (int i = 0; i < 2; ++i) {
                    camera_fb_t* warm = esp_camera_fb_get();
                    if (warm) esp_camera_fb_return(warm);
                    delay(10);
                }
            }
        } else {
            // While AVI is recording in VGA, keep VGA without ping-ponging
            wantQ = 18;
        }
        // Only write I2C quality register when changed (writing every frame stalls sensor VSYNC!)
        if (currentQuality_ != wantQ) {
            s->set_quality(s, wantQ);
            currentQuality_ = wantQ;
        }
    }

    camera_fb_t* fb = esp_camera_fb_get();
    bool ok = false;
    if (fb && fb->format == PIXFORMAT_JPEG && fb->len > 0) {
        ok = fn(fb->buf, fb->len);
    }
    if (fb) esp_camera_fb_return(fb);
    xSemaphoreGive(mutex_);
    return ok;
}
