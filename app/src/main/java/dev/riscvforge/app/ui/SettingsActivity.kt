package dev.riscvforge.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import dev.riscvforge.app.R
import dev.riscvforge.app.databinding.ActivitySettingsBinding
import dev.riscvforge.app.mcp.McpServer
import dev.riscvforge.app.engine.DownloadSources
import dev.riscvforge.app.engine.EngineCatalog
import dev.riscvforge.app.engine.EngineInfo
import dev.riscvforge.app.engine.EngineManager
import dev.riscvforge.app.settings.SettingsStore
import kotlinx.coroutines.launch

/** 设置页：明暗主题、下载源、引擎管理、关于。 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    private lateinit var settings: SettingsStore
    private lateinit var engines: EngineManager
    private var downloading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        settings = SettingsStore(this)
        engines = EngineManager(this)

        b.toolbar.setNavigationOnClickListener { finish() }

        setupTheme()
        setupMcp()
        setupDownloadSource()
        setupEngines()
        setupAbout()
        refreshEngineStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshEngineStatus()
        refreshMcpStatus()
    }

    // ------------------------------------------------------------ 外观
    private fun setupTheme() {
        b.themeGroup.check(
            when (settings.themeMode) {
                "light" -> R.id.radioLight
                "dark" -> R.id.radioDark
                else -> R.id.radioSystem
            }
        )
        b.themeGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.radioLight -> "light"
                R.id.radioDark -> "dark"
                else -> "system"
            }
            if (mode == settings.themeMode) return@setOnCheckedChangeListener
            settings.themeMode = mode
            AppCompatDelegate.setDefaultNightMode(
                when (mode) {
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
    }

    // ------------------------------------------------------------ MCP
    private fun setupMcp() {
        b.mcpEnabled.isChecked = settings.mcpEnabled
        b.mcpPort.setText(settings.mcpPort.toString())
        b.mcpToken.setText(settings.mcpToken)
        b.mcpLan.isChecked = settings.mcpAllowLan
        refreshMcpStatus()

        b.mcpApply.setOnClickListener {
            val port = b.mcpPort.text?.toString()?.toIntOrNull() ?: settings.mcpPort
            settings.mcpEnabled = b.mcpEnabled.isChecked
            settings.mcpPort = port.coerceIn(1024, 65535)
            settings.mcpToken = b.mcpToken.text?.toString()?.trim().orEmpty()
            settings.mcpAllowLan = b.mcpLan.isChecked
            McpServer.restart(settings)
            refreshMcpStatus()
            toast("MCP 设置已应用")
        }
    }

    private fun refreshMcpStatus() {
        b.mcpStatus.text = if (McpServer.isRunning) {
            val host = if (settings.mcpAllowLan) "0.0.0.0" else "127.0.0.1"
            "运行中：http://$host:${settings.mcpPort}/mcp" +
                (if (settings.mcpToken.isNotBlank()) "（需 Token）" else "")
        } else "未运行"
    }

    // ------------------------------------------------------------ 下载源
    private fun setupDownloadSource() {
        val mapping = linkedMapOf(
            R.id.radioGithub to "github",
            R.id.radioProxyCom to "gh-proxy.com",
            R.id.radioProxyOrg to "gh-proxy.org",
            R.id.radioGhfast to "ghfast.top",
            R.id.radioProxyNet to "ghproxy.net",
            R.id.radioCustom to "custom",
        )
        mapping.entries.firstOrNull { it.value == settings.downloadSourceId }
            ?.let { b.downloadGroup.check(it.key) }
        b.customSourceInput.setText(settings.customSourcePrefix)
        b.customSourceInput.isEnabled = settings.downloadSourceId == "custom"
        updateSourcePreview()

        b.downloadGroup.setOnCheckedChangeListener { _, checkedId ->
            val id = mapping[checkedId] ?: "github"
            settings.downloadSourceId = id
            b.customSourceInput.isEnabled = id == "custom"
            updateSourcePreview()
        }
        b.customSourceInput.doAfterTextChanged {
            settings.customSourcePrefix = b.customSourceInput.text?.toString().orEmpty().trim()
            updateSourcePreview()
        }
    }

    private fun updateSourcePreview() {
        val prefix = settings.effectiveSourcePrefix()
        val tail = "xieani090612/RiscVForge/releases/latest/download/riscvforge-engine-arm64-v8a.zip"
        b.sourcePreview.text = if (prefix.isBlank()) {
            "实际地址：https://github.com/$tail"
        } else {
            "实际地址：${prefix.trimEnd('/')}/https://github.com/$tail"
        }
    }

    // ------------------------------------------------------------ 引擎
    private fun setupEngines() {
        b.qemuBtnInstall.setOnClickListener {
            installEngine(EngineCatalog.QEMU_RISCV, b.qemuProgress, b.qemuStatus, b.qemuBtnInstall)
        }
        b.espBtnInstall.setOnClickListener {
            installEngine(EngineCatalog.QEMU_ESP, b.espProgress, b.espStatus, b.espBtnInstall)
        }
        b.qemuBtnDefault.setOnClickListener {
            setDefault(EngineCatalog.QEMU_RISCV)
        }
        b.espBtnDefault.setOnClickListener {
            setDefault(EngineCatalog.QEMU_ESP)
        }
        b.qemuBtnDelete.setOnClickListener { confirmDelete(EngineCatalog.QEMU_RISCV) }
        b.espBtnDelete.setOnClickListener { confirmDelete(EngineCatalog.QEMU_ESP) }
        b.emuBtnInstall.setOnClickListener {
            installEngine(EngineCatalog.ESP_EMU, b.emuProgress, b.emuStatus, b.emuBtnInstall)
        }
        b.emuBtnDefault.setOnClickListener { setDefault(EngineCatalog.ESP_EMU) }
        b.emuBtnDelete.setOnClickListener { confirmDelete(EngineCatalog.ESP_EMU) }
    }

    private fun refreshEngineStatus() {
        bindEngineStatus(EngineCatalog.QEMU_RISCV, b.qemuStatus, b.qemuBtnInstall, b.qemuBtnDefault, b.qemuBtnDelete)
        bindEngineStatus(EngineCatalog.QEMU_ESP, b.espStatus, b.espBtnInstall, b.espBtnDefault, b.espBtnDelete)
        bindEngineStatus(EngineCatalog.ESP_EMU, b.emuStatus, b.emuBtnInstall, b.emuBtnDefault, b.emuBtnDelete)
    }

    private fun bindEngineStatus(
        engine: EngineInfo,
        status: android.widget.TextView,
        installBtn: com.google.android.material.button.MaterialButton,
        defaultBtn: com.google.android.material.button.MaterialButton,
        deleteBtn: com.google.android.material.button.MaterialButton,
    ) {
        val installed = engines.isInstalled(engine.id)
        val isDefault = settings.defaultEngineId == engine.id
        val bins = if (installed) engines.installedBinaries(engine.id) else emptyList()
        status.text = when {
            !installed -> "未安装"
            isDefault -> "已安装（默认引擎）· ${bins.joinToString(" ")}"
            else -> "已安装 · ${bins.joinToString(" ")}"
        }
        installBtn.text = if (installed) "重新下载" else "下载"
        installBtn.isEnabled = !downloading
        defaultBtn.isEnabled = installed && !isDefault
        deleteBtn.isEnabled = installed && !downloading
    }

    private fun installEngine(
        engine: EngineInfo,
        progress: android.widget.ProgressBar,
        status: android.widget.TextView,
        installBtn: com.google.android.material.button.MaterialButton,
    ) {
        if (downloading) {
            toast("已有下载任务进行中，请稍候")
            return
        }
        downloading = true
        val prefix = settings.effectiveSourcePrefix()
        val sourceLabel = if (prefix.isBlank()) "GitHub 官方" else prefix
        val url = DownloadSources.resolve(
            prefix,
            "https://github.com/xieani090612/RiscVForge/releases/latest/download/${engine.assetName}"
        )
        progress.visibility = View.VISIBLE
        progress.progress = 0
        status.text = "正在从 $sourceLabel 下载…"
        installBtn.isEnabled = false
        b.qemuBtnInstall.isEnabled = false
        b.espBtnInstall.isEnabled = false
        b.emuBtnInstall.isEnabled = false
        toast("开始下载 ${engine.displayName}")
        lifecycleScope.launch {
            val r = engines.downloadAndInstall(engine.id, url) { pct ->
                runOnUiThread {
                    if (pct in 0..100) {
                        progress.progress = pct
                        status.text = "下载中 $pct%"
                    }
                }
            }
            downloading = false
            progress.visibility = View.GONE
            if (r.isSuccess) {
                toast("${engine.displayName} 安装完成")
            } else {
                val msg = r.exceptionOrNull()?.message ?: "未知错误"
                toast("下载失败：$msg（可在本页换下载源重试）")
            }
            refreshEngineStatus()
        }
    }

    private fun confirmDelete(engine: EngineInfo) {
        AlertDialog.Builder(this)
            .setTitle("删除引擎")
            .setMessage("删除 ${engine.displayName} 的本地文件？已下载的引擎需要重新下载。")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    engines.delete(engine.id)
                    toast("已删除 ${engine.displayName}")
                    refreshEngineStatus()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun setDefault(engine: EngineInfo) {
        settings.defaultEngineId = engine.id
        toast("默认引擎：${engine.displayName}")
        refreshEngineStatus()
    }

    // ------------------------------------------------------------ 关于
    private fun setupAbout() {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        b.aboutVersion.text = "RiscVForge $version"

        b.licensesLink.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("开源许可与素材来源")
                .setMessage(
                    "界面组件：Material Components for Android（Apache-2.0）\n" +
                        "图标：Material Symbols，Google（Apache-2.0）\n" +
                        "https://fonts.google.com/icons\n" +
                        "AndroidX 库（Apache-2.0）\n" +
                        "QEMU：GPL-2.0（含 Espressif QEMU 分支 GPL-2.0）\n" +
                        "ESP-EMU：Apache-2.0（Espressif）\n" +
                        "OpenSBI（BSD-2-Clause）\n\n" +
                        "本应用不含任何需要付费授权的素材。"
                )
                .setPositiveButton("好的", null)
                .show()
        }
        b.repoLink.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/xieani090612/RiscVForge")))
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
