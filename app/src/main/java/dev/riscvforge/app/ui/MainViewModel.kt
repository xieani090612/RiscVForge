package dev.riscvforge.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.riscvforge.app.audio.AudioPlayer
import dev.riscvforge.app.engine.DownloadSources
import dev.riscvforge.app.engine.EmulationService
import dev.riscvforge.app.engine.EngineCatalog
import dev.riscvforge.app.engine.EngineInfo
import dev.riscvforge.app.engine.EngineManager
import dev.riscvforge.app.engine.PeripheralSpec
import dev.riscvforge.app.engine.PeripheralSpecParser
import dev.riscvforge.app.engine.QemuProcess
import dev.riscvforge.app.engine.RunConfig
import dev.riscvforge.app.engine.RunState
import dev.riscvforge.app.log.LogPacker
import dev.riscvforge.app.settings.SettingsStore
import dev.riscvforge.app.vnc.EmuDisplayClient
import dev.riscvforge.app.vnc.VncClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

class MainViewModel(private val ctx: Context) : ViewModel() {

    init { instance = this }

    companion object {
        /** MCP 服务器等外部调用方使用的当前活跃实例。 */
        @Volatile
        var instance: MainViewModel? = null
            private set
    }

    private val settings = SettingsStore(ctx)
    private val engines = EngineManager(ctx)
    private val qemu = QemuProcess(ctx)
    private val packer = LogPacker(ctx)

    private val _selectedEngineId = MutableStateFlow(settings.defaultEngineId)
    val selectedEngineId: StateFlow<String> = _selectedEngineId.asStateFlow()

    private val _config = MutableStateFlow(defaultConfig(_selectedEngineId.value))
    val config: StateFlow<RunConfig> = _config.asStateFlow()

    val state: StateFlow<RunState> = qemu.state
    val logLines: StateFlow<List<String>> = qemu.logLines

    private val _engineReady = MutableStateFlow(false)
    val engineReady: StateFlow<Boolean> = _engineReady.asStateFlow()

    private val _installProgress = MutableStateFlow(-1)
    val installProgress: StateFlow<Int> = _installProgress.asStateFlow()

    private val _installing = MutableStateFlow(false)
    val installing: StateFlow<Boolean> = _installing.asStateFlow()

    /** 一次性提示（Snackbar 用）。 */
    private val _message = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val message: SharedFlow<String> = _message

    /** 启动前的本地校验错误提示。 */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    // ---- VNC / ESP-EMU 虚拟屏幕 ----
    private var vnc: VncClient? = null
    private var emuDisplay: EmuDisplayClient? = null
    private val _vncConnected = MutableStateFlow(false)
    val vncConnected: StateFlow<Boolean> = _vncConnected.asStateFlow()
    private val _vncFrame = MutableStateFlow<FrameData?>(null)
    val vncFrame: StateFlow<FrameData?> = _vncFrame.asStateFlow()

    // ---- 音频 ----
    private var audio: AudioPlayer? = null

    private val firmwareDir: File get() = File(ctx.filesDir, "firmware").apply { mkdirs() }

    private fun defaultCpu(arch: String): String = when (arch) {
        "riscv64" -> "rv64"
        "riscv32" -> "rv32"
        else -> "max"
    }

    private fun defaultConfig(engineId: String): RunConfig {
        val engine = EngineCatalog.byId(engineId)
        val m = engine.defaultMachine
        return RunConfig(
            machine = m.id,
            arch = m.arch,
            cpu = defaultCpu(m.arch),
            vncEnabled = if (engine.isEsp) false else engine.isEspEmu && engine.defaultMachine.id == "esp32s31",
            audioEnabled = false,
            serialToStdout = true,
        )
    }

    // ---------------------------------------------------------------- 引擎
    fun bootstrap() {
        syncSettings()
        viewModelScope.launch {
            var any = false
            // APK 里可能内置了多个引擎包；把还没装的都装上，ESP32 / RISC-V 都可离线使用
            EngineCatalog.ALL.forEach { engine ->
                if (engines.isInstalled(engine.id)) return@forEach
                val asset = bundledAssetName(engine) ?: return@forEach
                any = true
                _installing.value = true
                _message.tryEmit("正在安装内置引擎：${engine.displayName}…")
                val r = engines.installFromAssets(asset, engine.id)
                if (r.isFailure) {
                    _message.tryEmit("${engine.displayName} 内置安装失败：${r.exceptionOrNull()?.message ?: "未知错误"}")
                }
                _installing.value = false
                refreshEngineState()
            }
            if (any) {
                _message.tryEmit("内置引擎安装完成")
                refreshEngineState()
            }
        }
    }

    private fun bundledAssetName(engine: EngineInfo): String? = runCatching {
        ctx.assets.list("engine")?.firstOrNull { it == engine.assetName }
            ?.let { "engine/$it" }
    }.getOrNull()

    /** 从设置页返回后同步默认引擎等设置。 */
    fun syncSettings() {
        val id = EngineCatalog.ALL.firstOrNull { it.id == settings.defaultEngineId }?.id
            ?: EngineCatalog.DEFAULT_ID
        if (_selectedEngineId.value != id) {
            _selectedEngineId.value = id
            val engine = EngineCatalog.byId(id)
            val cur = _config.value
            val m = engine.machines.firstOrNull { it.id == cur.machine } ?: engine.defaultMachine
            _config.value = cur.copy(
                machine = m.id,
                arch = m.arch,
                cpu = defaultCpu(m.arch),
                vncEnabled = if (engine.isEsp || engine.isEspEmu)
                    (engine.isEspEmu && m.id == "esp32s31") else cur.vncEnabled,
                audioEnabled = if (engine.isEsp || engine.isEspEmu) false else cur.audioEnabled,
            )
        }
        refreshEngineState()
    }

    fun refreshEngineState() {
        val cfg = _config.value
        _engineReady.value = engines.binaryFor(_selectedEngineId.value, cfg.machine, cfg.arch) != null
    }

    fun isEngineInstalled(id: String): Boolean = engines.isInstalled(id)

    fun selectEngine(id: String) {
        val engine = EngineCatalog.byId(id)
        settings.defaultEngineId = engine.id
        _selectedEngineId.value = engine.id
        val m = engine.defaultMachine
        _config.value = _config.value.copy(
            machine = m.id,
            arch = m.arch,
            cpu = defaultCpu(m.arch),
            vncEnabled = if (engine.isEsp) false
                else if (engine.isEspEmu) m.id == "esp32s31" else _config.value.vncEnabled,
            audioEnabled = if (engine.isEsp || engine.isEspEmu) false else _config.value.audioEnabled,
        )
        refreshEngineState()
        _message.tryEmit(
            if (engines.isInstalled(engine.id)) "已切换到 ${engine.displayName}"
            else "已选择 ${engine.displayName}，请先下载引擎"
        )
    }

    /** 用户从机型列表选择机型：同时切 arch/cpu。 */
    fun selectMachine(machine: String, arch: String) {
        _config.value = _config.value.copy(machine = machine, arch = arch, cpu = defaultCpu(arch))
        refreshEngineState()
    }

    /** 用户手动输入机型名时，按引擎清单推断架构。 */
    fun applyMachineName(name: String) {
        val engine = EngineCatalog.byId(_selectedEngineId.value)
        val matches = engine.machines.filter { it.id == name }
        if (matches.isEmpty()) return
        val chosen = matches.firstOrNull { it.arch == _config.value.arch } ?: matches.first()
        if (chosen.arch != _config.value.arch) {
            _config.value = _config.value.copy(arch = chosen.arch, cpu = defaultCpu(chosen.arch))
            refreshEngineState()
        }
    }

    private fun releaseAssetUrl(engine: EngineInfo): String =
        "https://github.com/xieani090612/RiscVForge/releases/latest/download/${engine.assetName}"

    /** 下载并安装指定引擎；进度写进 installProgress，结果通过 message 提示。 */
    fun installEngine(id: String) {
        if (_installing.value) {
            _message.tryEmit("已有下载任务进行中，请稍候")
            return
        }
        val engine = EngineCatalog.byId(id)
        val prefix = settings.effectiveSourcePrefix()
        val url = DownloadSources.resolve(prefix, releaseAssetUrl(engine))
        val sourceLabel = if (prefix.isBlank()) "GitHub 官方" else prefix
        viewModelScope.launch {
            _installing.value = true
            _installProgress.value = 0
            _message.tryEmit("开始下载 ${engine.displayName}（$sourceLabel）…")
            val r = engines.downloadAndInstall(engine.id, url) { pct ->
                if (pct in 0..100) _installProgress.value = pct
            }
            _installProgress.value = -1
            _installing.value = false
            if (r.isSuccess) {
                _message.tryEmit("${engine.displayName} 安装完成，可以使用")
            } else {
                val msg = r.exceptionOrNull()?.message ?: "未知错误"
                _message.tryEmit("${engine.displayName} 下载失败：$msg。可在设置里换下载源重试")
            }
            refreshEngineState()
        }
    }

    // ---------------------------------------------------------------- 导入
    suspend fun importFirmware(uri: Uri, name: String): File? =
        copyIn(uri, name).also { f ->
            if (f != null) _config.value = _config.value.copy(firmwarePath = f.absolutePath)
        }

    suspend fun importInitrd(uri: Uri, name: String): File? =
        copyIn(uri, name).also { f ->
            if (f != null) _config.value = _config.value.copy(initrdPath = f.absolutePath)
        }

    suspend fun importBios(uri: Uri, name: String): File? =
        copyIn(uri, name).also { f ->
            if (f != null) _config.value = _config.value.copy(biosPath = f.absolutePath)
        }

    private suspend fun copyIn(uri: Uri, name: String): File? = withContext(Dispatchers.IO) {
        runCatching {
            val safeName = name.replace(Regex("[/\\\\]"), "_").take(120)
            val dest = File(firmwareDir, safeName)
            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                dest.outputStream().use { outs -> ins.copyTo(outs) }
            } ?: error("无法读取文件")
            dest
        }.getOrNull()
    }

    /** 导入外设 JSON（见 docs/PERIPHERALS_JSON.md），解析成功后追加到自定义参数并去重。 */
    suspend fun importPeripheralSpec(uri: Uri): Result<PeripheralSpec> {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { ins ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > PeripheralSpecParser.MAX_FILE_BYTES) {
                            error("JSON 文件超过 ${PeripheralSpecParser.MAX_FILE_BYTES / 1024}KB")
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: error("无法读取 JSON 文件")

                val spec = PeripheralSpecParser.parse(bytes.toString(Charsets.UTF_8))
                val err = PeripheralSpecParser.compatibilityError(
                    spec, _selectedEngineId.value, _config.value.machine
                )
                if (err != null) error(err)
                spec
            }
        }
        if (result.isFailure) {
            val msg = result.exceptionOrNull()?.message ?: "未知错误"
            _message.tryEmit("外设 JSON 导入失败：$msg")
            return result
        }
        val spec = result.getOrThrow()
        val before = _config.value.customArgs.size
        val merged = (_config.value.customArgs + spec.args).distinct()
        if (merged.size > PeripheralSpecParser.MAX_TOTAL_ARGS) {
            val msg = "自定义参数总数不能超过 ${PeripheralSpecParser.MAX_TOTAL_ARGS} 条"
            _message.tryEmit("外设 JSON 导入失败：$msg")
            return Result.failure(IllegalArgumentException(msg))
        }
        _config.value = _config.value.copy(customArgs = merged)
        refreshEngineState()
        _message.tryEmit("已导入外设 JSON「${spec.name.ifBlank { "未命名" }}」，新增 ${merged.size - before} 条参数")
        return result
    }

    fun updateConfig(block: (RunConfig) -> RunConfig) {
        _config.value = block(_config.value)
        refreshEngineState()
    }

    // ---------------------------------------------------------------- 运行
    fun start() {
        val cfg = _config.value
        if (cfg.firmwarePath.isBlank()) {
            _lastError.value = "请先选择固件"
            return
        }
        val id = _selectedEngineId.value
        val engine = EngineCatalog.byId(id)
        if (engine.isEspEmu) {
            val fw = cfg.firmwarePath.lowercase()
            if (!fw.endsWith(".bin") && !fw.endsWith(".hex")) {
                _lastError.value = "ESP-EMU 需要合并后的 flash 镜像（.bin 或 .hex）"
                return
            }
        }
        val bin = engines.binaryFor(id, cfg.machine, cfg.arch)
        if (bin == null) {
            _lastError.value = if (engines.isInstalled(id))
                "引擎缺少 ${cfg.arch} 架构的二进制，请重新安装引擎"
            else
                "引擎「${engine.displayName}」未安装，请先下载"
            return
        }
        _lastError.value = null
        viewModelScope.launch {
            EmulationService.start(ctx)
            val r = qemu.start(bin, cfg, engine)
            if (r.isFailure) {
                _message.tryEmit("启动失败：${r.exceptionOrNull()?.message ?: "未知错误"}")
                EmulationService.stop(ctx)
                return@launch
            }
            _message.tryEmit("已启动 ${cfg.machine}（${engine.displayName}）")
            startVncIfNeeded(cfg, engine)
            startAudioIfNeeded()
            qemu.awaitExit()
            stopVnc()
            stopAudio()
            EmulationService.stop(ctx)
        }
    }

    private fun startVncIfNeeded(cfg: RunConfig, engine: EngineInfo) {
        if (!cfg.vncEnabled) return
        if (engine.isEspEmu) {
            startEmuDisplay(cfg)
            return
        }
        val client = VncClient(port = cfg.vncPort, password = cfg.vncPassword)
        vnc = client
        client.connect(object : VncClient.Listener {
            override fun onFrame(pixels: IntArray, width: Int, height: Int) {
                _vncFrame.value = FrameData(pixels, width, height)
            }

            override fun onError(message: String) {
                _vncConnected.value = false
            }

            override fun onConnected(width: Int, height: Int) {
                _vncConnected.value = true
            }
        })
    }

    private fun startAudioIfNeeded() {
        val f = qemu.audioFile ?: return
        audio = AudioPlayer(f.absolutePath).also { it.start() }
    }

    /** ESP-EMU 虚拟屏幕：控制通道轮询 part render，帧走 _vncFrame（复用 VncView）。 */
    private fun startEmuDisplay(cfg: RunConfig) {
        val client = EmuDisplayClient(port = cfg.vncPort, listener = object : EmuDisplayClient.Listener {
            override fun onFrame(pixels: IntArray, width: Int, height: Int) {
                _vncFrame.value = FrameData(pixels, width, height)
            }

            override fun onConnected(width: Int, height: Int) {
                _vncConnected.value = true
            }

            override fun onError(message: String) {
                _vncConnected.value = false
            }
        })
        emuDisplay = client
        client.connect()
    }

    private fun stopVnc() {
        vnc?.disconnect(); vnc = null
        emuDisplay?.stop(); emuDisplay = null
        _vncConnected.value = false
        _vncFrame.value = null
    }

    private fun stopAudio() {
        audio?.stop(); audio = null
    }

    /** 供 MCP 等外部调用：向固件控制台发文本。 */
    fun sendConsoleInput(text: String): Boolean = qemu.sendConsoleInput(text)

    fun stop() {
        viewModelScope.launch {
            qemu.stop()
            stopVnc()
            stopAudio()
            EmulationService.stop(ctx)
            _message.tryEmit("已停止")
        }
    }

    // ---------------------------------------------------------------- 日志
    suspend fun exportLog(): File? {
        val dir = qemu.currentLogDir ?: return null
        val cfg = _config.value
        val meta = mapOf(
            "引擎" to _selectedEngineId.value,
            "固件" to cfg.firmwarePath,
            "机器" to cfg.machine,
            "架构" to cfg.arch,
            "CPU" to cfg.cpu,
            "内存" to "${cfg.memoryMb}MB",
            "SMP" to cfg.smp.toString(),
            "状态" to state.value.toString(),
        )
        return packer.pack(dir, meta).getOrNull()
    }

    fun shareIntent(zip: File): Intent = packer.shareIntent(zip)

    override fun onCleared() {
        super.onCleared()
        if (instance === this) instance = null
        stopVnc()
        stopAudio()
    }
}

/** 一帧画面数据。 */
data class FrameData(val pixels: IntArray, val width: Int, val height: Int)
