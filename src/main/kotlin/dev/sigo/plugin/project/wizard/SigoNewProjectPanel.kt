package dev.sigo.plugin.project.wizard

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.sigoc.BoardSummary
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.sigoc.TargetSummary
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

/**
 * The SiGo part of the New Project wizard: the board (from `sigoc boards`),
 * the target CPU (from `sigoc targets`, the board's when one is chosen), its
 * flash programmer, the Go module path and debug info. Shared by GoLand's
 * generator and IntelliJ IDEA's module builder.
 */
class SigoNewProjectPanel(parent: Disposable) {
    private val board = ComboBox<BoardSummary>().apply {
        renderer = textListCellRenderer { b ->
            b?.let {
                if (it.boardPackage.isEmpty()) SigoBundle.message("wizard.board.none")
                else "${it.name}  —  ${it.cpus.joinToString(", ")}"
            }
        }
        ComboboxSpeedSearch.installSpeedSearch(this) { it.name }
    }
    private val cpu = ComboBox<TargetSummary>().apply {
        renderer = textListCellRenderer { t ->
            t?.let {
                "${it.cpu}  —  ${it.core}, ${StringUtil.formatFileSize(it.flashBytes)} flash, " +
                    "${StringUtil.formatFileSize(it.ramBytes)} RAM"
            }
        }
        ComboboxSpeedSearch.installSpeedSearch(this) { it.cpu }
    }
    /** The selected CPU's AMP layout, for the cores labels. */
    private var ampLayout: AmpLayout? = null
    private val cores = ComboBox<CoreMode>().apply {
        renderer = textListCellRenderer { mode -> mode?.let { coresLabel(it) } }
    }
    private var coresRow: com.intellij.ui.dsl.builder.Row? = null

    /** Each RP2350 core's architecture in an AMP project, by core number. */
    private val coreArchs = List(SigoMulticore.RP2350_CORES) {
        ComboBox<TargetSummary>().apply {
            renderer = textListCellRenderer { t -> t?.let { SigoMulticore.architectureLabel(it) } }
        }
    }
    private val coreArchRows = mutableListOf<com.intellij.ui.dsl.builder.Row>()
    private val programmer = ComboBox<String>().apply {
        renderer = textListCellRenderer { it?.ifEmpty { null } ?: SigoBundle.message("wizard.programmer.auto") }
    }
    private val modulePath = JBTextField().apply {
        emptyText.text = SigoBundle.message("wizard.module.placeholder")
    }
    private val debug = JBCheckBox(SigoBundle.message("wizard.debug"), true)
    private val usbSerial = JBCheckBox(SigoBundle.message("wizard.usb.serial"), true)
    private var usbSerialRow: com.intellij.ui.dsl.builder.Row? = null
    private val status = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }

    @Volatile
    var loading = true
        private set
    private var loadError: String? = null
    private val listeners = mutableListOf<() -> Unit>()

    private var targets: List<TargetSummary> = emptyList()

    val component: DialogPanel = panel {
        row(SigoBundle.message("wizard.board")) {
            cell(board).align(AlignX.FILL).comment(SigoBundle.message("wizard.board.comment"))
        }
        row(SigoBundle.message("wizard.cpu")) {
            cell(cpu).align(AlignX.FILL).comment(SigoBundle.message("wizard.cpu.comment"))
        }
        coresRow = row(SigoBundle.message("wizard.cores")) {
            cell(cores).align(AlignX.FILL).comment(SigoBundle.message("wizard.cores.comment"))
        }.visible(false)
        coreArchs.forEachIndexed { i, box ->
            coreArchRows += row(SigoBundle.message("wizard.core.arch", i)) {
                val c = cell(box).align(AlignX.FILL)
                if (i == coreArchs.lastIndex) c.comment(SigoBundle.message("wizard.core.arch.comment"))
            }.visible(false)
        }
        row(SigoBundle.message("wizard.programmer")) {
            cell(programmer).align(AlignX.FILL)
        }
        row(SigoBundle.message("wizard.module")) {
            cell(modulePath).align(AlignX.FILL).comment(SigoBundle.message("wizard.module.comment"))
        }
        usbSerialRow = row { cell(usbSerial).comment(SigoBundle.message("wizard.usb.serial.comment")) }.visible(false)
        row { cell(debug) }
        row { cell(status) }
    }

    @Volatile
    private var disposed = false

    init {
        Disposer.register(parent) { disposed = true }
        board.addActionListener {
            showCpus()
            changed()
        }
        cpu.addActionListener {
            updateCores()
            updateProgrammers()
            changed()
        }
        usbSerial.addActionListener { changed() }
        cores.addActionListener {
            updateCoreArchRows()
            updateUSBSerial()
            changed()
        }
        for (box in coreArchs) box.addActionListener {
            updateAmpLayout()
            updateUSBSerial()
            cores.repaint()
            changed()
        }
        modulePath.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) = changed()
        })
        load(parent)
    }

    /** Calls [listener] when a setting changes, for revalidation. */
    fun onChange(listener: () -> Unit) {
        listeners += listener
    }

    private fun changed() = listeners.forEach { it() }

    private fun load(parent: Disposable) {
        status.text = SigoBundle.message("wizard.loading")
        board.isEnabled = false
        cpu.isEnabled = false
        val cached = targetsCache
        val cachedBoards = boardsCache
        if (cached != null && cachedBoards != null) {
            show(cached, cachedBoards, null)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            // Boards are optional: a sigoc before `sigoc boards`, or no
            // board module, leaves only the CPUs.
            val boards = try {
                Sigoc.boards(null)
            } catch (e: Exception) {
                LOG.info("sigoc boards failed: ${e.message}")
                emptyList()
            }
            val (targets, error) = try {
                Sigoc.targets(null).sortedBy { it.cpu } to null
            } catch (e: SigocException) {
                emptyList<TargetSummary>() to e.message
            } catch (e: Exception) {
                LOG.warn("sigoc targets failed", e)
                emptyList<TargetSummary>() to (e.message ?: e.toString())
            }
            if (targets.isNotEmpty()) {
                targetsCache = targets
                boardsCache = boards
            }
            ApplicationManager.getApplication().invokeLater({
                if (!disposed) show(targets, boards, error)
            }, ModalityState.any())
        }
    }

    private fun show(targets: List<TargetSummary>, boards: List<BoardSummary>, error: String?) {
        loading = false
        loadError = error ?: if (targets.isEmpty()) SigoBundle.message("wizard.no.targets") else null
        this.targets = targets
        // Only boards whose CPUs this sigoc knows.
        val known = targets.mapTo(HashSet()) { it.cpu }
        val usable = boards.filter { b -> b.cpus.any { it in known } }
        board.model = DefaultComboBoxModel((listOf(NO_BOARD) + usable).toTypedArray())
        board.selectedItem = NO_BOARD
        board.isEnabled = usable.isNotEmpty()
        status.text = loadError?.let { SigoBundle.message("wizard.sigoc.failed", it) } ?: ""
        showCpus()
        changed()
    }

    private val selectedBoard: BoardSummary?
        get() = (board.selectedItem as? BoardSummary)?.takeIf { it.boardPackage.isNotEmpty() }

    /** Lists every CPU, or the board's (its usual one selected). */
    private fun showCpus() {
        val b = selectedBoard
        val byCpu = targets.associateBy { it.cpu }
        val list = if (b == null) targets else b.cpus.mapNotNull { byCpu[it] }
        cpu.model = DefaultComboBoxModel(list.toTypedArray())
        cpu.selectedItem = if (b == null) null else list.firstOrNull()
        cpu.isEnabled = list.isNotEmpty()
        updateCores()
        updateProgrammers()
    }

    /** Offers the CPU's ways of using its cores, SMP (or one core) first; hidden on a single-core CPU. */
    private fun updateCores() {
        val target = cpu.selectedItem as? TargetSummary
        val archs = target?.let { SigoMulticore.rp2350Architectures(it.cpu, targets) }.orEmpty()
        // Every core runs the target CPU's architecture unless changed.
        for (box in coreArchs) {
            box.model = DefaultComboBoxModel(archs.toTypedArray())
            box.selectedItem = archs.firstOrNull { it.cpu == target?.cpu }
        }
        updateAmpLayout()
        val modes = SigoMulticore.modes(target, targets)
        cores.model = DefaultComboBoxModel(modes.toTypedArray())
        cores.selectedItem = modes.firstOrNull()
        coresRow?.visible(modes.isNotEmpty())
        updateCoreArchRows()
        updateUSBSerial()
    }

    /** The CPU the program that would drive USB runs on: core 0's in an AMP project. */
    private val usbCpu: String?
        get() = if (cores.selectedItem == CoreMode.AMP) ampLayout?.cores?.firstOrNull()?.cpu
        else (cpu.selectedItem as? TargetSummary)?.cpu

    /** Whether the board has a USB serial port for [usbCpu]. */
    private val usbSerialAvailable: Boolean
        get() = usbCpu?.let { it in selectedBoard?.usbSerialCpus.orEmpty() } == true

    /** Offers USB serial where the board has it for the program's CPU. */
    private fun updateUSBSerial() {
        usbSerialRow?.visible(usbSerialAvailable)
    }

    private fun updateAmpLayout() {
        val target = cpu.selectedItem as? TargetSummary
        ampLayout = target?.let { SigoMulticore.ampLayout(it, targets, coreArchs.map { box -> box.selectedItem as? TargetSummary }) }
    }

    /** Shows each core's architecture for an RP2350 AMP project. */
    private fun updateCoreArchRows() {
        val show = cores.selectedItem == CoreMode.AMP && coreArchs[0].model.size > 0
        coreArchRows.forEach { it.visible(show) }
    }

    private fun coresLabel(mode: CoreMode): String {
        val target = cpu.selectedItem as? TargetSummary
        return when (mode) {
            CoreMode.SMP -> SigoBundle.message("wizard.cores.smp", target?.numCores ?: 2)
            CoreMode.SINGLE ->
                if ((target?.numCores ?: 1) > 1) SigoBundle.message("wizard.cores.single")
                else SigoBundle.message("wizard.cores.this", target?.cpu.orEmpty())
            CoreMode.AMP -> SigoBundle.message("wizard.cores.amp", ampLayout?.cores?.joinToString(" + ") { "${it.name}/ (${it.cpu})" }.orEmpty())
        }
    }

    /** Lists the CPU's programmers, the board's selected when it has one. */
    private fun updateProgrammers() {
        val target = cpu.selectedItem as? TargetSummary
        val usual = selectedBoard?.programmer.orEmpty()
        val list = (listOf("", usual) + target?.programmers.orEmpty()).filterIndexed { i, p -> i == 0 || p.isNotEmpty() }.distinct()
        programmer.model = DefaultComboBoxModel(list.toTypedArray())
        programmer.selectedItem = if (target != null && usual.isNotEmpty()) usual else ""
        programmer.isEnabled = target != null
    }

    val settings: SigoNewProjectSettings
        get() {
            val target = cpu.selectedItem as? TargetSummary
            val b = selectedBoard
            return SigoNewProjectSettings(
                modulePath = modulePath.text.trim(),
                cpu = target?.cpu.orEmpty(),
                platformPackage = target?.platformPackage.orEmpty(),
                hardFloat = target != null && target.fpu.isNotEmpty() && target.fpu != "none",
                programmer = (programmer.selectedItem as? String).orEmpty(),
                debug = debug.isSelected,
                boardPackage = b?.boardPackage.orEmpty(),
                boardName = b?.name.orEmpty(),
                led = b?.led.orEmpty(),
                pinPackage = b?.pinPackage.orEmpty(),
                // One core of a CPU that isn't SMP is its default build.
                coreMode = when (val mode = cores.selectedItem as? CoreMode) {
                    null -> CoreMode.SMP
                    CoreMode.SINGLE -> if ((target?.numCores ?: 1) > 1) CoreMode.SINGLE else CoreMode.SMP
                    else -> mode
                },
                amp = ampLayout?.takeIf { cores.selectedItem == CoreMode.AMP },
                usbSerial = usbSerial.isSelected && usbSerialAvailable,
            )
        }

    fun validate(): ValidationInfo? {
        if (loading) return ValidationInfo(SigoBundle.message("wizard.loading"), cpu)
        loadError?.let { return ValidationInfo(SigoBundle.message("wizard.sigoc.failed", it), cpu) }
        if (cpu.selectedItem == null) return ValidationInfo(SigoBundle.message("wizard.cpu.required"), cpu)
        SigoProjectTemplate.validateModulePath(modulePath.text)?.let { return ValidationInfo(it, modulePath) }
        return null
    }

    val preferredFocus: JComponent get() = board

    /** Selects the board whose package is [pkg]; false if it isn't listed. For tests. */
    internal fun selectBoard(pkg: String): Boolean {
        val model = board.model
        val b = (0 until model.size).map { model.getElementAt(it) }.firstOrNull { it.boardPackage == pkg } ?: return false
        board.selectedItem = b
        return true
    }

    /** The boards listed, None aside. For tests. */
    internal val boards: List<BoardSummary>
        get() = (0 until board.model.size).map { board.model.getElementAt(it) }.filter { it.boardPackage.isNotEmpty() }

    /** The core modes offered. For tests. */
    internal val coreModes: List<CoreMode>
        get() = (0 until cores.model.size).map { cores.model.getElementAt(it) }

    /** Selects [mode]; false if it isn't offered. For tests. */
    internal fun selectCoreMode(mode: CoreMode): Boolean {
        if (mode !in coreModes) return false
        cores.selectedItem = mode
        return true
    }

    /** Selects core [core]'s CPU (an RP2350 architecture) named [name]; false if it isn't offered. For tests. */
    internal fun selectCoreArch(core: Int, name: String): Boolean {
        val box = coreArchs[core]
        val model = box.model
        val target = (0 until model.size).map { model.getElementAt(it) }.firstOrNull { it.cpu == name } ?: return false
        box.selectedItem = target
        return true
    }

    /** Whether USB serial is offered. For tests. */
    internal val usbSerialOffered: Boolean get() = usbSerialAvailable

    /** Checks or clears USB serial. For tests. */
    internal fun setUSBSerial(on: Boolean) {
        usbSerial.isSelected = on
    }

    /** Selects the target CPU named [name]; false if it isn't listed. For tests. */
    internal fun selectCpu(name: String): Boolean {
        val model = cpu.model
        val target = (0 until model.size).map { model.getElementAt(it) }.firstOrNull { it.cpu == name } ?: return false
        cpu.selectedItem = target
        return true
    }

    companion object {
        private val LOG = logger<SigoNewProjectPanel>()

        /** `sigoc targets`, kept for the IDE session: listing them takes a moment. */
        @Volatile
        private var targetsCache: List<TargetSummary>? = null

        @Volatile
        private var boardsCache: List<BoardSummary>? = null

        /** The board list's first entry: no board. */
        private val NO_BOARD = BoardSummary()

        /** Clears cached target and board lists after switching SiGo toolchains. */
        fun invalidateCache() {
            targetsCache = null
            boardsCache = null
        }
    }
}
