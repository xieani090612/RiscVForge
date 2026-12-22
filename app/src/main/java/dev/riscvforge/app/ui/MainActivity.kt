package dev.riscvforge.app.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import dev.riscvforge.app.R
import dev.riscvforge.app.databinding.ActivityMainBinding
import dev.riscvforge.app.databinding.ItemCustomArgBinding
import dev.riscvforge.app.engine.CustomArg
import dev.riscvforge.app.engine.EngineCatalog
import dev.riscvforge.app.engine.RunState
import dev.riscvforge.app.settings.SettingsStore
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var vm: MainViewModel
    private lateinit var settings: SettingsStore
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
                b.firmwarePath.visibility = View.VISIBLE
                toast("已导入固件：${f.name}")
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

    private val pickPeripheralJson = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch { vm.importPeripheralSpec(uri) }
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
        settings = SettingsStore(this)

        setupUi()
        observe()
        vm.bootstrap()
        updateThemeIcon()
    }

    override fun onResume() {
        super.onResume()
        // 从设置页返回：同步默认引擎、明暗主题
        vm.syncSettings()
        updateThemeIcon()
        renderEngineCard()
        syncInputsFromConfig()
    }

    private fun setupUi() = with(b) {
        toolbar.title = getString(R.string.app_name)
        toolbar.inflateMenu(R.menu.menu_main)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_settings -> {
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                    true
                }
                R.id.action_theme -> {
                    toggleTheme()
                    true
                }
                else -> false
            }
        }

        // 参数 tab 真正切换到参数页（原先没有任何监听，点了没反应）
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val configPage = tab.position == 1
                pageRun.visibility = if (configPage) View.GONE else View.VISIBLE
                pageConfig.visibility = if (configPage) View.VISIBLE else View.GONE
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        logRecycler.layoutManager = LinearLayoutManager(this@MainActivity)
        logRecycler.adapter = logAdapter

        btnPickFirmware.setOnClickListener { pickFirmware.launch(arrayOf("*/*")) }
        btnPickInitrd.setOnClickListener { pickInitrd.launch(arrayOf("*/*")) }
        btnPickBios.setOnClickListener { pickBios.launch(arrayOf("*/*")) }

        btnStart.setOnClickListener { commitInputs(); vm.start() }
        btnStop.setOnClickListener { vm.stop() }
        btnChooseEngine.setOnClickListener { showEnginePicker() }
        btnInstallEngine.setOnClickListener { vm.installEngine(vm.selectedEngineId.value) }
        btnPickMachine.setOnClickListener { showMachinePicker() }
        btnImportPeripherals.setOnClickListener { pickPeripheralJson.launch(arrayOf("*/*")) }

        btnExportLog.setOnClickListener {
            lifecycleScope.launch {
                val zip = vm.exportLog()
                if (zip != null) startActivity(vm.shareIntent(zip)) else toast("没有可打包的日志")
            }
        }

        advancedHeader.setOnClickListener { toggleAdvanced() }
        btnAddCustomArg.setOnClickListener { showAddCustomArg() }
        advancedContainer.visibility = if (settings.showAdvanced) View.VISIBLE else View.GONE
        advancedExpandIcon.rotation = if (settings.showAdvanced) 180f else 0f
        extraArgsInput.setText(vm.config.value.extraArgs)
    }

    private fun toggleAdvanced() = with(b) {
        val show = advancedContainer.visibility != View.VISIBLE
        advancedContainer.visibility = if (show) View.VISIBLE else View.GONE
        advancedExpandIcon.animate().rotation(if (show) 180f else 0f).setDuration(150).start()
        settings.showAdvanced = show
        if (show) advancedContainer.requestFocus()
    }

    private fun showEnginePicker() {
        val engines = EngineCatalog.ALL
        val current = engines.indexOfFirst { it.id == vm.selectedEngineId.value }
        val labels = engines.map { e ->
            val status = if (vm.isEngineInstalled(e.id)) "已安装" else "未安装"
            "${e.displayName} · ${e.version}（$status）"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("选择引擎")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                vm.selectEngine(engines[which].id)
                dialog.dismiss()
                syncInputsFromConfig()
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("管理 / 下载引擎") { _, _ ->
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            .show()
    }

    private fun showMachinePicker() {
        val engine = EngineCatalog.byId(vm.selectedEngineId.value)
        val machines = engine.machines
        val labels = machines.map { "${it.label}\n${it.id} · ${it.arch} · ${it.binary}" }.toTypedArray()
        val currentIdx = machines.indexOfFirst { it.id == vm.config.value.machine }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("选择机型")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val m = machines[which]
                vm.selectMachine(m.id, m.arch)
                dialog.dismiss()
                syncInputsFromConfig()
                toast("机型：${m.label}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAddCustomArg() {
        val view = layoutInflater.inflate(R.layout.dialog_custom_arg, null)
        val flag = view.findViewById<EditText>(R.id.newArgFlag)
        val value = view.findViewById<EditText>(R.id.newArgValue)
        val dialog = AlertDialog.Builder(this)
            .setTitle("添加自定义外设 / 硬件")
            .setView(view)
            .setPositiveButton("添加", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val f = flag.text.toString().trim()
                val v = value.text.toString().trim()
                if (!f.startsWith("-")) {
                    flag.error = "参数必须以 - 开头，例如 -device"
                    return@setOnClickListener
                }
                vm.updateConfig { it.copy(customArgs = it.customArgs + CustomArg(f, v)) }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun toggleTheme() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        settings.themeMode = if (night) "light" else "dark"
        AppCompatDelegate.setDefaultNightMode(
            if (night) AppCompatDelegate.MODE_NIGHT_NO else AppCompatDelegate.MODE_NIGHT_YES
        )
    }

    private fun updateThemeIcon() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val themeItem = b.toolbar.menu.findItem(R.id.action_theme)
        themeItem?.setIcon(if (night) R.drawable.ic_light_mode else R.drawable.ic_dark_mode)
        // 菜单图标跟随明暗主题着色，避免暗色模式下黑图标看不见
        val color = MaterialColors.getColor(b.toolbar, com.google.android.material.R.attr.colorOnSurface)
        listOf(R.id.action_theme, R.id.action_settings).forEach { id ->
            b.toolbar.menu.findItem(id)?.iconTintList = ColorStateList.valueOf(color)
        }
    }

    /** 把输入框的值写回配置，再启动。 */
    private fun commitInputs() {
        val machineName = b.machineInput.text?.toString()?.trim().orEmpty()
        vm.updateConfig { c ->
            c.copy(
                machine = machineName.ifBlank { c.machine },
                cpu = b.cpuInput.text?.toString()?.trim()?.ifBlank { c.cpu } ?: c.cpu,
                memoryMb = b.memInput.text?.toString()?.toIntOrNull() ?: c.memoryMb,
                smp = b.smpInput.text?.toString()?.toIntOrNull() ?: c.smp,
                kernelCmdline = b.cmdlineInput.text?.toString() ?: c.kernelCmdline,
                vncEnabled = b.switchVnc.isChecked,
                vncPort = b.vncPortInput.text?.toString()?.toIntOrNull() ?: c.vncPort,
                audioEnabled = b.switchAudio.isChecked,
                serialToStdout = b.switchSerial.isChecked,
                extraArgs = b.extraArgsInput.text?.toString() ?: c.extraArgs,
                emuSdaPin = b.emuSdaInput.text?.toString()?.toIntOrNull() ?: c.emuSdaPin,
                emuSclPin = b.emuSclInput.text?.toString()?.toIntOrNull() ?: c.emuSclPin,
            )
        }
        if (machineName.isNotBlank()) vm.applyMachineName(machineName)
    }

    /** 用配置刷新输入框（机型选择后调用）。 */
    private fun syncInputsFromConfig() {
        val cfg = vm.config.value
        b.machineInput.setText(cfg.machine)
        b.cpuInput.setText(cfg.cpu)
        b.memInput.setText(cfg.memoryMb.toString())
        b.smpInput.setText(cfg.smp.toString())
        b.vncPortInput.setText(cfg.vncPort.toString())
        b.cmdlineInput.setText(cfg.kernelCmdline)
        b.extraArgsInput.setText(cfg.extraArgs)
        if (cfg.emuSdaPin > 0) b.emuSdaInput.setText(cfg.emuSdaPin.toString())
        if (cfg.emuSclPin > 0) b.emuSclInput.setText(cfg.emuSclPin.toString())
        b.switchVnc.isChecked = cfg.vncEnabled
        b.switchAudio.isChecked = cfg.audioEnabled
        b.switchSerial.isChecked = cfg.serialToStdout
        if (cfg.firmwarePath.isNotBlank()) {
            b.firmwareLabel.text = java.io.File(cfg.firmwarePath).name
            b.firmwarePath.text = cfg.firmwarePath
            b.firmwarePath.visibility = View.VISIBLE
        }
        if (cfg.biosPath.isNotBlank()) b.biosPath.text = cfg.biosPath
        if (cfg.initrdPath.isNotBlank()) b.initrdPath.text = cfg.initrdPath
        renderCustomArgs()
    }

    private fun renderCustomArgs() = with(b) {
        val args = vm.config.value.customArgs
        customArgsList.removeAllViews()
        args.forEachIndexed { index, arg ->
            val row = ItemCustomArgBinding.inflate(layoutInflater, customArgsList, false)
            row.argFlag.text = arg.flag
            row.argValue.text = arg.value.ifBlank { "（无参数）" }
            row.btnDeleteArg.setOnClickListener {
                vm.updateConfig { c ->
                    c.copy(customArgs = c.customArgs.filterIndexed { i, _ -> i != index })
                }
            }
            customArgsList.addView(row.root)
        }
        customArgsEmpty.visibility = if (args.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderEngineCard() = with(b) {
        val engine = EngineCatalog.byId(vm.selectedEngineId.value)
        val ready = vm.engineReady.value
        val installing = vm.installing.value
        val pct = vm.installProgress.value
        engineName.text = engine.displayName
        engineStatus.text = when {
            installing && pct >= 0 -> "下载中 $pct%"
            installing -> "准备下载…"
            ready -> "已就绪 · ${engine.version} · 固件 ${engine.firmwareExts.joinToString("/") { ".$it" }}"
            else -> "未安装"
        }
        btnInstallEngine.visibility = if (ready || installing) View.GONE else View.VISIBLE
        btnStart.isEnabled = ready && vm.state.value !is RunState.Running
        engineProgress.visibility = if (installing && pct >= 0) View.VISIBLE else View.GONE
        if (pct >= 0) engineProgress.progress = pct
    }

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.config.collect { cfg ->
                        if (b.machineInput.text.isNullOrBlank()) b.machineInput.setText(cfg.machine)
                        if (b.cpuInput.text.isNullOrBlank()) b.cpuInput.setText(cfg.cpu)
                        if (b.memInput.text.isNullOrBlank()) b.memInput.setText(cfg.memoryMb.toString())
                        if (b.smpInput.text.isNullOrBlank()) b.smpInput.setText(cfg.smp.toString())
                        if (b.vncPortInput.text.isNullOrBlank()) b.vncPortInput.setText(cfg.vncPort.toString())
                        b.switchVnc.isChecked = cfg.vncEnabled
                        b.switchAudio.isChecked = cfg.audioEnabled
                        b.switchSerial.isChecked = cfg.serialToStdout
                        renderCustomArgs()
                        renderEngineCard()
                    }
                }
                launch {
                    vm.selectedEngineId.collect {
                        renderEngineCard()
                        syncInputsFromConfig()
                    }
                }
                launch {
                    vm.state.collect { st -> renderState(st) }
                }
                launch {
                    vm.logLines.collect { lines ->
                        logAdapter.submit(lines)
                        if (lines.isNotEmpty()) b.logRecycler.scrollToPosition(lines.size - 1)
                    }
                }
                launch {
                    vm.engineReady.collect { renderEngineCard() }
                }
                launch {
                    vm.installing.collect { renderEngineCard() }
                }
                launch {
                    vm.installProgress.collect { pct ->
                        b.engineProgress.visibility =
                            if (pct in 0..100) View.VISIBLE else View.GONE
                        if (pct in 0..100) b.engineProgress.progress = pct
                        renderEngineCard()
                    }
                }
                launch {
                    vm.vncFrame.collect { frame ->
                        if (frame != null) b.vncView.setFrame(frame.pixels, frame.width, frame.height)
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
                        if (!msg.isNullOrBlank()) {
                            toast(msg)
                            Snackbar.make(b.root, msg, Snackbar.LENGTH_LONG).show()
                        }
                    }
                }
                launch {
                    vm.message.collect { msg ->
                        Snackbar.make(b.root, msg, Snackbar.LENGTH_LONG).show()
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
