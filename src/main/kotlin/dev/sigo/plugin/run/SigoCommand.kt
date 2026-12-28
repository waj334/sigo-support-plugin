package dev.sigo.plugin.run

import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Files
import java.nio.file.Paths
import dev.sigo.plugin.target.SigoTarget

/** Builds the sigoc command line of a SiGo run configuration. */
object SigoCommand {
    /** Programmers that go through a debug probe, not the board's own USB port. */
    val PROBE_PROGRAMMERS = setOf("jlink", "probe-rs", "openocd", "stlink", "cubeprog", "qemu")

    val PROGRAMMERS = listOf(
        "jlink", "probe-rs", "openocd", "stlink", "cubeprog", "uf2", "teensy", "dfu", "bossac",
        "espserial", "esptool", "nrfdfu", "qemu",
    )

    /** `sigoc gdb` debug backends. */
    val DEBUG_BACKENDS = listOf("jlink", "openocd", "probe-rs", "qemu", "usb-stub", "esp-usb-jtag", "cmsis-dap")

    /**
     * The `sigoc gdb` arguments of a debug session (`sigoc dap` takes them in
     * its launch request). A Flash configuration debugs with its target and
     * device; its programmer only when it is also a debug backend.
     * [debugger] is the status bar's backend: when set, it is used instead.
     */
    fun debugArgs(
        kind: SigoRunKind, o: SigoRunOptions, active: SigoTarget?, selectedDevice: String?, debugger: String? = null,
    ): List<String> = buildList {
        val target = when {
            o.useActiveTarget -> active
            !o.configFile.isNullOrEmpty() -> SigoTarget(configFile = o.configFile, core = o.core)
            !o.cpu.isNullOrEmpty() -> SigoTarget(cpu = o.cpu, float = o.float)
            else -> null
        }
        target?.let { addAll(it.buildArgs()) }
        o.opt?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("-O", it)) }
        o.gc?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--gc", it)) }
        o.safety?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--safety", it)) }
        val backend = debugger?.takeIf { it.isNotEmpty() }
            ?: o.programmer?.takeIf { it.isNotEmpty() && (kind == SigoRunKind.DEBUG || it in DEBUG_BACKENDS) }
        backend?.let { addAll(listOf("-p", it)) }
        val device = o.deviceId?.takeIf { it.isNotEmpty() } ?: selectedDevice?.takeIf { it.isNotEmpty() }
        device?.let { addAll(listOf("--device-id", it)) }
        if (kind == SigoRunKind.DEBUG) {
            o.remote?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--remote", it.trim())) }
            if (!o.goroutines) add("--no-goroutines")
            o.extraArgs?.takeIf { it.isNotBlank() }?.let { addAll(ParametersListUtil.parse(it)) }
        }
        addAll(packageArgs(o, target))
    }

    /**
     * The arguments after `sigoc`. [active] is the status bar's target, used
     * when the options say so; [selectedDevice] is the toolbar's device, used
     * when the options name none.
     */
    fun args(kind: SigoRunKind, o: SigoRunOptions, active: SigoTarget?, selectedDevice: String?): List<String> = buildList {
        add(kind.command)
        add("--json")
        add("--no-tui")

        val target = when {
            o.useActiveTarget -> active
            !o.configFile.isNullOrEmpty() -> SigoTarget(configFile = o.configFile, core = o.core)
            !o.cpu.isNullOrEmpty() -> SigoTarget(cpu = o.cpu, float = o.float)
            else -> null // sigoc test's default: QEMU
        }
        if (target != null) {
            if (kind == SigoRunKind.TEST) {
                // 'sigoc test' has no --core; a target.yaml goes to --config.
                if (target.isConfig) addAll(listOf("--config", target.configFile!!))
                else {
                    target.cpu?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--cpu", it)) }
                    target.float?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--float", it)) }
                }
            } else {
                addAll(target.buildArgs())
            }
        }

        o.opt?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("-O", it)) }
        o.gc?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--gc", it)) }
        o.safety?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--safety", it)) }
        if (o.debugInfo) add("-g")

        val onHardware = kind == SigoRunKind.FLASH || (kind == SigoRunKind.TEST && target != null)
        if (onHardware) {
            o.programmer?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("-p", it)) }
            val device = o.deviceId?.takeIf { it.isNotEmpty() } ?: selectedDevice?.takeIf { it.isNotEmpty() }
            device?.let { addAll(listOf(if (kind == SigoRunKind.TEST) "--probe" else "--device-id", it)) }
        }
        if (kind == SigoRunKind.FLASH) {
            o.erase?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--erase", it)) }
            if (!o.verify) add("--verify=false")
            if (!o.reset) add("--reset=false")
        }
        if (kind == SigoRunKind.TEST) {
            o.runPattern?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--run", it)) }
            if (o.short) add("--short")
            o.timeout?.takeIf { it.isNotEmpty() }?.let { addAll(listOf("--timeout", it)) }
        }

        o.extraArgs?.takeIf { it.isNotBlank() }?.let { addAll(ParametersListUtil.parse(it)) }
        if (kind == SigoRunKind.TEST) o.packages?.takeIf { it.isNotBlank() }?.let { addAll(ParametersListUtil.parse(it)) }
        else addAll(packageArgs(o, target))
    }

    /**
     * The package arguments of a build, flash or debug: the configuration's,
     * else the target.yaml's directory when it holds the program, so choosing
     * a target in the status bar is enough. A target.yaml that names its
     * `package:` or lists `cores:` (each with its own package), or sits apart
     * from any Go files (configs/dev.yaml), is left to sigoc, which falls back
     * to the working directory's package.
     */
    fun packageArgs(o: SigoRunOptions, target: SigoTarget?): List<String> {
        o.packages?.takeIf { it.isNotBlank() }?.let { return ParametersListUtil.parse(it) }
        val config = target?.configFile?.takeIf { target.isConfig }?.let { Paths.get(it) } ?: return emptyList()
        val dir = config.toAbsolutePath().parent ?: return emptyList()
        val text = runCatching { Files.readString(config) }.getOrNull() ?: return emptyList()
        // A package key, top-level or a core's (a cores: list), is sigoc's to resolve.
        if (PACKAGE_KEY.containsMatchIn(text) || CORES_KEY.containsMatchIn(text)) return emptyList()
        val hasGo = runCatching { Files.list(dir).use { files -> files.anyMatch { it.fileName.toString().endsWith(".go") } } }.getOrDefault(false)
        return if (hasGo) listOf(dir.toString()) else emptyList()
    }

    private val PACKAGE_KEY = Regex("""^package\s*:""", RegexOption.MULTILINE)
    private val CORES_KEY = Regex("""^cores\s*:""", RegexOption.MULTILINE)
}
