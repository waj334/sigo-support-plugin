package dev.sigo.plugin.lang

import com.goide.psi.GoAssignmentStatement
import com.goide.psi.GoCallExpr
import com.goide.psi.GoCompositeLit
import com.goide.psi.GoFile
import com.goide.psi.GoImportSpec
import com.goide.psi.GoKey
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoShortVarDeclaration
import com.goide.psi.GoTypeReferenceExpression
import com.goide.psi.GoVarSpec
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightInfoFilter
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.ResolveState
import com.intellij.psi.util.PsiTreeUtil
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService

/**
 * Suppresses GoLand's built-in Go plugin false-positive highlights on valid
 * SiGo native C interop constructs while letting all diagnostics from
 * `sigoc lsp`, `SigoExternalAnnotator`, and real Go errors through:
 * - Virtual `"c/..."` imports (`Cannot resolve symbol/file/directory`, `Unused import`).
 * - Lowercase / unexported C symbols, types, and struct fields resolved into
 *   generated `cstub_generated.go` packages (`Cannot use the unexported ...`,
 *   `Cannot assign a value to the unexported field ...`).
 * - Scoped SiGo C call / field assignability relaxations (`unsafe.Pointer` <-> C func ptr,
 *   `*T` -> `void*`, string literal -> `*int8`, `mem.Ref`/`mem.Mut` -> `*T`,
 *   2-value `errno` call form).
 * - Go reserved keywords used in C selector (`pkt.type`) or keyed composite
 *   literal (`S{type: 1}`) positions.
 */
class SigoCInteropHighlightFilter : HighlightInfoFilter {
    override fun accept(info: HighlightInfo, file: PsiFile?): Boolean {
        if (file !is GoFile) return true
        val severity = info.severity
        if (severity != HighlightSeverity.ERROR && severity != HighlightSeverity.WARNING) return true
        val description = info.description ?: return true

        // Never suppress diagnostics emitted by SiGo's own inspections or LSP.
        val toolId = info.inspectionToolId
        if (toolId != null && (toolId.startsWith("Sigo") || toolId.contains("Lsp", ignoreCase = true))) {
            return true
        }

        val contents = file.viewProvider.contents
        val hasCImport = hasNativeCImport(contents)
        val isSigoContext = hasCImport || isSigoFile(file)
        if (!isSigoContext) return true

        val offset = info.startOffset.coerceIn(0, contents.length)
        val element = file.findElementAt(offset)

        // 1. Virtual `"c/..."` import specs (both ERROR and WARNING, e.g. Unused import).
        val importSpec = element?.let { PsiTreeUtil.getParentOfType(it, GoImportSpec::class.java, false) }
        if (importSpec != null && importSpec.path.startsWith("c/")) {
            if (UNRESOLVED_IMPORT_PATTERNS.any { it.containsMatchIn(description) } ||
                UNUSED_IMPORT_PATTERN.containsMatchIn(description)
            ) {
                return false
            }
        }
        if (severity == HighlightSeverity.WARNING) {
            return true
        }

        // 2. Keyword C accessor syntax errors (`.type`, `S{type: 1}`, etc.).
        if (isKeywordCAccessorAt(contents, offset) && isKeywordSyntaxError(description)) {
            return false
        }

        val stubService = SigoCStubService.getInstance(file.project)

        // 3. Unexported C symbols/types/fields resolved to generated C stubs (or in a C-importing file).
        if (UNEXPORTED_PATTERNS.any { it.containsMatchIn(description) }) {
            if (element != null && resolvesToCStub(element, stubService)) {
                return false
            }
            if (hasCImport) {
                return false
            }
        }

        // 4. Scoped SiGo C call / field / `errno` assignability relaxations.
        if (C_ASSIGNABILITY_PATTERNS.any { it.containsMatchIn(description) }) {
            if (element != null && isInsideCInteropContext(element, stubService, contents, hasCImport)) {
                return false
            }
        }

        // 5. Fallback while async `sigoc ide cstubs` is still loading: suppress
        //    cascading unresolved references on `<cAlias>.*` before the stub arrives.
        if (hasCImport && hasUnresolvedCImport(file)) {
            val line = lineAtOffset(contents, offset)
            val aliases = nativeCImportAliases(contents)
            if ((UNRESOLVED_REF_PATTERNS.any { it.containsMatchIn(description) } ||
                    C_ASSIGNABILITY_PATTERNS.any { it.containsMatchIn(description) }) &&
                (aliases.any { alias -> Regex("""\b${Regex.escape(alias)}\.""").containsMatchIn(line) } ||
                    (UNRESOLVED_REF_PATTERNS.any { it.containsMatchIn(description) } && line.contains('.')))
            ) {
                return false
            }
        }

        return true
    }

    private fun isSigoFile(file: GoFile): Boolean {
        val vFile = file.virtualFile ?: return false
        if (!vFile.isValid) return false
        val svc = SigoProjectService.getInstance(file.project)
        return SigoFileClassifier.classify(vFile, svc.state.sdkRoot, svc.resolveHostGoRoot()) == SdkContext.SIGO
    }

    private fun hasUnresolvedCImport(file: GoFile): Boolean =
        file.imports.any { spec ->
            spec.path.startsWith("c/") && spec.resolve(ResolveState.initial()).isEmpty()
        }

    private fun resolvesToCStub(element: PsiElement, stubService: SigoCStubService): Boolean {
        val refExpr = PsiTreeUtil.getParentOfType(element, GoReferenceExpression::class.java, false)
        if (refExpr != null) {
            if (stubService.isCStubElement(refExpr.resolve())) return true
        }
        val typeRef = PsiTreeUtil.getParentOfType(element, GoTypeReferenceExpression::class.java, false)
        if (typeRef != null) {
            if (stubService.isCStubElement(typeRef.resolve())) return true
        }
        val key = PsiTreeUtil.getParentOfType(element, GoKey::class.java, false)
        if (key != null) {
            val fieldName = key.fieldName
            if (fieldName != null && stubService.isCStubElement(fieldName.resolve())) return true
        }
        return false
    }

    private fun isInsideCInteropContext(
        element: PsiElement,
        stubService: SigoCStubService,
        contents: CharSequence,
        hasCImport: Boolean,
    ): Boolean {
        // Inside arguments or call of a C stub function (e.g. `lwipc.tcp_recv(pcb.raw(), fn)`).
        var call = PsiTreeUtil.getParentOfType(element, GoCallExpr::class.java, false)
        while (call != null) {
            val calleeRef = call.expression as? GoReferenceExpression
            if (calleeRef != null && stubService.isCStubElement(calleeRef.resolve())) {
                return true
            }
            if (hasCImport && calleeRef != null) {
                val aliases = nativeCImportAliases(contents)
                val qText = calleeRef.qualifier?.text
                if (qText != null && qText in aliases) return true
            }
            call = PsiTreeUtil.getParentOfType(call, GoCallExpr::class.java, true)
        }

        // Assignment to a C struct field / C global variable, OR 2-value `errno` assignment from a C call.
        val assign = PsiTreeUtil.getParentOfType(element, GoAssignmentStatement::class.java, false)
        if (assign != null) {
            if (assign.leftHandExprList.expressionList.any { lhs ->
                    val ref = lhs as? GoReferenceExpression
                    ref != null && stubService.isCStubElement(ref.resolve())
                }
            ) {
                return true
            }
            if (assign.expressionList.any { rhs -> containsCStubCall(rhs, stubService) }) {
                return true
            }
        }
        val shortVar = PsiTreeUtil.getParentOfType(element, GoShortVarDeclaration::class.java, false)
        if (shortVar != null && shortVar.expressionList.any { rhs -> containsCStubCall(rhs, stubService) }) {
            return true
        }
        val varSpec = PsiTreeUtil.getParentOfType(element, GoVarSpec::class.java, false)
        if (varSpec != null && varSpec.expressionList.any { rhs -> containsCStubCall(rhs, stubService) }) {
            return true
        }

        // Keyed composite literal of a C stub struct (`pkt.header{field: val}`).
        val lit = PsiTreeUtil.getParentOfType(element, GoCompositeLit::class.java, false)
        if (lit != null) {
            val litTypeRef = lit.typeReferenceExpression
            if (litTypeRef != null && stubService.isCStubElement(litTypeRef.resolve())) {
                return true
            }
        }
        return false
    }

    private fun containsCStubCall(expr: PsiElement, stubService: SigoCStubService): Boolean {
        val call = expr as? GoCallExpr ?: PsiTreeUtil.findChildOfType(expr, GoCallExpr::class.java) ?: return false
        val calleeRef = call.expression as? GoReferenceExpression ?: return false
        return stubService.isCStubElement(calleeRef.resolve())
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
            Regex("""Cannot resolve (?:symbol|file|directory|package) ['"]?[^'"]+['"]?"""),
            Regex("""Unresolved import"""),
        )

        private val UNUSED_IMPORT_PATTERN = Regex("""Unused import""")

        private val UNEXPORTED_PATTERNS = listOf(
            Regex("""Cannot use the unexported """),
            Regex("""Cannot assign a value to the unexported field """),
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

        private val C_ASSIGNABILITY_PATTERNS = listOf(
            Regex("""Assignment count mismatch:"""),
            Regex("""Multiple-value .* in single-value context"""),
            Regex("""Cannot use .* as (?:the )?type"""),
            Regex("""Cannot convert .* to (?:the )?type"""),
            Regex("""Cannot assign .* to"""),
            Regex("""Not enough arguments in call to"""),
            Regex("""Too many arguments in call to"""),
        )

        private val UNRESOLVED_REF_PATTERNS = listOf(
            Regex("""Unresolved reference ['"][A-Za-z0-9_]+['"]"""),
            Regex("""Unresolved type ['"][A-Za-z0-9_]+['"]"""),
        )

        private fun isKeywordSyntaxError(description: String): Boolean =
            KEYWORD_SYNTAX_PATTERNS.any { it.containsMatchIn(description) } ||
                description.contains("expected", ignoreCase = true) ||
                description.contains("Unexpected", ignoreCase = true)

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

            val dotKw = Regex("""\.\s*(${GO_KEYWORDS.joinToString("|")})\b""")
            for (m in dotKw.findAll(line)) {
                if (col in (m.range.first - 1)..(m.range.last + 2)) {
                    return true
                }
            }

            val fieldKw = Regex("""[{,]\s*(${GO_KEYWORDS.joinToString("|")})\s*:""")
            for (m in fieldKw.findAll(line)) {
                if (col in (m.range.first - 1)..(m.range.last + 2)) {
                    return true
                }
            }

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
         * Pure text-based suppression predicate (unit-testable without PSI).
         */
        internal fun shouldSuppress(
            description: String,
            source: CharSequence,
            offset: Int,
            hasCImport: Boolean = hasNativeCImport(source),
        ): Boolean {
            val line = lineAtOffset(source, offset)

            if (isKeywordCAccessorAt(source, offset) && isKeywordSyntaxError(description)) {
                return true
            }

            if (!hasCImport) return false

            if ((line.contains("\"c/") || line.contains("`c/")) &&
                (UNRESOLVED_IMPORT_PATTERNS.any { it.containsMatchIn(description) } ||
                    UNUSED_IMPORT_PATTERN.containsMatchIn(description))
            ) {
                return true
            }

            if (UNEXPORTED_PATTERNS.any { it.containsMatchIn(description) }) {
                return true
            }

            if (C_ASSIGNABILITY_PATTERNS.any { it.containsMatchIn(description) } ||
                UNRESOLVED_REF_PATTERNS.any { it.containsMatchIn(description) }
            ) {
                val aliases = nativeCImportAliases(source)
                if (aliases.any { alias -> Regex("""\b${Regex.escape(alias)}\.""").containsMatchIn(line) }) {
                    return true
                }
                if (UNRESOLVED_REF_PATTERNS.any { it.containsMatchIn(description) } && line.contains('.')) {
                    return true
                }
            }

            return false
        }

        private fun lineAtOffset(text: CharSequence, offset: Int): String =
            text.subSequence(lineStartOf(text, offset), lineEndOf(text, offset)).toString()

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
