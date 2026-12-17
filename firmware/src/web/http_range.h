#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string>

struct ByteRangeResult {
    bool hasRange = false;
    bool valid = true;
    size_t start = 0;
    size_t end = 0;   // inclusive
};

// Pure RFC 7233 single-range parser (e.g. "bytes=0-", "bytes=0-4095", "bytes=-1024")
inline ByteRangeResult parseHttpByteRange(const std::string& headerVal, size_t totalSize) {
    ByteRangeResult res;
    if (headerVal.empty()) {
        res.hasRange = false;
        res.valid = true;
        res.start = 0;
        res.end = (totalSize > 0) ? (totalSize - 1) : 0;
        return res;
    }
    res.hasRange = true;
    if (totalSize == 0) {
        res.valid = false;
        return res;
    }
    const std::string prefix = "bytes=";
    if (headerVal.size() <= prefix.size() || headerVal.compare(0, prefix.size(), prefix) != 0) {
        res.valid = false;
        return res;
    }

    std::string spec = headerVal.substr(prefix.size());
    size_t comma = spec.find(',');
    if (comma != std::string::npos) {
        spec = spec.substr(0, comma);  // serve first range
    }
    size_t dash = spec.find('-');
    if (dash == std::string::npos) {
        res.valid = false;
        return res;
    }

    std::string startStr = spec.substr(0, dash);
    std::string endStr = spec.substr(dash + 1);

    try {
        if (startStr.empty()) {
            // Suffix range: bytes=-N
            if (endStr.empty()) {
                res.valid = false;
                return res;
            }
            size_t suffix = std::stoull(endStr);
            if (suffix == 0) {
                res.valid = false;
                return res;
            }
            res.start = (suffix >= totalSize) ? 0 : (totalSize - suffix);
            res.end = totalSize - 1;
        } else {
            res.start = std::stoull(startStr);
            if (res.start >= totalSize) {
                res.valid = false;
                return res;
            }
            if (endStr.empty()) {
                res.end = totalSize - 1;
            } else {
                res.end = std::stoull(endStr);
                if (res.end < res.start) {
                    res.valid = false;
                    return res;
                }
                if (res.end >= totalSize) res.end = totalSize - 1;
            }
        }
    } catch (...) {
        res.valid = false;
        return res;
    }
    res.valid = true;
    return res;
}
