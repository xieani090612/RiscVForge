package dev.riscvforge.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * 播放 QEMU 写出的 wav 文件。
 *
 * QEMU 的 wav 后端会持续追加数据到同一个文件（不是 FIFO，因为 QEMU 会先写
 * 44 字节头再顺序写 PCM）。所以这里用"跟随读"：不断读文件尾部新增的字节，
 * 边读边喂给 AudioTrack。
 */
class AudioPlayer(private val wavPath: String) {

    private var track: AudioTrack? = null
    private var thread: Thread? = null
    private var running = false

    @Volatile var sampleRate = 44100; private set
    @Volatile var channels = 2; private set
    @Volatile var bitsPerSample = 16; private set

    fun start() {
        running = true
        thread = Thread {
            try {
                playLoop()
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; name = "AudioPlayer"; start() }
    }

    private fun playLoop() {
        val f = File(wavPath)
        // 等文件出现且有足够数据
        var waited = 0
        while (running && (!f.exists() || f.length() < 44)) {
            Thread.sleep(50); waited += 50
            if (waited > 5000) return
        }
        if (!running) return

        RandomAccessFile(f, "r").use { raf ->
            parseHeader(raf)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(
                    if (channels == 1) AudioFormat.CHANNEL_OUT_MONO
                    else AudioFormat.CHANNEL_OUT_STEREO
                )
                .build()
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4096)

            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = t
            t.play()

            val buf = ByteArray(minBuf)
            var pos = 44L
            while (running) {
                val len = f.length()
                if (len > pos) {
                    val avail = (len - pos).coerceAtMost(buf.size.toLong()).toInt()
                    raf.seek(pos)
                    raf.readFully(buf, 0, avail)
                    t.write(buf, 0, avail)
                    pos += avail
                } else {
                    Thread.sleep(10)
                }
            }
            runCatching { t.stop(); t.release() }
            track = null
        }
    }

    private fun parseHeader(raf: RandomAccessFile) {
        val hdr = ByteArray(44)
        raf.seek(0)
        raf.readFully(hdr)
        // "RIFF" ... "WAVE" ... "fmt "
        if (String(hdr, 0, 4) != "RIFF") return
        channels = (hdr[22].toInt() and 0xff) or ((hdr[23].toInt() and 0xff) shl 8)
        sampleRate = (hdr[24].toInt() and 0xff) or
                ((hdr[25].toInt() and 0xff) shl 8) or
                ((hdr[26].toInt() and 0xff) shl 16) or
                ((hdr[27].toInt() and 0xff) shl 24)
        bitsPerSample = (hdr[34].toInt() and 0xff) or ((hdr[35].toInt() and 0xff) shl 8)
        if (channels !in 1..2) channels = 2
        if (sampleRate !in 8000..192000) sampleRate = 44100
    }

    fun stop() {
        running = false
        runCatching { thread?.join(500) }
        runCatching { track?.pause(); track?.flush(); track?.release() }
        track = null
    }
}
