#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string.h>

// Lightweight 1-packet XOR Forward Error Correction (FEC) for UDP MJPEG chunks.
// Recovers ANY single lost chunk in a frame with zero retransmission RTT (<0.05ms CPU on ESP32-S3).
namespace UdpFec {

static constexpr size_t kDefaultChunkPayload = 1200;

inline void accumulateXor(uint8_t* parityBuf, const uint8_t* chunkData, size_t chunkLen) {
    size_t i = 0;
    // Word-aligned 32-bit fast path when both pointers are 4-byte aligned
    if (((reinterpret_cast<uintptr_t>(parityBuf) | reinterpret_cast<uintptr_t>(chunkData)) & 3U) == 0U) {
        uint32_t* dst32 = reinterpret_cast<uint32_t*>(parityBuf);
        const uint32_t* src32 = reinterpret_cast<const uint32_t*>(chunkData);
        size_t words = chunkLen >> 2;
        for (size_t w = 0; w < words; ++w) {
            dst32[w] ^= src32[w];
        }
        i = words << 2;
    }
    for (; i < chunkLen; ++i) {
        parityBuf[i] ^= chunkData[i];
    }
}

// Builds full-frame XOR parity block (parityStride bytes) across all data chunks.
inline void computeParity(const uint8_t* frameData, size_t frameLen, size_t chunkStride, uint8_t* parityOut) {
    memset(parityOut, 0, chunkStride);
    if (!frameData || frameLen == 0 || chunkStride == 0) return;
    size_t offset = 0;
    while (offset < frameLen) {
        size_t clen = frameLen - offset;
        if (clen > chunkStride) clen = chunkStride;
        accumulateXor(parityOut, frameData + offset, clen);
        offset += chunkStride;
    }
}

// Reconstructs a single missing chunk (missingIdx) directly into frameBuf using parityBuf and the
// remaining (totalChunks - 1) received chunks. Returns true if reconstructed.
inline bool recoverSingleMissingChunk(uint8_t* frameBuf,
                                      size_t frameLen,
                                      size_t chunkStride,
                                      size_t totalChunks,
                                      size_t missingIdx,
                                      const uint8_t* parityBuf) {
    if (!frameBuf || !parityBuf || chunkStride == 0 || totalChunks < 2 || missingIdx >= totalChunks) {
        return false;
    }
    size_t missOffset = missingIdx * chunkStride;
    if (missOffset >= frameLen) return false;
    size_t missLen = frameLen - missOffset;
    if (missLen > chunkStride) missLen = chunkStride;

    // Start missing chunk with parity bytes (up to missLen)
    memcpy(frameBuf + missOffset, parityBuf, missLen);
    // XOR with every other chunk (note tail bytes beyond last chunk's length are implicit zeros)
    for (size_t ci = 0; ci < totalChunks; ++ci) {
        if (ci == missingIdx) continue;
        size_t off = ci * chunkStride;
        if (off >= frameLen) continue;
        size_t clen = frameLen - off;
        if (clen > chunkStride) clen = chunkStride;
        size_t xorLen = (clen < missLen) ? clen : missLen;
        accumulateXor(frameBuf + missOffset, frameBuf + off, xorLen);
    }
    return true;
}

}  // namespace UdpFec
