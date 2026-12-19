package dev.sigo.plugin.project.wizard

import com.intellij.ide.util.projectWizard.SettingsStep
import com.intellij.ide.util.projectWizard.WebProjectTemplate
import com.intellij.ide.util.projectWizard.WebTemplateNewProjectWizard
import com.intellij.ide.wizard.GeneratorNewProjectWizardBuilderAdapter
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ProjectGeneratorPeer
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoIcons
import dev.sigo.plugin.project.GoIntegration
import javax.swing.Icon
import javax.swing.JComponent

/**
 * File | New Project | SiGo. GoLand lists it as a directory project
 * generator; IntelliJ IDEA through [SigoModuleBuilder], which shows the same
 * settings in its New Project wizard.
 */
class SigoProjectGenerator : WebProjectTemplate<SigoNewProjectSettings>() {
    override fun getId(): String = "sigo"

    override fun getName(): String = SigoBundle.message("wizard.name")

    override fun getDescription(): String = SigoBundle.message("wizard.description")

    override fun getLogo(): Icon = SigoIcons.SIGO

    override fun getIcon(): Icon = SigoIcons.SIGO

    override fun createPeer(): ProjectGeneratorPeer<SigoNewProjectSettings> = Peer()

    override fun generateProject(project: Project, baseDir: VirtualFile, settings: SigoNewProjectSettings, module: Module) {
        SigoProjectCreator.create(project, baseDir.toNioPath(), settings)
        // The module is new: in an existing project nothing else turns Go on in it.
        ApplicationManager.getApplication().invokeLater({ GoIntegration.enableGoSupport(module) }, project.disposed)
    }

    private class Peer : ProjectGeneratorPeer<SigoNewProjectSettings> {
        // The peer lives as long as the New Project dialog, which gives no
        // disposable: the panel's loader only checks this one.
        private val disposable: Disposable = Disposer.newDisposable("SiGo new project")
        private val panel = SigoNewProjectPanel(disposable)

        override fun getComponent(location: TextFieldWithBrowseButton, checkValid: Runnable): JComponent {
            panel.onChange { checkValid.run() }
            return panel.component
        }

        override fun buildUI(settingsStep: SettingsStep) = settingsStep.addSettingsComponent(panel.component)

        override fun getSettings(): SigoNewProjectSettings = panel.settings

        override fun validate(): ValidationInfo? = panel.validate()

        override fun isBackgroundJobRunning(): Boolean = panel.loading
    }
}

/** IntelliJ IDEA's New Project wizard lists module builders: this one runs [SigoProjectGenerator]. */
class SigoModuleBuilder : GeneratorNewProjectWizardBuilderAdapter(WebTemplateNewProjectWizard(SigoProjectGenerator()))
