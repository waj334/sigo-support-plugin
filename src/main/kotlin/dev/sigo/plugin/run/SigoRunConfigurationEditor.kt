package dev.sigo.plugin.run

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.selected
import com.intellij.ui.layout.not
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.target.SigoTargetDiscovery
import java.io.File
import javax.swing.JCheckBox
import javax.swing.JComponent

/** The editor of a SiGo Build, Flash or Test configuration. */
class SigoRunConfigurationEditor(private val project: Project, private val kind: SigoRunKind) :
    SettingsEditor<SigoRunConfiguration>() {

    /** What the form edits; copied from and to the configuration's options. */
    private val model = SigoRunOptions()
    private val coreBox = ComboBox<String>().apply { isEditable = true }
    private lateinit var activeTarget: JCheckBox
    private val panel: DialogPanel = createPanel()

    private fun createPanel(): DialogPanel = panel {
        row(SigoBundle.message("run.editor.workdir")) {
            textFieldWithBrowseButton(
                FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle(SigoBundle.message("run.editor.workdir.title")),
                project,
            ).bindText({ model.workDir.orEmpty() }, { model.workDir = it.trim() }).align(AlignX.FILL)
        }
        row(SigoBundle.message(if (kind == SigoRunKind.TEST) "run.editor.packages.test" else "run.editor.packages")) {
            textField().bindText({ model.packages.orEmpty() }, { model.packages = it.trim() }).align(AlignX.FILL)
                .comment(SigoBundle.message(if (kind == SigoRunKind.TEST) "run.editor.packages.test.comment" else "run.editor.packages.comment"))
        }

        group(SigoBundle.message("run.editor.target")) {
            row {
                activeTarget = checkBox(SigoBundle.message(if (kind == SigoRunKind.TEST) "run.editor.active.target.test" else "run.editor.active.target"))
                    .bindSelected({ model.useActiveTarget }, { model.useActiveTarget = it }).component
            }
            val custom = activeTarget.selected.not()
            row(SigoBundle.message("run.editor.config")) {
                textFieldWithBrowseButton(
                    FileChooserDescriptorFactory.createSingleFileDescriptor("yaml").withTitle(SigoBundle.message("run.editor.config.title")),
                    project,
                ).bindText({ model.configFile.orEmpty() }, { model.configFile = it.trim() }).align(AlignX.FILL)
                    .onChanged { fillCores(it.text) }
            }.enabledIf(custom)
            if (kind != SigoRunKind.TEST) {
                row(SigoBundle.message("run.editor.core")) {
                    cell(coreBox).bindItem({ model.core.orEmpty() }, { model.core = it.orEmpty().trim() })
                        .comment(SigoBundle.message("run.editor.core.comment"))
                }.enabledIf(custom)
            }
            row(SigoBundle.message("run.editor.cpu")) {
                textField().bindText({ model.cpu.orEmpty() }, { model.cpu = it.trim() })
                    .comment(SigoBundle.message("run.editor.cpu.comment"))
                label(SigoBundle.message("run.editor.float"))
                comboBox(listOf("", "hardfp", "softfp")).bindItem({ model.float.orEmpty() }, { model.float = it.orEmpty() })
            }.enabledIf(custom)
        }

        group(SigoBundle.message("run.editor.build")) {
            row(SigoBundle.message("run.editor.opt")) {
                comboBox(listOf("", "0", "1", "2", "3", "s", "z")).bindItem({ model.opt.orEmpty() }, { model.opt = it.orEmpty() })
                    .applyToComponent { isEditable = true }
                    .comment(SigoBundle.message("run.editor.opt.comment"))
                if (kind != SigoRunKind.DEBUG) {
                    checkBox(SigoBundle.message("run.editor.debug")).bindSelected({ model.debugInfo }, { model.debugInfo = it })
                }
            }
            row(SigoBundle.message("run.editor.gc")) {
                comboBox(listOf("", "default", "none")).bindItem({ model.gc.orEmpty() }, { model.gc = it.orEmpty() })
                    .comment(SigoBundle.message("run.editor.gc.comment"))
            }
            row(SigoBundle.message("run.editor.safety")) {
                comboBox(listOf("", "off", "check", "strict")).bindItem({ model.safety.orEmpty() }, { model.safety = it.orEmpty() })
                    .comment(SigoBundle.message("run.editor.safety.comment"))
            }
        }

        if (kind != SigoRunKind.BUILD) {
            val debug = kind == SigoRunKind.DEBUG
            val title = when (kind) {
                SigoRunKind.TEST -> "run.editor.hardware"
                SigoRunKind.DEBUG -> "run.editor.debugging"
                else -> "run.editor.flash"
            }
            group(SigoBundle.message(title)) {
                row(SigoBundle.message(if (debug) "run.editor.backend" else "run.editor.programmer")) {
                    comboBox(listOf("") + if (debug) SigoCommand.DEBUG_BACKENDS else SigoCommand.PROGRAMMERS)
                        .bindItem({ model.programmer.orEmpty() }, { model.programmer = it.orEmpty().trim() })
                        .applyToComponent { isEditable = true }
                        .comment(SigoBundle.message(if (debug) "run.editor.backend.comment" else "run.editor.programmer.comment"))
                }
                row(SigoBundle.message("run.editor.device")) {
                    textField().bindText({ model.deviceId.orEmpty() }, { model.deviceId = it.trim() })
                        .comment(SigoBundle.message("run.editor.device.comment"))
                }
                if (debug) {
                    row(SigoBundle.message("run.editor.remote")) {
                        textField().bindText({ model.remote.orEmpty() }, { model.remote = it.trim() })
                            .comment(SigoBundle.message("run.editor.remote.comment"))
                    }
                    row {
                        checkBox(SigoBundle.message("run.editor.attach")).bindSelected({ model.attach }, { model.attach = it })
                            .comment(SigoBundle.message("run.editor.attach.comment"))
                    }
                    row {
                        checkBox(SigoBundle.message("run.editor.stop.on.entry")).bindSelected({ model.stopOnEntry }, { model.stopOnEntry = it })
                        checkBox(SigoBundle.message("run.editor.goroutines")).bindSelected({ model.goroutines }, { model.goroutines = it })
                    }
                }
                if (kind == SigoRunKind.FLASH) {
                    row(SigoBundle.message("run.editor.erase")) {
                        comboBox(listOf("", "sector", "chip", "none")).bindItem({ model.erase.orEmpty() }, { model.erase = it.orEmpty() })
                        checkBox(SigoBundle.message("run.editor.verify")).bindSelected({ model.verify }, { model.verify = it })
                        checkBox(SigoBundle.message("run.editor.reset")).bindSelected({ model.reset }, { model.reset = it })
                    }
                }
            }.let { if (kind == SigoRunKind.TEST) it.enabledIf(activeTarget.selected) }
        }

        if (kind == SigoRunKind.FLASH) {
            group(SigoBundle.message("run.editor.console")) {
                lateinit var open: JCheckBox
                row {
                    open = checkBox(SigoBundle.message("run.editor.console.open"))
                        .bindSelected({ model.openConsole }, { model.openConsole = it }).component
                }
                row(SigoBundle.message("run.editor.console.port")) {
                    textField().bindText({ model.consolePort.orEmpty() }, { model.consolePort = it.trim() })
                        .comment(SigoBundle.message("run.editor.console.port.comment"))
                }.enabledIf(open.selected)
            }
        }

        if (kind == SigoRunKind.TEST) {
            group(SigoBundle.message("run.editor.tests")) {
                row(SigoBundle.message("run.editor.run")) {
                    textField().bindText({ model.runPattern.orEmpty() }, { model.runPattern = it.trim() })
                        .comment(SigoBundle.message("run.editor.run.comment"))
                }
                row(SigoBundle.message("run.editor.timeout")) {
                    textField().bindText({ model.timeout.orEmpty() }, { model.timeout = it.trim() })
                        .comment(SigoBundle.message("run.editor.timeout.comment"))
                    checkBox(SigoBundle.message("run.editor.short")).bindSelected({ model.short }, { model.short = it })
                }
            }
        }

        row(SigoBundle.message("run.editor.extra")) {
            expandableTextField().bindText({ model.extraArgs.orEmpty() }, { model.extraArgs = it.trim() }).align(AlignX.FILL)
        }
    }

    /** Offers the cores of the target.yaml at [path]. */
    private fun fillCores(path: String) {
        val current = coreBox.editor.item?.toString().orEmpty()
        val cores = loadFileOrNull(File(path))?.let(SigoTargetDiscovery::coreNames).orEmpty()
        coreBox.removeAllItems()
        coreBox.addItem("")
        cores.forEach(coreBox::addItem)
        coreBox.selectedItem = current
    }

    override fun resetEditorFrom(configuration: SigoRunConfiguration) {
        model.copyFrom(configuration.options)
        fillCores(model.configFile.orEmpty())
        panel.reset()
    }

    override fun applyEditorTo(configuration: SigoRunConfiguration) {
        panel.apply()
        val kindId = configuration.options.kind
        configuration.options.copyFrom(model)
        configuration.options.kind = kindId
    }

    override fun createEditor(): JComponent = panel
}

private fun loadFileOrNull(file: File): String? =
    runCatching { if (file.isFile && file.length() < 256 * 1024) file.readText() else null }.getOrNull()
