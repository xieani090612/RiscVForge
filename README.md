# RiscVForge

在 Android 手机上运行 RISC-V 与 ESP32 固件的模拟器 App。

导入固件 → 选择引擎 → 一键运行 → 看串口日志 / 画面 → 打包分享。

## 功能

- **三种引擎**：
  - QEMU (RISC-V) 11.1.4：`virt`、`sifive_u`、`sifive_e`、`spike`、
    `microchip-icicle-kit`、`shakti_c`、`k230`、`opentitan` 等
  - QEMU (ESP32 系列) 9.2.2：`esp32`、`esp32s3`（Xtensa）；
    `esp32c3`、`esp32c5`、`esp32c6`、`esp32c61`、`esp32h2`、`esp32h4`、`esp32p4`（RISC-V）
  - ESP-EMU 1.6.0（含 **ESP32-S31**）：Espressif 官方模拟器，真实 ROM 启动，
    支持 `esp32s31`、`esp32s3`、`esp32`、C3/C5/C6、H2、P4；
    S31 自动挂载 Mosaico 虚拟屏幕（480x480 + 触摸），其它芯片挂 SSD1306 OLED；
    音频录 I2S 输出实时播放
- **选择引擎**：主界面可切换引擎，设置页可下载 / 删除 / 设为默认
- **下载源可选**：GitHub 官方、gh-proxy.com、gh-proxy.org、ghfast.top、
  ghproxy.net、自定义代理前缀
- **明暗主题**：跟随系统 / 浅色 / 深色，图标自动适配暗色
- **下载有反馈**：进度条、进度文本、成功/失败 Snackbar/Toast
- **参数页**：固件、机型（可手填）、CPU、内存、SMP、append、VNC 端口、
  音频、串口；**高级参数默认折叠**，展开后才显示
- **自定义外设 / 硬件**：用 `-device`、`-drive`、`-netdev` 等自定义参数，支持**直接导入 JSON**（见 [外设 JSON 规范](docs/PERIPHERALS_JSON.md)）
- **设置页**：明暗主题（跟随系统 / 浅色 / 深色）、下载源、引擎管理、关于
- **日志**：实时显示、错误行高亮、一键打包 zip 分享
- **前台服务**：长时间模拟不被系统杀
- **图标与界面素材**：Material Symbols（Apache-2.0）+ Material 3 组件。
  启动图标前景使用 Material Symbols 的 `memory`

## 文档

- [支持的固件与设备](docs/SUPPORTED.md)：扩展名、机型、外设、ESP32 固件准备
- [项目规范](docs/SPEC.md)：引擎包、下载源、命令行、配置、界面、发布规范
- [外设 JSON 规范](docs/PERIPHERALS_JSON.md)：直接导入外设/硬件定义的 JSON 格式

## 技术选型

| 部分 | 方案 |
|---|---|
| 引擎 | 自编译 QEMU；RISC-V 用官方 11.1.4，ESP32 用 Espressif QEMU 9.2.2；ESP32-S31 用 Espressif ESP-EMU 1.6.0 |
| 画面 | QEMU VNC 服务 + App 内嵌 RFB 客户端 |
| 音频 | QEMU wav 后端写文件 → AudioTrack 播放 |
| 日志 | 捕获 stdout；`-serial stdio` 进日志；zip 打包 |
| 构建 | GitHub Actions + NDK r27b |

## 架构

```
┌─────────────────────────────────────────┐
│ Android App (Kotlin)                    │
│  MainActivity ── MainViewModel          │
│    │                ├── EngineManager   │ 引擎下载/解压/校验
│    │                ├── QemuProcess     │ 子进程 + 日志流
│    │                └── LogPacker       │ 日志打包
│    ├── SettingsActivity                 │ 主题/下载源/引擎
│    └── LogAdapter (RecyclerView)        │
│  EmulationService (前台服务)             │
└────────────────┬────────────────────────┘
                 │ ProcessBuilder
                 ▼
┌─────────────────────────────────────────┐
│ qemu-system-riscv64/32/xtensa           │
│   -kernel/.bin → -drive if=mtd          │
│   -serial stdio   → 日志                │
│   -vnc 127.0.0.1:0 → 画面                │
│   -audiodev wav   → audio.wav → 音频    │
└─────────────────────────────────────────┘
```

## 目录结构

```
RiscVForge/
├── .github/workflows/build.yml     CI：三个引擎 + APK + 发布
├── engine/
│   ├── build-android.sh            QEMU 交叉编译（upstream / espressif）
│   ├── build-deps.sh               交叉编译 glib/pixman/libjpeg/dtc 等
│   └── patch-*.py                  QEMU/glib 补丁
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── java/dev/riscvforge/app/
│       │   ├── engine/             引擎管理、QEMU 进程、机型清单
│       │   ├── settings/           SettingsStore
│       │   ├── log/                日志打包
│       │   ├── ui/                 Main / Settings / Log
│       │   ├── vnc/                VNC 客户端
│       │   └── audio/              wav 播放
│       ├── res/                    Material 3 布局、矢量图标
│       └── AndroidManifest.xml
├── docs/
│   ├── SUPPORTED.md                支持的固件与设备
│   └── SPEC.md                     规范
└── scripts/
```

## 构建

### 云端

推送到 GitHub 后 Actions 自动构建；打 tag 触发 Release：

```bash
git tag v0.2.0 && git push --tags
```

Release 会包含 APK、`riscvforge-engine-arm64-v8a.zip`、
`riscvforge-esp-engine-arm64-v8a.zip`、`riscvforge-espemu-engine-arm64-v8a.zip`。

### 本地

```bash
# 1. 编译引擎（RISC-V）
export ANDROID_NDK=/path/to/ndk
./engine/build-android.sh ./engine/out

# 2. 编译引擎（ESP32）
QEMU_FLAVOR=espressif QEMU_VERSION=9.2.2 ESP_TAG=esp-develop-9.2.2-20261109 \
  ./engine/build-android.sh ./engine/out

# 3. 编译 APK
./gradlew assembleRelease
```

## 引擎包结构

```
riscvforge-engine-arm64-v8a.zip     （RISC-V）
├── bin/qemu-system-riscv64
├── bin/qemu-system-riscv32
└── share/qemu/opensbi-*.bin + keymaps/

riscvforge-esp-engine-arm64-v8a.zip （ESP32 QEMU）
├── bin/qemu-system-riscv32
├── bin/qemu-system-xtensa
└── share/qemu/...

riscvforge-espemu-engine-arm64-v8a.zip （ESP-EMU，含 ESP32-S31）
├── bin/esp-emu
└── share/esp-emu/LICENSE
```

App 首次启动时若 APK 内置了对应引擎包会自动安装；
否则到「设置 → 引擎管理」下载，安装到 `files/engines/<id>/`，写入 `.installed`。

## 已知限制

- 仅 `arm64-v8a`，Android 8.0+；`targetSdk 28` 是为了能执行私有目录里的引擎
- ESP32 QEMU 的 WiFi / 蓝牙不模拟；ESP32-C2 / S2 / E22 没有 Espressif QEMU 机型
- ESP32-S31 由 ESP-EMU 引擎支持，非 QEMU；ESP-EMU 只有串口日志，没有 VNC / 音频
- ESP-EMU 需要合并后的 flash 镜像（`.bin` / `.hex`），例如 `idf.py merge-bin`
- 画面和音频取决于固件是否初始化相应设备
- Renode / Spike 尚未提供自动下载（只保留了引擎清单里的位置）
- VNC 客户端为手写 RFB 3.8（Raw / CopyRect），不支持的编码会降级等新画面

## 开源与许可

- App 代码：Apache-2.0
- QEMU：GPL-2.0，作为独立可执行文件分发；Espressif QEMU 分支同样 GPL-2.0
- Material Components for Android / AndroidX：Apache-2.0
- 图标：Material Symbols（Google，Apache-2.0），https://fonts.google.com/icons
- ESP-EMU：Apache-2.0（Espressif，官方 aarch64 Linux 静态二进制）
- OpenSBI：BSD-2-Clause
