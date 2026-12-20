package dev.riscvforge.app.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * 引擎 = 一套可执行的模拟器二进制（QEMU / Renode / Spike 等）。
 *
 * 目录约定（全部在 App 私有目录，不需要存储权限）：
 *   files/engines/<id>/bin/qemu-system-riscv64
 *   files/engines/<id>/share/qemu/opensbi-*.bin
 *   files/engines/<id>/.installed      安装完成的标记
 */
data class EngineInfo(
    val id: String,
    val displayName: String,
    val version: String,
    val description: String,
    val downloadUrl: String?,
    val binaryName: String,
    val isBuiltIn: Boolean = false,
)

class EngineManager(private val context: Context) {

    private val root: File get() = File(context.filesDir, "engines").apply { mkdirs() }

    fun engineDir(id: String): File = File(root, id)

    fun binaryFor(id: String): File? {
        val dir = engineDir(id)
        val marker = File(dir, ".installed")
        if (!marker.exists()) return null
        return File(dir, "bin/qemu-system-riscv64").takeIf { it.exists() && it.canExecute() }
    }

    fun isInstalled(id: String): Boolean = File(engineDir(id), ".installed").exists()

    fun installedEngines(): List<String> =
        root.listFiles()?.filter { File(it, ".installed").exists() }?.map { it.name } ?: emptyList()

    /** 从 assets 里的 zip 安装（APK 内置引擎时用）。 */
    suspend fun installFromAssets(assetName: String, id: String): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = prepareDir(id)
                context.assets.open(assetName).use { input ->
                    unzip(input, dir)
                }
                finalize(dir)
            }
        }

    /** 从 URL 下载并安装。onProgress 回调 0..100。 */
    suspend fun downloadAndInstall(
        id: String,
        url: String,
        onProgress: (Int) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val tmpZip = File(context.cacheDir, "engine-$id.zip")
            download(url, tmpZip, onProgress)

            val dir = prepareDir(id)
            tmpZip.inputStream().use { unzip(it, dir) }
            tmpZip.delete()
            finalize(dir)
        }
    }

    /** 从用户选的文件安装（本地 zip）。 */
    suspend fun installFromFile(id: String, source: File): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = prepareDir(id)
                source.inputStream().use { unzip(it, dir) }
                finalize(dir)
            }
        }

    private fun prepareDir(id: String): File {
        val dir = engineDir(id)
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    private fun finalize(dir: File): File {
        val bin = File(dir, "bin/qemu-system-riscv64")
        require(bin.exists()) { "引擎包里没有 bin/qemu-system-riscv64" }
        bin.setExecutable(true, false)
        // 顺便给所有 bin 下的可执行文件加权限
        File(dir, "bin").listFiles()?.forEach { it.setExecutable(true, false) }
        File(dir, ".installed").writeText(System.currentTimeMillis().toString())
        return bin
    }

    private fun unzip(input: java.io.InputStream, dest: File) {
        ZipInputStream(input.buffered()).use { zis ->
            var entry = zis.nextEntry
            val canonicalDest = dest.canonicalPath
            while (entry != null) {
                val outFile = File(dest, entry.name)
                // 防 zip 路径穿越
                require(outFile.canonicalPath.startsWith(canonicalDest)) {
                    "非法路径: ${entry.name}"
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                    // 保留可执行位（zip 里未必有）
                    if (entry.name.contains("/bin/") || entry.name.endsWith(".sh")) {
                        outFile.setExecutable(true, false)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "RiscVForge")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("下载失败 HTTP $code")
            val total = conn.contentLengthLong
            var read = 0L
            conn.inputStream.use { ins ->
                FileOutputStream(dest).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        read += n
                        if (total > 0) onProgress(((read * 100) / total).toInt())
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }
}

/** 内置的可用引擎清单。默认选中第一个。 */
object EngineCatalog {
    val ALL = listOf(
        EngineInfo(
            id = "qemu-riscv",
            displayName = "QEMU (RISC-V)",
            version = "11.1.4",
            description = "官方 QEMU，支持 rv32/rv64 系统模拟，VNC 画面 + wav 音频",
            downloadUrl = "https://github.com/xieani090612/RiscVForge/releases/latest/download/riscvforge-engine-arm64-v8a.zip",
            binaryName = "qemu-system-riscv64",
            isBuiltIn = true,
        ),
        EngineInfo(
            id = "renode",
            displayName = "Renode",
            version = "1.17.1",
            description = "板级仿真，外设最全（K210 / FU540 / PolarFire 等 11 个 RISC-V 平台）",
            downloadUrl = null, // 需手动导入
            binaryName = "renode",
        ),
        EngineInfo(
            id = "spike",
            displayName = "Spike",
            version = "1.1.0",
            description = "RISC-V 官方 ISA 参考模拟器，指令语义最准确",
            downloadUrl = null,
            binaryName = "spike",
        ),
    )

    val DEFAULT_ID = "qemu-riscv"
}
