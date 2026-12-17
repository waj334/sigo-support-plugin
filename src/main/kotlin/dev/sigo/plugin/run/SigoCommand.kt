package dev.sigo.plugin.run

import com.intellij.util.execution.ParametersListUtil
import dev.sigo.plugin.target.SigoTarget

/** Builds the sigoc command line of a SiGo run configuration. */
object SigoCommand {
    /** Programmers that go through a debug probe, not the board's own USB port. */
    val PROBE_PROGRAMMERS = setOf("jlink", "probe-rs", "openocd", "stlink", "cubeprog", "qemu")

    val PROGRAMMERS = listOf(
        "jlink", "probe-rs", "openocd", "stlink", "cubeprog", "uf2", "teensy", "dfu", "bossac",
        "espserial", "esptool", "nrfdfu", "qemu",
    )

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
        o.packages?.takeIf { it.isNotBlank() }?.let { addAll(ParametersListUtil.parse(it)) }
    }
}
