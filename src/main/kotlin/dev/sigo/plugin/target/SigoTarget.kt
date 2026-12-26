package dev.sigo.plugin.target

import java.nio.file.Path
import java.nio.file.Paths

/**
 * A SiGo build target: a target.yaml (and a core of a multi-core one), or a
 * bare CPU with a float mode.
 */
data class SigoTarget(
    val configFile: String? = null,
    val core: String? = null,
    val cpu: String? = null,
    val float: String? = null,
) {
    val isConfig: Boolean get() = !configFile.isNullOrEmpty()

    /** The directory sigoc runs in for this target. */
    fun workDir(projectDir: Path): Path =
        configFile?.let { Paths.get(it).parent } ?: projectDir

    /** A short name for the status bar: "target.yaml", "target.yaml [cm4]", "rp2040 (softfp)". */
    fun label(projectDir: Path?): String {
        if (isConfig) {
            val file = Paths.get(configFile!!)
            val shown = projectDir?.let { base ->
                runCatching { base.relativize(file).toString() }.getOrNull()?.takeUnless { it.startsWith("..") }
            } ?: file.parent?.fileName?.let { "$it/${file.fileName}" } ?: file.fileName.toString()
            return if (core.isNullOrEmpty()) shown else "$shown [$core]"
        }
        return if (float.isNullOrEmpty()) cpu.orEmpty() else "$cpu ($float)"
    }

    /** sigoc build arguments selecting this target. */
    fun buildArgs(): List<String> = buildList {
        if (isConfig) {
            add(configFile!!)
            if (!core.isNullOrEmpty()) addAll(listOf("--core", core))
        } else {
            if (!cpu.isNullOrEmpty()) addAll(listOf("--cpu", cpu))
            if (!float.isNullOrEmpty()) addAll(listOf("--float", float))
        }
    }
}
