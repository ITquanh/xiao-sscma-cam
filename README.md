# XIAO-AI-Cam — Edge AI Vision Sentinel & Real-Time Voice Interpreter

<p align="center">
  <img src="docs/screenshots/cover_showcase.png" alt="XIAO-AI-Cam Showcase" width="100%" />
</p>

<p align="center">
  <b>基于 Seeed XIAO ESP32S3 Sense + SSCMA-Micro 端侧 AI 视觉哨兵与超低延迟实时双语同声传译系统</b><br/>
  Edge AI Vision Camera (ESP32-S3 Firmware) + Jetpack Compose Android Companion App
</p>

---

## ✨ Core Features / 核心特性

### 1. Edge AI Vision & Multi-Modal Sentinel (端侧 AI 视觉哨兵 · ESP32-S3)
- **Built-in High-Precision Models (SSCMA-Micro / TFLite Micro)**:
  - **192×192 INT8 Person / Face Detection** (`mAP 91.6%`, ~0.9s)
  - **192×192 INT8 Hand Gesture Recognition** (Rock / Paper / Scissors, `mAP 93.0%`, ~1.0s)
  - **320×320 INT8 COCO 80-Class Object Detection** (Person, Pet, Vehicle, Cup, Laptop, etc., with bilingual object tagging)
  - **Fast Motion Direct Trigger** (~180ms luma-grid motion detection with configurable sensitivity)
- **Simultaneous Capture + Video + Audio + Alert**:
  - Automatically triggers **HD JPEG photo + RIFF MJPEG AVI video + 16kHz PDM WAV audio** on detection, named by RTC timestamp & detected object class (`YYYYMMDD_HHMMSS_ai_<object>.*`).
  - **SD Card Loop-Overwrite Guard** protects active recordings while automatically evicting oldest media when free space drops below threshold.
  - **WeChat Work HD Image Push** via chunked TLS (`WiFiClientSecure`) with **SRAM concurrency protection** (PSRAM video/audio staging buffers + AI pause during TLS handshake).
- **Ultra-Low-Latency Wireless Streaming**:
  - **UDP MJPEG Live Video Stream** (port 50081 with frame-seq packet-loss skip + automatic TCP port 82 fallback) + configurable `320P / 480P / 640P` modes + live brightness/AE sliders.
  - **BLE Secure Connections + HMAC-SHA256 Auth** (`NimBLE`, 6-digit passkey + replay-safe nonce) with BLE Wi-Fi provisioning and automatic IP sync.

### 2. Real-Time Face-to-Face Simultaneous Interpreter (实时双语同声传译 · Android App)
- **Sub-Second Streaming Pipeline**:
  - **Alibaba Cloud DashScope WebSocket Streaming ASR** (`fun-asr-realtime` / `qwen-audio-3.1-asr-flash-streaming` / `paraformer-realtime-v2` with automatic fallback chain & 450ms fast VAD).
  - **SSE Token-Streaming Translation** (`stream=true`) with **Incremental Stable-Clause Commit** — translates & speaks completed clauses live (~0.5–0.8s behind speaker) even during 15+ second non-stop speech!
- **Face-to-Face Voice Interpreter (中 / 英 / 日 / 韩)**:
  - Clean 4-language selector (`中文` / `English` / `日本語` / `한국어`) with automatic face-to-face bidirectional interpretation.
  - **Echo-Gated Loudspeaker TTS**: Automatically suppresses phone microphone echo during TTS speech output, supports `0.9x / 1.1x / 1.3x` speech rate, and auto-detects ZH/EN/JA/KO voice locales.
  - **Dual Audio Sources & Archiving**: Supports both **ESP32 onboard PDM microphone live stream** and **phone microphone**, exporting WAV to `Music/XiaoAICam` and archiving bilingual transcripts.

---

## 📱 App Screenshots / 实机界面截图

| 实时视觉哨兵监视台 (Live Vision) | 无线相册与视频回放 (Media Gallery) |
| :---: | :---: |
| <img src="docs/screenshots/01_home_live_vision.png" width="320" /> | <img src="docs/screenshots/02_gallery_media.png" width="320" /> |

| 实时同录·同转·同声传译工作台 (Interpreter) | SSCMA-Micro 端侧 AI 模型引擎 (AI Models) |
| :---: | :---: |
| <img src="docs/screenshots/03_live_interpreter.png" width="320" /> | <img src="docs/screenshots/04_ai_models.png" width="320" /> |

---

## 🏗️ System Architecture / 系统架构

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

## 🚀 Quick Start / 快速开始

### 1. Firmware (`firmware/`)
- **Hardware**: Seeed Studio **XIAO ESP32S3 Sense** (8 MB Flash `default_8MB.csv`, 8 MB OPI PSRAM, Camera + PDM Mic + microSD).
- Copy `firmware/include/local_secrets.example.h` to `firmware/include/local_secrets.h` and configure your initial PIN / WeChat Work webhook (or configure later inside the App).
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
- Install `app-debug.apk`, pair with `XIAO-AI-Cam` over BLE, provision Wi-Fi, and enter your Alibaba Cloud DashScope / SiliconFlow API key in **Settings** to enable real-time simultaneous interpretation.

---

## 📄 License

MIT License
