package dev.riscvforge.app.ui

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import dev.riscvforge.app.databinding.ActivityMainBinding
import dev.riscvforge.app.engine.RunState
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var vm: MainViewModel
    private val logAdapter = LogAdapter()

    private val pickFirmware = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val name = queryName(uri) ?: "firmware.bin"
            val f = vm.importFirmware(uri, name)
            if (f != null) {
                b.firmwareLabel.text = f.name
                b.firmwarePath.text = f.absolutePath
                b.firmwarePath.visibility = android.view.View.VISIBLE
            } else {
                toast("导入失败")
            }
        }
    }

    private val pickInitrd = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val f = vm.importInitrd(uri, queryName(uri) ?: "initrd.img")
            if (f != null) b.initrdPath.text = f.absolutePath
        }
    }

    private val pickBios = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val f = vm.importBios(uri, queryName(uri) ?: "bios.bin")
            if (f != null) b.biosPath.text = f.absolutePath
        }
    }

    private fun queryName(uri: Uri): String? =
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) c.getString(i) else null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        vm = MainViewModel(applicationContext)

        setupUi()
        observe()
        vm.bootstrap()
    }

    private fun setupUi() = with(b) {
        logRecycler.layoutManager = LinearLayoutManager(this@MainActivity)
        logRecycler.adapter = logAdapter

        btnPickFirmware.setOnClickListener { pickFirmware.launch(arrayOf("*/*")) }
        btnPickInitrd.setOnClickListener { pickInitrd.launch(arrayOf("*/*")) }
        btnPickBios.setOnClickListener { pickBios.launch(arrayOf("*/*")) }

        btnStart.setOnClickListener { commitInputs(); vm.start() }
        btnStop.setOnClickListener { vm.stop() }

        btnExportLog.setOnClickListener {
            lifecycleScope.launch {
                val zip = vm.exportLog()
                if (zip != null) {
                    startActivity(vm.shareIntent(zip))
                } else {
                    toast("没有可打包的日志")
                }
            }
        }

        btnInstallEngine.setOnClickListener {
            lifecycleScope.launch { vm.installDefaultEngine() }
        }
    }

    /** 把输入框的值写回配置，再启动。 */
    private fun commitInputs() {
        vm.updateConfig { c ->
            c.copy(
                machine = b.machineInput.text?.toString()?.ifBlank { "virt" } ?: c.machine,
                cpu = b.cpuInput.text?.toString()?.ifBlank { "rv64" } ?: c.cpu,
                memoryMb = b.memInput.text?.toString()?.toIntOrNull() ?: c.memoryMb,
                smp = b.smpInput.text?.toString()?.toIntOrNull() ?: c.smp,
                kernelCmdline = b.cmdlineInput.text?.toString() ?: c.kernelCmdline,
                vncEnabled = b.switchVnc.isChecked,
                vncPort = b.vncPortInput.text?.toString()?.toIntOrNull() ?: c.vncPort,
                audioEnabled = b.switchAudio.isChecked,
                serialToStdout = b.switchSerial.isChecked,
            )
        }
    }

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.config.collect { cfg ->
                        // 只在输入框为空时填充，避免覆盖用户输入
                        if (b.machineInput.text.isNullOrBlank()) b.machineInput.setText(cfg.machine)
                        if (b.cpuInput.text.isNullOrBlank()) b.cpuInput.setText(cfg.cpu)
                        if (b.memInput.text.isNullOrBlank()) b.memInput.setText(cfg.memoryMb.toString())
                        if (b.smpInput.text.isNullOrBlank()) b.smpInput.setText(cfg.smp.toString())
                        if (b.vncPortInput.text.isNullOrBlank()) b.vncPortInput.setText(cfg.vncPort.toString())
                        b.switchVnc.isChecked = cfg.vncEnabled
                        b.switchAudio.isChecked = cfg.audioEnabled
                        b.switchSerial.isChecked = cfg.serialToStdout
                    }
                }
                launch {
                    vm.state.collect { st -> renderState(st) }
                }
                launch {
                    vm.logLines.collect { lines ->
                        logAdapter.submit(lines)
                        if (lines.isNotEmpty()) {
                            b.logRecycler.scrollToPosition(lines.size - 1)
                        }
                    }
                }
                launch {
                    vm.engineReady.collect { ready ->
                        b.btnInstallEngine.visibility =
                            if (ready) android.view.View.GONE else android.view.View.VISIBLE
                        b.engineStatus.text =
                            if (ready) "引擎就绪" else "引擎未安装，请先下载"
                        b.btnStart.isEnabled = ready && vm.state.value !is RunState.Running
                    }
                }
                launch {
                    vm.vncFrame.collect { frame ->
                        if (frame != null) {
                            b.vncView.setFrame(frame.pixels, frame.width, frame.height)
                        }
                    }
                }
                launch {
                    vm.vncConnected.collect { connected ->
                        if (!connected && vm.state.value is RunState.Running) {
                            b.vncView.showHint("等待画面…")
                        }
                    }
                }
                launch {
                    vm.lastError.collect { msg ->
                        if (!msg.isNullOrBlank()) toast(msg)
                    }
                }
                launch {
                    vm.installProgress.collect { pct ->
                        b.engineProgress.visibility =
                            if (pct in 0..99) android.view.View.VISIBLE else android.view.View.GONE
                        b.engineProgress.progress = pct.coerceAtLeast(0)
                        if (pct in 0..99) b.engineStatus.text = "下载中 $pct%"
                    }
                }
            }
        }
    }

    private fun renderState(st: RunState) = with(b) {
        val running = st is RunState.Running
        btnStart.isEnabled = !running && vm.engineReady.value
        btnStop.isEnabled = running
        stateText.text = when (st) {
            is RunState.Idle -> "空闲"
            is RunState.Starting -> "启动中…"
            is RunState.Running -> "运行中 (PID ${st.pid})"
            is RunState.Exited -> "已退出 (code ${st.code}, ${st.durationMs / 1000}s)"
            is RunState.Failed -> "失败: ${st.message}"
        }
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
