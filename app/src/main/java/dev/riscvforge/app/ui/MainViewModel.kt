package dev.riscvforge.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.riscvforge.app.engine.EmulationService
import dev.riscvforge.app.engine.EngineCatalog
import dev.riscvforge.app.engine.EngineManager
import dev.riscvforge.app.engine.QemuProcess
import dev.riscvforge.app.engine.RunConfig
import dev.riscvforge.app.engine.RunState
import dev.riscvforge.app.audio.AudioPlayer
import dev.riscvforge.app.log.LogPacker
import dev.riscvforge.app.vnc.VncClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainViewModel(private val ctx: Context) : ViewModel() {

    private val engines = EngineManager(ctx)
    private val qemu = QemuProcess(ctx)
    private val packer = LogPacker(ctx)

    private val _config = MutableStateFlow(RunConfig())
    val config: StateFlow<RunConfig> = _config.asStateFlow()

    val state: StateFlow<RunState> = qemu.state
    val logLines: StateFlow<List<String>> = qemu.logLines

    private val _engineReady = MutableStateFlow(false)
    val engineReady: StateFlow<Boolean> = _engineReady.asStateFlow()

    /** 启动前的本地校验错误提示。 */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _installProgress = MutableStateFlow(-1)
    val installProgress: StateFlow<Int> = _installProgress.asStateFlow()

    // ---- VNC ----
    private var vnc: VncClient? = null
    private val _vncConnected = MutableStateFlow(false)
    val vncConnected: StateFlow<Boolean> = _vncConnected.asStateFlow()
    private val _vncFrame = MutableStateFlow<FrameData?>(null)
    val vncFrame: StateFlow<FrameData?> = _vncFrame.asStateFlow()

    // ---- 音频 ----
    private var audio: AudioPlayer? = null

    private val firmwareDir: File get() = File(ctx.filesDir, "firmware").apply { mkdirs() }

    fun bootstrap() {
        val id = EngineCatalog.DEFAULT_ID
        if (engines.binaryFor(id) != null) {
            _engineReady.value = true
            return
        }
        // APK 里内置了引擎包就直接装，省得联网
        viewModelScope.launch {
            val asset = bundledAssetName()
            if (asset != null) {
                _installProgress.value = 0
                val r = engines.installFromAssets(asset, id)
                _installProgress.value = -1
                _engineReady.value = r.isSuccess
            } else {
                _engineReady.value = false
            }
        }
    }

    /** 检查 APK assets 里是否带了引擎包。 */
    private fun bundledAssetName(): String? = runCatching {
        ctx.assets.list("engine")?.firstOrNull { it.endsWith(".zip") }
            ?.let { "engine/$it" }
    }.getOrNull()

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

    fun updateConfig(block: (RunConfig) -> RunConfig) {
        _config.value = block(_config.value)
    }

    // ---------------------------------------------------------------- 运行
    fun start() {
        val cfg = _config.value
        if (cfg.firmwarePath.isBlank()) {
            _lastError.value = "请先选择固件"
            return
        }
        val bin = engines.binaryFor(EngineCatalog.DEFAULT_ID)
        if (bin == null) {
            _lastError.value = "引擎未安装"
            return
        }
        _lastError.value = null
        viewModelScope.launch {
            EmulationService.start(ctx)
            val r = qemu.start(bin, cfg)
            if (r.isFailure) {
                EmulationService.stop(ctx)
                return@launch
            }
            startVncIfNeeded(cfg)
            startAudioIfNeeded()
            qemu.awaitExit()
            stopVnc()
            stopAudio()
            EmulationService.stop(ctx)
        }
    }

    private fun startVncIfNeeded(cfg: RunConfig) {
        if (!cfg.vncEnabled) return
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

    private fun stopVnc() {
        vnc?.disconnect(); vnc = null
        _vncConnected.value = false
        _vncFrame.value = null
    }

    private fun stopAudio() {
        audio?.stop(); audio = null
    }

    fun stop() {
        viewModelScope.launch {
            qemu.stop()
            stopVnc()
            stopAudio()
            EmulationService.stop(ctx)
        }
    }

    // ---------------------------------------------------------------- 引擎
    suspend fun installDefaultEngine() {
        val info = EngineCatalog.ALL.first { it.id == EngineCatalog.DEFAULT_ID }
        val url = info.downloadUrl ?: return
        _installProgress.value = 0
        val r = engines.downloadAndInstall(info.id, url) { pct ->
            _installProgress.value = pct
        }
        _installProgress.value = -1
        _engineReady.value = r.isSuccess && engines.binaryFor(info.id) != null
    }

    // ---------------------------------------------------------------- 日志
    suspend fun exportLog(): File? {
        val dir = qemu.currentLogDir ?: return null
        val cfg = _config.value
        val meta = mapOf(
            "引擎" to EngineCatalog.DEFAULT_ID,
            "固件" to cfg.firmwarePath,
            "机器" to cfg.machine,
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
        stopVnc()
        stopAudio()
    }
}

/** 一帧画面数据。 */
data class FrameData(val pixels: IntArray, val width: Int, val height: Int)
