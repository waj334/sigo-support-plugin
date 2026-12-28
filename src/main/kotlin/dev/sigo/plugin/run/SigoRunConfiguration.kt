package dev.sigo.plugin.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.debug.SigoDebugState
import dev.sigo.plugin.project.SigoProjectService
import java.nio.file.Files
import java.nio.file.Paths
import javax.swing.Icon

/** What a SiGo run configuration does: one sigoc command. */
enum class SigoRunKind(val id: String, val command: String, val icon: Icon) {
    BUILD("build", "build", AllIcons.Actions.Compile),
    FLASH("flash", "flash", AllIcons.Actions.Execute),
    TEST("test", "test", AllIcons.RunConfigurations.Junit),
    DEBUG("debug", "dap", AllIcons.Actions.StartDebugger);

    val displayName: String get() = SigoBundle.message("run.kind.$id")

    companion object {
        fun of(id: String?): SigoRunKind = entries.firstOrNull { it.id == id } ?: FLASH
    }
}

class SigoRunOptions : LocatableRunConfigurationOptions() {
    var kind by string(SigoRunKind.FLASH.id)
    /** The directory sigoc runs in: the package's, or the target.yaml's. */
    var workDir by string("")
    /** Package arguments, space-separated; empty for the working directory's package. */
    var packages by string("")

    /** Build for the target chosen in the status bar; for tests, run on its hardware instead of QEMU. */
    var useActiveTarget by property(true)
    var configFile by string("")
    /** A core of a multi-core target.yaml; empty builds all cores into one image. */
    var core by string("")
    var cpu by string("")
    var float by string("")

    /** Optimization level; empty keeps the target's. */
    var opt by string("")
    /** Garbage collector mode (--gc); empty keeps sigoc's default. */
    var gc by string("")
    /** Borrow-checker safety mode (--safety); empty keeps the target's default. */
    var safety by string("")
    var debugInfo by property(false)

    /** Flash and hardware tests. Empty programmer: the target's, else auto. */
    var programmer by string("")
    /** --device-id; empty uses the device chosen on the toolbar. */
    var deviceId by string("")
    var erase by string("")
    var verify by property(true)
    var reset by property(true)
    var openConsole by property(false)
    /** The console's port; empty: the flashed device's, else the only USB serial port. */
    var consolePort by string("")

    /** Tests. */
    var runPattern by string("")
    var short by property(false)
    var timeout by string("")

    /** Debugging: attach to what runs instead of programming the target first. */
    var attach by property(false)
    /** Debugging: an existing GDB server (host:port) instead of starting one. */
    var remote by string("")
    var stopOnEntry by property(false)
    /** Debugging: goroutines as threads (sigoc's RSP middleware). */
    var goroutines by property(true)

    /** More sigoc flags, as on a command line. */
    var extraArgs by string("")
}

class SigoRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<SigoRunOptions>(project, factory, name) {

    public override fun getOptions(): SigoRunOptions = super.getOptions() as SigoRunOptions

    override fun getOptionsClass(): Class<out LocatableRunConfigurationOptions> = SigoRunOptions::class.java

    val kind: SigoRunKind get() = SigoRunKind.of(options.kind)

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = SigoRunConfigurationEditor(project, kind)

    override fun checkConfiguration() {
        val o = options
        val dir = o.workDir.orEmpty()
        if (dir.isEmpty() || !Files.isDirectory(Paths.get(dir))) {
            throw RuntimeConfigurationError(SigoBundle.message("run.error.workdir"))
        }
        if (o.useActiveTarget && kind != SigoRunKind.TEST && SigoProjectService.getInstance(project).activeTarget == null) {
            throw RuntimeConfigurationError(SigoBundle.message("run.error.no.active.target"))
        }
        if (!o.useActiveTarget && kind != SigoRunKind.TEST && o.configFile.isNullOrEmpty() && o.cpu.isNullOrEmpty()) {
            throw RuntimeConfigurationError(SigoBundle.message("run.error.no.target"))
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState? = when (executor.id) {
        // The debug runner starts the session; Flash configurations debug too.
        DefaultDebugExecutor.EXECUTOR_ID -> if (kind == SigoRunKind.DEBUG || kind == SigoRunKind.FLASH) SigoDebugState(this) else null
        DefaultRunExecutor.EXECUTOR_ID -> when (kind) {
            SigoRunKind.TEST -> SigoTestState(this, environment)
            SigoRunKind.DEBUG -> null
            else -> SigoRunState(this, environment)
        }
        else -> null
    }

    /** The `sigoc dap` launch or attach arguments ('sigoc gdb' args), resolving the active target and device now. */
    @Throws(ExecutionException::class)
    fun debugArgs(): List<String> {
        val active = SigoProjectService.getInstance(project).activeTarget
        if (options.useActiveTarget && active == null) {
            throw ExecutionException(SigoBundle.message("run.error.no.active.target"))
        }
        val device = dev.sigo.plugin.device.SigoDeviceService.getInstance(project).selectedId
        val debugger = SigoProjectService.getInstance(project).debugger
        return SigoCommand.debugArgs(kind, options, active, device, debugger)
    }

    /** The sigoc arguments, resolving the active target and the toolbar's device now. */
    @Throws(ExecutionException::class)
    fun commandArgs(): List<String> {
        val active = SigoProjectService.getInstance(project).activeTarget
        if (options.useActiveTarget && active == null && kind != SigoRunKind.TEST) {
            throw ExecutionException(SigoBundle.message("run.error.no.active.target"))
        }
        val device = dev.sigo.plugin.device.SigoDeviceService.getInstance(project).selectedId
        return SigoCommand.args(kind, options, active, device)
    }

    override fun suggestedName(): String? {
        val dir = options.workDir?.takeIf { it.isNotEmpty() } ?: return null
        val name = Paths.get(dir).fileName?.toString() ?: return null
        val pattern = options.runPattern?.removePrefix("^")?.removeSuffix("$")
        return when (kind) {
            SigoRunKind.TEST -> if (pattern.isNullOrEmpty()) SigoBundle.message("run.name.test.package", name)
            else SigoBundle.message("run.name.test", pattern)
            else -> SigoBundle.message("run.name.${kind.id}", name)
        }
    }
}

class SigoConfigurationFactory(type: SigoRunConfigurationType, val kind: SigoRunKind) : ConfigurationFactory(type) {
    override fun getId(): String = "SiGo ${kind.id}"
    override fun getName(): String = kind.displayName
    override fun getIcon(): Icon = kind.icon
    override fun getOptionsClass(): Class<out BaseState> = SigoRunOptions::class.java

    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        SigoRunConfiguration(project, this, kind.displayName).also { c ->
            c.options.kind = kind.id
            // Tests run on QEMU unless asked to run on the hardware.
            c.options.useActiveTarget = kind != SigoRunKind.TEST
            project.basePath?.let { c.options.workDir = it }
        }
}

class SigoRunConfigurationType : ConfigurationTypeBase(
    ID, SigoBundle.message("run.type.name"), SigoBundle.message("run.type.description"),
    NotNullLazyValue.createValue { AllIcons.Actions.Execute },
) {
    val build = SigoConfigurationFactory(this, SigoRunKind.BUILD)
    val flash = SigoConfigurationFactory(this, SigoRunKind.FLASH)
    val test = SigoConfigurationFactory(this, SigoRunKind.TEST)
    val debug = SigoConfigurationFactory(this, SigoRunKind.DEBUG)

    init {
        addFactory(flash)
        addFactory(debug)
        addFactory(build)
        addFactory(test)
    }

    fun factory(kind: SigoRunKind): SigoConfigurationFactory = when (kind) {
        SigoRunKind.BUILD -> build
        SigoRunKind.FLASH -> flash
        SigoRunKind.TEST -> test
        SigoRunKind.DEBUG -> debug
    }

    companion object {
        const val ID = "SigoRunConfiguration"

        fun getInstance(): SigoRunConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(SigoRunConfigurationType::class.java)
    }
}
