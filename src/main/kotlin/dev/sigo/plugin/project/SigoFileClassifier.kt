package dev.sigo.plugin.project

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import java.nio.file.Paths

/** Which Go SDK and build target should be active for a file in the editor. */
enum class SdkContext {
    /** SiGo's staged GOROOT (`sigoc root`) and the active target's bare-metal build tags. */
    SIGO,
    /** The user's normal host Go SDK and host build target. */
    HOST,
}

/** User-selectable SDK mode in the status bar: Auto, Go, or SiGo. */
enum class SdkMode(val id: String) {
    /** Switch between Go and SiGo (and nearest target.yaml) automatically based on the focused editor. */
    AUTO("auto"),
    /** Always use the host Go GOROOT and host build target. */
    GO("go"),
    /** Always use SiGo's staged GOROOT and the selected target's build tags. */
    SIGO("sigo"),
    ;

    companion object {
        fun fromId(id: String?): SdkMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

/** Classification of a focused editor file, including its nearest `target.yaml` if any. */
data class FileContext(
    val context: SdkContext,
    /** Nearest `target.yaml` / `target.yml` governing this file, or null for library/stdlib/host files. */
    val targetFile: Path? = null,
)

/**
 * Classifies an editor file as belonging to a SiGo bare-metal package ([SdkContext.SIGO]),
 * a normal host Go package ([SdkContext.HOST]), or neither (`null`, meaning non-Go files
 * that should not trigger an SDK switch).
 */
internal object SigoFileClassifier {
    private val SIGO_MODULES = setOf(
        "pkg.si-go.dev/chip",
        "pkg.si-go.dev/board",
        "pkg.si-go.dev/drivers",
    )

    private val TARGET_FILES = SigoProjectDetector.TARGET_FILE_NAMES.toSet()

    fun classify(
        file: VirtualFile,
        sdkRoot: String? = null,
        hostGoRoot: String? = null,
    ): SdkContext? = classifyWithTarget(file, sdkRoot, hostGoRoot)?.context

    fun classifyWithTarget(
        file: VirtualFile,
        sdkRoot: String? = null,
        hostGoRoot: String? = null,
    ): FileContext? {
        if (file.isDirectory) return null
        val name = file.name
        if (name in TARGET_FILES) return FileContext(SdkContext.SIGO, toNioPathOrNull(file))
        if (name == "go.mod") {
            val parent = file.parent
            val target = parent?.let(::findTargetFile)
            if (target != null) return FileContext(SdkContext.SIGO, toNioPathOrNull(target))
            return FileContext(if (isSigoGoMod(file)) SdkContext.SIGO else SdkContext.HOST)
        }
        if (!name.endsWith(".go", ignoreCase = true)) return null

        val filePath = toNioPathOrNull(file)
        if (filePath != null) {
            if (isUnder(filePath, sdkRoot)) return FileContext(SdkContext.SIGO)
            if (isUnder(filePath, hostGoRoot)) return FileContext(SdkContext.HOST)
        }

        var dir: VirtualFile? = file.parent
        while (dir != null) {
            val target = findTargetFile(dir)
            if (target != null) return FileContext(SdkContext.SIGO, toNioPathOrNull(target))
            // SiGo's own bare-metal stdlib/runtime lives under src/ next to src/index.yaml.
            if (dir.name == "src" && dir.findChild("index.yaml") != null) return FileContext(SdkContext.SIGO)
            val goMod = dir.findChild("go.mod")
            if (goMod != null && !goMod.isDirectory) {
                return FileContext(if (isSigoGoMod(goMod)) SdkContext.SIGO else SdkContext.HOST)
            }
            dir = dir.parent
        }
        return null
    }

    private fun findTargetFile(dir: VirtualFile): VirtualFile? =
        SigoProjectDetector.TARGET_FILE_NAMES.firstNotNullOfOrNull { name ->
            dir.findChild(name)?.takeIf { !it.isDirectory }
        }

    internal fun isSigoGoMod(goMod: VirtualFile): Boolean {
        val text = runCatching { VfsUtilCore.loadText(goMod) }.getOrNull() ?: return false
        return isSigoGoModText(text)
    }

    /**
     * Returns true when a `go.mod` declares or references one of the SiGo
     * bare-metal modules (`pkg.si-go.dev/chip`, `board`, `drivers`), while
     * ignoring comments and unrelated modules such as `pkg.si-go.dev/sigo`.
     */
    internal fun isSigoGoModText(text: String): Boolean {
        for (rawLine in text.lineSequence()) {
            val line = rawLine.substringBefore("//").trim()
            if (line.isEmpty()) continue
            val tokens = line.split(WHITESPACE)
            for (token in tokens) {
                val cleaned = token.trim('"', '`', '(', ')')
                if (cleaned in SIGO_MODULES) return true
            }
        }
        return false
    }

    private fun toNioPathOrNull(file: VirtualFile): Path? =
        runCatching { file.toNioPath().toAbsolutePath().normalize() }.getOrNull()

    private fun isUnder(filePath: Path, rootStr: String?): Boolean {
        if (rootStr.isNullOrBlank()) return false
        val root = runCatching { Paths.get(rootStr).toAbsolutePath().normalize() }.getOrNull() ?: return false
        return filePath.startsWith(root)
    }

    private val WHITESPACE = Regex("""\s+""")
}
