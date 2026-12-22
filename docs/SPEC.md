# RiscVForge 规范（v0.3.0）

本规范描述引擎包、下载源、命令行生成、配置、界面与发布约定。
新增引擎或扩展功能时应遵守。

## 1. 引擎包规范

### 1.1 引擎 id 与产物文件名

| 引擎 id | 分支 | 版本 | 产物 zip | 内置二进制 |
|---|---|---|---|---|
| `qemu-riscv` | 官方 QEMU | 11.1.4 | `riscvforge-engine-arm64-v8a.zip` | `qemu-system-riscv64`、`qemu-system-riscv32` |
| `qemu-esp` | Espressif QEMU | 9.2.2-20261109 | `riscvforge-esp-engine-arm64-v8a.zip` | `qemu-system-riscv32`、`qemu-system-xtensa` |
| `esp-emu` | Espressif ESP-EMU | 1.6.0 | `riscvforge-espemu-engine-arm64-v8a.zip` | `esp-emu`（静态 aarch64 Linux 可执行文件，官方发布二进制原样打包） |

发布地址固定为：

```
https://github.com/xieani090612/RiscVForge/releases/latest/download/<产物 zip>
```

### 1.2 zip 结构

zip 根目录直接是 `bin/` 和 `share/`，**不能**再套一层目录：

```
<engine>.zip
├── bin/
│   ├── qemu-system-riscv64      # qemu-riscv
│   ├── qemu-system-riscv32
│   ├── qemu-system-xtensa       # qemu-esp
│   ├── esp-emu                  # esp-emu（单文件静态二进制）
│   └── ...
├── share/esp-emu/LICENSE        # esp-emu 的 Apache-2.0 许可
└── share/qemu/
    ├── opensbi-riscv64-generic-fw_dynamic.bin
    ├── opensbi-riscv32-generic-fw_dynamic.bin
    └── keymaps/
```

- QEMU 引擎文件名必须是 `qemu-system-<arch>`；esp-emu 引擎为 `bin/esp-emu`；
  解压后 App 会补上可执行位（`bin/` 下任意常规文件都会被设为可执行，且至少要有 1 个）
- 解压后至少存在一个 `qemu-system-*`，否则安装失败（`引擎包里没有 qemu-system-* 二进制`）
- 解压使用 `ZipInputStream`，禁止 `..` 路径穿越
- 安装目录：`files/engines/<engineId>/`；成功后写入 `.installed` 标记
- APK 可内置引擎包于 `assets/engine/<产物 zip>`，首次启动且未安装时自动安装

### 1.3 体积与依赖

- 产物 zlib 压缩，约 11 MB（RISC-V）/ 15 MB（ESP32）
- 动态库只依赖 Android 系统自带的 `libz`、`libm`、`libdl`、`libc` 等；
  不得依赖 `libfdt.so` 等未打包库（libfdt 必须静态链接）
- ABI：`arm64-v8a`；API 28；NDK r27b

### 1.4 引擎构建

```bash
# QEMU (RISC-V)
ANDROID_NDK=/path/to/ndk ./engine/build-android.sh ./engine/out

# QEMU (ESP32)
QEMU_FLAVOR=espressif QEMU_VERSION=9.2.2 ESP_TAG=esp-develop-9.2.2-20261109 \
ANDROID_NDK=/path/to/ndk ./engine/build-android.sh ./engine/out
```

- 依赖库（glib、pixman、libjpeg、dtc/libfdt、pcre2）由 `engine/build-deps.sh` 交叉编译
- 补丁：Termux 的 QEMU Android 兼容补丁 + 本仓库的 `patch-qemu-rt.py`（跳过 librt）
- CI 缓存 key 必须包含 `build-android.sh`、`build-deps.sh`、`patch-*.py`

## 2. 下载源规范

设置项 `downloadSourceId` 与 `customSourcePrefix` 存储在
SharedPreferences `riscvforge.settings`。

内置源：

| id | 前缀 |
|---|---|
| `github` | 空（直连 GitHub） |
| `gh-proxy.com` | `https://gh-proxy.com/` |
| `gh-proxy.org` | `https://gh-proxy.org/` |
| `ghfast.top` | `https://ghfast.top/` |
| `ghproxy.net` | `https://ghproxy.net/` |
| `custom` | 用户填写的任意前缀 |

解析规则：

```
最终地址 = 前缀 + 原始 GitHub 地址      （前缀为空 => 原始地址）
示例：https://gh-proxy.com/https://github.com/xieani090612/RiscVForge/releases/latest/download/riscvforge-engine-arm64-v8a.zip
```

- 前缀末尾的 `/` 会被规范化（没有则补一个）
- 下载失败时提示「HTTP 状态码 + 来源域名」，并提示到设置换源重试
- 不在代码里写死任何第三方代理的可用性；用户可随时增删源、改自定义前缀

## 3. 命令行生成规范

`QemuProcess.buildCommand(binary, cfg, engine)`：

### 3.1 QEMU (RISC-V)

```
<binary> -machine <machine> -cpu <cpu> -m <memoryMb>M [-smp <n>]
         [-bios <biosPath>] [-kernel <firmwarePath>]
         [-initrd <initrdPath>] [-append <kernelCmdline>]
         -display none [-vnc 127.0.0.1:<vncPort-5900>[,password=on]]
         [-audiodev wav,id=snd0,path=<audioPath>]
         [-device virtio-sound-device,audiodev=snd0,streams=1]
         -serial stdio|null
         [-drive file=...,format=...,if=...[,readonly=on]]...
         <customArgs 展开>...
         <extraArgs 展开>...
         -monitor none
```

### 3.2 ESP-EMU

```
<bin/esp-emu> --chip <chip> --firmware <firmwarePath>
              [--i2s-wav <audioPath>]
              [--control-tcp 127.0.0.1:<vncPort>]
              [--cosim-board <boardPath>] [--efuse <efusePath>]
              [<customArgs 展开>...] [<extraArgs 展开>...]
```

- `--i2s-wav`：audioEnabled 时输出会话目录 audio.wav，AudioPlayer 跟随播放
- `--control-tcp` + `--cosim-board`：vncEnabled 时启用虚拟屏幕；board 文件由 App 生成：
  - `esp32s31` → 官方 Mosaico 板（co5300/cst9220/bq27220/es8311/bmi270，官方引脚）+
    V1.2 eFuse 文件；wasm 模块来自引擎 `share/esp-emu/parts/`
  - 其它 → SSD1306 OLED 板，引脚取 `emuSdaPin`/`emuSclPin`（0 = 芯片默认：
    ESP32 21/22、S3/P4 8/9、C3/C5/C6/H2 5/6）
  - 用户自定义参数里已有 `--cosim-board` 时不再自动生成
- 画面解码：控制通道 `part <名> render`，按 part state 里的 format 解码
  （`rgba-rows`：8 字节头 + RGBA 行；`mono`：位图），转 ARGB 交给 VncView

- `chip` = `cfg.machine`（`esp32s31` / `esp32s3` / `esp32` / `esp32c3` /
  `esp32c5` / `esp32c6` / `esp32h2` / `esp32p4`）
- 固件必须是合并后的 flash 镜像（`.bin` 或 `.hex`）；App 在启动前校验扩展名
- 不生成 QEMU 参数：无 `-machine`、`-serial`、`-drive`、`-initrd`、`-append`
- 画面不是 VNC 协议，是 esp-emu 控制通道轮询；App 复用同一开关（「启用 VNC 画面」）
- 需要真实 ROM（esp-emu 内置，无需额外文件）

### 3.3 QEMU (ESP32)

```
<binary> -machine <machine>
         (.bin) -drive file=<firmwarePath>,if=mtd,format=raw
         (.elf) -kernel <firmwarePath>
         [-bios <biosPath>]
         -display none [-vnc 127.0.0.1:<vncPort-5900>]
         -serial stdio|null
         [-drive ...]...
         <customArgs 展开>...
         <extraArgs 展开>...
         -monitor none
```

ESP32 注意：

- 不传 `-cpu`、`-m`、`-smp`、`-initrd`、`-append`
- 不启用音频（即使 UI 开关为 true 也忽略）
- 固件以 `.bin` 结尾（不区分大小写）按整片 flash 镜像处理，其余按 ELF 处理
- 运行架构由机型决定：`esp32`/`esp32s3` → `qemu-system-xtensa`，
  其余 `esp32*` → `qemu-system-riscv32`

### 3.4 参数拆分

- `extraArgs` 和 `customArgs.value` 按空白拆分，支持 `'...'` 与 `"..."` 引号
- `customArgs.flag` 必须以 `-` 开头，否则 UI 拒绝添加
- 参数直接传给 `ProcessBuilder`，不经过 shell

### 3.5 进程环境

```
QEMU_DATADIR = <engineDir>/share/qemu
HOME         = filesDir
TMPDIR       = cacheDir
LD_LIBRARY_PATH = <engineDir>/lib
cwd          = <engineDir>
```

## 4. 配置（RunConfig）规范

| 字段 | 默认 | 说明 |
|---|---|---|
| `machine` | `virt`（RISC-V）/ `esp32c3`（ESP） | QEMU `-machine` |
| `arch` | `riscv64` | `riscv64` / `riscv32` / `xtensa`，决定选哪个二进制 |
| `cpu` | `rv64` | RISC-V 引擎使用；ESP 不使用 |
| `memoryMb` | `256` | RISC-V 引擎使用 |
| `smp` | `1` | >1 才传 `-smp` |
| `firmwarePath` | `""` | 主固件 |
| `biosPath` | `""` | 可选 |
| `initrdPath` | `""` | 可选，仅 RISC-V |
| `kernelCmdline` | `""` | 可选，仅 RISC-V |
| `vncEnabled` | RISC-V `true`，ESP `false` | |
| `vncPort` | `5900` | host 端口 = `5900 + display` |
| `vncPassword` | `""` | 非空时加 `password=on` |
| `audioEnabled` | `false` | 仅 RISC-V |
| `audioPath` | `""` | 空则写入会话目录 `audio.wav` |
| `serialToStdout` | `true` | |
| `extraArgs` | `""` | 原样追加 |
| `customArgs` | `[]` | `(flag, value)` 列表 |
| `drives` | `[]` | 结构化磁盘配置（当前 UI 未暴露，可用自定义参数） |

切换引擎时重置机型为该引擎默认机型，并按架构重置 `arch`/`cpu`；
ESP QEMU 与 ESP-EMU 引擎自动关闭 VNC/音频开关。

## 5. 机型与二进制选择规范

```
binaryFor(engineId, machine, arch):
  1. 在 engine.machines 中找 (id == machine 且 arch 匹配)
  2. 否则找 arch 匹配的第一个机型
  3. 否则用引擎默认机型
  4. 返回 files/engines/<id>/bin/<该机型的 binary>（需存在且可执行）
```

- 机型下拉列表来自 `EngineCatalog`；输入框可手填 `<machine>` 之外的名字
- 手填后按 engine 清单推断 `arch`；推断不到则保持当前 arch

## 6. 界面规范

- 框架：Material 3（`Theme.Material3.DayNight.NoActionBar`），组件来自
  Material Components for Android（Apache-2.0）
- 图标：Material Symbols（Apache-2.0），矢量 `drawable/ic_*.xml`，
  每个文件注释标注原名与来源；启动图标前景使用 `memory`
- 主界面顶部：标题栏（主题切换、设置入口）+ Tab：**运行** / **参数**
  - 点击 Tab 必须真正切换页面
- 运行页：引擎卡片（当前引擎、状态、选择引擎、下载引擎）→ 启动/停止 →
  状态文本 → 画面（VNC）→ 日志（打包分享）
- 参数页：固件 → 机器参数 → 显示与输出 → 可选文件 →
  **高级参数（默认折叠，点击展开/折叠）**：额外参数 + 自定义外设/硬件列表
- 「选择引擎」弹窗列出所有引擎及安装状态；未安装引擎也可选，随后提示下载
- 下载引擎：进度条 0..100、进度文字、开始/完成/失败 Snackbar 或 Toast
- 设置页：外观（跟随系统/浅色/深色）、下载源（含自定义前缀）、
  引擎管理（每个引擎的下载/删除/设为默认、状态、进度）、关于
- 明暗主题立即生效并持久化到设置
- 所有操作结果都应有可见提示，不能静默失败

## 7. 固件导入规范

- 通过 SAF 选择文件，复制到 `files/firmware/<安全文件名>`，不依赖存储权限
- 文件名：`/`、`\` 替换为 `_`，截断到 120 字符
- 保存绝对路径到配置；日志元信息记录引擎、固件、机器、CPU、内存、SMP、状态

## 8. 发布规范

- `versionCode` 递增；`versionName` 采用 `0.2.0` 形式
- tag `v*` 触发 Release，上传 APK 与两个引擎 zip
- APK 使用 v3 签名；无签名 secret 时自动生成临时签名，保证可安装
- CI 任务：`engine`（RISC-V）、`engine-esp`（ESP32）、`apk`、`release`

## 9. 自定义外设 / 硬件规范

- 表单字段：参数（必须 `-` 开头）、值（可为空）
- 显示为列表，支持删除；随配置传给引擎
- 语义：`-device`、`-drive`、`-netdev`、`-chardev`、`-serial`、`-fsdev`、
  `-virtfs`、`-object`、`-machine` 相关等所有 QEMU 选项
- 不建议填会抢占 App 管理参数的选项（`-serial stdio`、`-display`、`-vnc` 等），
  若填写以用户自定义为准（追加在后，QEMU 可能报重复错）
- 设备名必须在引擎的 `-device help` 中存在；文档 `docs/SUPPORTED.md` 给出常用列表
- **JSON 导入**：高级参数页的「导入 JSON」按 `docs/PERIPHERALS_JSON.md`（v1）解析，
  校验 `schema` / `engines` / `machines` / `args`，追加并去重，单个文件最多 64 条、
  合并后总数最多 128 条；任何校验失败都不修改现有参数
- JSON 参数只在本次进程内保存（参数预设持久化属于路线图功能）

## 10. 验收清单

- [ ] `assembleRelease` 通过；APK 安装后图标/明暗主题正常
- [ ] 运行/参数 Tab 切换有效；高级参数默认折叠
- [ ] 选择引擎弹窗可用；未安装时显示下载入口
- [ ] 设置页可切换主题、下载源、下载/删除/设默认引擎
- [ ] 下载有进度和成功/失败提示
- [ ] QEMU RISC-V 引擎在 Android 上可执行（`qemu-system-riscv64 --version`）
- [ ] ESP32 引擎包含 `qemu-system-xtensa` 与 `qemu-system-riscv32`
- [ ] ESP-EMU 引擎包含可执行的 `esp-emu`，支持 `esp32s31` 芯片
- [ ] 暗色模式下菜单 / 返回 / 折叠 / 删除图标可见；启动图标居中
- [ ] BOTH 引擎 zip 上传到 Release
