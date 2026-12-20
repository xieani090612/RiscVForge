package dev.riscvforge.app.log

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 把一次运行的日志目录打成 zip，便于分享。
 *
 * 包内容：
 *   console.log          串口 + QEMU 全部输出
 *   meta.txt             设备信息、引擎版本、完整命令行、退出码
 *   session/*.png        （若有）画面截图
 *   audio/*.wav          （若有）音频录制
 */
class LogPacker(private val context: Context) {

    /** 打包指定会话目录，返回 zip 文件。 */
    suspend fun pack(sessionDir: File, extraMeta: Map<String, String> = emptyMap()): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val outDir = File(context.cacheDir, "exports").apply { mkdirs() }
                val zip = File(outDir, "riscvforge-log-$stamp.zip")

                ZipOutputStream(zip.outputStream().buffered()).use { zos ->
                    // 1. meta
                    zos.putNextEntry(ZipEntry("meta.txt"))
                    zos.write(buildMeta(sessionDir, extraMeta).toByteArray())
                    zos.closeEntry()

                    // 2. 目录里所有文件
                    sessionDir.walkTopDown()
                        .filter { it.isFile }
                        .forEach { f ->
                            val rel = f.relativeTo(sessionDir).path.replace('\\', '/')
                            zos.putNextEntry(ZipEntry(rel))
                            f.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                }
                zip
            }
        }

    private fun buildMeta(dir: File, extra: Map<String, String>): String = buildString {
        appendLine("RiscVForge 运行日志")
        appendLine("=".repeat(40))
        appendLine("打包时间: ${Date()}")
        appendLine("日志目录: ${dir.name}")
        appendLine()
        appendLine("--- 设备 ---")
        appendLine("厂商: ${android.os.Build.MANUFACTURER}")
        appendLine("型号: ${android.os.Build.MODEL}")
        appendLine("Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
        appendLine("ABI: ${android.os.Build.SUPPORTED_ABIS.joinToString()}")
        appendLine("SoC: ${runCatching { android.os.Build.SOC_MODEL }.getOrDefault("未知")}")
        appendLine("CPU 核数: ${Runtime.getRuntime().availableProcessors()}")
        appendLine()
        appendLine("--- App ---")
        appendLine("版本: ${appVersion()}")
        appendLine()
        extra.forEach { (k, v) -> appendLine("$k: $v") }
        appendLine()
        appendLine("--- 文件清单 ---")
        dir.walkTopDown().filter { it.isFile }.forEach {
            appendLine("${it.relativeTo(dir).path}  (${it.length()} bytes)")
        }
    }

    private fun appVersion(): String = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        "${pi.versionName} (${pi.versionCode})"
    }.getOrDefault("未知")

    /** 生成分享 Intent。 */
    fun shareIntent(zip: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            zip,
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "RiscVForge 日志")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
