#include <unity.h>

#include "ai/post_processor.h"
#include "auth/auth_manager.h"
#include "power/power_manager.h"
#include "web/http_range.h"
#include "web/udp_fec.h"

void test_auth_hmac_and_lockout() {
    AuthManager auth;
    auth.setSecret("123456");

    uint64_t t = 10000;
    std::string nonce = auth.issueChallenge(t);
    TEST_ASSERT_EQUAL(32, nonce.size());

    // Valid HMAC login
    std::string mac = AuthManager::hmacSha256Hex("123456", nonce);
    TEST_ASSERT_EQUAL(64, mac.size());
    std::string tok = auth.loginWithHmac(nonce, mac, t + 100);
    TEST_ASSERT_FALSE(tok.empty());
    TEST_ASSERT_TRUE(auth.verifyToken(tok, t + 500));

    // Replay of same nonce must fail
    TEST_ASSERT_TRUE(auth.loginWithHmac(nonce, mac, t + 600).empty());

    // 4 more bad logins -> triggers 60s lockout (5 total failures)
    for (int i = 0; i < 4; ++i) {
        std::string n2 = auth.issueChallenge(t + 1000 + i * 10);
        TEST_ASSERT_TRUE(auth.loginWithHmac(n2, "deadbeef", t + 1005 + i * 10).empty());
    }
    TEST_ASSERT_TRUE(auth.isLockedOut(t + 2000));
    TEST_ASSERT_FALSE(auth.isLockedOut(t + 70000));

    // Revoke invalidates token
    auth.revokeAll();
    TEST_ASSERT_FALSE(auth.verifyToken(tok, t + 2000));
}

void test_post_processor_face_and_presence_disarm() {
    PostProcessor pp;
    pp.configure(0.6f, 2, 30);

    std::vector<DetectionItem> hits = {{0, 0.82f, 0.1f, 0.1f, 0.3f, 0.4f}};
    // Frame 1: not yet confirmed
    auto d1 = pp.evaluateFacePerson(hits, 1000);
    TEST_ASSERT_FALSE(d1.triggered);
    // Frame 2: confirmed -> trigger!
    auto d2 = pp.evaluateFacePerson(hits, 2000);
    TEST_ASSERT_TRUE(d2.triggered);
    TEST_ASSERT_EQUAL_STRING("face", d2.sceneTag.c_str());

    // Within 30s cooldown -> suppressed
    pp.evaluateFacePerson(hits, 5000);
    auto d3 = pp.evaluateFacePerson(hits, 6000);
    TEST_ASSERT_FALSE(d3.triggered);

    // After 30s cooldown, enable owner presence -> suppressedByPresence
    pp.setOwnerPresent(true);
    pp.evaluateFacePerson(hits, 35000);
    auto d4 = pp.evaluateFacePerson(hits, 36000);
    TEST_ASSERT_FALSE(d4.triggered);
    TEST_ASSERT_TRUE(d4.suppressedByPresence);
}

void test_post_processor_gesture_switch() {
    PostProcessor pp;
    pp.configure(0.55f, 2, 10);

    // Frame 1: Gesture 1, Frame 2: Gesture 2 -> resets consecutive count
    TEST_ASSERT_FALSE(pp.evaluateGesture({{1, 0.9f}}, 1000).triggered);
    TEST_ASSERT_FALSE(pp.evaluateGesture({{2, 0.9f}}, 2000).triggered);
    // Frame 3: Gesture 2 again -> confirmed!
    auto d = pp.evaluateGesture({{2, 0.91f}}, 3000);
    TEST_ASSERT_TRUE(d.triggered);
    TEST_ASSERT_EQUAL_STRING("Scissors / Victory", d.label.c_str());
}

void test_http_byte_range_parser() {
    auto r1 = parseHttpByteRange("bytes=0-4095", 100000);
    TEST_ASSERT_TRUE(r1.hasRange && r1.valid);
    TEST_ASSERT_EQUAL(0, r1.start);
    TEST_ASSERT_EQUAL(4095, r1.end);

    auto r2 = parseHttpByteRange("bytes=5000-", 10000);
    TEST_ASSERT_TRUE(r2.hasRange && r2.valid);
    TEST_ASSERT_EQUAL(5000, r2.start);
    TEST_ASSERT_EQUAL(9999, r2.end);

    auto r3 = parseHttpByteRange("bytes=-1024", 10000);
    TEST_ASSERT_TRUE(r3.hasRange && r3.valid);
    TEST_ASSERT_EQUAL(8976, r3.start);
    TEST_ASSERT_EQUAL(9999, r3.end);

    auto bad = parseHttpByteRange("bytes=20000-30000", 10000);
    TEST_ASSERT_FALSE(bad.valid);
}

void test_power_timer_logic() {
    PowerTimerLogic p;
    p.bootTimeMs = 0;
    p.wifiRequestedByApp = true;
    p.lastHttpActivityMs = 10000;

    TEST_ASSERT_FALSE(p.shouldAutoDisableWifiModeB(100000, 180));
    TEST_ASSERT_TRUE(p.shouldAutoDisableWifiModeB(200000, 180));

    // Active alert blocks auto-off
    p.wifiRequestedByAlert = true;
    TEST_ASSERT_FALSE(p.shouldAutoDisableWifiModeB(500000, 180));
}

void test_udp_fec_single_chunk_recovery() {
    // 5237 bytes -> 5 chunks of 1200 bytes (last chunk = 437 bytes)
    const size_t frameLen = 5237;
    const size_t stride = UdpFec::kDefaultChunkPayload;
    const size_t totalChunks = (frameLen + stride - 1) / stride;
    uint8_t orig[frameLen];
    for (size_t i = 0; i < frameLen; ++i) {
        orig[i] = static_cast<uint8_t>((i * 73 + 19) & 0xFF);
    }
    uint8_t parity[stride];
    UdpFec::computeParity(orig, frameLen, stride, parity);

    // Verify recovery for EVERY possible single missing chunk (first, middle, and truncated last!)
    for (size_t miss = 0; miss < totalChunks; ++miss) {
        uint8_t rx[frameLen];
        memcpy(rx, orig, frameLen);
        size_t off = miss * stride;
        size_t clen = (frameLen - off > stride) ? stride : (frameLen - off);
        memset(rx + off, 0xAA, clen);  // corrupt missing chunk

        TEST_ASSERT_TRUE(UdpFec::recoverSingleMissingChunk(rx, frameLen, stride, totalChunks, miss, parity));
        TEST_ASSERT_EQUAL_UINT8_ARRAY(orig, rx, frameLen);
    }
}

int main() {
    UNITY_BEGIN();
    RUN_TEST(test_auth_hmac_and_lockout);
    RUN_TEST(test_post_processor_face_and_presence_disarm);
    RUN_TEST(test_post_processor_gesture_switch);
    RUN_TEST(test_http_byte_range_parser);
    RUN_TEST(test_power_timer_logic);
    RUN_TEST(test_udp_fec_single_chunk_recovery);
    return UNITY_END();
}
