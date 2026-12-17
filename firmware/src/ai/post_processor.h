#pragma once

#include <stdint.h>
#include <stddef.h>
#include <string>
#include <vector>

struct DetectionItem {
    int target = 0;
    float score = 0.0f;
    float x = 0.0f;
    float y = 0.0f;
    float w = 0.0f;
    float h = 0.0f;
};

struct AlertDecision {
    bool triggered = false;
    bool suppressedByPresence = false;
    std::string sceneTag;     // "face" or "gesture"
    std::string label;        // Human-readable label
    float topScore = 0.0f;
    int hitCount = 0;
};

class PostProcessor {
public:
    void configure(float scoreThreshold, uint8_t confirmFrames, uint32_t cooldownSec);
    void setOwnerPresent(bool present) { ownerPresent_ = present; }
    bool isOwnerPresent() const { return ownerPresent_; }
    void resetDebounce();

    AlertDecision evaluateFacePerson(const std::vector<DetectionItem>& items, uint64_t nowMs);
    AlertDecision evaluateGesture(const std::vector<DetectionItem>& items, uint64_t nowMs);
    AlertDecision evaluateCoco80(const std::vector<DetectionItem>& items, uint64_t nowMs);

    static std::string mapFacePersonLabel(int targetId);
    static std::string mapGestureLabel(int targetId);
    static std::string mapCocoTag(int targetId);
    static std::string mapCocoLabel(int targetId);

private:
    float scoreThreshold_ = 0.55f;
    uint8_t confirmFrames_ = 2;
    uint32_t cooldownSec_ = 30;
    bool ownerPresent_ = false;

    uint8_t faceConsec_ = 0;
    uint8_t gestureConsec_ = 0;
    uint8_t cocoConsec_ = 0;
    int lastGestureTarget_ = -1;
    int lastCocoTarget_ = -1;
    uint64_t lastFaceAlertMs_ = 0;
    uint64_t lastGestureAlertMs_ = 0;
    uint64_t lastCocoAlertMs_ = 0;
};
