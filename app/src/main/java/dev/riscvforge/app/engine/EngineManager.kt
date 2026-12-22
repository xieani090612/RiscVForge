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
 * 引擎 = 一套可执行的模拟器二进制（QEMU RISC-V / ESP32 等）。
 *
 * 目录约定（全部在 App 私有目录，不需要存储权限）：
 *   files/engines/<id>/bin/qemu-system-riscv64
 *   files/engines/<id>/bin/qemu-system-riscv32
 *   files/engines/<id>/bin/qemu-system-xtensa
 *   files/engines/<id>/share/qemu/opensbi-*.bin
 *   files/engines/<id>/.installed      安装完成的标记
 */
class EngineManager(private val context: Context) {

    private val root: File get() = File(context.filesDir, "engines").apply { mkdirs() }

    fun engineDir(id: String): File = File(root, id)

    /**
     * 按引擎 + 机型 + 架构挑二进制。
     * 找不到指定机型时退到同架构机型，再退到引擎默认机型。
     */
    fun binaryFor(id: String, machine: String = "", arch: String = ""): File? {
        val engine = EngineCatalog.byId(id)
        val mi = engine.machines.firstOrNull { it.id == machine && (arch.isBlank() || it.arch == arch) }
            ?: engine.machines.firstOrNull { it.arch == arch }
            ?: engine.defaultMachine
        val bin = File(engineDir(id), "bin/${mi.binary}")
        return bin.takeIf { it.exists() && it.canExecute() }
    }

    fun isInstalled(id: String): Boolean = File(engineDir(id), ".installed").exists()

    fun installedBinaries(id: String): List<String> =
        File(engineDir(id), "bin").listFiles()
            ?.filter { it.isFile && it.name.startsWith("qemu-system-") && it.canExecute() }
            ?.map { it.name } ?: emptyList()

    /** 从 assets 里的 zip 安装（APK 内置引擎时用）。 */
    suspend fun installFromAssets(assetName: String, id: String): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = prepareDir(id)
                context.assets.open(assetName).use { input -> unzip(input, dir) }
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
            if (tmpZip.exists()) tmpZip.delete()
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

    /** 卸载引擎（删除整个引擎目录）。 */
    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        val dir = engineDir(id)
        dir.exists() && dir.deleteRecursively()
    }

    private fun prepareDir(id: String): File {
        val dir = engineDir(id)
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    private fun finalize(dir: File): File {
        val binDir = File(dir, "bin")
        val bins = binDir.listFiles { f -> f.isFile && f.name.startsWith("qemu-system-") }
            ?: emptyArray()
        require(bins.isNotEmpty()) { "引擎包里没有 qemu-system-* 二进制" }
        bins.forEach { it.setExecutable(true, false) }
        binDir.listFiles()?.forEach { it.setExecutable(true, false) }
        File(dir, ".installed").writeText(System.currentTimeMillis().toString())
        return bins.first()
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
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "RiscVForge")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val host = runCatching { URL(url).host }.getOrDefault(url)
                error("下载失败 HTTP $code（来源 $host）")
            }
            val total = conn.contentLengthLong
            if (total in 1..1024) error("服务器返回的不是引擎包（仅 $total 字节）")
            var read = 0L
            conn.inputStream.use { ins ->
                FileOutputStream(dest).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        read += n
                        if (total > 0) onProgress(((read * 100) / total).toInt().coerceIn(0, 100))
                    }
                }
            }
            if (read < 1024) error("下载的文件过小（$read 字节），请检查下载源")
        } finally {
            conn.disconnect()
        }
    }
}
