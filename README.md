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
  - **并发 SRAM 保护（v1.2.0 回收 36KB 内部堆）**：录像、音频、UDP/FEC 发送与 3 槽实时视频邮箱全部驻留 8MB OPI PSRAM，空闲内部 SRAM 稳定在 **90–93KB**；后台企业微信 4KB 分块 TLS 推送在实时视频播放期间自动顺延避让，彻底杜绝内存不足与网络饿死。
- **超低延迟抗卡顿图传（v1.2.0）与安全认证**：
  - **双核 PSRAM 3 槽解耦 + Raw LwIP UDP + 单包 XOR-FEC**：Core 1 专用线程采集、Core 0 零堆分配发包（`1200B` 分片 + WMM `AC_VI` 视频队列 `IP_TOS=0xA0`），每帧附带 1 个 XOR 校验包实现单包丢失 **0 RTT 瞬时纠错**；Android 端配备 2 槽乱序容忍、`RGB_565` 异步解码、`WIFI_MODE_FULL_LOW_LATENCY` 锁与 **`智能抗卡顿 / TCP稳流 / UDP+FEC`** 一键切线（高丢包自动无感切至合包低延迟 TCP 82）。
  - **2.4GHz Wi-Fi / BLE 协同**：推流期间自动将已连接 BLE 通信间隔拉长至 200–400ms（`latency=4`）并暂停后台扫描，同时锁定 `ESP_COEX_PREFER_WIFI`，显著消除单天线射频抢占抖动。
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
│  OV2640/3660 镜头 ──► SSCMA-Micro TFLite AI │◄────────►│  BLE 安全配对 + HMAC 认证 & 低功耗推流协同     │
│  I2S PDM 麦      ──► 16kHz WAV / 实时 PCM流 │          │  UDP+XOR-FEC / TCP 82 智能抗卡顿实时图传      │
│  microSD (SPI)   ──► 循环存储 + AVI / JPG   │ Wi-Fi LAN│  相册浏览器（照片 / AVI 播放 / WAV 播放）      │
│  企业微信 TLS    ──► 4KB 分块推图(推流避让)  │◄────────►│  WebSocket 流式 ASR + 增量稳定子句 SSE 同译    │
│  双核 3 槽邮箱    ──► PSRAM 零分配 + WMM QoS │          │  防回声同声朗读 TTS + 全屏双语字幕台           │
└─────────────────────────────────────────────┘          └──────────────────────────────────────────────┘
```

---

## 📦 免编译成品一键下载（推荐小白直接上手）

所有预编译安装包均已托管在 [**GitHub Releases v1.1.0**](https://github.com/ITquanh/xiao-sscma-cam/releases/tag/v1.1.0)（100% 纯净无内置个人密钥）：

> **💡 两个固件怎么选？（只需二选一，不要两个都刷！）**
> - **首次用 USB 烧录（推荐大多数人）** → 只下载 **`full-merged-0x0.bin`**，一条命令从 `0x0` **一次性烧录完成**（已合并 Bootloader + 8MB 分区表 + 主程序），**不用管 `ota-firmware.bin`**。
> - **以后不插线升级新版本** → 才需要下载 **`ota-firmware.bin`**，直接在手机 App「设置 → Wi-Fi OTA 无线升级」里选中该文件无线升级（OTA 只能刷纯应用固件，不能传 `full-merged-0x0.bin`）。

| 文件名 | 适用场景 | 直接下载 |
| :--- | :--- | :---: |
| **`xiao-ai-cam-v1.1.0-android.apk`** | Android 配套 App 安装包（Android 8.0+，手机直接安装） | [⬇️ 下载 APK](https://github.com/ITquanh/xiao-sscma-cam/releases/download/v1.1.0/xiao-ai-cam-v1.1.0-android.apk) |
| **`xiao-ai-cam-v1.1.0-esp32s3-full-merged-0x0.bin`** | **✅ 首次 USB 一次性全量烧录包**（含 Bootloader + 8MB 分区表 + 主固件，偏移 `0x0` 一次搞定） | [⬇️ 下载全量固件](https://github.com/ITquanh/xiao-sscma-cam/releases/download/v1.1.0/xiao-ai-cam-v1.1.0-esp32s3-full-merged-0x0.bin) |
| **`xiao-ai-cam-v1.1.0-esp32s3-ota-firmware.bin`** | **📶 后续免插线 OTA 升级包**（仅用于 App 内「设置 → Wi-Fi OTA 无线升级」，首次刷机不需要） | [⬇️ 下载 OTA 固件](https://github.com/ITquanh/xiao-sscma-cam/releases/download/v1.1.0/xiao-ai-cam-v1.1.0-esp32s3-ota-firmware.bin) |

### 🧭 4 步快速上手指南（免编译）

1. **硬件准备**：Seeed Studio **XIAO ESP32S3 Sense**（插好摄像头排线、外置 IPEX Wi-Fi/BLE 天线和 FAT32 格式 microSD 卡），用 USB-C 数据线连接电脑。
2. **一次性刷入全量固件**（二选一，只需 `full-merged-0x0.bin`）：
   - **方法 A（命令行 `esptool`）**：将全量固件烧录到 `0x0`（串口号按实际替换，如 `COM3` 或 `/dev/ttyACM0`）：
     ```bash
     esptool --chip esp32s3 --port COM3 --baud 460800 --after hard-reset write-flash 0x0 xiao-ai-cam-v1.1.0-esp32s3-full-merged-0x0.bin
     ```
   - **方法 B（浏览器免装软件）**：Chrome/Edge 打开 [ESP Web Tool](https://espressif.github.io/esptool-js/) → 连接串口 → Offset 填 **`0x0`** → 选择 `xiao-ai-cam-v1.1.0-esp32s3-full-merged-0x0.bin` → 点击 **Program**。
3. **安装并配对 Android App**：
   - 手机下载安装 `xiao-ai-cam-v1.1.0-android.apk`，授予蓝牙与麦克风权限。
   - 打开 App 首页点击 **「蓝牙连接」**，选择 `XIAO-AI-Cam`，使用初始认证口令 **`123456`** 完成安全配对与 HMAC 认证（连上后建议在「设置」页修改口令）。
4. **蓝牙配网 & 开启 AI / 同声传译**：
   - 在 App **「设置」** 填入家庭 2.4GHz Wi-Fi 名称和密码，点 **「通过蓝牙直接配网」**，联网后设备局域网 IP 会自动同步到首页。
   - **企业微信原图告警**：在「设置」填入你自己的企业微信群机器人 Webhook URL 并保存。
   - **实时有声同声传译**：在「设置 → 语音转写与翻译 API」填入你自己的阿里云百炼 `sk-...`（推荐 `fun-asr-realtime` + 免费额度翻译模型）或硅基流动 API Key，切到 **「同译」** 页即可体验面对面中/英/日/韩实时语音同传。
5. **后续如何免插线 OTA 升级（使用 `ota-firmware.bin`）**：
   - 手机下载新版 `*-ota-firmware.bin` → 确保 App 已通过局域网 Wi-Fi 连上设备 → 打开 App **「设置」** 滑到底部 → 点击 **「选择本地 firmware.bin 开始无线 OTA」** → 选中 `*-ota-firmware.bin` 等待上传完成，设备自动重启即升级成功（原有 Wi-Fi 和配置全部保留）。

---

## 🛠️ 开发者源码编译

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
