package dev.sigo.plugin.asm

import com.goide.psi.GoCallExpr
import com.goide.psi.GoFile
import com.intellij.lang.LanguageDocumentation
import com.intellij.lang.documentation.AbstractDocumentationProvider
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import dev.sigo.plugin.project.SigoProjectService

/**
 * Provides hover documentation, Quick Documentation (`Ctrl+Q`), and
 * `Ctrl+Hover` quick-navigate tooltips for SiGo assembly files and `asm.Inline`
 * templates:
 * - Resolved Go functions/variables are left to GoLand's native Go documentation
 *   provider (which IntelliJ invokes automatically for the resolved Go target).
 * - Assembly labels (`PendSvHandler:`, `.Lrestore_incoming:`, `1:`) show their
 *   label signature, attributes (`.global`, `.thumb_func`, `.type`), and any
 *   preceding comment block.
 * - Assembly constants (`.equ`, `.set`, `.literal`, `#define`) show their
 *   definition line and any preceding comment block.
 * - `asm.Inline` `{{alias}}` and `$N` placeholders show their constraint
 *   expression (`asm.Out(asm.Alias("dst"), &mask)`).
 * - Common GNU/LLVM assembler directives show concise reference docs.
 */
class SigoAsmDocumentationProvider : AbstractDocumentationProvider() {
    override fun getCustomDocumentationElement(
        editor: Editor,
        file: PsiFile,
        contextElement: PsiElement?,
        targetOffset: Int,
    ): PsiElement? {
        if (file !is SigoAsmFile || contextElement == null) return null
        val type = contextElement.node?.elementType ?: return null
        return when {
            type == SigoAsmTokenTypes.LABEL_DEF ->
                contextElement.parent as? SigoAsmLabelElement ?: contextElement
            contextElement.parent is SigoAsmConstDefElement ->
                contextElement.parent
            type == SigoAsmTokenTypes.DIRECTIVE && contextElement.text.lowercase() in DIRECTIVE_DOCS ->
                contextElement
            type == SigoAsmTokenTypes.PREPROCESSOR && normalizePreprocKey(contextElement.text) in PREPROCESSOR_DOCS ->
                contextElement
            contextElement.parent is SigoAsmRefElement -> {
                // Resolve via the cached SigoAsmElementReference so hover/Quick Doc gets the actual
                // GoFunctionDeclaration / GoVarDefinition / SigoAsmBuiltinDefineElement /
                // SigoAsmLabelElement / SigoAsmConstDefElement instead of stopping on PsiPolyVariantReference.element.
                // Keep SigoAsmRefElement for `//sigo:define` and `target.yaml` targets so SigoAsmDocumentationProvider
                // formats them directly rather than delegating to generic Go/YAML providers.
                val refEl = contextElement.parent as SigoAsmRefElement
                val resolved = resolveRef(refEl)
                when {
                    resolved == null ->
                        if (SigoAsmDefines.builtinByName(refEl.text) != null) refEl else null
                    resolved is PsiComment && SigoAsmDefines.extractGoDefine(resolved) != null -> refEl
                    SigoAsmDefines.extractTargetYamlDefine(resolved) != null -> refEl
                    else -> resolved
                }
            }
            else -> null
        }
    }

    override fun generateHoverDoc(element: PsiElement, originalElement: PsiElement?): String? =
        generateDoc(element, originalElement)

    override fun getQuickNavigateInfo(element: PsiElement?, originalElement: PsiElement?): String? {
        if (element == null) return null

        // If a caller passed the SigoAsmRefElement itself, resolve and delegate (or format built-in define).
        if (element is SigoAsmRefElement) {
            val resolved = resolveRef(element)
            if (resolved == null) {
                val builtin = SigoAsmDefines.builtinByName(element.text) ?: return null
                return formatBuiltinQuickNavigateInfo(element.project, builtin)
            }
            val orig = originalElement ?: element
            formatDefineQuickNavigateInfo(resolved)?.let { return it }
            for (provider in LanguageDocumentation.INSTANCE.allForLanguage(resolved.language)) {
                if (provider === this) continue
                provider.getQuickNavigateInfo(resolved, orig)?.let { return it }
            }
            return getQuickNavigateInfo(resolved, orig)
        }

        // Compiler/toolchain built-in define, Go `//sigo:define`, or `target.yaml` `linkerDefines`
        formatDefineQuickNavigateInfo(element)?.let { return it }

        // Inline asm `{{alias}}` / `$N` placeholder resolved to a Go constraint argument
        inlinePlaceholderSummary(element, originalElement)?.let { return it.first }

        val asmFile = element.containingFile as? SigoAsmFile ?: return null
        val leaf = unwrapLeaf(element)
        val type = leaf.node?.elementType ?: return null
        val loc = fileLineLabel(asmFile, leaf.textOffset)

        return when {
            type == SigoAsmTokenTypes.LABEL_DEF -> {
                val name = leaf.text.removeSuffix(":")
                "label $name ($loc)"
            }
            type == SigoAsmTokenTypes.IDENTIFIER && isAsmConstantDefinition(leaf) -> {
                val defLine = lineAtOffset(asmFile.text, leaf.textOffset).trim()
                "$defLine ($loc)"
            }
            else -> null
        }
    }

    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): String? {
        if (element == null) return null

        // If a caller passed the SigoAsmRefElement itself, resolve and delegate (or format built-in define).
        if (element is SigoAsmRefElement) {
            val resolved = resolveRef(element)
            if (resolved == null) {
                val builtin = SigoAsmDefines.builtinByName(element.text) ?: return null
                return formatBuiltinDoc(element.project, builtin)
            }
            val orig = originalElement ?: element
            formatDefineDoc(resolved)?.let { return it }
            for (provider in LanguageDocumentation.INSTANCE.allForLanguage(resolved.language)) {
                if (provider === this) continue
                provider.generateDoc(resolved, orig)?.let { return it }
            }
            return generateDoc(resolved, orig)
        }

        // 0. Compiler/toolchain built-in define, Go `//sigo:define`, or `target.yaml` `linkerDefines`
        formatDefineDoc(element)?.let { return it }

        // 1. Inline asm placeholder (`{{alias}}` or `$N`)
        inlinePlaceholderSummary(element, originalElement)?.let { (_, html) -> return html }

        val asmFile = element.containingFile as? SigoAsmFile ?: return null
        val leaf = unwrapLeaf(element)
        val type = leaf.node?.elementType ?: return null

        // 2. Assembly directive (`.global`, `.equ`, `.thumb_func`, `.cfi_startproc`, ...) or preprocessor directive (`#ifdef`, `#define`, ...)
        if (type == SigoAsmTokenTypes.DIRECTIVE) {
            val key = leaf.text.lowercase()
            val doc = DIRECTIVE_DOCS[key] ?: return null
            return formatDirectiveDoc(leaf.text, doc)
        }
        if (type == SigoAsmTokenTypes.PREPROCESSOR) {
            val key = normalizePreprocKey(leaf.text)
            val doc = PREPROCESSOR_DOCS[key] ?: return null
            return formatDirectiveDoc(leaf.text.trim(), doc)
        }

        // 3. Assembly label definition (`PendSvHandler:`, `.Lrestore:`, `1:`)
        if (type == SigoAsmTokenTypes.LABEL_DEF) {
            return formatLabelDoc(asmFile, leaf)
        }

        // 4. Assembly `.equ` / `.set` / `.literal` / `#define` constant
        if (type == SigoAsmTokenTypes.IDENTIFIER && isAsmConstantDefinition(leaf)) {
            return formatConstantDoc(asmFile, leaf)
        }

        return null
    }

    private fun resolveRef(refElement: SigoAsmRefElement): PsiElement? {
        val poly = refElement.reference as? com.intellij.psi.PsiPolyVariantReference
        if (poly != null) {
            return poly.multiResolve(false).firstNotNullOfOrNull { it.element }
        }
        val asmFile = refElement.containingFile as? SigoAsmFile ?: return null
        val leaf = refElement.firstChild ?: return null
        return SigoAsmGotoDeclarationHandler.resolveAsmLeaf(leaf, asmFile, includeBuiltins = true).firstOrNull()
    }

    private fun formatBuiltinQuickNavigateInfo(project: com.intellij.openapi.project.Project, builtin: BuiltinDefine): String {
        val svc = SigoProjectService.getInstance(project)
        val activeDefines = SigoAsmDefines.activeTargetDefines(project)
        val activeVal = activeDefines[builtin.name]
        val cpu = svc.activeCpu
        val hasTarget = activeDefines.isNotEmpty() || svc.appliedTags.isNotEmpty()
        return when {
            activeVal != null ->
                "#define ${builtin.name} $activeVal${cpu?.let { " (active for $it)" } ?: " (active)"}"
            hasTarget ->
                "${builtin.name} — not defined${cpu?.let { " for $it" } ?: ""} (${builtin.source})"
            else ->
                "${builtin.name} (${builtin.source})"
        }
    }

    private fun formatBuiltinDoc(project: com.intellij.openapi.project.Project, builtin: BuiltinDefine): String {
        val esc = StringUtil::escapeXmlEntities
        val svc = SigoProjectService.getInstance(project)
        val activeDefines = SigoAsmDefines.activeTargetDefines(project)
        val activeVal = activeDefines[builtin.name]
        val cpu = svc.activeCpu
        val hasTarget = activeDefines.isNotEmpty() || svc.appliedTags.isNotEmpty()
        return buildString {
            append(DocumentationMarkup.DEFINITION_START)
            if (activeVal != null) {
                append("#define ").append(esc(builtin.name)).append(" ").append(esc(activeVal))
            } else {
                append(esc(builtin.name)).append(" (undefined)")
            }
            append(DocumentationMarkup.DEFINITION_END)
            append(DocumentationMarkup.CONTENT_START)
            append(esc(builtin.description))
            append(DocumentationMarkup.CONTENT_END)
            append(DocumentationMarkup.SECTIONS_START)
            when {
                activeVal != null -> section(
                    "Status",
                    "Active${cpu?.let { " for $it" } ?: ""} (= $activeVal)",
                )
                hasTarget -> section(
                    "Status",
                    "Inactive — not defined${cpu?.let { " for $it" } ?: ""}",
                )
            }
            section("Source", builtin.source)
            append(DocumentationMarkup.SECTIONS_END)
        }
    }

    private fun formatDefineQuickNavigateInfo(element: PsiElement): String? {
        if (element is SigoAsmBuiltinDefineElement) {
            return formatBuiltinQuickNavigateInfo(element.project, element.builtin)
        }
        if (element is PsiComment) {
            val (name, value) = SigoAsmDefines.extractGoDefine(element) ?: return null
            val loc = element.containingFile?.let { fileLineLabel(it, element.textOffset) }.orEmpty()
            val defText = if (value.isNotEmpty()) "#define $name $value" else "#define $name"
            return if (loc.isNotEmpty()) "$defText ($loc)" else defText
        }
        SigoAsmDefines.extractTargetYamlDefine(element)?.let { (name, value) ->
            val loc = element.containingFile?.let { fileLineLabel(it, element.textOffset) }.orEmpty()
            val defText = if (value.isNotEmpty()) "#define $name $value" else "#define $name"
            return if (loc.isNotEmpty()) "$defText ($loc)" else defText
        }
        return null
    }

    private fun formatDefineDoc(element: PsiElement): String? {
        val esc = StringUtil::escapeXmlEntities
        if (element is SigoAsmBuiltinDefineElement) {
            return formatBuiltinDoc(element.project, element.builtin)
        }
        if (element is PsiComment) {
            val (name, value) = SigoAsmDefines.extractGoDefine(element) ?: return null
            val goFile = element.containingFile ?: return null
            val lineNum = lineNumber(goFile, element.textOffset)
            val comment = leadingCommentBlock(goFile.text, lineNum)
            val builtin = SigoAsmDefines.builtinByName(name)
            return buildString {
                append(DocumentationMarkup.DEFINITION_START)
                append("#define ").append(esc(name))
                if (value.isNotEmpty()) append(" ").append(esc(value))
                append(DocumentationMarkup.DEFINITION_END)
                append(DocumentationMarkup.CONTENT_START)
                if (comment.isNotEmpty()) {
                    append(formatCommentHtml(comment))
                } else if (builtin != null) {
                    append(esc(builtin.description))
                } else {
                    append("Preprocessor and linker define declared via <code>//sigo:define</code>.")
                }
                append(DocumentationMarkup.CONTENT_END)
                append(DocumentationMarkup.SECTIONS_START)
                section("Source", "//sigo:define")
                section("File", "${goFile.name}:$lineNum")
                append(DocumentationMarkup.SECTIONS_END)
            }
        }
        SigoAsmDefines.extractTargetYamlDefine(element)?.let { (name, value) ->
            val yamlFile = element.containingFile ?: return null
            val lineNum = lineNumber(yamlFile, element.textOffset)
            val builtin = SigoAsmDefines.builtinByName(name)
            return buildString {
                append(DocumentationMarkup.DEFINITION_START)
                append("#define ").append(esc(name))
                if (value.isNotEmpty()) append(" ").append(esc(value))
                append(DocumentationMarkup.DEFINITION_END)
                append(DocumentationMarkup.CONTENT_START)
                if (builtin != null) {
                    append(esc(builtin.description))
                } else {
                    append("Preprocessor and linker define configured in <code>target.yaml</code> <code>linkerDefines</code>.")
                }
                append(DocumentationMarkup.CONTENT_END)
                append(DocumentationMarkup.SECTIONS_START)
                section("Source", "target.yaml linkerDefines")
                section("File", "${yamlFile.name}:$lineNum")
                append(DocumentationMarkup.SECTIONS_END)
            }
        }
        return null
    }

    private fun normalizePreprocKey(tokenText: String): String =
        "#${tokenText.trimStart('#', ' ', '\t').lowercase()}"

    private fun formatLabelDoc(file: SigoAsmFile, labelLeaf: PsiElement): String {
        val text = file.text
        val lineNum = lineNumber(file, labelLeaf.textOffset)
        val attrs = precedingLabelAttributes(text, lineNum, labelLeaf.text.removeSuffix(":"))
        val comment = leadingCommentBlock(text, lineNum - attrs.size).ifEmpty {
            followingCommentBlock(text, lineNum)
        }
        val esc = StringUtil::escapeXmlEntities
        return buildString {
            append(DocumentationMarkup.DEFINITION_START)
            for (attr in attrs) {
                append(esc(attr)).append("<br/>")
            }
            append(esc(labelLeaf.text))
            append(DocumentationMarkup.DEFINITION_END)
            if (comment.isNotEmpty()) {
                append(DocumentationMarkup.CONTENT_START)
                append(formatCommentHtml(comment))
                append(DocumentationMarkup.CONTENT_END)
            }
            append(DocumentationMarkup.SECTIONS_START)
            section("File", "${file.name}:$lineNum")
            append(DocumentationMarkup.SECTIONS_END)
        }
    }

    private fun formatConstantDoc(file: SigoAsmFile, identLeaf: PsiElement): String {
        val text = file.text
        val lineNum = lineNumber(file, identLeaf.textOffset)
        val defLine = lineAtOffset(text, identLeaf.textOffset).trim()
        val comment = leadingCommentBlockForConstantGroup(text, lineNum)
        val esc = StringUtil::escapeXmlEntities
        return buildString {
            append(DocumentationMarkup.DEFINITION_START)
            append(esc(defLine))
            append(DocumentationMarkup.DEFINITION_END)
            if (comment.isNotEmpty()) {
                append(DocumentationMarkup.CONTENT_START)
                append(formatCommentHtml(comment))
                append(DocumentationMarkup.CONTENT_END)
            }
            append(DocumentationMarkup.SECTIONS_START)
            section("File", "${file.name}:$lineNum")
            append(DocumentationMarkup.SECTIONS_END)
        }
    }

    private fun formatDirectiveDoc(name: String, doc: DirectiveDoc): String {
        val esc = StringUtil::escapeXmlEntities
        return buildString {
            append(DocumentationMarkup.DEFINITION_START)
            append(esc(name))
            if (doc.syntax.isNotEmpty()) append(" ").append(esc(doc.syntax))
            append(DocumentationMarkup.DEFINITION_END)
            append(DocumentationMarkup.CONTENT_START)
            append(esc(doc.description))
            append(DocumentationMarkup.CONTENT_END)
        }
    }

    private fun inlinePlaceholderSummary(
        target: PsiElement,
        original: PsiElement?,
    ): Pair<String, String>? {
        val placeholderLeaf = original?.let(::unwrapLeaf)
            ?.takeIf { it.node?.elementType == SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER }
            ?: return null
        if (target.containingFile !is GoFile) return null
        val injectedFile = placeholderLeaf.containingFile as? SigoAsmFile ?: return null
        val hostLit = InjectedLanguageManager.getInstance(target.project).getInjectionHost(injectedFile)
            as? com.goide.psi.GoStringLiteral ?: return null
        val inlineCall = SigoInlineAsmUtil.findEnclosingInlineAsmCall(hostLit) ?: return null

        // Walk up from target (e.g. `"dst"` inside `asm.Alias("dst")` inside `asm.Out(...)`) to the direct argument of asm.Inline.
        val constraintExpr = directArgumentOf(inlineCall, target) ?: target
        val summary = "${placeholderLeaf.text}  →  ${constraintExpr.text}"
        val esc = StringUtil::escapeXmlEntities
        val goFile = target.containingFile
        val lineNum = lineNumber(goFile, constraintExpr.textOffset)
        val html = buildString {
            append(DocumentationMarkup.DEFINITION_START)
            append(esc(placeholderLeaf.text)).append(" &rarr; ").append(esc(constraintExpr.text))
            append(DocumentationMarkup.DEFINITION_END)
            append(DocumentationMarkup.CONTENT_START)
            append("Inline assembly operand bound by ")
            append("<code>").append(esc(constraintExpr.text)).append("</code>.")
            append(DocumentationMarkup.CONTENT_END)
            append(DocumentationMarkup.SECTIONS_START)
            section("File", "${goFile.name}:$lineNum")
            append(DocumentationMarkup.SECTIONS_END)
        }
        return summary to html
    }

    private fun directArgumentOf(call: GoCallExpr, descendant: PsiElement): PsiElement? {
        val args = call.argumentList.expressionList
        for (arg in args) {
            if (PsiTreeUtil.isAncestor(arg, descendant, false)) return arg
        }
        return null
    }

    private fun unwrapLeaf(element: PsiElement): PsiElement = when (element) {
        is SigoAsmRefElement -> element.firstChild ?: element
        is SigoAsmLabelElement -> element.firstChild ?: element
        is SigoAsmConstDefElement -> element.firstChild ?: element
        else -> element
    }

    private fun fileLineLabel(file: PsiFile, offset: Int): String =
        "${file.name}:${lineNumber(file, offset)}"

    private fun lineNumber(file: PsiFile, offset: Int): Int {
        val doc = PsiDocumentManager.getInstance(file.project).getDocument(file)
        if (doc != null && offset in 0..doc.textLength) {
            return doc.getLineNumber(offset) + 1
        }
        val text = file.text
        val clamped = offset.coerceIn(0, text.length)
        var line = 1
        for (i in 0 until clamped) {
            if (text[i] == '\n') line++
        }
        return line
    }

    private fun lineAtOffset(text: String, offset: Int): String {
        val clamped = offset.coerceIn(0, text.length)
        val start = text.lastIndexOf('\n', (clamped - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val end = text.indexOf('\n', clamped).let { if (it < 0) text.length else it }
        return text.substring(start, end)
    }

    /** Collects `.global`, `.weak`, `.type`, `.thumb_func`, `.align` lines immediately above a label. */
    private fun precedingLabelAttributes(text: String, labelLine1Based: Int, labelName: String): List<String> {
        val lines = text.lines()
        val out = mutableListOf<String>()
        var idx = labelLine1Based - 2
        while (idx >= 0) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty()) break
            val isAttr = trimmed.startsWith(".thumb_func") ||
                (trimmed.startsWith(".global ") && labelName in trimmed) ||
                (trimmed.startsWith(".globl ") && labelName in trimmed) ||
                (trimmed.startsWith(".weak ") && labelName in trimmed) ||
                (trimmed.startsWith(".type ") && labelName in trimmed)
            if (!isAttr) break
            out += trimmed
            idx--
        }
        return out.asReversed()
    }

    /** Walks up over contiguous `.equ`/`.set`/`#define` lines to find the group's doc comment block. */
    private fun leadingCommentBlockForConstantGroup(text: String, line1Based: Int): String {
        val direct = leadingCommentBlock(text, line1Based)
        if (direct.isNotEmpty()) return direct
        val lines = text.lines()
        var idx = line1Based - 2
        while (idx >= 0) {
            val trimmed = lines[idx].trim()
            val isConstLine = trimmed.startsWith(".equ ") || trimmed.startsWith(".set ") ||
                trimmed.startsWith(".literal ") || trimmed.startsWith("#define ")
            if (!isConstLine) break
            idx--
        }
        return leadingCommentBlock(text, idx + 2)
    }

    private fun leadingCommentBlock(text: String, beforeLine1Based: Int): String {
        val lines = text.lines()
        var idx = beforeLine1Based - 2
        if (idx < 0) return ""
        val collected = mutableListOf<String>()
        while (idx >= 0) {
            val trimmed = lines[idx].trim()
            val stripped = when {
                trimmed.startsWith("//") -> trimmed.removePrefix("//")
                trimmed.startsWith("#") && !trimmed.startsWith("#if") && !trimmed.startsWith("#else") &&
                    !trimmed.startsWith("#endif") && !trimmed.startsWith("#define") && !trimmed.startsWith("#include") ->
                    trimmed.removePrefix("#")
                trimmed.startsWith(";") -> trimmed.removePrefix(";")
                trimmed.startsWith("@") && !trimmed.startsWith("@function") && !trimmed.startsWith("@object") ->
                    trimmed.removePrefix("@")
                else -> null
            } ?: break
            val cleaned = stripped.trim()
            // Skip pure divider lines like //----------
            if (cleaned.isNotEmpty() && cleaned.all { it == '-' || it == '=' || it == '*' }) {
                idx--
                continue
            }
            collected += stripped.removePrefix(" ")
            idx--
        }
        return collected.asReversed().joinToString("\n").trim()
    }

    /** Captures a doc comment block placed immediately below a label (e.g. `.Lrun_scheduler:\n // ...`). */
    private fun followingCommentBlock(text: String, afterLine1Based: Int): String {
        val lines = text.lines()
        var idx = afterLine1Based
        val collected = mutableListOf<String>()
        while (idx < lines.size) {
            val trimmed = lines[idx].trim()
            val stripped = when {
                trimmed.startsWith("//") -> trimmed.removePrefix("//")
                trimmed.startsWith("#") && !trimmed.startsWith("#if") && !trimmed.startsWith("#else") &&
                    !trimmed.startsWith("#endif") && !trimmed.startsWith("#define") && !trimmed.startsWith("#include") ->
                    trimmed.removePrefix("#")
                trimmed.startsWith(";") -> trimmed.removePrefix(";")
                trimmed.startsWith("@") && !trimmed.startsWith("@function") && !trimmed.startsWith("@object") ->
                    trimmed.removePrefix("@")
                else -> null
            } ?: break
            val cleaned = stripped.trim()
            if (cleaned.isNotEmpty() && cleaned.all { it == '-' || it == '=' || it == '*' }) {
                idx++
                continue
            }
            collected += stripped.removePrefix(" ")
            idx++
        }
        return collected.joinToString("\n").trim()
    }

    private fun formatCommentHtml(comment: String): String {
        val esc = StringUtil::escapeXmlEntities
        val hasIndentedCode = comment.lines().any { it.startsWith("  ") || it.startsWith("\t") }
        return if (hasIndentedCode) {
            "<pre>${esc(comment)}</pre>"
        } else {
            comment.split(Regex("""\n\s*\n""")).joinToString("<br/><br/>") { para ->
                esc(para.replace('\n', ' ').trim())
            }
        }
    }

    private fun StringBuilder.section(title: String, value: String) {
        append(DocumentationMarkup.SECTION_HEADER_START).append(StringUtil.escapeXmlEntities(title)).append(":")
        append(DocumentationMarkup.SECTION_SEPARATOR).append(StringUtil.escapeXmlEntities(value))
        append(DocumentationMarkup.SECTION_END)
    }

    private data class DirectiveDoc(val syntax: String, val description: String)

    companion object {
        private val DIRECTIVE_DOCS = mapOf(
            ".syntax" to DirectiveDoc("unified | divided", "Selects ARM assembly syntax (unified supports both ARM and Thumb instructions uniformly)."),
            ".thumb" to DirectiveDoc("", "Assembles subsequent instructions in 16/32-bit Thumb mode."),
            ".thumb_func" to DirectiveDoc("[symbol]", "Marks the next symbol as a Thumb entry point so the linker sets bit 0 of its address for interworking/exception vectors."),
            ".arm" to DirectiveDoc("", "Assembles subsequent instructions in 32-bit ARM mode."),
            ".text" to DirectiveDoc("", "Switches assembly output to the executable code (.text) section."),
            ".data" to DirectiveDoc("", "Switches assembly output to the initialized read-write data (.data) section."),
            ".bss" to DirectiveDoc("", "Switches assembly output to the zero-initialized data (.bss) section."),
            ".rodata" to DirectiveDoc("", "Switches assembly output to the read-only data (.rodata) section."),
            ".section" to DirectiveDoc("name[, \"flags\"[, @type]]", "Switches assembly output to the named ELF section."),
            ".global" to DirectiveDoc("symbol", "Exports symbol to the linker so other object files and Go packages can reference it."),
            ".globl" to DirectiveDoc("symbol", "Exports symbol to the linker so other object files and Go packages can reference it."),
            ".extern" to DirectiveDoc("symbol", "Declares an external symbol defined in another object file or Go package."),
            ".weak" to DirectiveDoc("symbol", "Gives symbol weak linkage so another strong definition can override it at link time."),
            ".local" to DirectiveDoc("symbol", "Marks symbol as local to the current translation unit."),
            ".type" to DirectiveDoc("symbol, %function | %object", "Sets the ELF symbol type metadata for symbol."),
            ".size" to DirectiveDoc("symbol, expression", "Sets the ELF size metadata for symbol."),
            ".equ" to DirectiveDoc("symbol, expression", "Defines an assembly-time symbolic constant equal to expression."),
            ".set" to DirectiveDoc("symbol, expression", "Assigns expression to symbol (may be reassigned later in the file)."),
            ".literal" to DirectiveDoc("label, value...", "Defines an Xtensa literal-pool entry referenced by l32r."),
            ".literal_position" to DirectiveDoc("", "Places the Xtensa literal pool at the current location."),
            ".align" to DirectiveDoc("n[, fill]", "Aligns the location counter (power-of-two on ARM/RISC-V/Xtensa)."),
            ".balign" to DirectiveDoc("bytes[, fill]", "Aligns the location counter to a multiple of bytes."),
            ".p2align" to DirectiveDoc("power[, fill]", "Aligns the location counter to a 2^power byte boundary."),
            ".word" to DirectiveDoc("expr...", "Emits 32-bit word values."),
            ".long" to DirectiveDoc("expr...", "Emits 32-bit values."),
            ".short" to DirectiveDoc("expr...", "Emits 16-bit halfword values."),
            ".hword" to DirectiveDoc("expr...", "Emits 16-bit halfword values."),
            ".byte" to DirectiveDoc("expr...", "Emits 8-bit byte values."),
            ".ascii" to DirectiveDoc("\"string\"", "Emits string bytes without a trailing NUL terminator."),
            ".asciz" to DirectiveDoc("\"string\"", "Emits NUL-terminated string bytes."),
            ".string" to DirectiveDoc("\"string\"", "Emits NUL-terminated string bytes."),
            ".space" to DirectiveDoc("size[, fill]", "Reserves size bytes initialized to fill (default 0)."),
            ".zero" to DirectiveDoc("size", "Emits size zero bytes."),
            ".option" to DirectiveDoc("opt", "Configures RISC-V assembler options (e.g. push, pop, norvc, rvc, norelax)."),
            ".cfi_sections" to DirectiveDoc(".debug_frame | .eh_frame", "Selects which DWARF call-frame information sections to emit."),
            ".cfi_startproc" to DirectiveDoc("", "Starts DWARF Call Frame Information (CFI) unwind metadata for a function."),
            ".cfi_endproc" to DirectiveDoc("", "Ends DWARF Call Frame Information (CFI) unwind metadata for a function."),
            ".cfi_def_cfa_offset" to DirectiveDoc("offset", "Updates the CFA (Canonical Frame Address) offset from the current CFA register for debugger unwinding."),
            ".cfi_offset" to DirectiveDoc("reg, offset", "Records that reg's previous value is saved at CFA + offset."),
            ".cfi_restore" to DirectiveDoc("reg", "Records that reg has been restored to its caller value."),
            ".cfi_register" to DirectiveDoc("reg1, reg2", "Records that reg1's previous value is currently held in reg2."),
            ".macro" to DirectiveDoc("name [args...]", "Starts a GAS assembler macro definition."),
            ".endm" to DirectiveDoc("", "Ends a GAS assembler macro definition."),
        )

        private val PREPROCESSOR_DOCS = mapOf(
            "#define" to DirectiveDoc("NAME [value]", "Defines a preprocessor macro or constant for conditional assembly and token substitution."),
            "#undef" to DirectiveDoc("NAME", "Undefines a previously defined preprocessor macro."),
            "#ifdef" to DirectiveDoc("NAME", "Assembles the following block only if macro NAME is defined."),
            "#ifndef" to DirectiveDoc("NAME", "Assembles the following block only if macro NAME is not defined."),
            "#if" to DirectiveDoc("expr", "Assembles the following block if constant expression expr evaluates to non-zero (supports defined(NAME), &&, ||, !, comparisons)."),
            "#elif" to DirectiveDoc("expr", "Alternative conditional branch evaluated when preceding #if/#ifdef/#elif branches were false."),
            "#else" to DirectiveDoc("", "Fallback conditional branch assembled when all preceding #if/#ifdef/#elif branches were false."),
            "#endif" to DirectiveDoc("", "Terminates a #if, #ifdef, or #ifndef conditional block."),
            "#include" to DirectiveDoc("\"file\" | <file>", "Includes another assembly or header file before assembling."),
        )
    }
}
