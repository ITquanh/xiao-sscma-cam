#include "post_processor.h"

#include <algorithm>

void PostProcessor::configure(float scoreThreshold, uint8_t confirmFrames, uint32_t cooldownSec) {
    scoreThreshold_ = scoreThreshold;
    confirmFrames_ = (confirmFrames < 1) ? 1 : confirmFrames;
    cooldownSec_ = cooldownSec;
}

void PostProcessor::resetDebounce() {
    faceConsec_ = 0;
    gestureConsec_ = 0;
    cocoConsec_ = 0;
    lastGestureTarget_ = -1;
    lastCocoTarget_ = -1;
}

std::string PostProcessor::mapFacePersonLabel(int targetId) {
    // Compatible with SenseCraft AI Face / Person single-class (0) or 2-class (0=person, 1=face)
    switch (targetId) {
        case 0:  return "Person/Face";
        case 1:  return "Face";
        default: return "Target#" + std::to_string(targetId);
    }
}

std::string PostProcessor::mapGestureLabel(int targetId) {
    // Matches official Seeed SenseCraft AI Gesture model classes: ["paper", "rock", "scissors"]
    switch (targetId) {
        case 0:  return "Paper / Palm";
        case 1:  return "Rock / Fist";
        case 2:  return "Scissors / Victory";
        case 3:  return "OK";
        case 4:  return "Thumbs Up";
        default: return "Gesture#" + std::to_string(targetId);
    }
}

AlertDecision PostProcessor::evaluateFacePerson(const std::vector<DetectionItem>& items, uint64_t nowMs) {
    AlertDecision dec;
    dec.sceneTag = "face";

    float bestScore = 0.0f;
    int bestTarget = 0;
    int count = 0;
    for (const auto& it : items) {
        if (it.score >= scoreThreshold_) {
            count++;
            if (it.score > bestScore) {
                bestScore = it.score;
                bestTarget = it.target;
            }
        }
    }

    if (count == 0) {
        faceConsec_ = 0;
        return dec;
    }

    if (faceConsec_ < 255) faceConsec_++;
    dec.hitCount = count;
    dec.topScore = bestScore;
    dec.label = mapFacePersonLabel(bestTarget);

    if (faceConsec_ < confirmFrames_) {
        return dec;
    }

    if (ownerPresent_) {
        dec.suppressedByPresence = true;
        return dec;
    }

    uint64_t coolMs = static_cast<uint64_t>(cooldownSec_) * 1000ULL;
    if (lastFaceAlertMs_ != 0 && nowMs >= lastFaceAlertMs_ && (nowMs - lastFaceAlertMs_) < coolMs) {
        return dec;
    }

    dec.triggered = true;
    lastFaceAlertMs_ = nowMs;
    faceConsec_ = 0;
    return dec;
}

AlertDecision PostProcessor::evaluateGesture(const std::vector<DetectionItem>& items, uint64_t nowMs) {
    AlertDecision dec;
    dec.sceneTag = "gesture";

    float bestScore = 0.0f;
    int bestTarget = -1;
    int count = 0;
    for (const auto& it : items) {
        if (it.score >= scoreThreshold_) {
            count++;
            if (it.score > bestScore) {
                bestScore = it.score;
                bestTarget = it.target;
            }
        }
    }

    if (count == 0 || bestTarget < 0) {
        gestureConsec_ = 0;
        lastGestureTarget_ = -1;
        return dec;
    }

    if (bestTarget == lastGestureTarget_) {
        if (gestureConsec_ < 255) gestureConsec_++;
    } else {
        lastGestureTarget_ = bestTarget;
        gestureConsec_ = 1;
    }

    dec.hitCount = count;
    dec.topScore = bestScore;
    dec.label = mapGestureLabel(bestTarget);

    if (gestureConsec_ < confirmFrames_) {
        return dec;
    }

    uint64_t coolMs = static_cast<uint64_t>(cooldownSec_) * 1000ULL;
    if (lastGestureAlertMs_ != 0 && nowMs >= lastGestureAlertMs_ && (nowMs - lastGestureAlertMs_) < coolMs) {
        return dec;
    }

    dec.triggered = true;
    lastGestureAlertMs_ = nowMs;
    gestureConsec_ = 0;
    return dec;
}

static const char* const kCocoTags[80] = {
    "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic_light",
    "fire_hydrant", "stop_sign", "parking_meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow",
    "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
    "skis", "snowboard", "sports_ball", "kite", "baseball_bat", "baseball_glove", "skateboard", "surfboard", "tennis_racket", "bottle",
    "wine_glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
    "broccoli", "carrot", "hot_dog", "pizza", "donut", "cake", "chair", "couch", "potted_plant", "bed",
    "dining_table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard", "cell_phone", "microwave", "oven",
    "toaster", "sink", "refrigerator", "book", "clock", "vase", "scissors", "teddy_bear", "hair_drier", "toothbrush"
};

static const char* const kCocoLabelsZh[80] = {
    "人(person)", "自行车(bicycle)", "汽车(car)", "摩托车(motorcycle)", "飞机(airplane)", "公交车(bus)", "火车(train)", "卡车(truck)", "船(boat)", "红绿灯(traffic_light)",
    "消防栓(fire_hydrant)", "停止牌(stop_sign)", "停车表(parking_meter)", "长椅(bench)", "鸟(bird)", "猫(cat)", "狗(dog)", "马(horse)", "羊(sheep)", "牛(cow)",
    "大象(elephant)", "熊(bear)", "斑马(zebra)", "长颈鹿(giraffe)", "背包(backpack)", "雨伞(umbrella)", "手提包(handbag)", "领带(tie)", "行李箱(suitcase)", "飞盘(frisbee)",
    "滑雪板(skis)", "单板(snowboard)", "球(sports_ball)", "风筝(kite)", "球棒(baseball_bat)", "手套(baseball_glove)", "滑板(skateboard)", "冲浪板(surfboard)", "球拍(tennis_racket)", "瓶子(bottle)",
    "红酒杯(wine_glass)", "杯子(cup)", "叉子(fork)", "刀(knife)", "勺子(spoon)", "碗(bowl)", "香蕉(banana)", "苹果(apple)", "三明治(sandwich)", "橙子(orange)",
    "西兰花(broccoli)", "胡萝卜(carrot)", "热狗(hot_dog)", "披萨(pizza)", "甜甜圈(donut)", "蛋糕(cake)", "椅子(chair)", "沙发(couch)", "盆栽(potted_plant)", "床(bed)",
    "餐桌(dining_table)", "马桶(toilet)", "电视(tv)", "笔记本电脑(laptop)", "鼠标(mouse)", "遥控器(remote)", "键盘(keyboard)", "手机(cell_phone)", "微波炉(microwave)", "烤箱(oven)",
    "烤面包机(toaster)", "洗手池(sink)", "冰箱(refrigerator)", "书(book)", "时钟(clock)", "花瓶(vase)", "剪刀(scissors)", "泰迪熊(teddy_bear)", "吹风机(hair_drier)", "牙刷(toothbrush)"
};

std::string PostProcessor::mapCocoTag(int targetId) {
    if (targetId >= 0 && targetId < 80) return kCocoTags[targetId];
    return "obj" + std::to_string(targetId);
}

std::string PostProcessor::mapCocoLabel(int targetId) {
    if (targetId >= 0 && targetId < 80) return kCocoLabelsZh[targetId];
    return "物体#" + std::to_string(targetId);
}

AlertDecision PostProcessor::evaluateCoco80(const std::vector<DetectionItem>& items, uint64_t nowMs) {
    AlertDecision dec;
    dec.sceneTag = "coco";

    float bestScore = 0.0f;
    int bestTarget = -1;
    int count = 0;
    std::vector<int> uniqueTargets;
    for (const auto& it : items) {
        if (it.score >= scoreThreshold_) {
            count++;
            if (it.score > bestScore) {
                bestScore = it.score;
                bestTarget = it.target;
            }
            if (std::find(uniqueTargets.begin(), uniqueTargets.end(), it.target) == uniqueTargets.end()) {
                uniqueTargets.push_back(it.target);
            }
        }
    }

    if (count == 0 || bestTarget < 0) {
        cocoConsec_ = 0;
        lastCocoTarget_ = -1;
        return dec;
    }

    if (bestTarget == lastCocoTarget_) {
        if (cocoConsec_ < 255) cocoConsec_++;
    } else {
        lastCocoTarget_ = bestTarget;
        cocoConsec_ = 1;
    }

    dec.hitCount = count;
    dec.topScore = bestScore;
    dec.sceneTag = mapCocoTag(bestTarget);  // Used directly in photo/video/audio filenames!

    std::string combined;
    for (size_t i = 0; i < uniqueTargets.size() && i < 4; ++i) {
        if (i > 0) combined += "、";
        combined += mapCocoLabel(uniqueTargets[i]);
    }
    dec.label = combined;

    if (cocoConsec_ < confirmFrames_) {
        return dec;
    }
    if (ownerPresent_) {
        dec.suppressedByPresence = true;
        return dec;
    }
    uint64_t coolMs = static_cast<uint64_t>(cooldownSec_) * 1000ULL;
    if (lastCocoAlertMs_ != 0 && nowMs >= lastCocoAlertMs_ && (nowMs - lastCocoAlertMs_) < coolMs) {
        return dec;
    }

    dec.triggered = true;
    lastCocoAlertMs_ = nowMs;
    cocoConsec_ = 0;
    return dec;
}
