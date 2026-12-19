package dev.sigo.plugin.project

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.ModuleListener
import com.intellij.openapi.project.Project

/**
 * Turns on Go support in a module added to a SiGo project (File | New |
 * Module, or importing one), which the Go plugin otherwise leaves off: its
 * Go files would show the "Go support is disabled" banner and resolve nothing.
 * The SiGo module builder turns it on itself, also in projects SiGo doesn't
 * configure yet.
 */
class SigoModuleListener : ModuleListener {
    override fun modulesAdded(project: Project, modules: List<Module>) {
        if (!SigoProjectService.getInstance(project).isConfigured) return
        ApplicationManager.getApplication().invokeLater({
            modules.forEach(GoIntegration::enableGoSupport)
        }, project.disposed)
    }
}
