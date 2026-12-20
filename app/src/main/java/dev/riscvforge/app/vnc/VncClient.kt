package dev.riscvforge.app.vnc

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.util.zip.Inflater

/**
 * 极简 VNC (RFB 3.8) 客户端。
 *
 * 只实现显示所需的最小集合：
 *   - None 认证（本地回环，QEMU 未设密码时）
 *   - Raw / CopyRect 编码
 *   - ZRLE 之外的常用压缩不实现，回退到 Raw
 *
 * 为什么自己写而不引第三方库：RFB 协议本身不复杂，自己写可以精确控制
 * 重连、超时和内存，避免为一个小功能拖进几百 KB 依赖。
 */
class VncClient(
    private val host: String = "127.0.0.1",
    private val port: Int,
    private val password: String = "",
) {

    interface Listener {
        /** 收到一帧完整更新。pixels 是 ARGB_8888 格式，长度 = width*height。 */
        fun onFrame(pixels: IntArray, width: Int, height: Int)
        fun onError(message: String)
        fun onConnected(width: Int, height: Int)
    }

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null

    var width = 0; private set
    var height = 0; private set

    private var running = false
    private var thread: Thread? = null

    // 像素格式参数（服务端告知）
    private var bitsPerPixel = 32
    private var depth = 24
    private var bigEndian = false
    private var trueColour = true
    private var redMax = 255; private var greenMax = 255; private var blueMax = 255
    private var redShift = 16; private var greenShift = 8; private var blueShift = 0

    private var framebuffer = IntArray(0)

    fun connect(listener: Listener) {
        running = true
        thread = Thread {
            try {
                doConnect(listener)
            } catch (e: Exception) {
                if (running) listener.onError(e.message ?: "连接失败")
            }
        }.apply { isDaemon = true; start() }
    }

    private fun doConnect(listener: Listener) {
        val s = Socket(host, port).apply { tcpNoDelay = true; soTimeout = 0 }
        socket = s
        input = DataInputStream(s.getInputStream().buffered())
        output = DataOutputStream(s.getOutputStream())

        val ins = input!!
        val outs = output!!

        // ---- 版本握手
        val ver = ByteArray(12)
        ins.readFully(ver)
        val serverVer = String(ver)
        // 统一用 3.8
        outs.write("RFB 003.008\n".toByteArray()); outs.flush()

        // ---- 安全类型
        val numTypes = ins.readUnsignedByte()
        val types = ByteArray(numTypes); ins.readFully(types)
        val chosen = when {
            types.contains(1.toByte()) -> 1            // None
            types.contains(2.toByte()) && password.isNotEmpty() -> 2  // VNC Auth
            else -> throw IOException("服务端不支持无密码连接")
        }
        outs.writeByte(chosen); outs.flush()

        if (chosen == 2) doVncAuth(ins, outs)

        // ---- SecurityResult（3.8 下 None 也会发）
        if (chosen == 1 && serverVer >= "RFB 003.008") {
            val result = ins.readInt()
            if (result != 0) throw IOException("认证被拒绝")
        }

        // ---- ClientInit
        outs.writeByte(1); outs.flush()  // shared

        // ---- ServerInit
        width = ins.readUnsignedShort()
        height = ins.readUnsignedShort()
        val pf = ByteArray(16); ins.readFully(pf)
        bitsPerPixel = pf[0].toInt() and 0xff
        depth = pf[1].toInt() and 0xff
        bigEndian = pf[2].toInt() != 0
        trueColour = pf[3].toInt() != 0
        redMax = ((pf[4].toInt() and 0xff) shl 8) or (pf[5].toInt() and 0xff)
        greenMax = ((pf[6].toInt() and 0xff) shl 8) or (pf[7].toInt() and 0xff)
        blueMax = ((pf[8].toInt() and 0xff) shl 8) or (pf[9].toInt() and 0xff)
        redShift = pf[10].toInt() and 0xff
        greenShift = pf[11].toInt() and 0xff
        blueShift = pf[12].toInt() and 0xff
        val nameLen = ins.readInt()
        val name = ByteArray(nameLen); ins.readFully(name)

        framebuffer = IntArray(width * height)
        listener.onConnected(width, height)

        // 只请求 Raw 编码（最简单、最可靠）
        outs.writeByte(2); outs.writeByte(0); outs.writeShort(1)
        outs.writeInt(0)  // Raw
        outs.flush()

        // ---- 主循环
        while (running) {
            val msgType = ins.readUnsignedByte()
            when (msgType) {
                0 -> readFramebufferUpdate(ins, listener)
                1 -> readColourMap(ins)
                2 -> { /* bell */ }
                3 -> readServerCutText(ins)
                else -> throw IOException("未知消息类型 $msgType")
            }
            // 持续请求增量更新
            if (running) {
                outs.writeByte(3); outs.writeByte(1)  // FramebufferUpdateRequest, incremental
                outs.writeShort(0); outs.writeShort(0)
                outs.writeShort(width); outs.writeShort(height)
                outs.flush()
            }
        }
    }

    private fun doVncAuth(ins: DataInputStream, outs: DataOutputStream) {
        val challenge = ByteArray(16); ins.readFully(challenge)
        val response = DesVnc.encryptChallenge(password, challenge)
        outs.write(response); outs.flush()
        val result = ins.readInt()
        if (result != 0) throw IOException("VNC 密码错误")
    }

    private fun readFramebufferUpdate(ins: DataInputStream, listener: Listener) {
        ins.readUnsignedByte()  // padding
        val numRects = ins.readUnsignedShort()
        for (i in 0 until numRects) {
            val x = ins.readUnsignedShort()
            val y = ins.readUnsignedShort()
            val w = ins.readUnsignedShort()
            val h = ins.readUnsignedShort()
            val enc = ins.readInt()
            when (enc) {
                0 -> readRawRect(ins, x, y, w, h)
                1 -> readCopyRect(ins, x, y, w, h)
                else -> throw IOException("不支持的编码 $enc")
            }
        }
        listener.onFrame(framebuffer.copyOf(), width, height)
    }

    private fun readRawRect(ins: DataInputStream, x: Int, y: Int, w: Int, h: Int) {
        val bytesPerPixel = bitsPerPixel / 8
        val row = ByteArray(w * bytesPerPixel)
        for (yy in 0 until h) {
            ins.readFully(row)
            val baseY = y + yy
            if (baseY >= height) continue
            for (xx in 0 until w) {
                val px = x + xx
                if (px >= width) continue
                val off = xx * bytesPerPixel
                val color = readPixel(row, off, bytesPerPixel)
                framebuffer[baseY * width + px] = color
            }
        }
    }

    private fun readPixel(buf: ByteArray, off: Int, bpp: Int): Int {
        var raw = 0
        if (bigEndian) {
            for (i in 0 until bpp) raw = (raw shl 8) or (buf[off + i].toInt() and 0xff)
        } else {
            for (i in bpp - 1 downTo 0) raw = (raw shl 8) or (buf[off + i].toInt() and 0xff)
        }
        if (!trueColour) return raw or 0xff000000.toInt()
        val r = ((raw shr redShift) and redMax).let { scale(it, redMax) }
        val g = ((raw shr greenShift) and greenMax).let { scale(it, greenMax) }
        val b = ((raw shr blueShift) and blueMax).let { scale(it, blueMax) }
        return (0xff shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun scale(v: Int, max: Int): Int = if (max == 255) v else (v * 255 / max)

    private fun readCopyRect(ins: DataInputStream, x: Int, y: Int, w: Int, h: Int) {
        val sx = ins.readUnsignedShort()
        val sy = ins.readUnsignedShort()
        for (yy in 0 until h) {
            for (xx in 0 until w) {
                val dx = x + xx; val dy = y + yy
                val srcX = sx + xx; val srcY = sy + yy
                if (dx < width && dy < height && srcX < width && srcY < height) {
                    framebuffer[dy * width + dx] = framebuffer[srcY * width + srcX]
                }
            }
        }
    }

    private fun readColourMap(ins: DataInputStream) {
        ins.readUnsignedByte()
        ins.readUnsignedShort()
        val n = ins.readUnsignedShort()
        // 跳过 RGB 三元组
        repeat(n * 6) { ins.readByte() }
    }

    private fun readServerCutText(ins: DataInputStream) {
        ins.readFully(ByteArray(3))
        val len = ins.readInt()
        ins.readFully(ByteArray(len))
    }

    fun disconnect() {
        running = false
        runCatching { socket?.close() }
        socket = null
    }
}

/** VNC 认证用的 DES 加密（标准实现，QEMU 只在这条路径上用）。 */
private object DesVnc {
    fun encryptChallenge(password: String, challenge: ByteArray): ByteArray {
        val key = ByteArray(8)
        val pw = password.toByteArray(Charsets.ISO_8859_1)
        for (i in 0 until 8) key[i] = if (i < pw.size) pw[i] else 0
        // 按 VNC 规范做位反转
        for (i in 0 until 8) key[i] = reverseBits(key[i])
        return Des(key).encrypt(challenge)
    }

    private fun reverseBits(b: Byte): Byte {
        var v = b.toInt() and 0xff
        var r = 0
        repeat(8) { r = (r shl 1) or (v and 1); v = v shr 1 }
        return r.toByte()
    }
}

/** 最小 DES 实现，仅用于 VNC 认证。 */
private class Des(key: ByteArray) {
    private val subkeys = LongArray(16)

    init {
        val k = bytesToLong(key)
        val pc1 = permute(k, PC1, 64)
        var c = (pc1 ushr 28) and 0xFFFFFFFL
        var d = pc1 and 0xFFFFFFFL
        for (i in 0 until 16) {
            c = ((c shl SHIFTS[i]) or (c ushr (28 - SHIFTS[i]))) and 0xFFFFFFFL
            d = ((d shl SHIFTS[i]) or (d ushr (28 - SHIFTS[i]))) and 0xFFFFFFFL
            subkeys[i] = permute((c shl 28) or d, PC2, 56)
        }
    }

    fun encrypt(input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var i = 0
        while (i + 8 <= input.size) {
            var block = bytesToLong(input.copyOfRange(i, i + 8))
            block = permute(block, IP, 64)
            var l = (block ushr 32) and 0xFFFFFFFFL
            var r = block and 0xFFFFFFFFL
            for (round in 0 until 16) {
                val f = feistel(r, subkeys[round])
                val nl = r
                val nr = l xor f
                l = nl; r = nr
            }
            val pre = ((r and 0xFFFFFFFFL) shl 32) or (l and 0xFFFFFFFFL)
            val res = permute(pre, FP, 64)
            longToBytes(res).copyInto(out, i)
            i += 8
        }
        return out
    }

    private fun feistel(r: Long, subkey: Long): Long {
        val e = permute(r, E, 32) xor subkey
        var s = 0L
        for (i in 0 until 8) {
            val six = ((e ushr (42 - i * 6)) and 0x3F).toInt()
            val row = ((six and 0x20) shr 4) or (six and 1)
            val col = (six shr 1) and 0xF
            s = (s shl 4) or SBOX[i][row * 16 + col].toLong()
        }
        return permute(s, P, 32)
    }

    private fun permute(input: Long, table: IntArray, inBits: Int): Long {
        var out = 0L
        for (pos in table) {
            out = (out shl 1) or ((input ushr (inBits - pos)) and 1)
        }
        return out
    }

    private fun bytesToLong(b: ByteArray): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xff)
        return v
    }

    private fun longToBytes(v: Long): ByteArray {
        val b = ByteArray(8)
        for (i in 0 until 8) b[i] = ((v ushr (56 - i * 8)) and 0xff).toByte()
        return b
    }

    companion object {
        private val SHIFTS = intArrayOf(1,1,2,2,2,2,2,2,1,2,2,2,2,2,2,1)
        private val PC1 = intArrayOf(57,49,41,33,25,17,9,1,58,50,42,34,26,18,10,2,59,51,43,35,27,19,11,3,60,52,44,36,63,55,47,39,31,23,15,7,62,54,46,38,30,22,14,6,61,53,45,37,29,21,13,5,28,20,12,4)
        private val PC2 = intArrayOf(14,17,11,24,1,5,3,28,15,6,21,10,23,19,12,4,26,8,16,7,27,20,13,2,41,52,31,37,47,55,30,40,51,45,33,48,44,49,39,56,34,53,46,42,50,36,29,32)
        private val IP = intArrayOf(58,50,42,34,26,18,10,2,60,52,44,36,28,20,12,4,62,54,46,38,30,22,14,6,64,56,48,40,32,24,16,8,57,49,41,33,25,17,9,1,59,51,43,35,27,19,11,3,61,53,45,37,29,21,13,5,63,55,47,39,31,23,15,7)
        private val FP = intArrayOf(40,8,48,16,56,24,64,32,39,7,47,15,55,23,63,31,38,6,46,14,54,22,62,30,37,5,45,13,53,21,61,29,36,4,44,12,52,20,60,28,35,3,43,11,51,19,59,27,34,2,42,10,50,18,58,26,33,1,41,9,49,17,57,25)
        private val E = intArrayOf(32,1,2,3,4,5,4,5,6,7,8,9,8,9,10,11,12,13,12,13,14,15,16,17,16,17,18,19,20,21,20,21,22,23,24,25,24,25,26,27,28,29,28,29,30,31,32,1)
        private val P = intArrayOf(16,7,20,21,29,12,28,17,1,15,23,26,5,18,31,10,2,8,24,14,32,27,3,9,19,13,30,6,22,11,4,25)
        private val SBOX = arrayOf(
            intArrayOf(14,4,13,1,2,15,11,8,3,10,6,12,5,9,0,7,0,15,7,4,14,2,13,1,10,6,12,11,9,5,3,8,4,1,14,8,13,6,2,11,15,12,9,7,3,10,5,0,15,12,8,2,4,9,1,7,5,11,3,14,10,0,6,13),
            intArrayOf(15,1,8,14,6,11,3,4,9,7,2,13,12,0,5,10,3,13,4,7,15,2,8,14,12,0,1,10,6,9,11,5,0,14,7,11,10,4,13,1,5,8,12,6,9,3,2,15,13,8,10,1,3,15,4,2,11,6,7,12,0,5,14,9),
            intArrayOf(10,0,9,14,6,3,15,5,1,13,12,7,11,4,2,8,13,7,0,9,3,4,6,10,2,8,5,14,12,11,15,1,13,6,4,9,8,15,3,0,11,1,2,12,5,10,14,7,1,10,13,0,6,9,8,7,4,15,14,3,11,5,2,12),
            intArrayOf(7,13,14,3,0,6,9,10,1,2,8,5,11,12,4,15,13,8,11,5,6,15,0,3,4,7,2,12,1,10,14,9,10,6,9,0,12,11,7,13,15,1,3,14,5,2,8,4,3,15,0,6,10,1,13,8,9,4,5,11,12,7,2,14),
            intArrayOf(2,12,4,1,7,10,11,6,8,5,3,15,13,0,14,9,14,11,2,12,4,7,13,1,5,0,15,10,3,9,8,6,4,2,1,11,10,13,7,8,15,9,12,5,6,3,0,14,11,8,12,7,1,14,2,13,6,15,0,9,10,4,5,3),
            intArrayOf(12,1,10,15,9,2,6,8,0,13,3,4,14,7,5,11,10,15,4,2,7,12,9,5,6,1,13,14,0,11,3,8,9,14,15,5,2,8,12,3,7,0,4,10,1,13,11,6,4,3,2,12,9,5,15,10,11,14,1,7,6,0,8,13),
            intArrayOf(4,11,2,14,15,0,8,13,3,12,9,7,5,10,6,1,13,0,11,7,4,9,1,10,14,3,5,12,2,15,8,6,1,4,11,13,12,3,7,14,10,15,6,8,0,5,9,2,6,11,13,8,1,4,10,7,9,5,0,15,14,2,3,12),
            intArrayOf(13,2,8,4,6,15,11,1,10,9,3,14,5,0,12,7,1,15,13,8,10,3,7,4,12,5,6,11,0,14,9,2,7,11,4,1,9,12,14,2,0,6,10,13,15,3,5,8,2,1,14,7,4,10,8,13,15,12,9,0,3,5,6,11)
        )
    }
}
