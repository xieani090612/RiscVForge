# 外加外设 / 硬件 JSON 规范（v1）

RiscVForge 支持直接导入 JSON 文件来描述「自定义模拟外设 / 硬件」，
无需在界面里一条条手填。

- 文件名：任意，建议 `.json`
- 编码：UTF-8
- 大小：≤ 64 KB
- 入口：主界面 →「参数」→「高级参数」→「导入 JSON」

## 1. 顶层结构

```json
{
  "schema": "riscvforge.peripherals.v1",
  "name": "virtio 网络",
  "description": "可选说明",
  "engines": ["qemu-riscv"],
  "machines": ["virt"],
  "args": [
    { "flag": "-netdev", "value": "user,id=net0,hostfwd=tcp::2222-:22" },
    { "flag": "-device", "value": "virtio-net-device,netdev=net0" }
  ]
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `schema` | string | 否 | 省略时按 `riscvforge.peripherals.v1` 处理；填写其它值会被拒绝 |
| `name` | string | 否 | 显示名，≤ 80 字符 |
| `description` | string | 否 | 说明，≤ 500 字符 |
| `engines` | string[] | 否 | 适用引擎 id；省略 = 所有引擎。导入时不匹配会报错 |
| `machines` | string[] | 否 | 适用机型（如 `virt`、`esp32c3`、`esp32s31`）；省略 = 所有机型 |
| `args` | object[] | **是** | 1..64 条参数；按顺序追加到命令行 |

### 1.1 `args` 每项

| 字段 | 类型 | 必填 | 限制 |
|---|---|---|---|
| `flag` | string | **是** | 1..64 字符；以 `-` 或 `--` 开头，后接字母开头的选项名，例如 `-device`、`-netdev`、`--net` |
| `value` | string | 否 | ≤ 1024 字符；不能包含 NUL、回车、换行 |

`flag` 正则：`^-{1,2}[A-Za-z][A-Za-z0-9_-]*$`

`value` 不需要写 shell 引号以外的转义；App 会把 `flag` 与 `value` 作为独立参数传给
子进程（不经过 shell）。`value` 内部用空格分隔的内容会按 QEMU 参数规则再次拆分，
带空格的路径请用单/双引号包住。

## 2. 引擎与机型过滤

- `engines` 中写的是引擎 id：
  - `qemu-riscv`：QEMU (RISC-V)
  - `qemu-esp`：QEMU (ESP32 系列)
  - `esp-emu`：ESP-EMU（含 ESP32-S31）
- 当前选中的引擎不在 `engines` 内，导入会被拒绝并提示。
- `machines` 匹配当前机型名；不匹配同样拒绝。
- 两个字段都省略表示通用；建议明确写出，避免把 QEMU 参数导入 ESP-EMU。

## 3. 参数合并规则

1. 解析成功后，JSON 的 `args` 追加到「高级参数」已有列表末尾。
2. 与已有条目 `(flag, value)` 完全相同的项会被去重，不重复添加。
3. 导入后自定义参数总数上限为 **128 条**；超过则整次导入失败，不作任何修改。
4. 导入结果会以 Snackbar 提示新增条数。
5. **当前版本的参数保存在本次 App 进程中**；杀掉 App 后清空。需要长期保存请用
   「保存参数预设」（路线图功能）。JSON 文件本身可以长期复用。

## 4. 引擎差异

### 4.1 QEMU (RISC-V) / QEMU (ESP32 系列)

JSON 参数会原样追加到 QEMU 命令行，所以使用 QEMU 选项：

```json
{
  "schema": "riscvforge.peripherals.v1",
  "name": "virtio-net + 端口转发",
  "engines": ["qemu-riscv"],
  "machines": ["virt"],
  "args": [
    { "flag": "-netdev", "value": "user,id=net0,hostfwd=tcp::2222-:22" },
    { "flag": "-device", "value": "virtio-net-device,netdev=net0" }
  ]
}
```

磁盘 + 9p 共享目录（路径必须是 App 能访问的绝对路径）：

```json
{
  "schema": "riscvforge.peripherals.v1",
  "name": "disk + 9p",
  "engines": ["qemu-riscv"],
  "args": [
    { "flag": "-drive", "value": "file=/data/user/0/dev.riscvforge.app/files/firmware/disk.img,format=raw,if=none,id=hd0" },
    { "flag": "-device", "value": "virtio-blk-device,drive=hd0" },
    { "flag": "-fsdev", "value": "local,id=fs0,path=/data/user/0/dev.riscvforge.app/files/firmware,security_model=none" },
    { "flag": "-device", "value": "virtio-9p-device,fsdev=fs0,mount_tag=host0" }
  ]
}
```

常用 QEMU 设备见 [SUPPORTED.md](SUPPORTED.md)。

### 4.2 ESP-EMU（含 ESP32-S31）

ESP-EMU 的命令行选项与 QEMU 不同，JSON 里应填 esp-emu 自己的选项，例如：

```json
{
  "schema": "riscvforge.peripherals.v1",
  "name": "S31 用户态网络",
  "engines": ["esp-emu"],
  "machines": ["esp32s31"],
  "args": [
    { "flag": "--net", "value": "user" }
  ]
}
```

其它常用选项：`--timeout 5s`、`--uart-tcp 127.0.0.1:5555`、`--exit-on READY`。
完整的 esp-emu 选项可用 `esp-emu --help` 查看。

> 不要把 QEMU 的 `-device` / `-drive` 等填给 ESP-EMU，它不识别这些选项。

## 5. 与 App 管理参数的关系

下列选项由 App 自动生成，**不建议**在 JSON 中再次填写；如果填写，追加参数会覆盖或与
App 生成的参数冲突，后果由使用者承担：

| 引擎 | 由 App 管理的选项 |
|---|---|
| `qemu-riscv` | `-machine`、`-cpu`、`-m`、`-smp`、`-kernel`、`-initrd`、`-bios`、`-append`、`-display`、`-vnc`、`-serial`、`-monitor`、`-audiodev` |
| `qemu-esp` | 同上的适用项，以及固件的 `-drive file=...mtd` / `-kernel` |
| `esp-emu` | `--chip`、`--firmware` |

外设建议只使用：`-device`、`-drive`、`-netdev`、`-chardev`、`-fsdev`、`-virtfs`、
`-object`、`-global`、`-nic`，或 ESP-EMU 的 `--net` / `--uart-tcp` 等。

## 6. 校验与报错

| 情况 | 提示 |
|---|---|
| 文件超过 64 KB | `JSON 文件超过 64KB` |
| 不是合法 JSON | `JSON 解析失败：…` |
| `schema` 不认识 | `不支持的 schema：…` |
| 缺 `args` / 空数组 | `缺少 args 数组` / `args 必须包含 1..64 项` |
| 某项不是对象 | `args[i] 必须是对象` |
| `flag` 非法 | `args[i].flag 格式非法：…` |
| `value` 含换行/NUL | `args[i].value 不能包含控制字符或换行` |
| 引擎或机型不匹配 | `此 JSON 仅适用于引擎 …，当前引擎是 …` |
| 合并后超过 128 条 | `自定义参数总数不能超过 128 条` |

任何失败都不会修改当前参数列表。

## 7. 安全说明

- JSON 在 App 本地解析，不会上传到任何服务器。
- 参数直接作为子进程参数传递，不经过 shell；但选项本身可以让 QEMU/esp-emu 访问
  本机文件或监听端口，因此**只导入自己编写或可信来源的 JSON**。
- App 不会执行 JSON 中的任何脚本 / 命令；只有 `flag` 和 `value` 字符串。

## 8. 版本

- 当前：`riscvforge.peripherals.v1`
- 后续若修改语义，会提升版本号；旧版本 JSON 仍按 v1 处理。
- 规范文件：本文件；入口代码 `app/src/main/java/dev/riscvforge/app/engine/PeripheralSpec.kt`
