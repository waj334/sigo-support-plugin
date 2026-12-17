package dev.sigo.plugin.run

import com.goide.psi.GoFile
import com.intellij.execution.Location
import com.intellij.execution.PsiLocation
import com.intellij.execution.testframework.sm.runner.SMTestLocator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope

/**
 * Locations of test nodes: `sigo_qn://<package dir>` for a package and
 * `sigo_qn://<package dir>#<Test>` for a test, a subtest pointing at its
 * top-level test function.
 */
object SigoTestLocator : SMTestLocator {
    const val PROTOCOL = "sigo_qn"

    fun url(dir: String, test: String?): String =
        if (test.isNullOrEmpty()) "$PROTOCOL://$dir" else "$PROTOCOL://$dir#$test"

    override fun getLocation(protocol: String, path: String, project: Project, scope: GlobalSearchScope): List<Location<*>> {
        if (protocol != PROTOCOL) return emptyList()
        val dirPath = path.substringBefore('#')
        val test = path.substringAfter('#', "").substringBefore('/')
        val dir = LocalFileSystem.getInstance().findFileByPath(dirPath) ?: return emptyList()
        val psiManager = PsiManager.getInstance(project)
        if (test.isEmpty()) {
            return listOfNotNull(psiManager.findDirectory(dir)?.let { PsiLocation(it) })
        }
        return dir.children.asSequence()
            .filter { it.name.endsWith("_test.go") }
            .mapNotNull { psiManager.findFile(it) as? GoFile }
            .flatMap { it.getFunctions(test).asSequence() }
            .map { PsiLocation(it) as Location<*> }
            .toList()
    }
}
