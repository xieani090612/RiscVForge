package dev.riscvforge.app.engine

/** 引擎支持的一个机型（machine）及其可执行文件。 */
data class MachineInfo(
    val id: String,
    val label: String,
    val arch: String,
    val binary: String,
    val firmwareExts: List<String> = listOf("elf", "bin", "img"),
)

/** 一个可下载的引擎。 */
data class EngineInfo(
    val id: String,
    val displayName: String,
    val version: String,
    val description: String,
    val assetName: String,
    val repoUrl: String,
    val license: String,
    val machines: List<MachineInfo>,
    val isEsp: Boolean = false,
    val isEspEmu: Boolean = false,
    val supportsAudio: Boolean = true,
    val supportsBios: Boolean = true,
    val supportsInitrd: Boolean = true,
    val sizeMb: Int = 0,
) {
    val defaultMachine: MachineInfo get() = machines.first()
    val firmwareExts: List<String> get() = machines.flatMap { it.firmwareExts }.distinct()
}

/**
 * 引擎清单。
 *
 * qemu-riscv / qemu-esp 的 zip 由 GitHub Actions 构建并发布到
 * https://github.com/xieani090612/RiscVForge/releases/latest/download/<assetName>
 */
object EngineCatalog {
    val QEMU_RISCV = EngineInfo(
        id = "qemu-riscv",
        displayName = "QEMU (RISC-V)",
        version = "11.1.4",
        description = "上游 QEMU：64/32 位 RISC-V 通用机器。画面走 VNC，音频走 wav 录制。",
        assetName = "riscvforge-engine-arm64-v8a.zip",
        repoUrl = "https://github.com/xieani090612/RiscVForge",
        license = "GPL-2.0",
        machines = listOf(
            MachineInfo("virt", "virt · RV64", "riscv64", "qemu-system-riscv64"),
            MachineInfo("virt", "virt · RV32", "riscv32", "qemu-system-riscv32"),
            MachineInfo("sifive_u", "SiFive U54", "riscv64", "qemu-system-riscv64"),
            MachineInfo("sifive_e", "SiFive E31", "riscv32", "qemu-system-riscv32"),
            MachineInfo("spike", "Spike 参考平台", "riscv64", "qemu-system-riscv64"),
            MachineInfo("microchip-icicle-kit", "Microchip Icicle Kit", "riscv64", "qemu-system-riscv64"),
            MachineInfo("shakti_c", "Shakti C", "riscv64", "qemu-system-riscv64"),
            MachineInfo("k230", "Canaan K230", "riscv64", "qemu-system-riscv64"),
            MachineInfo("opentitan", "OpenTitan", "riscv32", "qemu-system-riscv32"),
        ),
        sizeMb = 11,
    )

    val QEMU_ESP = EngineInfo(
        id = "qemu-esp",
        displayName = "QEMU (ESP32 系列)",
        version = "9.2.2-20261109",
        description = "Espressif 官方 QEMU 分支：ESP32 / ESP32-S3 (Xtensa) 与 ESP32-C3/C5/C6/C61/H2/H4/P4 (RISC-V)。固件用整片 flash 镜像 (.bin) 或 .elf。",
        assetName = "riscvforge-esp-engine-arm64-v8a.zip",
        repoUrl = "https://github.com/espressif/qemu",
        license = "GPL-2.0",
        isEsp = true,
        supportsAudio = false,
        supportsBios = false,
        supportsInitrd = false,
        machines = listOf(
            MachineInfo("esp32", "ESP32 · Xtensa LX6", "xtensa", "qemu-system-xtensa", listOf("bin", "elf")),
            MachineInfo("esp32s3", "ESP32-S3 · Xtensa LX7", "xtensa", "qemu-system-xtensa", listOf("bin", "elf")),
            MachineInfo("esp32c3", "ESP32-C3 · RISC-V", "riscv32", "qemu-system-riscv32", listOf("bin", "elf")),
            MachineInfo("esp32c5", "ESP32-C5 · RISC-V", "riscv32", "qemu-system-riscv32", listOf("bin", "elf")),
            MachineInfo("esp32c6", "ESP32-C6 · RISC-V", "riscv32", "qemu-system-riscv32", listOf("bin", "elf")),
            MachineInfo("esp32c61", "ESP32-C61 · RISC-V", "riscv32", "qemu-system-riscv32", listOf("bin", "elf")),
            MachineInfo("esp32h2", "ESP32-H2 · RISC-V", "riscv32", "qemu-system-riscv32", listOf("bin", "elf")),
            MachineInfo("esp32h4", "ESP32-H4 · RISC-V", "riscv32", "qemu-system-riscv32", listOf("bin", "elf")),
            MachineInfo("esp32p4", "ESP32-P4 · RISC-V", "riscv32", "qemu-system-riscv32", listOf("bin", "elf")),
        ),
        sizeMb = 15,
    )

    val ESP_EMU = EngineInfo(
        id = "esp-emu",
        displayName = "ESP-EMU",
        version = "1.6.0",
        description = "Espressif 官方 ESP-EMU：真实芯片 ROM 启动，支持 ESP32-S31（含 Mosaico 屏幕触摸）与 S3、C3/C5/C6、H2、P4。画面走虚拟屏幕（需固件驱动），音频录 I2S 输出。",
        assetName = "riscvforge-espemu-engine-arm64-v8a.zip",
        repoUrl = "https://github.com/espressif/esp-emulator",
        license = "Apache-2.0",
        isEspEmu = true,
        supportsAudio = true,
        supportsBios = false,
        supportsInitrd = false,
        machines = listOf(
            MachineInfo("esp32s31", "ESP32-S31 · 双核 RISC-V", "riscv32", "esp-emu", listOf("bin", "hex")),
            MachineInfo("esp32s3", "ESP32-S3 · Xtensa LX7", "xtensa", "esp-emu", listOf("bin", "hex")),
            MachineInfo("esp32", "ESP32 · Xtensa LX6", "xtensa", "esp-emu", listOf("bin", "hex")),
            MachineInfo("esp32c3", "ESP32-C3 · RISC-V", "riscv32", "esp-emu", listOf("bin", "hex")),
            MachineInfo("esp32c5", "ESP32-C5 · RISC-V", "riscv32", "esp-emu", listOf("bin", "hex")),
            MachineInfo("esp32c6", "ESP32-C6 · RISC-V", "riscv32", "esp-emu", listOf("bin", "hex")),
            MachineInfo("esp32h2", "ESP32-H2 · RISC-V", "riscv32", "esp-emu", listOf("bin", "hex")),
            MachineInfo("esp32p4", "ESP32-P4 · RISC-V", "riscv32", "esp-emu", listOf("bin", "hex")),
        ),
        sizeMb = 9,
    )

    val ALL = listOf(QEMU_RISCV, QEMU_ESP, ESP_EMU)
    const val DEFAULT_ID = "qemu-riscv"

    fun byId(id: String): EngineInfo = ALL.firstOrNull { it.id == id } ?: QEMU_RISCV
}

/** 下载源：GitHub 直连或加速前缀。 */
data class DownloadSource(
    val id: String,
    val label: String,
    val prefix: String,
) {
    val isCustom: Boolean get() = id == "custom"
}

object DownloadSources {
    val ALL = listOf(
        DownloadSource("github", "GitHub 官方（直连）", ""),
        DownloadSource("gh-proxy.com", "gh-proxy.com", "https://gh-proxy.com/"),
        DownloadSource("gh-proxy.org", "gh-proxy.org", "https://gh-proxy.org/"),
        DownloadSource("ghfast.top", "ghfast.top", "https://ghfast.top/"),
        DownloadSource("ghproxy.net", "ghproxy.net", "https://ghproxy.net/"),
        DownloadSource("custom", "自定义代理前缀", "custom"),
    )

    fun byId(id: String): DownloadSource = ALL.firstOrNull { it.id == id } ?: ALL[0]

    /** 把 https://github.com/... 变成 https://<前缀>/https://github.com/... */
    fun resolve(prefix: String, originalUrl: String): String {
        val p = prefix.trim()
        if (p.isEmpty() || p == "custom") return originalUrl
        return if (p.endsWith("/")) "$p$originalUrl" else "$p/$originalUrl"
    }
}
