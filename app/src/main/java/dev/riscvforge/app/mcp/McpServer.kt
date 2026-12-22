package dev.riscvforge.app.mcp

import android.util.Log
import dev.riscvforge.app.settings.SettingsStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 内嵌 MCP（Model Context Protocol）服务器，供 Agent 连接控制模拟器。
 *
 * 传输：MCP "Streamable HTTP" —— 客户端 POST JSON-RPC 到 /mcp，
 * 服务器回单个 JSON 响应（通知回 202）；GET/DELETE /mcp 返回 405。
 * initialize 时下发 Mcp-Session-Id，之后原样带回即可（不强校验）。
 *
 * 默认只监听 127.0.0.1；设置里可开局域网并配 Bearer Token。
 */
object McpServer {

    private const val PROTOCOL_VERSION = "2025-06-18"
    private const val TAG = "McpServer"

    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    private val sessionId = AtomicReference<String?>(null)
    @Volatile private var running = false

    fun restart(settings: SettingsStore) {
        stop()
        if (!settings.mcpEnabled) {
            Log.i(TAG, "MCP disabled")
            return
        }
        val port = settings.mcpPort.coerceIn(1024, 65535)
        val addr = if (settings.mcpAllowLan) InetSocketAddress(port) else InetSocketAddress("127.0.0.1", port)
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(addr)
            serverSocket = ss
            running = true
            Log.i(TAG, "MCP listening on ${if (settings.mcpAllowLan) "0.0.0.0" else "127.0.0.1"}:$port")
            executor.execute {
                while (running) {
                    try {
                        val client = ss.accept()
                        executor.execute { handle(client, settings) }
                    } catch (e: Exception) {
                        if (running) Log.w(TAG, "accept: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "start failed: ${e.message}")
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    val isRunning: Boolean get() = running

    // ------------------------------------------------------------ HTTP

    private fun handle(socket: Socket, settings: SettingsStore) {
        try {
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            var contentLength = 0
            var auth = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val name = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    if (name == "content-length") contentLength = value.toIntOrNull() ?: 0
                    if (name == "authorization") auth = value
                }
            }
            val body = if (contentLength > 0) {
                val buf = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(buf, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                String(buf, 0, read, Charsets.UTF_8)
            } else ""

            if (path != "/mcp") {
                respond(socket, 404, """{"error":"not found"}""")
                return
            }
            if (settings.mcpToken.isNotBlank() && auth != "Bearer ${settings.mcpToken}") {
                respond(socket, 401, """{"error":"unauthorized"}""")
                return
            }
            when (method) {
                "POST" -> handlePost(socket, body)
                "GET", "DELETE" -> respond(socket, 405,
                    """{"error":"streaming not supported; POST JSON-RPC to /mcp"}""")
                else -> respond(socket, 405, """{"error":"method not allowed"}""")
            }
        } catch (e: Exception) {
            Log.w(TAG, "handle: ${e.message}")
            runCatching { respond(socket, 500, """{"error":"${e.message}"}""") }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun respond(socket: Socket, status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        val reason = when (status) {
            200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; 500 -> "Internal Server Error"
            else -> "OK"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        sb.append("Content-Type: application/json\r\n")
        sb.append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("Connection: close\r\n\r\n")
        sb.append(body)
        socket.getOutputStream().write(sb.toString().toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }

    // ------------------------------------------------------------ JSON-RPC

    private fun handlePost(socket: Socket, body: String) {
        val msg = try {
            JSONObject(body)
        } catch (e: Exception) {
            respond(socket, 400, rpcError(null, -32700, "Parse error"))
            return
        }
        val id = msg.opt("id")
        val rpcMethod = msg.optString("method")

        if (id == null || id == JSONObject.NULL) {
            respond(socket, 202, "")
            return
        }

        val result: JSONObject? = when (rpcMethod) {
            "initialize" -> {
                sessionId.compareAndSet(null, UUID.randomUUID().toString())
                JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put("serverInfo", JSONObject()
                        .put("name", "RiscVForge")
                        .put("version", "0.4.0"))
                    .put("instructions",
                        "RiscVForge Android 模拟器。用 tools 查询状态、启动/停止 " +
                        "RISC-V 与 ESP32 固件模拟、读日志、发控制台输入、截取虚拟屏幕画面。")
            }
            "tools/list" -> McpTools.toolsList()
            "tools/call" -> {
                val params = msg.optJSONObject("params") ?: JSONObject()
                McpTools.call(params.optString("name"), params.optJSONObject("arguments") ?: JSONObject())
            }
            "ping" -> JSONObject()
            else -> null
        }

        if (result == null) {
            respond(socket, 200, rpcError(id, -32601, "Method not found: $rpcMethod"))
            return
        }
        val resp = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)
        val headers = sessionId.get()?.let { mapOf("Mcp-Session-Id" to it) } ?: emptyMap()
        respond(socket, 200, resp.toString(), headers)
    }

    private fun rpcError(id: Any?, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()
}
