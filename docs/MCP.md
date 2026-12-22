# MCP 服务器（供 Agent 连接）

RiscVForge 内嵌一个 MCP（Model Context Protocol）服务器，
Agent 可以直接连接并控制手机上的模拟器：查询状态、启动/停止固件、
读日志、发控制台输入、截取虚拟屏幕画面。

- 协议：MCP **Streamable HTTP**（JSON-RPC 2.0 over HTTP POST）
- 端点：`http://<地址>:<端口>/mcp`（默认端口 **9330**）
- 默认只监听 `127.0.0.1`（本机）；设置里可开关局域网监听与 Bearer Token
- 开关与端口：App → 设置 → 「MCP 服务器（供 Agent 连接）」

## 1. 连接方式

### 1.1 同一台手机上的 Agent

直接连 `http://127.0.0.1:9330/mcp`。

### 1.2 电脑上的 Agent（经 adb）

```bash
adb forward tcp:9330 tcp:9330
# 然后 Agent 连 http://127.0.0.1:9330/mcp
```

局域网方式：设置里打开「允许局域网连接」，Agent 连
`http://<手机IP>:9330/mcp`（建议先设置 Token）。

### 1.3 MCP 客户端配置示例

支持 Streamable HTTP 的 MCP 客户端（如较新的 Claude、Cline 等）：

```json
{
  "mcpServers": {
    "riscvforge": {
      "url": "http://127.0.0.1:9330/mcp",
      "headers": { "Authorization": "Bearer <token>" }
    }
  }
}
```

## 2. 协议细节

- `initialize` → 返回 `protocolVersion: 2025-06-18`、`capabilities.tools`、
  `serverInfo { name: "RiscVForge", version }`；响应头带 `Mcp-Session-Id`
  （之后原样带回即可，服务器不强校验）
- 通知（无 id）→ HTTP 202
- `tools/list` / `tools/call` / `ping` → JSON 响应
- 未实现的方法 → `-32601`；非法 JSON → HTTP 400 + `-32700`
- GET/DELETE `/mcp` → 405（本服务器不支持 SSE 推送，轮询 get_logs 即可）

## 3. 工具列表

| 工具 | 参数 | 说明 |
|---|---|---|
| `get_status` | — | 运行状态、引擎、机型、固件、PID、运行时长、画面状态 |
| `list_engines` | — | 引擎清单与安装状态（qemu-riscv / qemu-esp / esp-emu） |
| `list_firmware` | — | 已导入 App 私有目录的固件文件 |
| `start_emulation` | `firmwareName?` `machine?` `cpu?` `memoryMb?` `smp?` | 启动模拟；固件必须已导入，画面/音频开关沿用 App 当前配置 |
| `stop_emulation` | — | 停止 |
| `get_logs` | `lines?=200` | 控制台日志尾部（最多 1000 行） |
| `send_console_input` | `text` | 向固件控制台（stdin/UART）发送一行 |
| `screenshot` | — | 当前虚拟屏幕 / VNC 帧，返回 MCP image 内容（PNG） |
| `get_display_info` | — | 画面通道连接状态与分辨率 |

## 4. 典型流程

```
list_engines → list_firmware
→ start_emulation {firmwareName: "demo.bin", machine: "esp32s31"}
→ get_logs {lines: 100}                      # 轮询看启动输出
→ screenshot                                  # S31 虚拟屏幕画面（PNG）
→ send_console_input {text: "help"}          # 与固件交互
→ stop_emulation
```

## 5. 安全说明

- 服务器默认只绑定 127.0.0.1，外部设备连不上
- 开启局域网监听前务必设置 Token（HTTP 401 拒绝无 Token 请求）
- 工具只能操作 App 自身的模拟功能，不能访问 shell 或任意文件；
  固件文件必须先通过 App 界面导入
- App 进程被杀后 MCP 随之停止；重新打开 App 自动恢复

## 6. 已知限制

- 无 SSE 推送：日志靠轮询 `get_logs`
- 一次只有一个 App 界面实例：MCP 通过当前活跃的 MainViewModel 操作；
  App 完全退出（onCleared）后工具返回提示而非报错
- 会话不做持久化，服务器重启（改设置）后 `Mcp-Session-Id` 变化
