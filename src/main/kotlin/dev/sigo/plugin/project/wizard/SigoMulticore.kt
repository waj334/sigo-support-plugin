package dev.sigo.plugin.project.wizard

import dev.sigo.plugin.sigoc.TargetSummary

/** How a new project uses a multi-core chip's cores. */
enum class CoreMode {
    /** One program scheduled across every core: sigoc's default on a multi-core CPU. */
    SMP,

    /** One program on core 0 alone (the nosmp build tag on a multi-core CPU). */
    SINGLE,

    /** A program per core, each its own image with its own runtime (target.yaml's cores:). */
    AMP,
}

/** How core 0's program starts the other core of an AMP project. */
enum class AmpBoot {
    /** STM32H7 dual-core: the Cortex-M7 releases the Cortex-M4 (cm7.BootCM4). */
    STM32H7_CM4,

    /**
     * RP2350: core 0 launches core 1 from its image's flash window. Each core
     * runs Arm or RISC-V, chosen per core: mixing them is only possible as AMP.
     */
    RP2350,
}

/** One core's program in an AMP project. */
data class AmpCore(
    /** The core's name in target.yaml's cores:, also its package directory. */
    val name: String,
    val cpu: String,
    val platformPackage: String,
    val hardFloat: Boolean,
)

/** The cores of an AMP project, core 0 first, and how core 0 starts the rest. */
data class AmpLayout(val cores: List<AmpCore>, val boot: AmpBoot)

/**
 * Which ways of using its cores the wizard offers for a CPU.
 *
 * SMP and one core are offered on every multi-core CPU. AMP only where the
 * wizard has a template: it needs the chip's API for starting the other core
 * and, where the cores share memory, a linker script per core that splits it.
 */
object SigoMulticore {
    private val STM32H7_DUAL = Regex("""^(stm32h7\w+?)(-cm7|-cm4)?$""")

    /** Flash and RAM windows of the RP2350 AMP template's two images, as the amp-mixed example has them. */
    const val RP2350_CORE1_FLASH = "0x10080000"

    /** The RP2350's cores, each of which runs Arm or RISC-V. */
    const val RP2350_CORES = 2

    /** The CPU targets of the RP2350's two architectures, Arm first; empty if [cpu] isn't an RP2350. */
    fun rp2350Architectures(cpu: String, targets: List<TargetSummary>): List<TargetSummary> =
        if (cpu != "rp2350" && cpu != "rp2350-riscv") emptyList()
        else listOf("rp2350", "rp2350-riscv").mapNotNull { name -> targets.firstOrNull { it.cpu == name } }

    /** Whether [t] is a RISC-V target. */
    fun isRiscV(t: TargetSummary): Boolean = t.arch.startsWith("riscv") || t.cpu.endsWith("-riscv")

    /** The RP2350 core's architecture, as the dialog names it. */
    fun architectureLabel(t: TargetSummary): String =
        if (isRiscV(t)) "RISC-V Hazard3 (${t.cpu})" else "Arm Cortex-M33 (${t.cpu})"

    /**
     * The AMP layout for [target] (core 0's CPU), or null where the wizard has
     * none. On the RP2350 [archs] picks each core's architecture, by core
     * number; a core without one runs [target]'s.
     */
    fun ampLayout(target: TargetSummary, targets: List<TargetSummary>, archs: List<TargetSummary?> = emptyList()): AmpLayout? {
        val byCpu = targets.associateBy { it.cpu }
        STM32H7_DUAL.matchEntire(target.cpu)?.let { m ->
            val base = m.groupValues[1]
            val cm7 = byCpu["$base-cm7"]
            val cm4 = byCpu["$base-cm4"]
            if (cm7 != null && cm4 != null && cm7.platformPackage.endsWith("/cm7")) {
                return AmpLayout(listOf(core("cm7", cm7), core("cm4", cm4)), AmpBoot.STM32H7_CM4)
            }
        }
        if (rp2350Architectures(target.cpu, targets).isNotEmpty()) {
            fun arch(i: Int) = archs.getOrNull(i)?.takeIf { rp2350Architectures(it.cpu, targets).isNotEmpty() } ?: target
            return AmpLayout((0 until RP2350_CORES).map { core("core$it", arch(it)) }, AmpBoot.RP2350)
        }
        return null
    }

    /** The modes offered for [target]: empty for a single-core CPU without an AMP template. */
    fun modes(target: TargetSummary?, targets: List<TargetSummary>): List<CoreMode> {
        if (target == null) return emptyList()
        val amp = ampLayout(target, targets) != null
        return buildList {
            if (target.numCores > 1) {
                add(CoreMode.SMP)
                add(CoreMode.SINGLE)
            } else if (amp) {
                add(CoreMode.SINGLE)
            }
            if (amp) add(CoreMode.AMP)
        }
    }

    private fun core(name: String, t: TargetSummary) =
        AmpCore(name, t.cpu, t.platformPackage, t.fpu.isNotEmpty() && t.fpu != "none")
}
