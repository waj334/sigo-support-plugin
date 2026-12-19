package dev.sigo.plugin.project.wizard

/** What the New Project wizard asks for a SiGo project. */
data class SigoNewProjectSettings(
    /** The Go module path; empty means the project directory's name. */
    var modulePath: String = "",
    /** The target CPU, as `sigoc targets` lists it. */
    var cpu: String = "",
    /** The CPU's platform package, which main.go imports. */
    var platformPackage: String = "",
    /** The CPU has an FPU: build hardfp, which uses it. */
    var hardFloat: Boolean = false,
    /** The flash programmer; empty lets sigoc choose. */
    var programmer: String = "",
    /** Build with DWARF debug information. */
    var debug: Boolean = true,
    /** The board package's import path; empty for no board. */
    var boardPackage: String = "",
    /** The board's name, for main.go's comments. */
    var boardName: String = "",
    /** The board package's user LED pin, which main.go blinks; empty for none. */
    var led: String = "",
    /** The HAL pin package of the LED. */
    var pinPackage: String = "",
    /**
     * How a multi-core CPU's cores are used. SMP is sigoc's default (and the
     * value for a single-core CPU); SINGLE adds nosmp on an SMP-capable CPU.
     */
    var coreMode: CoreMode = CoreMode.SMP,
    /** The programs per core, with [CoreMode.AMP]. */
    var amp: AmpLayout? = null,
    /**
     * Start the board's USB CDC serial port (core 0's in an AMP project) and
     * send os.Stdout and os.Stderr, so println and panics, to it. Needs a
     * board whose package has one for the CPU.
     */
    var usbSerial: Boolean = false,
)

/** The files of a new SiGo project. */
object SigoProjectTemplate {
    const val CHIP_MODULE = "pkg.si-go.dev/chip"
    const val BOARD_MODULE = "pkg.si-go.dev/board"

    /** The modules a project for [settings] requires. */
    fun modules(settings: SigoNewProjectSettings): List<String> =
        if (settings.boardPackage.isEmpty()) listOf(CHIP_MODULE) else listOf(CHIP_MODULE, BOARD_MODULE)

    /** The go line written when Go itself can't write go.mod. */
    const val FALLBACK_GO_VERSION = "1.25"

    private val MODULE_PATH = Regex("""^[A-Za-z0-9._~\-]+(/[A-Za-z0-9._~\-]+)*$""")

    /** The module path for [settings] in a directory named [dirName]. */
    fun modulePath(settings: SigoNewProjectSettings, dirName: String): String =
        settings.modulePath.trim().ifEmpty { moduleNameOf(dirName) }

    /** A module name from a directory name: lower case, unsupported characters as dashes. */
    fun moduleNameOf(dirName: String): String =
        dirName.lowercase().replace(Regex("""[^a-z0-9._~\-]+"""), "-").trim('-', '.').ifEmpty { "firmware" }

    /** Why [path] isn't a usable module path, or null if it is. */
    fun validateModulePath(path: String): String? {
        val p = path.trim()
        return when {
            p.isEmpty() -> null
            !MODULE_PATH.matches(p) -> "A module path is slash-separated elements of letters, digits and . _ ~ -"
            p.split('/').any { it.startsWith(".") || it.endsWith(".") } -> "A module path element can't start or end with a dot"
            else -> null
        }
    }

    /** The project's files, by path relative to its directory (go.mod aside: Go writes it). */
    fun files(settings: SigoNewProjectSettings, dirName: String): Map<String, String> {
        val amp = settings.amp?.takeIf { settings.coreMode == CoreMode.AMP }
            ?: return linkedMapOf(
                "target.yaml" to targetYaml(settings, dirName),
                "main.go" to mainGo(settings),
                ".gitignore" to GITIGNORE,
            )
        val files = linkedMapOf("target.yaml" to ampTargetYaml(settings, amp, dirName))
        amp.cores.forEachIndexed { i, core ->
            files["${core.name}/main.go"] = if (i == 0) ampCore0Main(settings, amp) else ampCoreMain(core, amp)
            rp2350LinkerScript(amp, i)?.let { files["${core.name}/target.ld"] = it }
        }
        files[".gitignore"] = GITIGNORE
        return files
    }

    /** The main.go to open after creating the project: core 0's in an AMP project. */
    fun mainFile(settings: SigoNewProjectSettings): String =
        settings.amp?.takeIf { settings.coreMode == CoreMode.AMP }?.let { "${it.cores[0].name}/main.go" } ?: "main.go"

    private const val GITIGNORE = "# sigoc's build output\n/build/\n"

    fun targetYaml(settings: SigoNewProjectSettings, dirName: String): String = buildString {
        append("# The SiGo build target: 'sigoc schema target' describes every setting.\n")
        append("cpu: ").append(settings.cpu).append('\n')
        if (settings.hardFloat) append("float: hardfp\n")
        append("# Optimization level: 0, 1, 2, 3, s or z.\n")
        append("opt: z\n")
        append("debug: ").append(settings.debug).append('\n')
        append("output: build/").append(moduleNameOf(dirName)).append(".elf\n")
        if (settings.coreMode == CoreMode.SINGLE) {
            append("# Run on core 0 alone; without nosmp, goroutines run on every core.\n")
            append("tags: [nosmp]\n")
        }
        if (settings.programmer.isNotEmpty()) {
            append("flash:\n")
            append("  programmer: ").append(settings.programmer).append('\n')
        }
    }

    /** target.yaml of an AMP project: shared settings, then a program per core. */
    fun ampTargetYaml(settings: SigoNewProjectSettings, amp: AmpLayout, dirName: String): String = buildString {
        append("# The SiGo build target: 'sigoc schema target' describes every setting.\n")
        append("# A program per core: 'sigoc build' builds each core's image and merges\n")
        append("# them into output; '--core <name>' builds or flashes one core.\n")
        append("# Optimization level: 0, 1, 2, 3, s or z.\n")
        append("opt: z\n")
        append("debug: ").append(settings.debug).append('\n')
        append("output: build/").append(moduleNameOf(dirName)).append(".elf\n")
        if (settings.programmer.isNotEmpty()) {
            append("flash:\n")
            append("  programmer: ").append(settings.programmer).append('\n')
        }
        append("cores:\n")
        val rp2350 = amp.boot != AmpBoot.STM32H7_CM4
        amp.cores.forEachIndexed { i, core ->
            append("  - name: ").append(core.name).append('\n')
            append("    package: ./").append(core.name).append('\n')
            append("    cpu: ").append(core.cpu).append('\n')
            if (core.hardFloat) append("    float: hardfp\n")
            if (rp2350) {
                append("    # Each core runs its own runtime: neither starts the other core as SMP.\n")
                append("    tags: [nosmp]\n")
            }
            append("    output: build/").append(core.name).append(".elf\n")
            if (i > 0) {
                append("    flash:\n")
                append("      # ").append(amp.cores[0].name).append(" starts this core: flashing it alone doesn't reset the chip.\n")
                append("      reset: false\n")
            }
        }
    }

    /** Core 0's program: the usual main, which also starts the other core. */
    fun ampCore0Main(settings: SigoNewProjectSettings, amp: AmpLayout): String {
        val core = amp.cores[0]
        val (alias, start) = when (amp.boot) {
            AmpBoot.STM32H7_CM4 -> core.platformPackage.substringAfterLast('/') to
                "// Release the Cortex-M4, which waits after reset, to run ${amp.cores[1].name}/.\n\t${core.platformPackage.substringAfterLast('/')}.BootCM4()"
            AmpBoot.RP2350 -> {
                val riscv = amp.cores[1].cpu.endsWith("-riscv")
                "rp2350" to
                    "// Switch core 1 to ${if (riscv) "RISC-V" else "Arm"} and start it on ${amp.cores[1].name}/'s image,\n" +
                    "\t// linked at ${SigoMulticore.RP2350_CORE1_FLASH} (${amp.cores[1].name}/target.ld).\n" +
                    "\trp2350.LaunchCore1${if (riscv) "RISCV" else "ARM"}Image(${SigoMulticore.RP2350_CORE1_FLASH})"
            }
        }
        val main = mainGo(settings.copy(cpu = core.cpu, platformPackage = ""))
        val platformImport = buildString {
            append("\n\t// The platform package sets up ").append(core.cpu).append(" and starts the other core.\n")
            // Named: a package's name isn't always its path's last element (stm32h7x7 for .../cm7).
            append("\t").append(alias).append(' ')
            append('"').append(core.platformPackage).append("\"\n")
        }
        // The import block's end, then main's start: an init (USB serial) may sit between.
        val importsEnd = main.indexOf("\n)\n") + 1
        val withImport = main.substring(0, importsEnd) + platformImport + main.substring(importsEnd)
        val mainStart = "func main() {\n"
        check(importsEnd > 0 && withImport.contains(mainStart)) { "main.go has no import block or main" }
        return withImport.replaceFirst(mainStart, mainStart + "\t" + start + "\n\n")
    }

    /** Another core's program: its own runtime, scheduler and heap. */
    fun ampCoreMain(core: AmpCore, amp: AmpLayout): String = buildString {
        append("// ").append(core.name).append(" runs on its own core, started by ").append(amp.cores[0].name)
        append("/: a separate\n")
        append("// program with its own runtime, scheduler and heap. Share data with\n")
        append("// the other core through memory both images map, as the SiGo AMP examples do.\n")
        append("package main\n\n")
        append("import (\n")
        append("\t\"time\"\n\n")
        append("\t// The platform package sets up ").append(core.cpu).append(".\n")
        append("\t_ \"").append(core.platformPackage).append("\"\n")
        append(")\n\n")
        append("// beats counts this core's loop: watch it in the debugger.\n")
        append("var beats uint32\n\n")
        append("func main() {\n")
        append("\tfor {\n")
        append("\t\tbeats++\n")
        append("\t\ttime.Sleep(time.Second)\n")
        append("\t}\n")
        append("}\n")
    }

    /**
     * An RP2350 AMP core's linker script: core 0 the first 512 KB of flash and
     * SRAM0-3, core 1 the next 512 KB and SRAM4-7, and SRAM8-9 shared by both.
     * Null for other chips, whose per-core targets have their own memory.
     */
    fun rp2350LinkerScript(amp: AmpLayout, index: Int): String? {
        if (amp.boot == AmpBoot.STM32H7_CM4) return null
        val (flash, sram) = if (index == 0) "0x10000000" to "0x20000000" else SigoMulticore.RP2350_CORE1_FLASH to "0x20040000"
        return """
            |/* ${amp.cores[index].name}'s memory: the windows of the two images must not overlap. */
            |MEMORY
            |{
            |    FLASH (rx)  : ORIGIN = $flash, LENGTH = 512K   /* this core's own window */
            |    SRAM  (rwx) : ORIGIN = $sram, LENGTH = 256K   /* this core's own window */
            |    IPC   (rwx) : ORIGIN = 0x20080000, LENGTH = 8K     /* shared: identical in both images */
            |}
            |
            |REGION_ALIAS("TEXT",  FLASH);
            |REGION_ALIAS("RAM",   SRAM);
            |REGION_ALIAS("HEAP",  SRAM);
            |REGION_ALIAS("STACK", SRAM);
            |
            |SECTIONS
            |{
            |    .flash (NOLOAD) : ALIGN(32)
            |    {
            |        __flash_start = .;
            |        KEEP(*(.flash))
            |        KEEP(*(.flash.*))
            |        . = ALIGN(32);
            |        __flash_end = .;
            |    } > FLASH
            |
            |    .sram (NOLOAD) : ALIGN(32)
            |    {
            |        __sram_start = .;
            |        KEEP(*(.sram))
            |        KEEP(*(.sram.*))
            |        . = ALIGN(32);
            |        __sram_end = .;
            |    } > SRAM
            |}
            |
            |/* Variables in section .ipc_shared live in IPC, at the same address in both images. */
            |#define IPC_REGION IPC
            |__stack_size = 8K;
            |/* The PICOBIN block the bootrom (core 0) or the launch (core 1) reads. */
            |#define POST_VECTOR_SECTIONS . = ALIGN(4); KEEP(*(.picobin_block))
            |#include <program.ld>
            |""".trimMargin()
    }

    fun mainGo(settings: SigoNewProjectSettings): String = buildString {
        val blink = settings.boardPackage.isNotEmpty() && settings.led.isNotEmpty() && settings.pinPackage.isNotEmpty()
        val usb = settings.usbSerial && settings.boardPackage.isNotEmpty()
        append("package main\n\n")
        append("import (\n")
        if (usb) append("\t\"os\"\n")
        append("\t\"time\"\n")
        if (settings.boardPackage.isNotEmpty()) {
            append("\n")
            val what = settings.boardName.ifEmpty { "the board" }
            if (blink || usb) {
                val names = when {
                    blink && usb -> "the pins and USB port"
                    blink -> "the pins"
                    else -> "the USB port"
                }
                append("\t// The board package names ").append(names).append(" of ").append(what).append(".\n")
                append("\tboard \"").append(settings.boardPackage).append("\"\n")
                if (blink) append("\t\"").append(settings.pinPackage).append("\"\n")
            } else {
                append("\t// The board package sets up ").append(what).append(": its pin names and flash layout.\n")
                append("\t_ \"").append(settings.boardPackage).append("\"\n")
            }
        }
        if (settings.platformPackage.isNotEmpty()) {
            append("\n")
            append("\t// The platform package sets up ").append(settings.cpu).append(": its clocks, memory and runtime.\n")
            append("\t_ \"").append(settings.platformPackage).append("\"\n")
        }
        append(")\n\n")
        if (usb) {
            append("// Buffers of the board's USB serial port.\n")
            append("var usbRx, usbTx [256]byte\n\n")
            append("func init() {\n")
            append("\t// Start the board's USB CDC serial port and send println, panics and\n")
            append("\t// os.Stdout to it. Opening it at 1200 baud resets the board into its\n")
            append("\t// bootloader, which flashing uses; with -tags gdbstub the debugger shares\n")
            append("\t// the USB port.\n")
            append("\tif err := board.ConfigureUSBSerial(usbRx[:], usbTx[:]); err != nil {\n")
            append("\t\tpanic(err)\n")
            append("\t}\n")
            append("\tos.Stdin = &board.USBSerial\n")
            append("\tos.Stdout = &board.USBSerial\n")
            append("\tos.Stderr = &board.USBSerial\n")
            append("}\n\n")
        }
        append("func main() {\n")
        if (blink) {
            append("\tboard.").append(settings.led).append(".SetMode(pin.Output)\n")
            append("\tfor i := 0; ; i++ {\n")
            append("\t\tboard.").append(settings.led).append(".Toggle()\n")
            append("\t\tprintln(\"Hello from SiGo!\", i)\n")
            append("\t\ttime.Sleep(500 * time.Millisecond)\n")
        } else {
            append("\tfor i := 0; ; i++ {\n")
            append("\t\tprintln(\"Hello from SiGo!\", i)\n")
            append("\t\ttime.Sleep(time.Second)\n")
        }
        append("\t}\n")
        append("}\n")
    }

    /** go.mod as written when the Go tool can't write it. */
    fun fallbackGoMod(modulePath: String): String = "module $modulePath\n\ngo $FALLBACK_GO_VERSION\n"
}
