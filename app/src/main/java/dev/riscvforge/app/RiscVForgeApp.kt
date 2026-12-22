package dev.riscvforge.app

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import dev.riscvforge.app.mcp.McpServer
import dev.riscvforge.app.mcp.McpTools
import dev.riscvforge.app.settings.SettingsStore

/** 应用入口：按设置应用明暗主题。 */
class RiscVForgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        applyTheme(SettingsStore(this))
        McpTools.appContext = this
        McpServer.restart(SettingsStore(this))
    }

    companion object {
        fun applyTheme(store: SettingsStore) {
            AppCompatDelegate.setDefaultNightMode(
                when (store.themeMode) {
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
    }
}
