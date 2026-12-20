# RiscVForge

在 Android 手机上运行 RISC-V 固件的模拟器前端。

导入固件 → 一键运行 → 看串口日志 → 打包分享。

## 特性

- **一键导入固件**：从文件管理器选 ELF / bin，自动复制到私有目录
- **参数可调**：machine、CPU 类型、内存、SMP、内核命令行、BIOS、initrd
- **串口日志实时显示**：等宽字体，错误行自动高亮
- **日志一键打包**：生成 zip，含设备信息、完整命令行、全部输出，可直接分享
- **引擎可替换**：默认 QEMU，也支持 Renode / Spike（手动导入）
- **前台服务保活**：长时间模拟不被系统杀掉

## 技术选型

| 部分 | 方案 | 原因 |
|---|---|---|
| 模拟引擎 | 自编译 QEMU 11.1.4 | 只保留 riscv32/riscv64 softmmu，体积约 20MB |
| 画面输出 | QEMU VNC 服务 + App 内嵌客户端 | 不依赖 GUI 后端，本地 socket 零延迟 |
| 音频输出 | QEMU wav 后端写 FIFO | 避开 Android 上不可用的 ALSA |
| 日志采集 | 捕获 QEMU stdout | 串口 `-serial stdio` 直接进日志 |
| 构建 | GitHub Actions + NDK r27b | 本机无法编译 Android（空间/网络受限） |

## 架构

```
┌─────────────────────────────────────────┐
│  Android App (Kotlin)                   │
│                                         │
│  MainActivity ── MainViewModel          │
│       │              │                  │
│       │              ├── EngineManager  │  引擎下载/解压/校验
│       │              ├── QemuProcess    │  子进程 + 日志流
│       │              └── LogPacker      │  日志打包
│       │                                 │
│       └── LogAdapter (RecyclerView)     │  实时日志
│                                         │
│  EmulationService (前台服务)            │  保活 + 通知
└────────────────┬────────────────────────┘
                 │ ProcessBuilder
                 ▼
┌─────────────────────────────────────────┐
│  qemu-system-riscv64 (NDK 编译)         │
│    -kernel firmware.elf                 │
│    -serial stdio      → 日志            │
│    -vnc 127.0.0.1:0    → 画面            │
│    -audiodev wav       → FIFO → 音频    │
└─────────────────────────────────────────┘
```

## 目录结构

```
RiscVForge/
├── .github/workflows/build.yml     CI：编译引擎 + APK + 发布
├── engine/
│   └── build-android.sh            QEMU 交叉编译脚本
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── java/dev/riscvforge/app/
│       │   ├── engine/             引擎管理、QEMU 进程、前台服务
│       │   ├── log/                日志打包
│       │   └── ui/                 界面
│       ├── res/                    资源
│       └── AndroidManifest.xml
└── scripts/                        辅助脚本
```

## 构建

### 云端（推荐）

推送到 GitHub 后 Actions 自动构建：

1. 打 tag 触发 Release：`git tag v0.1.0 && git push --tags`
2. 在 Release 页下载 APK 和引擎包

首次构建约 **50 分钟**（引擎编译占大部分），之后有缓存约 **8 分钟**。

### 本地（需要 Android SDK + NDK）

```bash
# 1. 编译引擎
export ANDROID_NDK=/path/to/ndk
./engine/build-android.sh ./engine/out

# 2. 编译 APK
cd app
./gradlew assembleRelease
```

## 引擎说明

引擎包结构：

```
riscvforge-engine-arm64-v8a.zip
├── bin/
│   ├── qemu-system-riscv64
│   └── qemu-system-riscv32
└── share/qemu/
    ├── opensbi-riscv64-generic-fw_dynamic.bin
    ├── opensbi-riscv32-generic-fw_dynamic.bin
    └── keymaps/
```

App 首次启动时下载到 `files/engines/qemu-riscv/`，也可手动放入。

### 换成其他引擎

Renode 和 Spike 需要手动导入（它们的体积和依赖不适合自动下载）：

- **Renode**：下载 [linux-arm64 便携版](https://github.com/renode/renode/releases)，
  解包后把 `renode` 和依赖放进 `bin/`
- **Spike**：需要自己交叉编译到 Android，或通过 Termux 安装后提取

## 已知限制

- **画面取决于固件**：固件没初始化 GPU/帧缓冲，VNC 就是黑屏。这是固件能力问题，不是 App 的问题
- **音频取决于固件**：同理，固件得驱动 virtio-sound 才有声音
- **仅 arm64-v8a**：armeabi-v7a 未编译（QEMU 在 32 位 Android 上问题较多）
- **VNC 客户端待实现**：第一版只起了 VNC 服务，内嵌客户端在路线图里

## 路线图

- [x] 引擎编译脚本 + CI
- [x] 固件导入 / 参数配置 / 日志 / 打包
- [ ] 内嵌 VNC 客户端（显示画面）
- [ ] 音频播放（读 FIFO → AudioTrack）
- [ ] 引擎切换 UI（Renode / Spike）
- [ ] 保存/加载参数预设
- [ ] 固件库管理

## 许可证

Apache-2.0。QEMU 本体是 GPL-2.0，作为独立可执行文件分发。
