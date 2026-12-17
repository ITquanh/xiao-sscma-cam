#include "auth_manager.h"

#include <algorithm>
#include <cstdio>
#include <cstring>

#ifndef UNIT_TEST_NATIVE
#include <Arduino.h>
#include <esp_system.h>
#include <mbedtls/md.h>
AuthManager g_auth;
#else
#include <random>
// Compact pure-C++ SHA-256 for host native unit tests
namespace {
static const uint32_t kSha256K[64] = {
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};
inline uint32_t rotr(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

void sha256(const uint8_t* data, size_t len, uint8_t out[32]) {
    uint32_t h[8] = {
        0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,
        0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19
    };
    std::vector<uint8_t> msg(data, data + len);
    uint64_t bitLen = static_cast<uint64_t>(len) * 8ULL;
    msg.push_back(0x80);
    while ((msg.size() % 64) != 56) msg.push_back(0x00);
    for (int i = 7; i >= 0; --i) msg.push_back((bitLen >> (i * 8)) & 0xFF);

    for (size_t off = 0; off < msg.size(); off += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = (uint32_t(msg[off + i * 4]) << 24) |
                   (uint32_t(msg[off + i * 4 + 1]) << 16) |
                   (uint32_t(msg[off + i * 4 + 2]) << 8) |
                   (uint32_t(msg[off + i * 4 + 3]));
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a=h[0], b=h[1], c=h[2], d=h[3], e=h[4], f=h[5], g=h[6], hh=h[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t t1 = hh + S1 + ch + kSha256K[i] + w[i];
            uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t t2 = S0 + maj;
            hh=g; g=f; f=e; e=d+t1; d=c; c=b; b=a; a=t1+t2;
        }
        h[0]+=a; h[1]+=b; h[2]+=c; h[3]+=d; h[4]+=e; h[5]+=f; h[6]+=g; h[7]+=hh;
    }
    for (int i = 0; i < 8; ++i) {
        out[i*4]   = (h[i] >> 24) & 0xFF;
        out[i*4+1] = (h[i] >> 16) & 0xFF;
        out[i*4+2] = (h[i] >> 8) & 0xFF;
        out[i*4+3] = h[i] & 0xFF;
    }
}
}
#endif

static std::string toHexLower(const uint8_t* bytes, size_t len) {
    static const char kHex[] = "0123456789abcdef";
    std::string out;
    out.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out.push_back(kHex[(bytes[i] >> 4) & 0x0F]);
        out.push_back(kHex[bytes[i] & 0x0F]);
    }
    return out;
}

void AuthManager::setSecret(const std::string& secret) {
    if (!secret.empty()) {
        secret_ = secret;
    }
}

bool AuthManager::isLockedOut(uint64_t nowMs) const {
    return nowMs < lockoutUntilMs_;
}

uint32_t AuthManager::lockoutRemainingSec(uint64_t nowMs) const {
    if (nowMs >= lockoutUntilMs_) return 0;
    return static_cast<uint32_t>((lockoutUntilMs_ - nowMs + 999) / 1000);
}

void AuthManager::pruneExpired(uint64_t nowMs) {
    challenges_.erase(
        std::remove_if(challenges_.begin(), challenges_.end(),
                       [nowMs](const PendingChallenge& c) { return nowMs >= c.expiresAtMs; }),
        challenges_.end());
    sessions_.erase(
        std::remove_if(sessions_.begin(), sessions_.end(),
                       [nowMs](const AuthSession& s) { return nowMs >= s.expiresAtMs; }),
        sessions_.end());
}

std::string AuthManager::randomHex(size_t numBytes) {
    std::vector<uint8_t> buf(numBytes);
#ifndef UNIT_TEST_NATIVE
    esp_fill_random(buf.data(), buf.size());
#else
    static std::mt19937 rng(0x5A17C0DE);
    for (auto& b : buf) b = static_cast<uint8_t>(rng() & 0xFF);
#endif
    return toHexLower(buf.data(), buf.size());
}

std::string AuthManager::hmacSha256Hex(const std::string& key, const std::string& message) {
    uint8_t mac[32] = {0};
#ifndef UNIT_TEST_NATIVE
    const mbedtls_md_info_t* info = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    mbedtls_md_hmac(info,
                    reinterpret_cast<const unsigned char*>(key.data()), key.size(),
                    reinterpret_cast<const unsigned char*>(message.data()), message.size(),
                    mac);
#else
    uint8_t kPad[64] = {0};
    if (key.size() > 64) {
        sha256(reinterpret_cast<const uint8_t*>(key.data()), key.size(), kPad);
    } else {
        std::memcpy(kPad, key.data(), key.size());
    }
    uint8_t iPad[64], oPad[64];
    for (int i = 0; i < 64; ++i) {
        iPad[i] = kPad[i] ^ 0x36;
        oPad[i] = kPad[i] ^ 0x5c;
    }
    std::vector<uint8_t> inner(64 + message.size());
    std::memcpy(inner.data(), iPad, 64);
    std::memcpy(inner.data() + 64, message.data(), message.size());
    uint8_t innerHash[32];
    sha256(inner.data(), inner.size(), innerHash);

    uint8_t outer[96];
    std::memcpy(outer, oPad, 64);
    std::memcpy(outer + 64, innerHash, 32);
    sha256(outer, 96, mac);
#endif
    return toHexLower(mac, 32);
}

bool AuthManager::constantTimeEquals(const std::string& a, const std::string& b) {
    if (a.size() != b.size()) return false;
    uint8_t diff = 0;
    for (size_t i = 0; i < a.size(); ++i) {
        uint8_t ca = static_cast<uint8_t>(a[i]);
        uint8_t cb = static_cast<uint8_t>(b[i]);
        // Normalize ASCII hex case
        if (ca >= 'A' && ca <= 'F') ca = ca - 'A' + 'a';
        if (cb >= 'A' && cb <= 'F') cb = cb - 'A' + 'a';
        diff |= (ca ^ cb);
    }
    return diff == 0;
}

std::string AuthManager::issueChallenge(uint64_t nowMs) {
    pruneExpired(nowMs);
    std::string nonce = randomHex(16);
    if (challenges_.size() >= kMaxChallenges) {
        challenges_.erase(challenges_.begin());
    }
    challenges_.push_back({nonce, nowMs + kChallengeTtlMs});
    return nonce;
}

std::string AuthManager::loginWithHmac(const std::string& nonce,
                                       const std::string& hmacHex,
                                       uint64_t nowMs) {
    pruneExpired(nowMs);
    if (isLockedOut(nowMs)) return "";

    auto it = std::find_if(challenges_.begin(), challenges_.end(),
                           [&nonce](const PendingChallenge& c) { return c.nonce == nonce; });
    if (it == challenges_.end()) {
        failCount_++;
        if (failCount_ >= kMaxFailures) {
            lockoutUntilMs_ = nowMs + kLockoutMs;
            failCount_ = 0;
        }
        return "";
    }

    // One-time nonce consumption
    challenges_.erase(it);

    std::string expected = hmacSha256Hex(secret_, nonce);
    if (!constantTimeEquals(expected, hmacHex)) {
        failCount_++;
        if (failCount_ >= kMaxFailures) {
            lockoutUntilMs_ = nowMs + kLockoutMs;
            failCount_ = 0;
        }
        return "";
    }

    failCount_ = 0;
    lockoutUntilMs_ = 0;

    std::string token = randomHex(24);
    if (sessions_.size() >= kMaxSessions) {
        sessions_.erase(sessions_.begin());
    }
    sessions_.push_back({token, nowMs + kSessionTtlMs});
    return token;
}

bool AuthManager::verifyToken(const std::string& token, uint64_t nowMs) {
    if (token.empty()) return false;
    pruneExpired(nowMs);
    for (const auto& s : sessions_) {
        if (constantTimeEquals(s.token, token)) {
            return true;
        }
    }
    return false;
}

void AuthManager::revokeAll() {
    sessions_.clear();
    challenges_.clear();
}

size_t AuthManager::activeSessionCount(uint64_t nowMs) {
    pruneExpired(nowMs);
    return sessions_.size();
}
