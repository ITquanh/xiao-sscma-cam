package com.xiaoai.cam.data

import org.junit.Assert.*
import org.junit.Test

class CryptoAndSpeechTest {
    @Test
    fun hmacMatchesRfcVectorAndDeviceSecret() {
        // Known RFC 4231 Test Case 2: key="Jefe", data="what do ya want for nothing?"
        val rfc = CryptoUtils.hmacSha256Hex("Jefe", "what do ya want for nothing?")
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", rfc)

        // Device initial pin 847874
        val mac = CryptoUtils.hmacSha256Hex("847874", "0123456789abcdef0123456789abcdef")
        assertEquals(64, mac.length)
    }

    @Test
    fun wavHeaderHasValidRiffStructure() {
        val pcm = ByteArray(3200) { 0x10 }
        val wav = CryptoUtils.wrapPcmAsWav(pcm, 16000)
        assertEquals(44 + 3200, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
    }

    @Test
    fun pcmRmsDetectsSilenceVsSignal() {
        val silence = ByteArray(640)
        assertEquals(0.0, CryptoUtils.computePcm16Rms(silence), 0.001)

        // Constant amplitude 1000 (0x03E8 LE)
        val tone = ByteArray(640)
        for (i in 0 until 640 step 2) {
            tone[i] = 0xE8.toByte()
            tone[i + 1] = 0x03.toByte()
        }
        assertEquals(1000.0, CryptoUtils.computePcm16Rms(tone), 0.01)
    }

    @Test
    fun speechAndTranslationParsersHandleJson() {
        val tr = SpeechTranslateService.parseTranscriptionResponse("""{"text":"  你好，测试录音。 "}""")
        assertEquals("你好，测试录音。", tr)

        val tl = SpeechTranslateService.parseTranslationResponse(
            """{"choices":[{"message":{"content":"Hello, this is a recording test."}}]}"""
        )
        assertEquals("Hello, this is a recording test.", tl)
    }
}
