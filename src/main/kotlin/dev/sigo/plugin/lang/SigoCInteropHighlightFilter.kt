package dev.sigo.plugin.lang

import com.goide.psi.GoFile
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightInfoFilter
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiFile
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService

/**
 * Suppresses GoLand's built-in Go plugin false-positive errors on valid SiGo
 * native C interop syntax while allowing all diagnostics from `sigoc lsp` and
 * `SigoExternalAnnotator` through:
 * - Virtual `"c/..."` imports (e.g. `import "c/stdio"`, `import lwipc "c/./lwip_headers.h"`).
 * - Lowercase / unexported C declarations and struct fields imported from `"c/..."`.
 * - Go reserved keywords used in C selector (`pkt.type`) or keyed composite
 *   literal (`S{type: 1}`) positions.
 * - Scoped C call / `errno` 2-value assignment mismatches on C package calls.
 */
class SigoCInteropHighlightFilter : HighlightInfoFilter {
    override fun accept(info: HighlightInfo, file: PsiFile?): Boolean {
        if (file !is GoFile || info.severity != HighlightSeverity.ERROR) return true
        val description = info.description ?: return true
        // Never suppress diagnostics emitted by SiGo's own inspections or external annotators.
        val toolId = info.inspectionToolId
        if (toolId != null && (toolId.startsWith("Sigo") || toolId.contains("Lsp", ignoreCase = true))) {
            return true
        }
        val contents = file.viewProvider.contents
        val hasCImport = hasNativeCImport(contents)
        val isSigoContext = hasCImport || isSigoFile(file)
        if (!isSigoContext) return true

        val offset = info.startOffset.coerceIn(0, contents.length)
        return !shouldSuppress(description, contents, offset, hasCImport)
    }

    private fun isSigoFile(file: GoFile): Boolean {
        val vFile = file.virtualFile ?: return false
        if (!vFile.isValid) return false
        val svc = SigoProjectService.getInstance(file.project)
        return SigoFileClassifier.classify(vFile, svc.state.sdkRoot, svc.resolveHostGoRoot()) == SdkContext.SIGO
    }

    companion object {
        private val GO_KEYWORDS = setOf(
            "break", "case", "chan", "const", "continue",
            "default", "defer", "else", "fallthrough", "for",
            "func", "go", "goto", "if", "import",
            "interface", "map", "package", "range", "return",
            "select", "struct", "switch", "type", "var",
        )

        private val C_IMPORT_REGEX = Regex("""(?:([A-Za-z_][A-Za-z0-9_]*)\s+)?["`]c/([^"`\r\n]+)["`]""")

        private val UNRESOLVED_IMPORT_PATTERNS = listOf(
            Regex("""Cannot resolve (?:file|directory|package) ['"]?c/"""),
            Regex("""Cannot resolve (?:file|directory) ['"][^'"]+['"]"""),
            Regex("""Unresolved import"""),
        )

        private val UNEXPORTED_PATTERNS = listOf(
            Regex("""Unexported (?:field|symbol|function|type|variable|constant|method)"""),
            Regex("""Cannot refer to unexported"""),
            Regex("""Usage of unexported"""),
        )

        private val KEYWORD_SYNTAX_PATTERNS = listOf(
            Regex("""<[^>]+> expected, got '(?:${GO_KEYWORDS.joinToString("|")})'"""),
            Regex("""Unexpected '(?:${GO_KEYWORDS.joinToString("|")})'"""),
            Regex("""expected (?:identifier|selector|field|operand), found '(?:${GO_KEYWORDS.joinToString("|")})'""", RegexOption.IGNORE_CASE),
            Regex("""Expected identifier"""),
        )

        private val C_CALL_MISMATCH_PATTERNS = listOf(
            Regex("""Assignment count mismatch:"""),
            Regex("""Multiple-value .* in single-value context"""),
            Regex("""Cannot use .* as (?:the )?type"""),
            Regex("""Cannot assign .* to"""),
            Regex("""Not enough arguments in call to"""),
            Regex("""Too many arguments in call to"""),
            Regex("""Unresolved reference ['"][A-Za-z0-9_]+['"]"""),
            Regex("""Unresolved type ['"][A-Za-z0-9_]+['"]"""),
        )

        /** Fast check for whether [source] contains any `import "c/..."` spec. */
        fun hasNativeCImport(source: CharSequence): Boolean =
            source.contains("\"c/") || source.contains("`c/")

        /** Extracts local package alias names bound to `"c/..."` imports. */
        fun nativeCImportAliases(source: CharSequence): Set<String> {
            val aliases = LinkedHashSet<String>()
            for (m in C_IMPORT_REGEX.findAll(source)) {
                val explicit = m.groupValues[1]
                if (explicit == "_" || explicit == ".") {
                    continue
                }
                if (explicit.isNotEmpty()) {
                    aliases += explicit
                    continue
                }
                val path = m.groupValues[2]
                val base = path.substringAfterLast('/')
                    .removeSuffix(".h")
                    .removeSuffix(".hpp")
                    .replace('-', '_')
                    .replace('.', '_')
                if (base.isNotEmpty()) aliases += base
            }
            return aliases
        }

        /**
         * Returns true when [offset] sits on or immediately adjacent to a Go
         * keyword used as a C selector (`expr.<kw>`) or keyed composite literal
         * field (`<kw>: value`).
         */
        fun isKeywordCAccessorAt(source: CharSequence, offset: Int): Boolean {
            if (source.isEmpty()) return false
            val lineStart = lineStartOf(source, offset)
            val lineEnd = lineEndOf(source, offset)
            val line = source.subSequence(lineStart, lineEnd).toString()
            val col = (offset - lineStart).coerceIn(0, line.length)

            // Look for `.keyword` near the offset on this line.
            val dotKw = Regex("""\.\s*(${GO_KEYWORDS.joinToString("|")})\b""")
            for (m in dotKw.findAll(line)) {
                if (col in (m.range.first - 1)..(m.range.last + 2)) {
                    // Preserve real Go type assertions `x.(type)` — those are valid Go anyway.
                    return true
                }
            }

            // Look for `keyword:` (keyed struct literal field, excluding `default:` in switch/select and `case ...:`).
            val fieldKw = Regex("""[{,]\s*(${GO_KEYWORDS.joinToString("|")})\s*:""")
            for (m in fieldKw.findAll(line)) {
                if (col in (m.range.first - 1)..(m.range.last + 2)) {
                    return true
                }
            }

            // Also handle multi-line composite literal field on its own indented line: `    type: 1,`
            val trimmed = line.trimStart()
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx > 0 && (colonIdx + 1 >= trimmed.length || trimmed[colonIdx + 1] != '=')) {
                val head = trimmed.substring(0, colonIdx).trim()
                if (head in GO_KEYWORDS && head != "default") {
                    val indent = line.length - trimmed.length
                    if (col in indent..(indent + colonIdx + 1)) {
                        return true
                    }
                }
            }
            return false
        }

        /**
         * Core suppression predicate (pure and unit-testable without PSI).
         */
        internal fun shouldSuppress(
            description: String,
            source: CharSequence,
            offset: Int,
            hasCImport: Boolean = hasNativeCImport(source),
        ): Boolean {
            val lineStart = lineStartOf(source, offset)
            val lineEnd = lineEndOf(source, offset)
            val line = source.subSequence(lineStart, lineEnd).toString()

            // 1. Keyword C accessor syntax errors (`.type`, `S{type: 1}`, etc.).
            if (isKeywordCAccessorAt(source, offset) &&
                (KEYWORD_SYNTAX_PATTERNS.any { it.containsMatchIn(description) } ||
                    description.contains("expected", ignoreCase = true) ||
                    description.contains("Unexpected", ignoreCase = true))
            ) {
                return true
            }

            if (!hasCImport) return false

            // 2. Virtual `"c/..."` import path unresolved by GoLand.
            if ((line.contains("\"c/") || line.contains("`c/")) &&
                UNRESOLVED_IMPORT_PATTERNS.any { it.containsMatchIn(description) }
            ) {
                return true
            }

            // 3. Unexported C symbols/fields in a file that imports `"c/..."`.
            if (UNEXPORTED_PATTERNS.any { it.containsMatchIn(description) }) {
                return true
            }

            // 4. Unresolved C package members, C struct fields, C call assignability,
            //    or 2-value `errno` calls on lines referencing a `"c/..."` alias or C value.
            if (C_CALL_MISMATCH_PATTERNS.any { it.containsMatchIn(description) }) {
                val aliases = nativeCImportAliases(source)
                if (aliases.any { alias -> Regex("""\b${Regex.escape(alias)}\.""").containsMatchIn(line) }) {
                    return true
                }
                // Field/method access or assignment on C values in a file importing `"c/..."`
                // (e.g. `n.raw().mtu` or `p.tot_len` where GoLand cannot resolve the C struct type).
                if (description.startsWith("Unresolved reference") || description.startsWith("Unresolved type")) {
                    if (line.contains('.')) return true
                }
            }

            return false
        }

        private fun lineStartOf(text: CharSequence, offset: Int): Int {
            var i = offset.coerceIn(0, text.length)
            while (i > 0 && text[i - 1] != '\n') i--
            return i
        }

        private fun lineEndOf(text: CharSequence, offset: Int): Int {
            var i = offset.coerceIn(0, text.length)
            while (i < text.length && text[i] != '\n') i++
            return i
        }
    }
}
