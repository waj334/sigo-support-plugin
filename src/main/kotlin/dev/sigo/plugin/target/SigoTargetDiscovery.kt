package dev.sigo.plugin.target

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope

/** Finds the project's target YAML files and their cores. */
internal object SigoTargetDiscovery {
    private const val MAX_YAML_BYTES = 256 * 1024
    private val TOP_LEVEL_KEY = Regex("""^(cpu|cores)\s*:""", RegexOption.MULTILINE)
    private val CORES_BLOCK = Regex("""^cores[ \t]*:[ \t]*\n((?:[ \t]+.*\n?|-.*\n?|[ \t]*\n)*)""", RegexOption.MULTILINE)
    private val NAME_VALUE = Regex("""^name[ \t]*:[ \t]*["']?([^"'\s#]+)""")

    /**
     * Targets from the project's YAML files: target.yaml / target.yml, and any
     * other YAML with a top-level `cpu:` or `cores:` (such as configs/dev.yaml).
     * A multi-core file gives one target per core. Needs smart mode.
     */
    fun discover(project: Project): List<SigoTarget> = ApplicationManager.getApplication().runReadAction(Computable<List<SigoTarget>> {
        val scope = GlobalSearchScope.projectScope(project)
        val files = (FilenameIndex.getAllFilesByExt(project, "yaml", scope) +
            FilenameIndex.getAllFilesByExt(project, "yml", scope))
            .filter { isTargetFile(it) }
            .sortedWith(compareBy({ it.path.count { c -> c == '/' } }, { it.path }))
        files.flatMap { file ->
            val path = file.toNioPath().toString()
            val cores = coreNames(text(file).orEmpty())
            if (cores.isEmpty()) listOf(SigoTarget(configFile = path))
            else cores.map { SigoTarget(configFile = path, core = it) }
        }
    })

    private fun isTargetFile(file: VirtualFile): Boolean {
        if (file.name == "target.yaml" || file.name == "target.yml") return true
        val text = text(file) ?: return false
        return TOP_LEVEL_KEY.containsMatchIn(text)
    }

    /**
     * The `name:` of each item of a top-level `cores:` list. Only keys of the
     * items themselves count, not of lists nested in them (flash loaders).
     */
    fun coreNames(yaml: String): List<String> {
        val block = CORES_BLOCK.find(yaml)?.groupValues?.get(1) ?: return emptyList()
        val names = mutableListOf<String>()
        var itemIndent = -1
        var keyIndent = -1
        for (line in block.lines()) {
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = line.length - trimmed.length
            if (trimmed.startsWith("-") && (itemIndent < 0 || indent == itemIndent)) {
                itemIndent = indent
                val rest = trimmed.removePrefix("-").trimStart()
                keyIndent = indent + (trimmed.length - rest.length)
                NAME_VALUE.find(rest)?.let { names += it.groupValues[1] }
            } else if (indent == keyIndent) {
                NAME_VALUE.find(trimmed)?.let { names += it.groupValues[1] }
            }
        }
        return names
    }

    private fun text(file: VirtualFile): String? =
        if (file.length > MAX_YAML_BYTES) null else runCatching { VfsUtilCore.loadText(file) }.getOrNull()
}
