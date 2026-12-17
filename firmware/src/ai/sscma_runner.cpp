#include "sscma_runner.h"

#include <cstring>
#include <esp_heap_caps.h>

// Direct access to SSCMA-Micro Core bundled inside Seeed_Arduino_SSCMACore
#include <SSCMA_Micro_Core.h>
#include <components/sscma-micro/sscma/core/ma_core.h>

#include "../storage/sd_storage.h"

SscmaRunner g_sscma;

extern "C" {
extern uint8_t* _ma_static_tensor_arena;
}

static ma::EngineTFLite* s_engine = nullptr;
static ma::Model* s_model = nullptr;

static const char* maModelTypeToStr(ma_model_type_t t) {
    switch (t) {
        case MA_MODEL_TYPE_FOMO:       return "FOMO";
        case MA_MODEL_TYPE_PFLD:       return "PFLD";
        case MA_MODEL_TYPE_YOLOV5:     return "Swift-YOLO/v5";
        case MA_MODEL_TYPE_YOLOV8:     return "YOLOv8";
        case MA_MODEL_TYPE_IMCLS:      return "Classifier";
        case MA_MODEL_TYPE_NVIDIA_DET: return "NVIDIA-Det";
        case MA_MODEL_TYPE_YOLO_WORLD: return "YOLO-World";
        case MA_MODEL_TYPE_YOLOV8_POSE:return "YOLOv8-Pose";
        default:                       return "Unknown";
    }
}

bool SscmaRunner::begin() {
    if (!mutex_) {
        mutex_ = xSemaphoreCreateMutex();
    }
    xSemaphoreTake(mutex_, portMAX_DELAY);

    if (_ma_static_tensor_arena == nullptr) {
        _ma_static_tensor_arena = static_cast<uint8_t*>(
            heap_caps_aligned_alloc(16, MA_ENGINE_TFLITE_TENSOE_ARENA_SIZE,
                                    MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
        if (_ma_static_tensor_arena == nullptr) {
            lastError_ = "Failed to allocate 2MB Tensor Arena in PSRAM";
            Serial.printf("[AI] %s\n", lastError_.c_str());
            xSemaphoreGive(mutex_);
            return false;
        }
        Serial.printf("[AI] Allocated %u KB Tensor Arena in PSRAM.\n",
                      (unsigned)(MA_ENGINE_TFLITE_TENSOE_ARENA_SIZE / 1024));
    }

    if (s_engine == nullptr) {
        s_engine = new ma::EngineTFLite();
        if (s_engine->init() != MA_OK) {
            lastError_ = "SSCMA EngineTFLite init failed";
            Serial.printf("[AI] %s\n", lastError_.c_str());
            delete s_engine;
            s_engine = nullptr;
            xSemaphoreGive(mutex_);
            return false;
        }
    }

    engineReady_ = true;
    xSemaphoreGive(mutex_);
    Serial.println("[AI] SSCMA-Micro Engine ready.");
    return true;
}

void SscmaRunner::unloadModel() {
    if (!mutex_) return;
    xSemaphoreTake(mutex_, portMAX_DELAY);
    if (s_model != nullptr) {
        delete s_model;
        s_model = nullptr;
    }
    if (modelBuf_ != nullptr) {
        heap_caps_free(modelBuf_);
        modelBuf_ = nullptr;
        modelSize_ = 0;
    }
    modelLoaded_ = false;
    loadedPath_ = "";
    modelTypeName_ = "NONE";
    xSemaphoreGive(mutex_);
}

bool SscmaRunner::loadModelFromSd(const String& sdPath) {
    if (!engineReady_) {
        if (!begin()) return false;
    }

    xSemaphoreTake(mutex_, portMAX_DELAY);

    if (modelLoaded_ && loadedPath_ == sdPath) {
        xSemaphoreGive(mutex_);
        return true;
    }

    // Release previous model wrapper, but keep oldModelBuf alive until s_engine->load() finishes
    // (~MicroInterpreter() inside s_engine->load() still references the previous FlatBuffer!)
    if (s_model != nullptr) {
        delete s_model;
        s_model = nullptr;
    }
    uint8_t* oldModelBuf = modelBuf_;
    modelBuf_ = nullptr;
    modelSize_ = 0;
    modelLoaded_ = false;
    loadedPath_ = "";
    modelTypeName_ = "NONE";

    size_t sz = 0;
    uint8_t* buf = g_sd.readFileToPsram(sdPath, &sz, 3 * 1024 * 1024);
    if (!buf || sz < 16) {
        lastError_ = "Model file missing or unreadable: " + sdPath;
        Serial.printf("[AI] %s\n", lastError_.c_str());
        if (buf) heap_caps_free(buf);
        modelBuf_ = oldModelBuf;
        xSemaphoreGive(mutex_);
        return false;
    }

    // Validate TFLite FlatBuffer magic 'TFL3' at offset 4
    if (memcmp(buf + 4, "TFL3", 4) != 0) {
        lastError_ = "Invalid .tflite file (missing TFL3 magic): " + sdPath;
        Serial.printf("[AI] %s\n", lastError_.c_str());
        heap_caps_free(buf);
        modelBuf_ = oldModelBuf;
        xSemaphoreGive(mutex_);
        return false;
    }

    ma_err_t ret = s_engine->load(buf, sz);
    if (oldModelBuf != nullptr) {
        heap_caps_free(oldModelBuf);
        oldModelBuf = nullptr;
    }
    if (ret != MA_OK) {
        lastError_ = "Engine load failed (" + String((int)ret) + ") for " + sdPath;
        Serial.printf("[AI] %s\n", lastError_.c_str());
        heap_caps_free(buf);
        xSemaphoreGive(mutex_);
        return false;
    }

    s_model = ma::ModelFactory::create(s_engine, 0);
    if (s_model == nullptr) {
        lastError_ = "ModelFactory::create failed for " + sdPath;
        Serial.printf("[AI] %s\n", lastError_.c_str());
        heap_caps_free(buf);
        xSemaphoreGive(mutex_);
        return false;
    }

    s_model->setConfig(MA_MODEL_CFG_OPT_THRESHOLD, g_config.get().scoreThreshold);
    s_model->setConfig(MA_MODEL_CFG_OPT_NMS, g_config.get().nmsThreshold);

    modelBuf_ = buf;
    modelSize_ = sz;
    modelLoaded_ = true;
    loadedPath_ = sdPath;
    modelTypeName_ = maModelTypeToStr(s_model->getType());
    lastError_ = "";

    Serial.printf("[AI] Loaded %s (%u KB) -> Algorithm=%s\n",
                  sdPath.c_str(), (unsigned)(sz / 1024), modelTypeName_.c_str());
    xSemaphoreGive(mutex_);
    return true;
}

bool SscmaRunner::runOnRgb565(const uint8_t* data, size_t size, uint16_t width, uint16_t height, InferenceSummary& out) {
    out = {};
    if (!data || size == 0 || width == 0 || height == 0) return false;
    if (!mutex_) return false;
    if (xSemaphoreTake(mutex_, pdMS_TO_TICKS(1500)) != pdTRUE) return false;

    if (!modelLoaded_ || s_model == nullptr) {
        out.modelLoaded = false;
        out.lastError = lastError_;
        xSemaphoreGive(mutex_);
        return false;
    }

    ma_img_t img = {};
    img.width = width;
    img.height = height;
    img.size = size;
    img.data = const_cast<uint8_t*>(data);
    img.rotate = MA_PIXEL_ROTATE_0;
    img.timestamp = millis();
    img.format = MA_PIXEL_FORMAT_RGB565;

    s_model->setConfig(MA_MODEL_CFG_OPT_THRESHOLD, g_config.get().scoreThreshold);
    s_model->setConfig(MA_MODEL_CFG_OPT_NMS, g_config.get().nmsThreshold);

    ma_err_t ret = MA_OK;
    switch (s_model->getType()) {
        case MA_MODEL_TYPE_IMCLS: {
            auto* cls = static_cast<ma::model::Classifier*>(s_model);
            ret = cls->run(&img);
            if (ret == MA_OK) {
                for (const auto& r : cls->getResults()) {
                    out.items.push_back({r.target, r.score, 0.f, 0.f, 1.f, 1.f});
                }
            }
            break;
        }
        case MA_MODEL_TYPE_FOMO:
        case MA_MODEL_TYPE_YOLOV5:
        case MA_MODEL_TYPE_YOLOV8:
        case MA_MODEL_TYPE_NVIDIA_DET:
        case MA_MODEL_TYPE_YOLO_WORLD: {
            auto* det = static_cast<ma::model::Detector*>(s_model);
            ret = det->run(&img);
            if (ret == MA_OK) {
                for (const auto& r : det->getResults()) {
                    out.items.push_back({r.target, r.score, r.x, r.y, r.w, r.h});
                }
            }
            break;
        }
        case MA_MODEL_TYPE_YOLOV8_POSE: {
            auto* pose = static_cast<ma::model::PoseDetector*>(s_model);
            ret = pose->run(&img);
            if (ret == MA_OK) {
                for (const auto& r : pose->getResults()) {
                    out.items.push_back({r.box.target, r.box.score, r.box.x, r.box.y, r.box.w, r.box.h});
                }
            }
            break;
        }
        default:
            ret = MA_ENOTSUP;
            break;
    }

    if (ret == MA_OK) {
        auto perf = s_model->getPerf();
        out.modelLoaded = true;
        out.loadedModelPath = loadedPath_;
        out.modelTypeName = modelTypeName_;
        out.preprocessMs = perf.preprocess;
        out.inferenceMs = perf.inference;
        out.postprocessMs = perf.postprocess;
        lastSummary_ = out;
    } else {
        out.lastError = "Inference error: " + String((int)ret);
        lastError_ = out.lastError;
    }

    xSemaphoreGive(mutex_);
    return (ret == MA_OK);
}

InferenceSummary SscmaRunner::getLastSummary() {
    InferenceSummary copy;
    if (mutex_ && xSemaphoreTake(mutex_, pdMS_TO_TICKS(200)) == pdTRUE) {
        copy = lastSummary_;
        copy.modelLoaded = modelLoaded_;
        copy.loadedModelPath = loadedPath_;
        copy.modelTypeName = modelTypeName_;
        copy.lastError = lastError_;
        xSemaphoreGive(mutex_);
    }
    return copy;
}
