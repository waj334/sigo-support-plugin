package dev.sigo.plugin

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.run.SigoRunConfiguration

class SigoProducerTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        SigoProjectService.getInstance(project).loadState(SigoProjectService.State().apply { configured = true })
    }

    override fun tearDown() {
        try {
            SigoProjectService.getInstance(project).loadState(SigoProjectService.State())
        } finally {
            super.tearDown()
        }
    }

    private fun configurationsAt(path: String, text: String): List<String> {
        val file = myFixture.addFileToProject(path, text.replace("<caret>", ""))
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        val offset = text.indexOf("<caret>")
        val element = file.findElementAt(offset)!!
        val context = ConfigurationContext(element)
        return context.configurationsFromContext.orEmpty().map { c ->
            val config = c.configuration
            if (config is SigoRunConfiguration) {
                "${config.kind.id} ${config.name} workDir=${config.options.workDir?.substringAfterLast('/')} " +
                    "config=${config.options.configFile?.substringAfterLast('/')} run=${config.options.runPattern}"
            } else {
                "other ${config.type.id}"
            }
        }
    }

    fun testFlashFromMain() {
        myFixture.addFileToProject("blink/target.yaml", "cpu: rp2040\n")
        val configs = configurationsAt("blink/main.go", "package main\n\nfunc ma<caret>in() {}\n")
        assertEquals(listOf("flash Flash blink workDir=blink config=target.yaml run="), configs)
    }

    fun testTestFromFunction() {
        val configs = configurationsAt(
            "calc/calc_test.go",
            "package calc\n\nimport \"testing\"\n\nfunc TestA<caret>dd(t *testing.T) {}\n",
        )
        assertEquals(listOf("test TestAdd workDir=calc config= run=^TestAdd$"), configs)
    }

    fun testNothingOutsideSigoProjects() {
        SigoProjectService.getInstance(project).loadState(SigoProjectService.State())
        val configs = configurationsAt("plain/main.go", "package main\n\nfunc ma<caret>in() {}\n")
        assertTrue(configs.toString(), configs.none { it.startsWith("flash") })
    }
}
