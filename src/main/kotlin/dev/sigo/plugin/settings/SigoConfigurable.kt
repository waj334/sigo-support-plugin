package dev.sigo.plugin.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.console.SigoConsoleDialogs
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException

/** Settings | Languages & Frameworks | SiGo. */
class SigoConfigurable : BoundConfigurable(SigoBundle.message("plugin.name")) {
    private val settings = SigoSettings.getInstance()
    private val status = JBLabel()

    override fun createPanel(): DialogPanel = panel {
        row(SigoBundle.message("settings.sigoc.path")) {
            textFieldWithBrowseButton(
                FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                    .withTitle(SigoBundle.message("settings.sigoc.path.title")),
            ).bindText(settings::sigocPath)
                .align(AlignX.FILL)
                .comment(SigoBundle.message("settings.sigoc.path.comment"))
        }
        row {
            button(SigoBundle.message("settings.sigoc.test")) { testSigoc() }
            cell(status)
        }
        group(SigoBundle.message("settings.group.project")) {
            row {
                checkBox(SigoBundle.message("settings.auto.configure"))
                    .bindSelected(settings::autoConfigure)
                    .comment(SigoBundle.message("settings.auto.configure.comment"))
            }
            row {
                checkBox(SigoBundle.message("settings.diagnostics.on.save"))
                    .bindSelected(settings::diagnosticsOnSave)
                    .comment(SigoBundle.message("settings.diagnostics.on.save.comment"))
            }
        }
        group(SigoBundle.message("settings.group.agents")) {
            lateinit var share: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
            row {
                share = checkBox(SigoBundle.message("settings.share.with.agents"))
                    .bindSelected(settings::shareWithAgents)
                    .comment(SigoBundle.message("settings.share.with.agents.comment"))
            }
            indent {
                row {
                    checkBox(SigoBundle.message("settings.agents.flash"))
                        .bindSelected(settings::agentsMayFlash)
                        .enabledIf(share.selected)
                }
                row {
                    checkBox(SigoBundle.message("settings.agents.write"))
                        .bindSelected(settings::agentsMayWrite)
                        .enabledIf(share.selected)
                        .comment(SigoBundle.message("settings.agents.gates.comment"))
                }
                row {
                    checkBox(SigoBundle.message("settings.keep.probe"))
                        .bindSelected(settings::keepProbeConnected)
                        .enabledIf(share.selected)
                        .comment(SigoBundle.message("settings.keep.probe.comment"))
                }
            }
        }
        group(SigoBundle.message("settings.group.console")) {
            row(SigoBundle.message("settings.console.baud")) {
                comboBox(SigoConsoleDialogs.BAUD_RATES).bindItem(
                    { settings.consoleBaud }, { settings.consoleBaud = it ?: 115200 },
                ).applyToComponent { isEditable = true }
            }
            row(SigoBundle.message("settings.console.eol")) {
                comboBox(SigoConsoleDialogs.EOLS, textListCellRenderer { it?.uppercase() }).bindItem(
                    { settings.consoleEol }, { settings.consoleEol = it ?: "lf" },
                ).comment(SigoBundle.message("settings.console.eol.comment"))
            }
        }
    }

    /** Applies the path, then reports what sigoc it finds and its version. */
    private fun testSigoc() {
        apply()
        status.text = SigoBundle.message("settings.sigoc.testing")
        ApplicationManager.getApplication().executeOnPooledThread {
            val text = try {
                val path = Sigoc.requireSigoc()
                val version = Sigoc.ideVersion()
                if (version.ideInterface < Sigoc.MIN_IDE_INTERFACE) {
                    SigoBundle.message("settings.sigoc.too.old", path, version.sigoc, version.ideInterface, Sigoc.MIN_IDE_INTERFACE)
                } else {
                    SigoBundle.message("settings.sigoc.ok", path, version.sigoc)
                }
            } catch (e: SigocException) {
                e.message.orEmpty()
            }
            ApplicationManager.getApplication().invokeLater({ status.text = text }, ModalityState.any())
        }
    }
}
