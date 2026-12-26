package dev.sigo.plugin.console

import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ConsoleView
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.sigo.plugin.SigoBundle
import java.awt.datatransfer.StringSelection
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * A console whose toolbar also copies its contents to the clipboard and
 * saves them to a file. The run, debug and serial consoles use it.
 */
class SigoConsoleView(project: Project) : ConsoleViewImpl(project, true) {
    override fun createConsoleActions(): Array<AnAction> =
        super.createConsoleActions() + consoleExportActions(project, this)
}

/** Copy to Clipboard and Save to File actions for [console]. */
fun consoleExportActions(project: Project, console: ConsoleView): Array<AnAction> = arrayOf(
    object : DumbAwareAction(SigoBundle.message("console.copy"), null, AllIcons.Actions.Copy) {
        override fun actionPerformed(e: AnActionEvent) {
            CopyPasteManager.getInstance().setContents(StringSelection(consoleText(console)))
        }
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = console.contentSize > 0
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    },
    object : DumbAwareAction(SigoBundle.message("console.save"), null, AllIcons.Actions.MenuSaveall) {
        override fun actionPerformed(e: AnActionEvent) {
            val text = consoleText(console)
            val descriptor = FileSaverDescriptor(SigoBundle.message("console.save.title"), "")
                .apply { withExtensionFilter("log", "txt") }
            val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
                .save(null as Path?, "console.log") ?: return
            try {
                Files.writeString(target.file.toPath(), text)
            } catch (error: IOException) {
                Messages.showErrorDialog(project, error.message ?: error.toString(), SigoBundle.message("console.save.title"))
            }
        }
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = console.contentSize > 0
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    },
)

/** Everything [console] shows, output still being buffered included. */
private fun consoleText(console: ConsoleView): String {
    val impl = console as? ConsoleViewImpl ?: return ""
    impl.flushDeferredText()
    return impl.editor?.document?.text ?: impl.text
}
