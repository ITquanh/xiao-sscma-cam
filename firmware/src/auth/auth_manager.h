#pragma once

#include <stdint.h>
#include <stddef.h>
#include <string>
#include <vector>

struct AuthSession {
    std::string token;
    uint64_t expiresAtMs = 0;
};

struct PendingChallenge {
    std::string nonce;
    uint64_t expiresAtMs = 0;
};

class AuthManager {
public:
    static constexpr size_t kMaxSessions = 4;
    static constexpr size_t kMaxChallenges = 6;
    static constexpr uint32_t kChallengeTtlMs = 60 * 1000;
    static constexpr uint64_t kSessionTtlMs = 24ULL * 3600ULL * 1000ULL;
    static constexpr uint8_t kMaxFailures = 5;
    static constexpr uint32_t kLockoutMs = 60 * 1000;

    void setSecret(const std::string& secret);
    const std::string& getSecret() const { return secret_; }

    bool isLockedOut(uint64_t nowMs) const;
    uint32_t lockoutRemainingSec(uint64_t nowMs) const;

    std::string issueChallenge(uint64_t nowMs);
    // Returns empty string on failure; returns Bearer token on success
    std::string loginWithHmac(const std::string& nonce,
                              const std::string& hmacHex,
                              uint64_t nowMs);

    bool verifyToken(const std::string& token, uint64_t nowMs);
    void revokeAll();
    size_t activeSessionCount(uint64_t nowMs);

    static std::string hmacSha256Hex(const std::string& key, const std::string& message);
    static bool constantTimeEquals(const std::string& a, const std::string& b);
    static std::string randomHex(size_t numBytes);

private:
    std::string secret_ = "123456";
    std::vector<PendingChallenge> challenges_;
    std::vector<AuthSession> sessions_;
    uint8_t failCount_ = 0;
    uint64_t lockoutUntilMs_ = 0;

    void pruneExpired(uint64_t nowMs);
};

#ifndef UNIT_TEST_NATIVE
extern AuthManager g_auth;
#endif
