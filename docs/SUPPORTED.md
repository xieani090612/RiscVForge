# 支持的固件与设备

本文档描述 RiscVForge v0.3.0 当前实际支持的引擎、机型、固件扩展名和外设。
所有机型列表来自实际构建产物 `qemu-system-*-M help`、`qemu-system-*-device help`。

## 1. 引擎与固件扩展名

| 引擎 id | 显示名 | 版本 | 固件扩展名 | 加载方式 |
|---|---|---|---|---|
| `qemu-riscv` | QEMU (RISC-V) | 11.1.4 | `.elf`、`.bin`、`.img` | `-kernel`（推荐 ELF）；BIOS/OpenSBI 用 `-bios`；initrd 用 `-initrd` |
| `qemu-esp` | QEMU (ESP32 系列) | 9.2.2-20261109 | `.bin`（整片 flash 镜像）、`.elf` | `.bin` → `-drive file=…,if=mtd,format=raw`；`.elf` → `-kernel` |
| `esp-emu` | ESP-EMU | 1.6.0 | `.bin`、`.hex`（合并后的 flash 镜像） | `esp-emu --chip <chip> --firmware <file>`（真实芯片 ROM 启动）；音频 `--i2s-wav`；画面 `--cosim-board` + `--control-tcp` |

补充说明：

- **QEMU RISC-V**：扩展名不做强制拦截，但 ELF（含入口地址）最可靠；裸 `.bin`
  由 QEMU 按机型默认地址加载，只有正确链接地址的镜像才能跑。
  `.img` 一般指磁盘/initrd 镜像，除非你明确知道怎么传，否则建议用 ELF。
  可选的 BIOS/OpenSBI 为 `.bin`，initrd 为 `.img`/`.cpio`/`.gz`。
- **ESP-EMU**：只接受合并后的 flash 镜像 `.bin` 或 Intel HEX `.hex`（如 ESP-IDF 的
  `idf.py merge-bin` 产物）。传入 `.elf` 会被拒绝并提示；不支持 `.elf`、
  BIOS、initrd、VNC、音频。固件格式由 esp-emu 自动识别。
- **ESP32 系列（QEMU）**：只区分 `.bin`（flash 镜像）和其余（按 ELF 处理）。
  ESP32 不支持 `-bios`、`-initrd`、`-append`、`-cpu`、`-m`、`-smp`。
- 所有文件都先复制到 App 私有目录 `files/firmware/`，文件名中的 `/`、`\`
  会被替换成 `_`，最长 120 字符。

### ESP32 固件怎么生成

1. 用 ESP-IDF 编译：`idf.py build`
2. 生成整片 flash 镜像（任选其一）：
   - ESP-IDF 5.x：`idf.py merge-bin`，产物一般在 `build/` 下，扩展名 `.bin`
   - 或用 `esptool.py merge_bin -o merged.bin @build/flash_args`（不同 IDF 版本参数略有差异）
3. 把合并后的 `.bin` 导入 RiscVForge，机型选择对应芯片（如 `esp32c3`、`esp32s3`）。
   或者直接导入 `build/<app>.elf`。

Flash 镜像大小必须是 QEMU 机型支持的大小。ESP32 机器目前支持 2 / 4 / 8 / 16 MB
的 flash 镜像；镜像太小或太大时 QEMU 会报 flash 型号错误。

## 2. 支持模拟的机型

### 2.1 QEMU (RISC-V) 11.1.4

`qemu-system-riscv64 -M help` 实际输出：

```
virt  sifive_u  sifive_e  spike  microchip-icicle-kit  shakti_c  k230
xiangshan-kunminghu  tt-atlantis  boston-aia  amd-microblaze-v-generic  none
```

`qemu-system-riscv32 -M help` 实际输出：

```
virt  sifive_e  sifive_u  spike  opentitan  amd-microblaze-v-generic  none
```

App 的下拉列表内置了常用项：

| 机型 | 架构 | 二进制 |
|---|---|---|
| `virt` | riscv64 / riscv32 | rv64 用 `qemu-system-riscv64`，rv32 用 `qemu-system-riscv32` |
| `sifive_u` | riscv64 | qemu-system-riscv64 |
| `sifive_e` | riscv32 | qemu-system-riscv32 |
| `spike` | riscv64 | qemu-system-riscv64 |
| `microchip-icicle-kit` | riscv64 | qemu-system-riscv64 |
| `shakti_c` | riscv64 | qemu-system-riscv64 |
| `k230` | riscv64 | qemu-system-riscv64 |
| `opentitan` | riscv32 | qemu-system-riscv32 |

**手填**：机型输入框可以输入上表之外的任何机器名（例如 `xiangshan-kunminghu`）。
架构按引擎清单推断；如果手动改 CPU，请保证与架构匹配（rv64/rv32）。

### 2.2 QEMU (ESP32 系列) 9.2.2-20261109

来自 Espressif QEMU 的机器定义：

| 机型 | 内核 | 架构 | 二进制 |
|---|---|---|---|
| `esp32` | Xtensa LX6 | xtensa | qemu-system-xtensa |
| `esp32s3` | Xtensa LX7 | xtensa | qemu-system-xtensa |
| `esp32c3` | RISC-V | riscv32 | qemu-system-riscv32 |
| `esp32c5` | RISC-V | riscv32 | qemu-system-riscv32 |
| `esp32c6` | RISC-V | riscv32 | qemu-system-riscv32 |
| `esp32c61` | RISC-V | riscv32 | qemu-system-riscv32 |
| `esp32h2` | RISC-V | riscv32 | qemu-system-riscv32 |
| `esp32h4` | RISC-V | riscv32 | qemu-system-riscv32 |
| `esp32p4` | RISC-V | riscv32 | qemu-system-riscv32 |

**当前 QEMU (ESP32 系列) 引擎不支持的芯片**（Espressif QEMU 分支里没有对应 machine）：

- ESP32-C2
- ESP32-S2
- ESP32-E22
- ESP32-S31（QEMU 分支没有该机型，改由下面的 ESP-EMU 引擎支持）

ESP32 QEMU 引擎的模拟范围（UART、SPI flash、GPIO、定时器、RNG、AES/SHA、GDMA 等）
取决于 Espressif QEMU 的实现；**WiFi、蓝牙、完整射频不模拟**。

### 2.3 ESP-EMU 1.6.0（含 ESP32-S31）

ESP-EMU 是 Espressif 官方模拟器，使用真实芯片 ROM 启动固件，
因此支持 QEMU 还没有的 **ESP32-S31**，也支持其他已模拟芯片：

| 芯片 | CPU | 已支持 |
|---|---|---|
| `esp32s31` | RV32IMAFC 双核 + LP 核 | ✅（本版本重点） |
| `esp32s3` | Xtensa LX7 双核 | ✅ |
| `esp32` | Xtensa LX6 双核 | ✅ |
| `esp32c3` | RV32IMC | ✅ |
| `esp32c5` | RV32IMAC | ✅ |
| `esp32c6` | RV32IMAC + LP 核 | ✅ |
| `esp32h2` | RV32IMAC | ✅ |
| `esp32p4` | RV32IMAFC 双核 | ✅ |

ESP-EMU 引擎：

- **音频**：`--i2s-wav` 把固件从 I2S 发出的数据录成 WAV，App 实时播放（跟随读取）。
  固件没有驱动 I2S 时没有声音；需要 microphone 回放可用自定义参数加 `--i2s-wav-in <file>`
- **画面（虚拟屏幕，无需重新编译 esp-emu）**：App 自动生成 board 文件并挂载官方虚拟外设，
  通过 `--control-tcp` 轮询 `part render` 解码显示
  - `esp32s31`：自动挂载官方 ESP-Mosaico 板（CO5300 480x480 AMOLED + CST9220 触摸 +
    ES8311 音频编解码器 + 电量计 + IMU），并生成 V1.2 板版本 eFuse 文件；
    需要 Mosaico BSP / Vibe Mode 固件才能点亮
  - 其它芯片：自动挂载 SSD1306 128x64 OLED（I2C 0x3C；引脚可在「高级参数」里改，
    留空按芯片默认：ESP32 21/22，S3/P4 8/9，C3/C5/C6/H2 5/6）；需要固件驱动 SSD1306
  - 固件没驱动对应屏幕外设时画面一直「等待画面」，关闭「启用 VNC 画面」可去掉虚拟外设
  - 高级用户可自带 board 文件：自定义参数加 `--cosim-board /path/board.json`，
    App 检测到后不再自动生成；part 名称自动发现（优先 display/oled/screen/lcd）
- 不是 QEMU，命令行选项也不同；App 会把「高级参数 / 自定义参数」原样追加给 esp-emu，
  例如 `--net user`、`--timeout 5s`、`--uart-tcp 127.0.0.1:5555`
- 运行 S31 固件：在 ESP-IDF 里 `idf.py set-target esp32s31 && idf.py build && idf.py merge-bin`，
  选择 ESP-EMU 引擎、机型 `esp32s31`，导入合并后的 `.bin`

ESP-EMU 由 Espressif 以 Apache-2.0 发布，本项目仅下载并原样打包其官方 aarch64 Linux
静态二进制。

## 3. 支持的外设

### 3.1 App 自动启用的外设

- **串口**：`-serial stdio`，UART 输出进入日志
- **画面**：RISC-V 引擎支持 VNC（`-vnc 127.0.0.1:<端口-5900>`，App 内嵌 RFB 客户端）
  ESP32 引擎默认关闭 VNC
- **音频**：仅 QEMU (RISC-V)：`-audiodev wav` + `-device virtio-sound-device`
- **磁盘**：通过自定义参数添加
- **BIOS / initrd**：仅 QEMU (RISC-V)

### 3.2 可用的 QEMU 设备（选自 `-device help`）

QEMU (RISC-V) 11.1.4 的 `virt` 机器上常用的设备：

| 类别 | 设备名 | 示例 |
|---|---|---|
| 网卡 | `virtio-net-device` | `-netdev user,id=net0 -device virtio-net-device,netdev=net0` |
| 网卡 (PCI) | `e1000`、`rtl8139`、`e1000e` | `-device e1000,netdev=net0` |
| 磁盘 | `virtio-blk-device` | `-drive file=/path/disk.img,format=raw,if=none,id=hd0 -device virtio-blk-device,drive=hd0` |
| 磁盘 (PCI) | `virtio-scsi-device` + `virtio-scsi-pci` | 需 PCI 总线（`virt` 有） |
| 串口 | `virtio-serial-device`、`virtserialport`、`virtconsole` | `-device virtio-serial-device -device virtconsole,chardev=…` |
| 随机数 | `virtio-rng-device` | `-device virtio-rng-device` |
| 显示 | `virtio-gpu-device`、`virtio-vga`、`VGA`、`bochs-display`、`ramfb` | `-device virtio-gpu-device` |
| 输入 | `virtio-keyboard-device`、`virtio-mouse-device`、`virtio-tablet-device` | 配合图形输出 |
| 共享目录 | `virtio-9p-device` | `-fsdev local,id=fsdev0,path=…,security_model=none -device virtio-9p-device,fsdev=fsdev0,mount_tag=host0` |
| 声卡 | `virtio-sound-device` | 需 `-audiodev` |
| RTC | `virtio-rtc-device` | `-device virtio-rtc-device` |
| 加解密 | `virtio-crypto-device` | `-device virtio-crypto-device` |
| IOMMU | `riscv-iommu-pci` | 需 PCI |

以上设备在 riscv64 和 riscv32 两个二进制中都存在（来自 `-device help` 实测）。
PCI 设备（`*-pci`、`e1000` 等）要求机型带 PCI 总线，例如 `virt`；`sifive_e`、
`spike` 等精简机型没有。

### 3.3 自定义外设 / 硬件

主界面 →「参数」→「高级参数（自定义外设 / 硬件）」展开后：

1. 点「添加设备 / 硬件」
2. 填**参数**（必须以 `-` 开头）和**值**
3. 保存后追加到 QEMU 命令行

支持任何以 `-` 开头的 QEMU 选项，例如：

```
-device virtio-net-device        virtio-net-device,netdev=net0
-netdev                          user,id=net0,hostfwd=tcp::2222-:22
-drive                           file=/path/disk.img,format=raw,if=none,id=hd0
-device                          virtio-blk-device,drive=hd0
-serial                          stdio
-chardev                         socket,id=ch0,path=/tmp/uart.sock,server=on,wait=off
-fsdev                           local,id=fs0,path=/path,security_model=none
-device                          virtio-9p-device,fsdev=fs0,mount_tag=host0
```

说明：

- 参数和值的拆分规则：值按空白切分，支持单/双引号包裹带空格的参数。
- 参数仅供本机引擎进程使用，不会经 shell 执行；所有参数直接传给 `ProcessBuilder`。
- 自定义参数追加在内置参数之后；重复参数以 QEMU 的行为为准（通常后者覆盖前者或报错）。
- 如果填了非法参数，启动时的报错会出现在日志中。
- 设备是否可用取决于机型与引擎版本；ESP32 机型可用的设备远少于 `virt`，
  请参考 Espressif QEMU 文档。
- **仅 QEMU 引擎**接受 `-device` / `-drive` 等 QEMU 参数；ESP-EMU 引擎的
  自定义参数是 esp-emu 自己的选项（如 `--net user`），不要把 QEMU 参数填给它。

## 4. 限制

- 仅支持 `arm64-v8a` Android 设备（Android 8.0+，`targetSdk 28`）
- 仅 RISC-V / Xtensa 用户态与系统模拟；不支持 ARM/x86 等目标
- VNC 画面与音频取决于固件是否初始化相应设备
- ESP32 的 WiFi/BLE 不模拟；外设覆盖以 Espressif QEMU 为准
- `targetSdk 28` 是为了允许执行 App 私有目录里的引擎二进制
