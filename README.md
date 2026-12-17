<h1 align="center">XIAO-AI-Cam</h1>

<p align="center">
  <b>基于 Seeed XIAO ESP32S3 Sense + SSCMA-Micro 的端侧 AI 视觉哨兵 & 面对面实时有声同声传译系统</b>
</p>

<p align="center">
  <strong>🇨🇳 简体中文</strong> &nbsp;|&nbsp; <a href="README_en.md">🇺🇸 English</a>
</p>

<p align="center">
  <img src="docs/screenshots/cover_showcase.png" alt="XIAO-AI-Cam 四屏展示" width="100%" />
</p>

---

## ✨ 核心特性

### 1. 端侧 AI 视觉哨兵（ESP32-S3 固件）
- **内置高精度端侧模型（SSCMA-Micro / TFLite Micro）**：
  - **192×192 INT8 人形 / 人脸检测**（`mAP 91.6%`，~0.9s）
  - **192×192 INT8 手势识别**（布 / 石头 / 剪刀，`mAP 93.0%`，~1.0s）
  - **320×320 INT8 COCO 80 类通用物体检测**（人、猫、狗、车、手机、杯子、电脑等，支持物体标签自动写入文件名与告警备注）
  - **快速移动侦测直接触发**（~180ms 亮度网格差分，支持阈值调节）
- **多模态并发采集与内存保护**：
  - 触发瞬间同步执行 **高清 JPEG 抓拍 + RIFF MJPEG AVI 录像 + 16kHz PDM 录音 + 企业微信高清原图告警**（文件按 RTC 时间与识别物体命名：`YYYYMMDD_HHMMSS_ai_<object>.*`）。
  - **SD 卡循环覆写保护**：自动清理最旧媒体文件，同时严格保护正在录制的视频/音频。
  - **并发 SRAM 保护**：录像帧缓冲与音频写盘缓冲全部迁至 8MB OPI PSRAM，企业微信采用 4KB 分块 TLS 推送并在低堆水位时自动保护，杜绝并发崩溃。
- **低延迟无线传输与安全认证**：
  - **UDP 50081 实时图传**（带帧序丢包跳过 + 自动回退 TCP 82），支持 `320P / 480P / 640P` 档位切换与实时亮度/曝光调节。
  - **BLE Secure Connections + HMAC-SHA256 防重放认证**（6 位动态配对码 + Nonce 签名），支持蓝牙直连配网与局域网 IP 自动同步。

### 2. 面对面实时有声同声传译（Android App）
- **毫秒级流式语音与增量翻译**：
  - 接入阿里云百炼 **WebSocket 实时流式 ASR**（`fun-asr-realtime` / `qwen-audio-3.1-asr-flash-streaming` / `paraformer-realtime-v2` 自动容错接力 + `450ms` 快速断句）。
  - **SSE 逐字流式翻译** + **增量稳定子句提交算法**：即使说话人一口气连说十几秒不喘气，系统也会在每个稳定分句处立刻翻译并顺序朗读，声音紧贴字幕（~0.5–0.8s）。
- **面对面防回声同声朗读（中 / 英 / 日 / 韩）**：
  - 极简 4 语切换（`中文` / `English` / `日本語` / `한국어`），运行中可随时秒切；支持说中文自动翻成外语读出、说外语自动翻成中文读出。
  - **防回声自激门控（Echo Gate）**：扬声器播报译文时自动静音手机麦克风回声，杜绝自激循环翻译；支持 `0.9x / 1.1x / 1.3x` 语速调节与全屏提词器字幕台。
  - 同时支持 **ESP32 板载 PDM 麦克风实时流** 与 **手机本机麦克风**，结束自动导出 WAV 到 `Music/XiaoAICam` 并归档双语文稿。

---

## 📱 实机界面截图

| 实时视觉哨兵监视台 | 无线相册与视频回放 |
| :---: | :---: |
| <img src="docs/screenshots/01_home_live_vision.png" width="320" /> | <img src="docs/screenshots/02_gallery_media.png" width="320" /> |

| 实时同录 · 同转 · 同声传译工作台 | SSCMA-Micro 端侧 AI 神经引擎 |
| :---: | :---: |
| <img src="docs/screenshots/03_live_interpreter.png" width="320" /> | <img src="docs/screenshots/04_ai_models.png" width="320" /> |

---

## 🏗️ 系统架构

```text
┌─────────────────────────────────────────────┐          ┌──────────────────────────────────────────────┐
│        Seeed XIAO ESP32S3 Sense (8MB)       │          │      Android App (Kotlin + Jetpack Compose)  │
│                                             │  BLE 5.0 │                                              │
│  OV2640/3660 镜头 ──► SSCMA-Micro TFLite AI │◄────────►│  BLE 安全配对 + HMAC 认证 & 蓝牙一键配网       │
│  I2S PDM 麦      ──► 16kHz WAV / 实时 PCM流 │          │  UDP 50081 / TCP 82 低延迟实时视频流          │
│  microSD (SPI)   ──► 循环存储 + AVI / JPG   │ Wi-Fi LAN│  相册浏览器（照片 / AVI 播放 / WAV 播放）      │
│  企业微信 TLS    ──► 4KB 分块高清原图推送    │◄────────►│  WebSocket 流式 ASR + 增量稳定子句 SSE 同译    │
│  SRAM 并发保护   ──► OPI PSRAM 缓冲调度      │          │  防回声同声朗读 TTS + 全屏双语字幕台           │
└─────────────────────────────────────────────┘          └──────────────────────────────────────────────┘
```

---

## 🚀 快速开始

### 1. 固件编译与烧录（`firmware/`）
- **硬件**：Seeed Studio **XIAO ESP32S3 Sense**（8 MB Flash `default_8MB.csv`，8 MB OPI PSRAM，摄像头 + PDM 麦克风 + microSD 卡）。
- 复制 `firmware/include/local_secrets.example.h` 为 `firmware/include/local_secrets.h`（已被 `.gitignore` 忽略），按需填入初始配对口令或企业微信 Webhook（也可烧录后在 App 内直接配置）。
- 使用 PlatformIO 编译并烧录：
  ```bash
  cd firmware
  pio run -e seeed_xiao_esp32s3 -t upload
  ```

### 2. Android App 编译与使用（`android-app/`）
- 使用 Android Studio（JDK 17，Android SDK 34）打开 `android-app/`，或命令行构建：
  ```bash
  cd android-app
  ./gradlew assembleDebug
  ```
- 安装 `app-debug.apk` 后，通过蓝牙连接 `XIAO-AI-Cam` 完成配网，在 **「设置」** 中填入阿里云百炼或硅基流动 API Key 即可体验超低延迟实时双语同声传译。

---

## 📄 开源协议

MIT License
