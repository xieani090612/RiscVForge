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
            val effectiveCfg = if (cfg.audioEnabled && cfg.audioPath.isBlank())
                cfg.copy(audioPath = File(dir, "audio.wav").absolutePath)
            else cfg
            audioFile = if (effectiveCfg.audioEnabled) File(effectiveCfg.audioPath) else null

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

    fun isRunning(): Boolean = process?.isAlive == true

    companion object {
        const val MAX_LOG_LINES = 5000
    }
}
