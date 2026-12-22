package dev.riscvforge.app.vnc

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * ESP-EMU 虚拟屏幕客户端。
 *
 * 通过 esp-emu 的 --control-tcp 控制通道（一行命令一行回答）轮询
 * `part NAME render`，把虚拟屏幕（co5300 480x480 / ssd1306 128x64 等）
 * 的内容解码成 ARGB 帧交给 VncView。不需要重新编译 esp-emu。
 *
 * render 输出格式（来自 parts README）：
 *  - rgba-rows：8 字节头（firstRow/rowCount/width/height 各 u16 LE）+ RGBA 行
 *  - mono：w*h/8 字节，行优先、每行 w/8 字节、高位在左，1 为亮
 */
class EmuDisplayClient(
    private val port: Int,
    private val preferredPart: String = "",
    private val pollIntervalMs: Long = 300,
    private val listener: Listener,
) {
    interface Listener {
        fun onFrame(pixels: IntArray, width: Int, height: Int)
        fun onConnected(width: Int, height: Int)
        fun onError(message: String)
    }

    @Volatile private var stopped = false
    private var socket: Socket? = null

    fun connect() {
        thread(name = "emu-display") {
            try {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", port), 8000)
                s.soTimeout = 8000
                socket = s
                run(s)
            } catch (e: Exception) {
                if (!stopped) listener.onError(e.message ?: "连接失败")
            }
        }
    }

    fun stop() {
        stopped = true
        runCatching { socket?.close() }
    }

    private fun run(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
        val writer = PrintWriter(socket.outputStream, true)

        fun cmd(line: String): String {
            writer.println(line)
            return reader.readLine() ?: throw IllegalStateException("esp-emu 控制通道已关闭")
        }

        // 1. 找到能画图的 part
        val listReply = cmd("part list")
        val names = listReply.removePrefix("ok").trim().split(' ').filter { it.isNotEmpty() }
        if (names.isEmpty()) {
            listener.onError("esp-emu 没有挂载任何虚拟外设")
            return
        }
        val order = buildList {
            if (preferredPart.isNotEmpty()) add(preferredPart)
            addAll(listOf("display", "oled", "screen", "lcd"))
            addAll(names)
        }.distinct()
        var part = ""
        var width = 0
        var height = 0
        var format = ""
        outer@ for (candidate in order) {
            if (candidate !in names) continue
            val state = runCatching { cmd("part $candidate state") }.getOrDefault("")
            if (state.startsWith("ok") && state.contains("format=")) {
                part = candidate
                width = Regex("width=(\\d+)").find(state)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                height = Regex("height=(\\d+)").find(state)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                format = Regex("format=([a-z0-9-]+)").find(state)?.groupValues?.get(1) ?: ""
                break@outer
            }
        }
        if (part.isEmpty() || width <= 0 || height <= 0) {
            listener.onError("没有可显示的虚拟屏幕（固件需要驱动虚拟屏幕外设）")
            return
        }

        listener.onConnected(width, height)
        Log.i("EmuDisplay", "part=$part ${width}x${height} format=$format")

        val frame = IntArray(width * height) // 默认全黑（0x00000000 → 透明黑，改为不透明黑）
        java.util.Arrays.fill(frame, 0xFF000000.toInt())
        var dirty = false

        while (!stopped) {
            val reply = runCatching { cmd("part $part render") }.getOrElse {
                if (!stopped) listener.onError("esp-emu 控制通道中断")
                return
            }
            if (reply.startsWith("ok") && reply.length > 3) {
                val bytes = hexDecode(reply.substring(3).trim())
                when (format) {
                    "rgba-rows" -> {
                        if (bytes.size >= 8) {
                            val firstRow = le16(bytes, 0)
                            val rowCount = le16(bytes, 2)
                            val w = le16(bytes, 4)
                            val rows = (bytes.size - 8) / (w * 4)
                            val count = minOf(rowCount, rows, height - firstRow)
                            for (r in 0 until count) {
                                var off = 8 + r * w * 4
                                val base = (firstRow + r) * width
                                for (x in 0 until minOf(w, width)) {
                                    frame[base + x] =
                                        (0xFF shl 24) or
                                        ((bytes[off].toInt() and 0xFF) shl 16) or
                                        ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                                        (bytes[off + 2].toInt() and 0xFF)
                                    off += 4
                                }
                            }
                            dirty = true
                        }
                    }
                    "mono" -> {
                        if (bytes.size >= (width + 7) / 8 * height) {
                            for (y in 0 until height) {
                                val rowBase = y * ((width + 7) / 8)
                                for (x in 0 until width) {
                                    val b = bytes[rowBase + x / 8].toInt() and 0xFF
                                    val bit = (b shr (7 - x % 8)) and 1
                                    frame[y * width + x] =
                                        if (bit == 1) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
                                }
                            }
                            dirty = true
                        }
                    }
                }
                if (dirty) {
                    listener.onFrame(frame.copyOf(), width, height)
                    dirty = false
                }
            }
            try {
                Thread.sleep(pollIntervalMs)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun hexDecode(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        var i = 0
        var o = 0
        while (i + 1 < hex.length) {
            out[o++] = ((Character.digit(hex[i], 16) shl 4) or Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return out
    }
}
