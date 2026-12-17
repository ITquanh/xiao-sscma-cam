#pragma once

// Verified hardware pinout for Seeed Studio XIAO ESP32S3 Sense
// (confirmed from live device inspection on COM3)

// Boot button (active LOW, hold >2s on boot to force stay-awake)
#define PIN_BOOT_BTN      0

// Onboard user LED (active LOW on XIAO ESP32S3)
#define PIN_USER_LED      21  // Note: GPIO21 is shared with SD_CS on Sense expansion board; avoid toggling while SD mounted!

// microSD Card (SPI on Sense expansion board)
#define PIN_SD_CS         21
#define PIN_SD_SCK        7
#define PIN_SD_MISO       8
#define PIN_SD_MOSI       9

// I2S PDM Digital Microphone (on Sense expansion board)
#define PIN_MIC_CLK       42
#define PIN_MIC_DATA      41

// Camera (OV2640 / OV3660 on Sense expansion board)
#define PIN_CAM_PWDN      -1
#define PIN_CAM_RESET     -1
#define PIN_CAM_XCLK      10
#define PIN_CAM_SIOD      40
#define PIN_CAM_SIOC      39
#define PIN_CAM_Y9        48
#define PIN_CAM_Y8        11
#define PIN_CAM_Y7        12
#define PIN_CAM_Y6        14
#define PIN_CAM_Y5        16
#define PIN_CAM_Y4        18
#define PIN_CAM_Y3        17
#define PIN_CAM_Y2        15
#define PIN_CAM_VSYNC     38
#define PIN_CAM_HREF      47
#define PIN_CAM_PCLK      13

// Audio parameters
#define AUDIO_SAMPLE_RATE 16000
#define AUDIO_BITS        16
#define AUDIO_CHANNELS    1

// Default device identifiers
#define FW_VERSION        "1.0.0"
#define HW_MODEL          "XIAO-ESP32S3-Sense"
#define DEFAULT_BLE_NAME  "XIAO-AI-Cam"
#define DEFAULT_AP_SSID   "XIAO-AI-Cam"
#define DEFAULT_MDNS_NAME "xiao-ai"
