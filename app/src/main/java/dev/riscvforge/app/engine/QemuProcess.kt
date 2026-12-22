package dev.riscvforge.app.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 一次模拟运行的完整配置。所有字段都能在 UI 里改。 */
data class RunConfig(
    // 机器
    val machine: String = "virt",
    val arch: String = "riscv64",
    val cpu: String = "rv64",
    val memoryMb: Int = 256,
    val smp: Int = 1,

    // 固件
    val firmwarePath: String = "",       // -kernel 指向的文件
    val biosPath: String = "",           // -bios，空则不传
    val initrdPath: String = "",

    // 内核命令行
    val kernelCmdline: String = "",

    // 显示
    val vncEnabled: Boolean = true,
    val vncPort: Int = 5900,
    val vncPassword: String = "",

    // 音频
    val audioEnabled: Boolean = false,
    val audioPath: String = "",          // wav 输出路径，空则由运行时自动分配

    // 串口
    val serialToStdout: Boolean = true,

    // 额外参数（高级用户手填）
    val extraArgs: String = "",

    // 自定义外设 / 硬件：每条对应一组 "-flag value"
    val customArgs: List<CustomArg> = emptyList(),

    // ESP-EMU 专用（运行时生成，不持久化）
    val emuBoardPath: String = "",
    val emuEfusePath: String = "",
    // 虚拟屏幕 I2C 引脚（0 = 按芯片默认）
    val emuSdaPin: Int = 0,
    val emuSclPin: Int = 0,

    // 驱动器
    val drives: List<DriveConfig> = emptyList(),
)

/** 一条自定义的 QEMU 参数，例如 flag="-device", value="virtio-net-device,netdev=net0" */
data class CustomArg(
    val flag: String = "-device",
    val value: String = "",
)

data class DriveConfig(
    val imagePath: String,
    val format: String = "raw",
    val iface: String = "virtio",
    val readOnly: Boolean = false,
)

/** 运行状态。 */
sealed class RunState {
    data object Idle : RunState()
    data class Starting(val cmd: String) : RunState()
    data class Running(val pid: Long, val startedAt: Long) : RunState()
    data class Exited(val code: Int, val signal: Int, val durationMs: Long) : RunState()
    data class Failed(val message: String) : RunState()
}

/**
 * 管理 QEMU 子进程的完整生命周期。
 *
 * 日志按行流式输出（StateFlow 保留全量给 UI 展示，SharedFlow 给实时消费者）。
 * 关键设计：所有日志同时落盘到 files/logs/<session>/，方便打包下载。
 */
class QemuProcess(private val context: Context) {

    private var process: Process? = null

    private val _state = MutableStateFlow<RunState>(RunState.Idle)
    val state: StateFlow<RunState> = _state

    /** 全量日志行（UI 用）。最多保留 MAX_LOG_LINES 行防止 OOM。 */
    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines

    /** 增量日志（实时订阅用）。 */
    private val _logStream = MutableSharedFlow<String>(extraBufferCapacity = 512)
    val logStream: SharedFlow<String> = _logStream

    private var sessionDir: File? = null
    private var logFile: File? = null
    /** 本次运行的音频输出文件（若启用）。 */
    var audioFile: File? = null
        private set
    private var startedAt = 0L
    private var readerThread: Thread? = null

    val currentLogDir: File? get() = sessionDir

    /** 组装命令行。抽出来便于单测和 UI 预览。 */
    fun buildCommand(
        binary: File,
        cfg: RunConfig,
        engine: EngineInfo = EngineCatalog.QEMU_RISCV,
    ): List<String> {
        val cmd = mutableListOf(binary.absolutePath)

        if (engine.isEspEmu) {
            // ESP-EMU：使用真实芯片 ROM；--firmware 是合并后的 flash 镜像（raw .bin / Intel HEX）
            cmd += listOf("--chip", cfg.machine.ifBlank { engine.defaultMachine.id })
            if (cfg.firmwarePath.isNotBlank()) cmd += listOf("--firmware", cfg.firmwarePath)

            // 音频：--i2s-wav 把固件从 I2S 发出的数据录成 wav，AudioPlayer 跟随播放
            if (cfg.audioEnabled) {
                val path = cfg.audioPath.ifBlank { "/dev/null" }
                cmd += listOf("--i2s-wav", path)
            }

            // 画面：--control-tcp 控制通道 + --cosim-board 虚拟屏幕（不重新编译 esp-emu）
            if (cfg.vncEnabled) {
                cmd += listOf("--control-tcp", "127.0.0.1:${cfg.vncPort}")
                if (cfg.emuBoardPath.isNotBlank()) cmd += listOf("--cosim-board", cfg.emuBoardPath)
                if (cfg.emuEfusePath.isNotBlank()) cmd += listOf("--efuse", cfg.emuEfusePath)
            }

            cfg.customArgs.forEach { arg ->
                val flag = arg.flag.trim()
                if (flag.startsWith("-")) {
                    cmd += flag
                    if (arg.value.isNotBlank()) cmd += splitArgs(arg.value)
                }
            }
            if (cfg.extraArgs.isNotBlank()) cmd += splitArgs(cfg.extraArgs)
            return cmd
        }

        cmd += listOf("-machine", cfg.machine.ifBlank { engine.defaultMachine.id })

        if (engine.isEsp) {
            // Espressif 分支的 esp32* 机器没有 -cpu / -m / -smp，也不支持 bios/initrd/append。
            // .bin 是整片 SPI flash 镜像（合并后的 flash 镜像），挂到 mtd 上启动；
            // .elf 直接作为 kernel 载入（Espressif 分支在机器里用 load_elf 加载）。
            val fw = cfg.firmwarePath
            if (fw.isNotBlank()) {
                if (fw.endsWith(".bin", ignoreCase = true)) {
                    cmd += listOf("-drive", "file=$fw,if=mtd,format=raw")
                } else {
                    cmd += listOf("-kernel", fw)
                }
            }
            if (cfg.biosPath.isNotBlank()) cmd += listOf("-bios", cfg.biosPath)
        } else {
            cmd += listOf("-cpu", cfg.cpu)
            cmd += listOf("-m", "${cfg.memoryMb}M")
            if (cfg.smp > 1) cmd += listOf("-smp", cfg.smp.toString())

            if (cfg.biosPath.isNotBlank()) cmd += listOf("-bios", cfg.biosPath)
            if (cfg.firmwarePath.isNotBlank()) cmd += listOf("-kernel", cfg.firmwarePath)
            if (cfg.initrdPath.isNotBlank()) cmd += listOf("-initrd", cfg.initrdPath)
            if (cfg.kernelCmdline.isNotBlank()) cmd += listOf("-append", cfg.kernelCmdline)
        }

        // 显示：VNC 服务，由 App 内嵌客户端连接
        if (cfg.vncEnabled) {
            val vncArg = if (cfg.vncPassword.isNotBlank())
                "127.0.0.1:${cfg.vncPort - 5900},password=on"
            else
                "127.0.0.1:${cfg.vncPort - 5900}"
            cmd += listOf("-display", "none", "-vnc", vncArg)
        } else {
            cmd += listOf("-display", "none")
        }

        // 音频：wav 后端写文件，AudioPlayer 跟随读取
        if (cfg.audioEnabled && engine.supportsAudio) {
            val path = cfg.audioPath.ifBlank { "/dev/null" }
            // streams=1 只启用输出方向：wav 后端不支持录音，不加会刷警告
            cmd += listOf("-audiodev", "wav,id=snd0,path=$path")
            cmd += listOf("-device", "virtio-sound-device,audiodev=snd0,streams=1")
        }

        // 串口：固件 UART 输出到 stdout，被我们捕获成日志
        if (cfg.serialToStdout) {
            cmd += listOf("-serial", "stdio")
        } else {
            cmd += listOf("-serial", "null")
        }

        cfg.drives.forEach { d ->
            val ro = if (d.readOnly) ",readonly=on" else ""
            cmd += listOf(
                "-drive",
                "file=${d.imagePath},format=${d.format},if=${d.iface}$ro"
            )
        }

        // 自定义外设 / 硬件（-device / -drive / -netdev / -chardev ...）
        cfg.customArgs.forEach { arg ->
            val flag = arg.flag.trim()
            if (flag.startsWith("-")) {
                cmd += flag
                if (arg.value.isNotBlank()) cmd += splitArgs(arg.value)
            }
        }

        if (cfg.extraArgs.isNotBlank()) {
            // 简单按空格切分，支持引号
            cmd += splitArgs(cfg.extraArgs)
        }

        // 始终不开图形加速相关，Android 上没有
        cmd += listOf("-monitor", "none")
        return cmd
    }

    private fun splitArgs(s: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (c in s) {
            when {
                quote != null && c == quote -> quote = null
                quote != null -> cur.append(c)
                c == '"' || c == '\'' -> quote = c
                c.isWhitespace() -> if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    suspend fun start(
        binary: File,
        cfg: RunConfig,
        engine: EngineInfo = EngineCatalog.QEMU_RISCV,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (process?.isAlive == true) {
            return@withContext Result.failure(IllegalStateException("已有实例在运行"))
        }

        runCatching {
            // 建日志目录
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val dir = File(context.filesDir, "logs/$stamp").apply { mkdirs() }
            sessionDir = dir
            logFile = File(dir, "console.log")
            startedAt = System.currentTimeMillis()
            _logLines.value = emptyList()

            // 若开了音频但没给路径，放到会话目录里
            var effectiveCfg = if (cfg.audioEnabled && cfg.audioPath.isBlank())
                cfg.copy(audioPath = File(dir, "audio.wav").absolutePath)
            else cfg
            audioFile = if (effectiveCfg.audioEnabled) File(effectiveCfg.audioPath) else null

            // ESP-EMU：按需生成虚拟屏幕 board 文件（用户自带 --cosim-board 时跳过）
            if (engine.isEspEmu && effectiveCfg.vncEnabled && effectiveCfg.emuBoardPath.isBlank()) {
                val userBoard = effectiveCfg.customArgs.any { it.flag == "--cosim-board" } ||
                    effectiveCfg.extraArgs.contains("--cosim-board")
                if (!userBoard) {
                    val board = generateEmuBoard(dir, effectiveCfg)
                    effectiveCfg = effectiveCfg.copy(
                        emuBoardPath = board.first,
                        emuEfusePath = board.second,
                    )
                }
            }

            val cmd = buildCommand(binary, effectiveCfg, engine)
            val cmdLine = cmd.joinToString(" ") { if (it.contains(' ')) "\"$it\"" else it }
            _state.value = RunState.Starting(cmdLine)
            emit("$ $cmdLine")
            logFile?.appendText("# 命令: $cmdLine\n# 时间: ${java.util.Date()}\n\n")

            // 运行环境：把引擎目录加入 PATH 和 QEMU 的数据目录
            val pb = ProcessBuilder(cmd)
            pb.directory(binary.parentFile?.parentFile ?: context.filesDir)
            pb.redirectErrorStream(true)
            val env = pb.environment()
            env["QEMU_DATADIR"] = File(binary.parentFile?.parentFile, "share/qemu").absolutePath
            env["HOME"] = context.filesDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath
            env["LD_LIBRARY_PATH"] = (binary.parentFile?.parentFile?.let { File(it, "lib").absolutePath } ?: "")

            val p = pb.start()
            process = p
            _state.value = RunState.Running(pid = processPid(p), startedAt = startedAt)

            // 异步读日志
            readerThread = Thread {
                try {
                    p.inputStream.bufferedReader().use { reader ->
                        reader.lineSequence().forEach { line -> emit(line) }
                    }
                } catch (_: IOException) {
                    // 进程结束时的正常异常
                }
            }.apply { isDaemon = true; start() }
        }
    }

    /**
     * 生成 ESP-EMU 虚拟屏幕 board 文件。
     * esp32s31 → 官方 ESP-Mosaico 板（480x480 AMOLED + 触摸 + 音频编解码器等）；
     * 其它芯片 → SSD1306 OLED（I2C，引脚留 0 用芯片默认）。
     * 第二个返回值是 Mosaico 固件需要的 eFuse 文件（板版本 V1.2）。
     */
    private fun generateEmuBoard(sessionDir: File, cfg: RunConfig): Pair<String, String> {
        val share = File(context.filesDir, "engines/esp-emu/share/esp-emu/parts")
        fun wasm(name: String): String {
            val f = File(share, "$name.wasm")
            if (!f.exists()) throw IOException("缺少虚拟外设模块 $name.wasm，请重新下载 ESP-EMU 引擎")
            return f.absolutePath
        }
        return if (cfg.machine == "esp32s31") {
            // 官方 ESP-Mosaico V1.2 布线
            val board = "{ \"parts\": { " +
                "\"display\": { \"module\": \"${wasm("co5300")}\", " +
                "\"pins\": { \"CS\": 50, \"SCK\": 42, \"D0\": 36, \"D1\": 51, \"D2\": 35, \"D3\": 9, \"TE\": 43 } }, " +
                "\"touch\": { \"module\": \"${wasm("cst9220")}\", \"pins\": { \"SCL\": 3, \"SDA\": 56, \"INT\": 6 } }, " +
                "\"gauge\": { \"module\": \"${wasm("bq27220")}\", \"pins\": { \"SCL\": 3, \"SDA\": 56 } }, " +
                "\"codec\": { \"module\": \"${wasm("es8311")}\", \"addr\": 25, " +
                "\"pins\": { \"SCL\": 3, \"SDA\": 56, \"DSDIN\": 52, \"ASDOUT\": 40, \"PA\": 45 } }, " +
                "\"imu\": { \"module\": \"${wasm("bmi270")}\", \"addr\": 105, \"pins\": { \"SCL\": 3, \"SDA\": 56 } } " +
            "} }"
            val bf = File(sessionDir, "mosaico-board.json").apply { writeText(board) }
            val ef = File(sessionDir, "efuse.bin").apply {
                val b = ByteArray(348)
                b[0x50] = 0x02; b[0x51] = 0x01 // V1.2 板版本
                writeBytes(b)
            }
            bf.absolutePath to ef.absolutePath
        } else {
            val (sda, scl) = defaultI2cPins(cfg.machine, cfg.emuSdaPin, cfg.emuSclPin)
            val board = "{ \"parts\": { " +
                "\"oled\": { \"module\": \"${wasm("ssd1306")}\", \"pins\": { \"SCL\": $scl, \"SDA\": $sda } } " +
            "} }"
            val bf = File(sessionDir, "oled-board.json").apply { writeText(board) }
            bf.absolutePath to ""
        }
    }

    private fun defaultI2cPins(machine: String, sda: Int, scl: Int): Pair<Int, Int> {
        if (sda > 0 && scl > 0) return sda to scl
        return when (machine) {
            "esp32" -> 21 to 22
            "esp32s3", "esp32p4" -> 8 to 9
            else -> 5 to 6 // c3 / c5 / c6 / h2
        }
    }

    /** Process.pid() 需要 API 24+ / Java 9，Android 的 android.jar stub 里没有，用反射拿。 */
    private fun processPid(p: Process): Long = runCatching {
        val m = Process::class.java.getMethod("pid")
        (m.invoke(p) as Number).toLong()
    }.getOrElse { -1L }

    private fun emit(line: String) {
        _logLines.value = (_logLines.value + line).takeLast(MAX_LOG_LINES)
        _logStream.tryEmit(line)
        runCatching { logFile?.appendText(line + "\n") }
    }

    suspend fun stop(force: Boolean = false): Unit = withContext(Dispatchers.IO) {
        val p = process ?: return@withContext
        runCatching {
            if (force) {
                p.destroyForcibly()
            } else {
                p.destroy()
                if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
            }
        }
        finish(p)
    }

    /** 在协程里等待进程退出并更新状态。 */
    suspend fun awaitExit(): Unit = withContext(Dispatchers.IO) {
        val p = process ?: return@withContext
        val code = runCatching { p.waitFor() }.getOrDefault(-1)
        finish(p, code)
    }

    private fun finish(p: Process, exitCode: Int = -1) {
        readerThread?.join(1000)
        val dur = System.currentTimeMillis() - startedAt
        _state.value = RunState.Exited(
            code = if (exitCode >= 0) exitCode else runCatching { p.exitValue() }.getOrDefault(-1),
            signal = -1,
            durationMs = dur,
        )
        emit("--- 进程结束，耗时 ${dur}ms ---")
        process = null
    }

    /** 向固件控制台（stdin）写入文本；返回是否成功。 */
    fun sendConsoleInput(text: String): Boolean {
        val p = process ?: return false
        if (!p.isAlive) return false
        return runCatching {
            val out = text.let { if (it.endsWith("\n")) it else "$it\n" }
            p.outputStream.write(out.toByteArray(Charsets.UTF_8))
            p.outputStream.flush()
            true
        }.getOrDefault(false)
    }

    fun isRunning(): Boolean = process?.isAlive == true

    companion object {
        const val MAX_LOG_LINES = 5000
    }
}
