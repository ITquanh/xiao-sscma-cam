<h1 align="center">XIAO-AI-Cam</h1>

<p align="center">
  <b>Edge AI Vision Sentinel (Seeed XIAO ESP32S3 Sense + SSCMA-Micro) & Real-Time Face-to-Face Simultaneous Voice Interpreter</b>
</p>

<p align="center">
  <a href="README.md">🇨🇳 简体中文</a> &nbsp;|&nbsp; <strong>🇺🇸 English</strong>
</p>

<p align="center">
  <img src="docs/screenshots/cover_showcase.png" alt="XIAO-AI-Cam 4-Screen Showcase" width="100%" />
</p>

---

## ✨ Core Features

### 1. Edge AI Vision Sentinel (ESP32-S3 Firmware)
- **Built-in High-Precision On-Device Models (SSCMA-Micro / TFLite Micro)**:
  - **192×192 INT8 Person / Face Detection** (`mAP 91.6%`, ~0.9s)
  - **192×192 INT8 Hand Gesture Recognition** (Rock / Paper / Scissors, `mAP 93.0%`, ~1.0s)
  - **320×320 INT8 COCO 80-Class Object Detection** (Person, Pet, Vehicle, Phone, Cup, Laptop, etc., with object tags embedded into filenames and alerts)
  - **Fast Motion Direct Trigger** (~180ms luma-grid motion detector with adjustable sensitivity)
- **Synchronized Multi-Modal Capture & SRAM Protection**:
  - Simultaneously captures **HD JPEG photo + RIFF MJPEG AVI video + 16kHz PDM WAV audio** and pushes **HD images to WeChat Work** via 4KB chunked TLS (`WiFiClientSecure`).
  - **SD Card Loop-Overwrite Guard**: Automatically evicts oldest media while strictly protecting active recordings.
  - **Concurrency Memory Guard**: Moves video frame and audio write buffers into 8MB OPI PSRAM with heap-watermark protection during TLS handshakes.
- **Low-Latency Streaming & Security**:
  - **UDP 50081 MJPEG Live Video** (frame-sequence skip + automatic TCP 82 fallback) with `320P / 480P / 640P` presets and real-time brightness/AE sliders.
  - **BLE Secure Connections + HMAC-SHA256 Auth** (`NimBLE`, 6-digit passkey + replay-safe nonce) with BLE Wi-Fi provisioning and auto IP sync.

### 2. Real-Time Face-to-Face Simultaneous Interpreter (Android App)
- **Sub-Second Streaming ASR & Incremental Translation**:
  - **Alibaba Cloud DashScope WebSocket Streaming ASR** (`fun-asr-realtime` / `qwen-audio-3.1-asr-flash-streaming` / `paraformer-realtime-v2` with automatic fallback chain and `450ms` fast VAD).
  - **SSE Token-Streaming Translation** + **Incremental Stable-Clause Commit**: Translates and speaks completed clauses in order while the speaker is still talking (~0.5–0.8s voice lag even during 15+ second continuous speech).
- **Face-to-Face Echo-Gated Voice Output (ZH / EN / JA / KO)**:
  - Clean 4-language selector (`中文` / `English` / `日本語` / `한국어`) switchable live mid-session; automatically interprets Chinese ↔ foreign language in face-to-face conversations.
  - **Echo Gate**: Suppresses phone microphone pickup while the loudspeaker is reading TTS output; includes `0.9x / 1.1x / 1.3x` speed presets and a full-screen teleprompter subtitle theater.
  - Supports both **ESP32 onboard PDM microphone stream** and **phone microphone**, exporting WAV to `Music/XiaoAICam` and archiving bilingual transcripts.

---

## 📱 App Screenshots

| Live Vision Sentinel | Wireless Media Gallery |
| :---: | :---: |
| <img src="docs/screenshots/01_home_live_vision.png" width="320" /> | <img src="docs/screenshots/02_gallery_media.png" width="320" /> |

| Live Simultaneous Interpreter | On-Device SSCMA-Micro AI Engine |
| :---: | :---: |
| <img src="docs/screenshots/03_live_interpreter.png" width="320" /> | <img src="docs/screenshots/04_ai_models.png" width="320" /> |

---

## 🏗️ System Architecture

```text
┌─────────────────────────────────────────────┐          ┌──────────────────────────────────────────────┐
│        Seeed XIAO ESP32S3 Sense (8MB)       │          │      Android App (Kotlin + Jetpack Compose)  │
│                                             │  BLE 5.0 │                                              │
│  OV2640/3660 Cam ──► SSCMA-Micro TFLite AI  │◄────────►│  BLE Secure + HMAC Auth & Wi-Fi Provisioning │
│  I2S PDM Mic     ──► 16kHz WAV / Live PCM   │          │  UDP 50081 / TCP 82 Low-Latency Live Video   │
│  microSD (SPI)   ──► Loop-Storage + AVI/JPG │ Wi-Fi LAN│  Gallery (Photos / AVI Videos / WAV Player)  │
│  WeChat TLS Push ──► Chunked HD Image Alert │◄────────►│  Real-Time WS ASR + SSE Clause Interpreter   │
│  SRAM Guard      ──► PSRAM Staging Buffers  │          │  Echo-Gated TTS Loudspeaker + Fullscreen UI  │
└─────────────────────────────────────────────┘          └──────────────────────────────────────────────┘
```

---

## 🚀 Quick Start

### 1. Firmware (`firmware/`)
- **Hardware**: Seeed Studio **XIAO ESP32S3 Sense** (8 MB Flash `default_8MB.csv`, 8 MB OPI PSRAM, Camera + PDM Mic + microSD).
- Copy `firmware/include/local_secrets.example.h` to `firmware/include/local_secrets.h` (gitignored) and optionally configure initial credentials, or configure directly via the App.
- Build & flash with PlatformIO:
  ```bash
  cd firmware
  pio run -e seeed_xiao_esp32s3 -t upload
  ```

### 2. Android App (`android-app/`)
- Open `android-app/` in Android Studio (JDK 17, Android SDK 34), or build via Gradle:
  ```bash
  cd android-app
  ./gradlew assembleDebug
  ```
- Install `app-debug.apk`, pair with `XIAO-AI-Cam` over BLE to provision Wi-Fi, and enter your DashScope / SiliconFlow API key in **Settings** for real-time simultaneous interpretation.

---

## 📄 License

MIT License
