package dev.riscvforge.app.settings

import android.content.Context
import dev.riscvforge.app.engine.DownloadSources
import dev.riscvforge.app.engine.EngineCatalog

/** 简单的 SharedPreferences 设置存储。 */
class SettingsStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("riscvforge.settings", Context.MODE_PRIVATE)

    /** "system" | "light" | "dark" */
    var themeMode: String
        get() = prefs.getString(KEY_THEME, "system") ?: "system"
        set(v) { prefs.edit().putString(KEY_THEME, v).apply() }

    /** DownloadSources 里的 id */
    var downloadSourceId: String
        get() = prefs.getString(KEY_SOURCE, "github") ?: "github"
        set(v) { prefs.edit().putString(KEY_SOURCE, v).apply() }

    /** 自定义下载源前缀 */
    var customSourcePrefix: String
        get() = prefs.getString(KEY_CUSTOM_SOURCE, "") ?: ""
        set(v) { prefs.edit().putString(KEY_CUSTOM_SOURCE, v).apply() }

    /** 默认 / 当前选中的引擎 id */
    var defaultEngineId: String
        get() = prefs.getString(KEY_ENGINE, EngineCatalog.DEFAULT_ID) ?: EngineCatalog.DEFAULT_ID
        set(v) { prefs.edit().putString(KEY_ENGINE, v).apply() }

    /** 高级参数区默认是否展开 */
    var showAdvanced: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ADVANCED, false)
        set(v) { prefs.edit().putBoolean(KEY_SHOW_ADVANCED, v).apply() }

    // ---- MCP 服务器（供 Agent 连接） ----
    var mcpEnabled: Boolean
        get() = prefs.getBoolean(KEY_MCP_ENABLED, true)
        set(v) { prefs.edit().putBoolean(KEY_MCP_ENABLED, v).apply() }

    var mcpPort: Int
        get() = prefs.getInt(KEY_MCP_PORT, 9330)
        set(v) { prefs.edit().putInt(KEY_MCP_PORT, v).apply() }

    /** 非空时要求 Authorization: Bearer <token> */
    var mcpToken: String
        get() = prefs.getString(KEY_MCP_TOKEN, "") ?: ""
        set(v) { prefs.edit().putString(KEY_MCP_TOKEN, v).apply() }

    /** true = 监听 0.0.0.0（局域网可达）；false = 仅 127.0.0.1 */
    var mcpAllowLan: Boolean
        get() = prefs.getBoolean(KEY_MCP_LAN, false)
        set(v) { prefs.edit().putBoolean(KEY_MCP_LAN, v).apply() }

    /** 当前生效的下载源前缀（GitHub 官方返回空串）。 */
    fun effectiveSourcePrefix(): String {
        val source = DownloadSources.byId(downloadSourceId)
        return if (source.isCustom) customSourcePrefix else source.prefix
    }

    companion object {
        private const val KEY_THEME = "theme_mode"
        private const val KEY_SOURCE = "download_source"
        private const val KEY_CUSTOM_SOURCE = "custom_source_prefix"
        private const val KEY_ENGINE = "default_engine"
        private const val KEY_SHOW_ADVANCED = "show_advanced"
        private const val KEY_MCP_ENABLED = "mcp_enabled"
        private const val KEY_MCP_PORT = "mcp_port"
        private const val KEY_MCP_TOKEN = "mcp_token"
        private const val KEY_MCP_LAN = "mcp_allow_lan"
    }
}
