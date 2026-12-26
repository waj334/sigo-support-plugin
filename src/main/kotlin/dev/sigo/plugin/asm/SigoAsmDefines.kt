package dev.sigo.plugin.asm

import com.goide.psi.GoFile
import com.intellij.lang.Language
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.FakePsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.util.PsiTreeUtil
import dev.sigo.plugin.SigoIcons
import dev.sigo.plugin.lang.DirectiveComment
import dev.sigo.plugin.project.SigoProjectService
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

/** Metadata for a compiler- or toolchain-provided preprocessor macro. */
data class BuiltinDefine(
    val name: String,
    val description: String,
    val source: String,
    val arch: String? = null, // "arm", "riscv", "xtensa", or null for all
)

/** A user-defined macro coming from `//sigo:define` or `target.yaml` `linkerDefines`. */
data class ProjectDefine(
    val name: String,
    val value: String,
    val sourceLabel: String,
    val element: PsiElement?,
)

/**
 * Synthetic non-navigatable PSI element representing a compiler/toolchain built-in
 * define (such as `SIGO_SMP`, `__thumb2__`, `__ARM_FP`) so `Ctrl+Hover` underlines it
 * with its active/inactive value tooltip, hover displays rich docs, and `Ctrl+Click` /
 * `Alt+F7` shows all usages across `.S`/`.s` files.
 */
class SigoAsmBuiltinDefineElement(
    private val anchorFile: PsiFile,
    val builtin: BuiltinDefine,
) : FakePsiElement() {
    override fun getParent(): PsiElement = anchorFile
    override fun getContainingFile(): PsiFile = anchorFile
    override fun getLanguage(): Language = SigoAsmLanguage
    override fun getName(): String = builtin.name
    override fun canNavigate(): Boolean = false
    override fun canNavigateToSource(): Boolean = false

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = builtin.name
        override fun getLocationString(): String = builtin.source
        override fun getIcon(unused: Boolean): Icon = SigoIcons.SIGO
    }

    override fun equals(other: Any?): Boolean =
        other is SigoAsmBuiltinDefineElement &&
            other.builtin.name == builtin.name &&
            other.anchorFile.project == anchorFile.project

    override fun hashCode(): Int = 31 * anchorFile.project.hashCode() + builtin.name.hashCode()
}

/**
 * Central catalog and evaluator for SiGo assembly preprocessor defines:
 * - Compiler & toolchain built-ins (`SIGO_SMP`, `SIGO_NUM_CORES`, `__thumb2__`, `__ARM_FP`, etc.)
 * - Go `//sigo:define NAME [VALUE]` directives
 * - `target.yaml` `linkerDefines:` entries
 * - In-file `#define` / `#undef`
 */
internal object SigoAsmDefines {
    private data class CachedYamlDefines(val mtimeMillis: Long, val defines: Map<String, String>)
    private val yamlDefinesCache = ConcurrentHashMap<Path, CachedYamlDefines>()

    val BUILTINS: List<BuiltinDefine> = listOf(
        // SiGo compiler defines
        BuiltinDefine(
            "SIGO_SMP",
            "Defined to 1 by sigoc on multi-core SMP targets (numCores > 1) to enable per-core CPU slot resolution, cross-core spinlocks, and IPIs.",
            "sigoc compiler",
        ),
        BuiltinDefine(
            "SIGO_NUM_CORES",
            "Defined by sigoc to the hardware core count on multi-core targets (numCores > 1).",
            "sigoc compiler",
        ),
        BuiltinDefine(
            "NIL_GUARD_SIZE",
            "Size in bytes (0x1000) of the guarded address-0 region when the nilguard build tag is enabled.",
            "sigoc compiler",
        ),
        BuiltinDefine(
            "TEXT_OFFSET",
            "Offset in bytes from the start of the text region, set by //sigo:textoffset or target.yaml.",
            "sigoc linker/assembler",
        ),
        BuiltinDefine(
            "TEXT_REGION",
            "Linker memory region for executable code, overridable via //sigo:define or target.yaml regions.",
            "sigoc linker/assembler",
        ),
        BuiltinDefine(
            "RAM_REGION",
            "Linker memory region for .data/.bss, overridable via //sigo:define or target.yaml regions.",
            "sigoc linker/assembler",
        ),
        BuiltinDefine(
            "HEAP_REGION",
            "Linker memory region for the garbage-collected heap, overridable via //sigo:define or target.yaml regions.",
            "sigoc linker/assembler",
        ),
        BuiltinDefine(
            "STACK_REGION",
            "Linker memory region for the initial stack, overridable via //sigo:define or target.yaml regions.",
            "sigoc linker/assembler",
        ),
        // Xtensa hardware capability defines injected by chip/xtensa/family.td
        BuiltinDefine(
            "SIGO_XTENSA_FPU",
            "Defined on Xtensa targets with a hardware FPU (saves/restores f0-f15, FCR, and FSR across context switches).",
            "sigoc Xtensa target",
            arch = "xtensa",
        ),
        BuiltinDefine(
            "SIGO_XTENSA_LOOPS",
            "Defined on Xtensa targets with zero-overhead loop registers (LBEG, LEND, LCOUNT).",
            "sigoc Xtensa target",
            arch = "xtensa",
        ),
        BuiltinDefine(
            "SIGO_XTENSA_S32C1I",
            "Defined on Xtensa targets with atomic compare-and-swap (SCOMPARE1 / s32c1i).",
            "sigoc Xtensa target",
            arch = "xtensa",
        ),
        BuiltinDefine(
            "SIGO_XTENSA_BOOLEANS",
            "Defined on Xtensa targets with the boolean register option (BR).",
            "sigoc Xtensa target",
            arch = "xtensa",
        ),
        BuiltinDefine(
            "SIGO_XTENSA_MAC16",
            "Defined on Xtensa targets with MAC16 accumulator registers (ACCLO, ACCHI).",
            "sigoc Xtensa target",
            arch = "xtensa",
        ),
        // ARM / Clang target macros
        BuiltinDefine(
            "__thumb2__",
            "Defined by Clang when targeting Thumb-2 capable cores (Cortex-M3, M4, M7, M33); undefined on ARMv6-M (Cortex-M0/M0+).",
            "Clang ARM target",
            arch = "arm",
        ),
        BuiltinDefine(
            "__thumb__",
            "Defined by Clang when assembling in Thumb mode (all Cortex-M targets).",
            "Clang ARM target",
            arch = "arm",
        ),
        BuiltinDefine(
            "__ARM_FP",
            "Defined by Clang when hardware floating-point instructions are enabled (hardfp / FPU present).",
            "Clang ARM target",
            arch = "arm",
        ),
        BuiltinDefine(
            "__arm__",
            "Defined by Clang when targeting 32-bit ARM / Thumb architectures.",
            "Clang ARM target",
            arch = "arm",
        ),
        BuiltinDefine(
            "__ARM_ARCH_6M__",
            "Defined by Clang when targeting ARMv6-M (Cortex-M0 / Cortex-M0+).",
            "Clang ARM target",
            arch = "arm",
        ),
        BuiltinDefine(
            "__ARM_ARCH_7M__",
            "Defined by Clang when targeting ARMv7-M (Cortex-M3).",
            "Clang ARM target",
            arch = "arm",
        ),
        BuiltinDefine(
            "__ARM_ARCH_7EM__",
            "Defined by Clang when targeting ARMv7E-M (Cortex-M4 / Cortex-M7).",
            "Clang ARM target",
            arch = "arm",
        ),
        BuiltinDefine(
            "__ARM_ARCH_8M_MAIN__",
            "Defined by Clang when targeting ARMv8-M Mainline (Cortex-M33).",
            "Clang ARM target",
            arch = "arm",
        ),
        // RISC-V / Clang target macros
        BuiltinDefine(
            "__riscv",
            "Defined by Clang when targeting RISC-V.",
            "Clang RISC-V target",
            arch = "riscv",
        ),
        BuiltinDefine(
            "__riscv_xlen",
            "Defined by Clang to the RISC-V integer register width in bits (32 on RV32).",
            "Clang RISC-V target",
            arch = "riscv",
        ),
        BuiltinDefine(
            "__riscv_compressed",
            "Defined by Clang when the RISC-V C (16-bit compressed instructions) extension is enabled.",
            "Clang RISC-V target",
            arch = "riscv",
        ),
        BuiltinDefine(
            "__riscv_flen",
            "Defined by Clang to the RISC-V floating-point register width in bits when hardware FPU is enabled.",
            "Clang RISC-V target",
            arch = "riscv",
        ),
        // Xtensa / Clang target macros
        BuiltinDefine(
            "__XTENSA__",
            "Defined by Clang when targeting Xtensa cores (ESP32, ESP32-S2, ESP32-S3).",
            "Clang Xtensa target",
            arch = "xtensa",
        ),
    )

    private val BUILTINS_BY_NAME: Map<String, BuiltinDefine> = BUILTINS.associateBy { it.name }

    fun builtinByName(name: String): BuiltinDefine? = BUILTINS_BY_NAME[name]

    fun isValidMacroName(name: String): Boolean =
        name.isNotEmpty() && (name[0].isLetter() || name[0] == '_') && name.all { it.isLetterOrDigit() || it == '_' }

    /** If [comment] is a `//sigo:define NAME [VALUE]` directive, returns `NAME to VALUE`. */
    fun extractGoDefine(comment: PsiComment): Pair<String, String>? {
        val dir = DirectiveComment.parse(comment) ?: return null
        if (dir.name != "define" || dir.args.isEmpty()) return null
        val name = dir.args[0]
        val afterName = comment.text.substringAfter(name, "").trim()
        return name to afterName
    }

    /** If [element] resides inside the active `target.yaml`'s `linkerDefines:` block, returns `NAME to VALUE`. */
    fun extractTargetYamlDefine(element: PsiElement): Pair<String, String>? {
        val file = element.containingFile ?: return null
        val vf = file.virtualFile ?: return null
        val svc = SigoProjectService.getInstance(element.project)
        val cfg = svc.state.configFile?.takeIf { it.isNotBlank() } ?: return null
        val cfgNorm = runCatching { Paths.get(cfg).toAbsolutePath().normalize() }.getOrNull() ?: return null
        val fileNorm = runCatching { vf.toNioPath().toAbsolutePath().normalize() }.getOrNull() ?: return null
        if (cfgNorm != fileNorm) return null
        val defs = activeTargetYamlDefines(svc)
        if (defs.isEmpty()) return null
        val tokenText = element.text.trim().trim('"', '\'', ':')
        val value = defs[tokenText] ?: return null
        return tokenText to value
    }

    /**
     * Returns the map of active preprocessor defines (`name -> value`) derived from
     * the project's active SiGo target tags, CPU, and active `target.yaml` `linkerDefines:`.
     * Returns an empty map when no SiGo target tags are configured yet.
     */
    fun activeTargetDefines(project: Project): Map<String, String> {
        val svc = SigoProjectService.getInstance(project)
        val tags = svc.appliedTags.map { it.lowercase() }.toSet()
        val goarch = svc.state.appliedGoarch.orEmpty().lowercase()
        val out = LinkedHashMap<String, String>()

        if (tags.isNotEmpty() || goarch.isNotEmpty()) {
            val isArm = "arm" in tags || "thumb" in tags || "thumb2" in tags || goarch == "arm"
            val isRiscv = "riscv" in tags || "riscv32" in tags || goarch.startsWith("riscv")
            val isXtensa = "xtensa" in tags || goarch == "xtensa"
            val hasFpu = "fpu" in tags || "hardfp" in tags

            if (isArm) {
                out["__arm__"] = "1"
                if ("thumb" in tags || "thumb2" in tags || "cortexm" in tags) out["__thumb__"] = "1"
                if ("thumb2" in tags) out["__thumb2__"] = "1"
                if (hasFpu) out["__ARM_FP"] = "1"
                if ("armv6m" in tags) out["__ARM_ARCH_6M__"] = "1"
                if ("armv7m" in tags) out["__ARM_ARCH_7M__"] = "1"
                if ("armv7em" in tags) out["__ARM_ARCH_7EM__"] = "1"
                if ("armv8m" in tags || "cortexm33" in tags) out["__ARM_ARCH_8M_MAIN__"] = "1"
            }
            if (isRiscv) {
                out["__riscv"] = "1"
                out["__riscv_xlen"] = "32"
                if ("rv32imc" in tags || "rv32imac" in tags || "rvc" in tags) out["__riscv_compressed"] = "1"
                if (hasFpu) out["__riscv_flen"] = "32"
            }
            if (isXtensa) {
                out["__XTENSA__"] = "1"
                if (hasFpu) out["SIGO_XTENSA_FPU"] = "1"
                val hasEsp32Like = "esp32" in tags || "esp32s3" in tags || "esp32sim" in tags || "esp32s3sim" in tags
                if (hasEsp32Like) {
                    out["SIGO_XTENSA_LOOPS"] = "1"
                    out["SIGO_XTENSA_S32C1I"] = "1"
                    out["SIGO_XTENSA_BOOLEANS"] = "1"
                    out["SIGO_XTENSA_MAC16"] = "1"
                }
            }
            if ("smp" in tags) {
                out["SIGO_SMP"] = "1"
                val cores = svc.info?.cores?.size?.takeIf { it > 1 } ?: 2
                out["SIGO_NUM_CORES"] = cores.toString()
            }
            if ("nilguard" in tags) {
                out["NIL_GUARD_SIZE"] = "0x1000"
            }
        }

        // Merge linkerDefines from active target.yaml if present.
        activeTargetYamlDefines(svc).forEach { (k, v) -> out[k] = v }

        return out
    }

    /** Parses `linkerDefines:` key/value pairs from the active `target.yaml`, cached by mtime. */
    fun activeTargetYamlDefines(svc: SigoProjectService): Map<String, String> {
        val cfg = svc.state.configFile?.takeIf { it.isNotBlank() } ?: return emptyMap()
        val path = runCatching { Paths.get(cfg).toAbsolutePath().normalize() }.getOrNull() ?: return emptyMap()
        val mtime = runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrNull() ?: return emptyMap()
        val cached = yamlDefinesCache[path]
        if (cached != null && cached.mtimeMillis == mtime) return cached.defines
        val text = runCatching { Files.readString(path) }.getOrNull() ?: return emptyMap()
        val parsed = parseYamlLinkerDefines(text)
        yamlDefinesCache[path] = CachedYamlDefines(mtime, parsed)
        return parsed
    }

    internal fun parseYamlLinkerDefines(yaml: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var inBlock = false
        var blockIndent = -1
        for (rawLine in yaml.lines()) {
            val noComment = rawLine.substringBefore('#')
            val trimmed = noComment.trim()
            if (trimmed.isEmpty()) continue
            val indent = rawLine.length - rawLine.trimStart().length
            if (!inBlock) {
                if (trimmed.startsWith("linkerDefines:")) {
                    inBlock = true
                    blockIndent = indent
                }
                continue
            }
            if (indent <= blockIndent) {
                inBlock = false
                continue
            }
            val colon = trimmed.indexOf(':')
            if (colon > 0) {
                val key = trimmed.substring(0, colon).trim().trim('"', '\'')
                val value = trimmed.substring(colon + 1).trim().trim('"', '\'')
                if (key.isNotEmpty()) out[key] = value
            }
        }
        return out
    }

    /** Finds `//sigo:define NAME [VALUE]` comments across the project matching [name]. */
    fun findGoDefineDirectives(project: Project, name: String): List<PsiComment> {
        if (name.isEmpty()) return emptyList()
        val helper = PsiSearchHelper.getInstance(project)
        val scope = GlobalSearchScope.projectScope(project)
        val found = mutableListOf<PsiComment>()
        val seenFiles = HashSet<PsiFile>()
        helper.processAllFilesWithWordInComments(name, scope) { psiFile ->
            ProgressManager.checkCanceled()
            if (psiFile is GoFile && seenFiles.add(psiFile)) {
                val contents = psiFile.viewProvider.contents
                if (contents.contains(":define") && contents.contains(name)) {
                    for (comment in PsiTreeUtil.findChildrenOfType(psiFile, PsiComment::class.java)) {
                        val dir = DirectiveComment.parse(comment) ?: continue
                        if (dir.name == "define" && dir.args.firstOrNull() == name) {
                            found += comment
                        }
                    }
                }
            }
            true
        }
        return found
    }

    /** Collects all `//sigo:define` declarations across the project (for completion). */
    fun findAllGoDefines(project: Project): List<ProjectDefine> {
        val helper = PsiSearchHelper.getInstance(project)
        val scope = GlobalSearchScope.projectScope(project)
        val out = mutableListOf<ProjectDefine>()
        val seenNames = HashSet<String>()
        val seenFiles = HashSet<PsiFile>()
        helper.processAllFilesWithWordInComments("define", scope) { psiFile ->
            ProgressManager.checkCanceled()
            if (psiFile is GoFile && seenFiles.add(psiFile)) {
                val contents = psiFile.viewProvider.contents
                if (contents.contains("//sigo:define")) {
                    for (comment in PsiTreeUtil.findChildrenOfType(psiFile, PsiComment::class.java)) {
                        val dir = DirectiveComment.parse(comment) ?: continue
                        if (dir.name == "define" && dir.args.isNotEmpty()) {
                            val defName = dir.args[0]
                            if (seenNames.add(defName)) {
                                val value = comment.text.substringAfter(defName).trim()
                                out += ProjectDefine(defName, value, psiFile.name, comment)
                            }
                        }
                    }
                }
            }
            true
        }
        return out
    }

    /** Resolves a `linkerDefines:` key in the active `target.yaml` to its PSI element for navigation. */
    fun findTargetYamlDefineElement(project: Project, name: String): PsiElement? {
        val svc = SigoProjectService.getInstance(project)
        val defs = activeTargetYamlDefines(svc)
        if (name !in defs) return null
        val cfg = svc.state.configFile ?: return null
        val vf = LocalFileSystem.getInstance().findFileByPath(cfg) ?: return null
        val psiFile = PsiManager.getInstance(project).findFile(vf) ?: return null
        val text = runCatching { VfsUtilCore.loadText(vf) }.getOrNull() ?: psiFile.text
        val blockIdx = text.indexOf("linkerDefines:")
        if (blockIdx < 0) return null
        val keyRegex = Regex("""(?m)^[ \t]+["']?${Regex.escape(name)}["']?[ \t]*:""")
        val m = keyRegex.find(text, blockIdx) ?: return null
        val nameOffset = text.indexOf(name, m.range.first)
        return psiFile.findElementAt(nameOffset.coerceAtLeast(m.range.first))
    }

    /**
     * Evaluates `#ifdef` / `#ifndef` / `#if` / `#elif` / `#else` / `#endif` blocks
     * in [text] against [initialDefines] (tracking in-file `#define` / `#undef` in
     * active branches) and returns the [TextRange]s of inactive code lines.
     */
    fun findInactiveRanges(text: String, initialDefines: Map<String, String>): List<TextRange> {
        data class BranchFrame(
            val parentActive: Boolean,
            var anyBranchTaken: Boolean,
            var currentActive: Boolean,
        )

        val defines = LinkedHashMap(initialDefines)
        val stack = ArrayDeque<BranchFrame>()
        val inactive = mutableListOf<TextRange>()

        var lineStart = 0
        val len = text.length
        while (lineStart < len) {
            var lineEnd = text.indexOf('\n', lineStart)
            val nextStart = if (lineEnd < 0) len else lineEnd + 1
            if (lineEnd < 0) lineEnd = len
            val line = text.substring(lineStart, lineEnd)
            val trimmed = line.trim()

            val currentlyActive = stack.lastOrNull()?.currentActive ?: true
            val directive = parsePreprocessorLine(trimmed)

            if (directive != null) {
                val (kw, rest) = directive
                when (kw) {
                    "ifdef" -> {
                        val macro = rest.split(WHITESPACE).firstOrNull().orEmpty()
                        val cond = currentlyActive && macro in defines
                        stack.addLast(BranchFrame(currentlyActive, cond, cond))
                    }
                    "ifndef" -> {
                        val macro = rest.split(WHITESPACE).firstOrNull().orEmpty()
                        val cond = currentlyActive && macro !in defines
                        stack.addLast(BranchFrame(currentlyActive, cond, cond))
                    }
                    "if" -> {
                        val cond = currentlyActive && evalIfExpression(rest, defines)
                        stack.addLast(BranchFrame(currentlyActive, cond, cond))
                    }
                    "elif" -> {
                        val top = stack.lastOrNull()
                        if (top != null) {
                            val cond = top.parentActive && !top.anyBranchTaken && evalIfExpression(rest, defines)
                            top.currentActive = cond
                            if (cond) top.anyBranchTaken = true
                        }
                    }
                    "else" -> {
                        val top = stack.lastOrNull()
                        if (top != null) {
                            val cond = top.parentActive && !top.anyBranchTaken
                            top.currentActive = cond
                            if (cond) top.anyBranchTaken = true
                        }
                    }
                    "endif" -> {
                        if (stack.isNotEmpty()) stack.removeLast()
                    }
                    "define" -> if (currentlyActive) {
                        val parts = rest.split(WHITESPACE, limit = 2)
                        val name = parts.firstOrNull().orEmpty().substringBefore('(')
                        if (name.isNotEmpty()) {
                            defines[name] = parts.getOrNull(1)?.trim()?.ifEmpty { "1" } ?: "1"
                        }
                    }
                    "undef" -> if (currentlyActive) {
                        val name = rest.split(WHITESPACE).firstOrNull().orEmpty()
                        if (name.isNotEmpty()) defines.remove(name)
                    }
                }
            } else if (!currentlyActive && lineEnd > lineStart) {
                inactive += TextRange(lineStart, lineEnd)
            }

            lineStart = nextStart
        }

        return inactive
    }

    private fun parsePreprocessorLine(trimmed: String): Pair<String, String>? {
        if (!trimmed.startsWith("#")) return null
        val afterHash = trimmed.substring(1).trimStart()
        var end = 0
        while (end < afterHash.length && afterHash[end].isLetter()) end++
        if (end == 0) return null
        val kw = afterHash.substring(0, end)
        if (kw !in PREPROC_BRANCH_KEYWORDS) return null
        val rest = afterHash.substring(end).substringBefore("//").substringBefore("/*").trim()
        return kw to rest
    }

    internal fun evalIfExpression(expr: String, defines: Map<String, String>): Boolean {
        val tokens = tokenizeExpr(expr)
        if (tokens.isEmpty()) return false
        val parser = ExprParser(tokens, defines)
        return parser.parseOr() != 0L
    }

    private fun tokenizeExpr(expr: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < expr.length) {
            val c = expr[i]
            when {
                c.isWhitespace() -> i++
                i + 1 < expr.length && expr.substring(i, i + 2) in TWO_CHAR_OPS -> {
                    out += expr.substring(i, i + 2)
                    i += 2
                }
                c in SINGLE_CHAR_OPS -> {
                    out += c.toString()
                    i++
                }
                c.isLetterOrDigit() || c == '_' -> {
                    val start = i
                    while (i < expr.length && (expr[i].isLetterOrDigit() || expr[i] == '_')) i++
                    out += expr.substring(start, i)
                }
                else -> i++
            }
        }
        return out
    }

    private class ExprParser(
        private val tokens: List<String>,
        private val defines: Map<String, String>,
    ) {
        private var pos = 0

        private fun peek(): String? = tokens.getOrNull(pos)
        private fun next(): String = tokens[pos++]

        fun parseOr(): Long {
            var left = parseAnd()
            while (peek() == "||") {
                next()
                val right = parseAnd()
                left = if (left != 0L || right != 0L) 1L else 0L
            }
            return left
        }

        private fun parseAnd(): Long {
            var left = parseEquality()
            while (peek() == "&&") {
                next()
                val right = parseEquality()
                left = if (left != 0L && right != 0L) 1L else 0L
            }
            return left
        }

        private fun parseEquality(): Long {
            var left = parseRelational()
            while (peek() == "==" || peek() == "!=") {
                val op = next()
                val right = parseRelational()
                left = if ((op == "==" && left == right) || (op == "!=" && left != right)) 1L else 0L
            }
            return left
        }

        private fun parseRelational(): Long {
            var left = parseUnary()
            while (peek() in RELATIONAL_OPS) {
                val op = next()
                val right = parseUnary()
                left = when (op) {
                    "<" -> if (left < right) 1L else 0L
                    "<=" -> if (left <= right) 1L else 0L
                    ">" -> if (left > right) 1L else 0L
                    ">=" -> if (left >= right) 1L else 0L
                    else -> 0L
                }
            }
            return left
        }

        private fun parseUnary(): Long = when (peek()) {
            "!" -> {
                next()
                if (parseUnary() == 0L) 1L else 0L
            }
            "-" -> {
                next()
                -parseUnary()
            }
            "+" -> {
                next()
                parseUnary()
            }
            else -> parsePrimary()
        }

        private fun parsePrimary(): Long {
            val tok = peek() ?: return 0L
            if (tok == "(") {
                next()
                val value = parseOr()
                if (peek() == ")") next()
                return value
            }
            if (tok == "defined") {
                next()
                val hasParen = peek() == "("
                if (hasParen) next()
                val name = if (peek() != null && peek() != ")") next() else ""
                if (hasParen && peek() == ")") next()
                return if (name in defines) 1L else 0L
            }
            next()
            parseNumber(tok)?.let { return it }
            val definedVal = defines[tok] ?: return 0L
            return parseNumber(definedVal.trim()) ?: if (definedVal.isNotBlank()) 1L else 0L
        }

        private fun parseNumber(s: String): Long? {
            val cleaned = s.trimEnd('u', 'U', 'l', 'L')
            return when {
                cleaned.startsWith("0x", ignoreCase = true) -> cleaned.substring(2).toLongOrNull(16)
                cleaned.startsWith("0b", ignoreCase = true) -> cleaned.substring(2).toLongOrNull(2)
                else -> cleaned.toLongOrNull(10)
            }
        }
    }

    private val WHITESPACE = Regex("""\s+""")
    private val PREPROC_BRANCH_KEYWORDS = setOf("ifdef", "ifndef", "if", "elif", "else", "endif", "define", "undef")
    private val TWO_CHAR_OPS = setOf("&&", "||", "==", "!=", "<=", ">=")
    private val RELATIONAL_OPS = setOf("<", "<=", ">", ">=")
    private const val SINGLE_CHAR_OPS = "!()<>+-"
}

/**
 * Dims inactive `#ifdef` / `#ifndef` / `#if` / `#elif` / `#else` branches in
 * standalone `.S`/`.s` files based on the active SiGo target's defines and
 * in-file `#define` directives.
 */
class SigoAsmPreprocessorAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element !is SigoAsmFile) return
        val project = element.project
        if (InjectedLanguageManager.getInstance(project).isInjectedFragment(element)) return
        val text = element.text
        if (!text.contains("#if")) return

        val targetDefines = SigoAsmDefines.activeTargetDefines(project)
        // Only dim branches when we actually know the active target's defines (avoid false dimming
        // in unconfigured workspaces that have no target tags yet).
        if (targetDefines.isEmpty()) return

        for (range in SigoAsmDefines.findInactiveRanges(text, targetDefines)) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                .range(range)
                .textAttributes(CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES)
                .create()
        }
    }
}
