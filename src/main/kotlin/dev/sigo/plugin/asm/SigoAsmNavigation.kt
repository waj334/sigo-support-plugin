package dev.sigo.plugin.asm

import com.goide.psi.GoFile
import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoVarDeclaration
import com.goide.psi.GoVarDefinition
import com.goide.psi.GoVarSpec
import com.goide.stubs.index.GoPackagesIndex
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.lang.cacheBuilder.DefaultWordsScanner
import com.intellij.lang.cacheBuilder.WordsScanner
import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.stubs.StubIndex
import com.intellij.psi.tree.TokenSet
import com.intellij.psi.util.PsiTreeUtil
import dev.sigo.plugin.lang.DirectiveComment
import dev.sigo.plugin.lang.DirectivePlacement
import java.nio.file.Path

/**
 * Navigates from usages to declarations across SiGo assembly and Go:
 * - Same-file `.S`/`.s` labels (including `.L*` local labels and `1f`/`2b` numeric branch targets)
 * - Same-file `.equ` / `.set` / `.literal` / `#define` constants
 * - Cross-file `.S`/`.s` assembly labels
 * - Go functions and variables called from assembly (e.g. `bl runtime.currentCPUSlot` ->
 *   `//go:export currentCPUSlot runtime.currentCPUSlot` or `package runtime` + `func currentCPUSlot`)
 * - `{{alias}}` and `$N` placeholders inside `asm.Inline(...)` -> their constraint argument
 * - `//sigo:extern` / `//sigo:export` / `//sigo:interrupt` / `//sigo:linkname` directive symbols in Go ->
 *   their assembly label or Go declaration
 */
class SigoAsmGotoDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(
        sourceElement: PsiElement?,
        offset: Int,
        editor: Editor?,
    ): Array<PsiElement>? {
        if (sourceElement == null) return null
        val file = sourceElement.containingFile ?: return null
        val project = file.project

        if (file is SigoAsmFile) {
            val refEl = sourceElement.parent as? SigoAsmRefElement
            val poly = refEl?.reference as? com.intellij.psi.PsiPolyVariantReference
            if (poly != null) {
                // Non-navigatable built-in compiler defines (SIGO_SMP, __thumb2__, ...) are filtered out
                // here so GotoDeclarationOrUsageHandler2 falls through to PsiReference -> Show Usages.
                val resolved = poly.multiResolve(false)
                    .mapNotNull { it.element }
                    .filterNot { it is SigoAsmBuiltinDefineElement }
                return resolved.takeIf { it.isNotEmpty() }?.toTypedArray()
            }
            return resolveInAsmFile(sourceElement, file, project, includeBuiltins = false)
        }
        if (file is GoFile) {
            if (sourceElement is PsiComment) {
                return resolveInGoDirectiveComment(sourceElement, offset, file, project)
            }
            return resolveGoExternDeclaration(sourceElement, file, project)
        }
        return null
    }

    private fun resolveInAsmFile(
        element: PsiElement,
        file: SigoAsmFile,
        project: Project,
        includeBuiltins: Boolean = false,
    ): Array<PsiElement>? {
        val type = element.node?.elementType ?: return null

        // 1. Inline assembly {{alias}} or $N placeholder -> constraint argument in enclosing asm.Inline(...)
        if (type == SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER) {
            return resolveInlinePlaceholder(element, file, project)
        }

        // 2. Local numeric branch target: 1f / 2b -> nearest forward/backward 1: / 2: label in this file
        if (type == SigoAsmTokenTypes.NUMBER) {
            val match = NUMERIC_BRANCH_REGEX.matchEntire(element.text) ?: return null
            val labelText = "${match.groupValues[1]}:"
            val forward = match.groupValues[2].equals("f", ignoreCase = true)
            val target = findNumericLabel(file, labelText, element.textOffset, forward) ?: return null
            return arrayOf(target)
        }

        // 3. Symbol reference (label, constant, preprocessor macro, cross-file asm label, or Go function/var)
        //    Do not navigate from a constant/macro's own declaration site (`.equ NAME, ...` / `#define NAME ...`)
        //    so Ctrl+Click on the declaration opens Show Usages instead.
        if (type != SigoAsmTokenTypes.IDENTIFIER) return null
        if (element.parent is SigoAsmConstDefElement) return null
        val symbol = element.text.trim()
        if (symbol.isEmpty()) return null

        val targets = resolveSymbol(symbol, currentAsmFile = file, project = project, includeBuiltins = includeBuiltins)
        return targets.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    private fun resolveInlinePlaceholder(
        element: PsiElement,
        file: SigoAsmFile,
        project: Project,
    ): Array<PsiElement>? {
        val host = InjectedLanguageManager.getInstance(project).getInjectionHost(file)
            as? com.goide.psi.GoStringLiteral ?: return null
        val call = SigoInlineAsmUtil.findEnclosingInlineAsmCall(host) ?: return null
        val text = element.text
        if (text.startsWith("{{") && text.endsWith("}}")) {
            val alias = text.substring(2, text.length - 2).trim()
            val matches = SigoInlineAsmUtil.extractConstraints(call).declared
                .filter { it.alias == alias }
                .map { it.element }
            return matches.takeIf { it.isNotEmpty() }?.toTypedArray()
        }
        if (text.startsWith("$")) {
            val idx = text.substring(1).toIntOrNull() ?: return null
            val arg = call.argumentList.expressionList.getOrNull(1 + idx) ?: return null
            return arrayOf(arg)
        }
        return null
    }

    private fun resolveInGoDirectiveComment(
        comment: PsiComment,
        offset: Int,
        goFile: GoFile,
        project: Project,
    ): Array<PsiElement>? {
        val directive = DirectiveComment.parse(comment) ?: return null
        if (directive.name !in NAVIGABLE_DIRECTIVES || directive.args.isEmpty()) return null
        val localOffset = offset - comment.textRange.startOffset
        val argHit = findDirectiveArgAt(comment.text, directive, localOffset) ?: return null
        val (argIndex, symbol) = argHit
        val selfTarget = DirectivePlacement.target(comment)

        // First argument of a 2-arg directive (`//sigo:extern localName asmSym` or
        // `//go:export localName linkName`) names a declaration in the same Go file.
        if (argIndex == 0 && directive.args.size >= 2) {
            val localGoDecl = findLocalGoDecl(goFile, symbol)
            if (localGoDecl != null) return arrayOf(localGoDecl)
        }

        val targets = resolveSymbol(symbol, currentAsmFile = null, project = project)
            .filter { it !== selfTarget }
        return targets.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    /**
     * When Ctrl+Clicking the name of a bodyless Go `func` or `var` bound by
     * `//sigo:extern <local> <asmSym>`, navigate to `<asmSym>` in assembly.
     */
    private fun resolveGoExternDeclaration(
        element: PsiElement,
        goFile: GoFile,
        project: Project,
    ): Array<PsiElement>? {
        val parent = element.parent
        val (decl, localName) = when {
            parent is GoFunctionDeclaration && parent.block == null && parent.identifier == element ->
                parent to (parent.name ?: return null)
            parent is GoVarDefinition && parent.parent?.parent is GoVarDeclaration && parent.identifier == element ->
                parent to parent.name
            else -> return null
        }

        val asmSymbols = LinkedHashSet<String>()
        for (dir in DirectivePlacement.directivesOf(decl)) {
            if (dir.name == "extern") {
                when (dir.args.size) {
                    1 -> asmSymbols += dir.args[0]
                    else -> if (dir.args.size >= 2 && dir.args[0] == localName) asmSymbols += dir.args[1]
                }
            }
        }
        // Also support grouped file-scope `//sigo:extern localName asmSym` above a block of declarations.
        if (asmSymbols.isEmpty()) {
            for (comment in PsiTreeUtil.findChildrenOfType(goFile, PsiComment::class.java)) {
                val dir = DirectiveComment.parse(comment) ?: continue
                if (dir.name == "extern" && dir.args.size >= 2 && dir.args[0] == localName) {
                    asmSymbols += dir.args[1]
                }
            }
        }
        if (asmSymbols.isEmpty()) return null

        val targets = LinkedHashSet<PsiElement>()
        for (sym in asmSymbols) {
            findAssemblyDefinitions(project, sym, exclude = null).forEach { targets += it }
        }
        return deduplicateTargets(targets.toList(), project).takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    private fun resolveSymbol(
        symbol: String,
        currentAsmFile: SigoAsmFile?,
        project: Project,
        includeBuiltins: Boolean = false,
    ): List<PsiElement> {
        val results = LinkedHashSet<PsiElement>()

        // (a) Same-file label / .equ / .set / .literal / #define
        if (currentAsmFile != null) {
            val localDefs = findDefinitionsInAsmFile(currentAsmFile, symbol)
            if (localDefs.isNotEmpty()) {
                results.addAll(localDefs)
                // File-local `.L*` labels or constants don't need cross-file search.
                if (symbol.startsWith(".L")) return results.toList()
            }
        }

        // (b) Cross-file assembly labels / #define in project + SDK
        findAssemblyDefinitions(project, symbol, exclude = currentAsmFile).forEach { results += it }

        // (c) Go functions & variables exported/linked under `symbol`
        findGoDefinitions(project, symbol).forEach { results += it }

        // (d) Go `//sigo:define NAME [VALUE]` and active `target.yaml` `linkerDefines:`
        if (SigoAsmDefines.isValidMacroName(symbol)) {
            SigoAsmDefines.findGoDefineDirectives(project, symbol).forEach { results += it }
            SigoAsmDefines.findTargetYamlDefineElement(project, symbol)?.let { results += it }
        }

        // (e) Compiler/toolchain built-in defines (`SIGO_SMP`, `__thumb2__`, `__ARM_FP`, ...)
        if (results.isEmpty() && includeBuiltins && currentAsmFile != null && SigoAsmDefines.isValidMacroName(symbol)) {
            SigoAsmDefines.builtinByName(symbol)?.let { builtin ->
                results += SigoAsmBuiltinDefineElement(currentAsmFile, builtin)
            }
        }

        return deduplicateTargets(results.toList(), project)
    }

    private fun findNumericLabel(file: SigoAsmFile, labelText: String, fromOffset: Int, forward: Boolean): PsiElement? {
        val labels = collectTokens(file, SigoAsmTokenTypes.LABEL_DEF).filter { it.text == labelText }
        val match = if (forward) {
            labels.firstOrNull { it.textOffset > fromOffset }
        } else {
            labels.lastOrNull { it.textOffset < fromOffset }
        } ?: return null
        return match.parent as? SigoAsmLabelElement ?: match
    }

    private fun findDefinitionsInAsmFile(file: SigoAsmFile, symbol: String): List<PsiElement> {
        val found = mutableListOf<PsiElement>()
        val labelText = "$symbol:"
        val allLeaves = mutableListOf<PsiElement>()
        collectLeaves(file, allLeaves)

        for (i in allLeaves.indices) {
            val leaf = allLeaves[i]
            val type = leaf.node?.elementType ?: continue
            if (type == SigoAsmTokenTypes.LABEL_DEF && leaf.text == labelText) {
                found += (leaf.parent as? SigoAsmLabelElement ?: leaf)
                continue
            }
            // `.equ NAME, ...`, `.set NAME, ...`, `.literal NAME, ...`
            if (type == SigoAsmTokenTypes.DIRECTIVE && leaf.text.lowercase() in VALUE_DEF_DIRECTIVES) {
                val next = nextNonWhitespace(allLeaves, i + 1)
                if (next != null && next.node?.elementType == SigoAsmTokenTypes.IDENTIFIER && next.text == symbol) {
                    found += (next.parent as? SigoAsmConstDefElement ?: next)
                }
                continue
            }
            // `#define NAME ...`
            if (type == SigoAsmTokenTypes.PREPROCESSOR && leaf.text.trimStart('#', ' ', '\t') == "define") {
                val next = nextNonWhitespace(allLeaves, i + 1)
                if (next != null && next.node?.elementType == SigoAsmTokenTypes.IDENTIFIER && next.text == symbol) {
                    found += (next.parent as? SigoAsmConstDefElement ?: next)
                }
            }
        }
        return found
    }

    private fun findAssemblyDefinitions(
        project: Project,
        symbol: String,
        exclude: SigoAsmFile?,
    ): List<PsiElement> {
        val searchWord = wordForIndex(symbol) ?: return emptyList()
        val found = mutableListOf<PsiElement>()
        val seenFiles = HashSet<PsiFile>()
        if (exclude != null) seenFiles += exclude

        val labelMarker = "$symbol:"
        val helper = PsiSearchHelper.getInstance(project)
        fun searchScope(scope: GlobalSearchScope) {
            helper.processAllFilesWithWord(searchWord, scope, { psiFile ->
                ProgressManager.checkCanceled()
                if (psiFile is SigoAsmFile && seenFiles.add(psiFile)) {
                    val text = psiFile.viewProvider.contents
                    if (text.contains(labelMarker) ||
                        (text.contains(symbol) && (text.contains(".equ") || text.contains(".set") || text.contains("#define")))
                    ) {
                        found.addAll(findDefinitionsInAsmFile(psiFile, symbol))
                    }
                }
                true
            }, true)
        }

        val projectScope = GlobalSearchScope.projectScope(project)
        searchScope(projectScope)
        if (found.isEmpty()) {
            searchScope(GlobalSearchScope.allScope(project))
        }

        // Light test fixtures may not have flushed word indexes for freshly created virtual files;
        // NEVER scan every .S/.s file in real workspaces (e.g. thirdparty/llvm-project).
        if (found.isEmpty() && ApplicationManager.getApplication().isUnitTestMode) {
            val psiManager = PsiManager.getInstance(project)
            for (ext in listOf("S", "s")) {
                for (vf in FilenameIndex.getAllFilesByExt(project, ext, projectScope)) {
                    ProgressManager.checkCanceled()
                    val psiFile = psiManager.findFile(vf) as? SigoAsmFile ?: continue
                    if (seenFiles.add(psiFile) && psiFile.viewProvider.contents.contains(symbol)) {
                        found.addAll(findDefinitionsInAsmFile(psiFile, symbol))
                    }
                }
            }
        }
        return found
    }

    private fun findGoDefinitions(project: Project, symbol: String): List<PsiElement> {
        val searchWord = wordForIndex(symbol) ?: return emptyList()
        val projectMatches = findGoDefinitionsInScope(project, symbol, searchWord, GlobalSearchScope.projectScope(project))
        if (projectMatches.isNotEmpty()) return projectMatches
        return findGoDefinitionsInScope(project, symbol, searchWord, GlobalSearchScope.allScope(project))
    }

    private fun findGoDefinitionsInScope(
        project: Project,
        symbol: String,
        searchWord: String,
        scope: GlobalSearchScope,
    ): List<PsiElement> {
        val helper = PsiSearchHelper.getInstance(project)
        val dotIndex = symbol.lastIndexOf('.')
        val wantPkg = if (dotIndex > 0) symbol.substring(0, dotIndex) else null
        val wantShortName = if (dotIndex > 0) symbol.substring(dotIndex + 1) else symbol

        val directiveMatches = mutableListOf<PsiElement>()
        val directMatches = mutableListOf<PsiElement>()
        val checkedDirect = HashSet<GoFile>()
        val checkedDirectives = HashSet<GoFile>()

        // 1. Direct Go package-level func/var matching `<pkg>.<name>` via GoPackagesIndex (stub-backed, O(1) lookup).
        if (wantPkg != null) {
            val pkgShort = wantPkg.substringAfterLast('/')
            for (psiFile in StubIndex.getElements(GoPackagesIndex.KEY, pkgShort, project, scope, GoFile::class.java)) {
                ProgressManager.checkCanceled()
                if (checkedDirect.add(psiFile) && packageMatches(psiFile, wantPkg)) {
                    for (fn in psiFile.functions) {
                        if (fn.name == wantShortName && fn.block != null) {
                            directMatches += fn
                        }
                    }
                    for (v in psiFile.vars) {
                        if (v.name == wantShortName) {
                            directMatches += v
                        }
                    }
                }
            }
        }

        // 2. Explicit `//go:export`, `//sigo:export`, `//go:linkname`, `//sigo:linkname`, `//sigo:interrupt`.
        //    Pre-filter raw text before touching PSI comments so unrelated stdlib files aren't parsed.
        helper.processAllFilesWithWordInComments(searchWord, scope) { psiFile ->
            ProgressManager.checkCanceled()
            if (psiFile is GoFile && checkedDirectives.add(psiFile)) {
                val text = psiFile.viewProvider.contents
                if (text.contains(symbol) &&
                    (text.contains(":export") || text.contains(":linkname") || text.contains(":interrupt"))
                ) {
                    for (comment in PsiTreeUtil.findChildrenOfType(psiFile, PsiComment::class.java)) {
                        val dir = DirectiveComment.parse(comment) ?: continue
                        if (dir.name !in EXPORT_DIRECTIVES) continue
                        val attached = DirectivePlacement.target(comment)
                        val targetDecl = when {
                            attached != null -> unwrapGoDecl(attached)
                            dir.args.size >= 2 -> findLocalGoDecl(psiFile, dir.args[0])
                            else -> null
                        } ?: continue
                        if (directiveExportsSymbol(dir, targetDecl, psiFile, symbol)) {
                            directiveMatches += targetDecl
                        }
                    }
                }
            }
            true
        }

        // Prefer explicit export directives first, then direct package.symbol matches.
        return (directiveMatches + directMatches).distinct()
    }

    private fun directiveExportsSymbol(
        dir: DirectiveComment,
        targetDecl: PsiElement,
        goFile: GoFile,
        symbol: String,
    ): Boolean {
        val declName = declarationName(targetDecl)
        return when (dir.name) {
            "export" -> when (dir.args.size) {
                0 -> declName != null && (declName == symbol || "${goFile.packageName}.$declName" == symbol)
                1 -> dir.args[0] == symbol
                else -> dir.args[1] == symbol || dir.args[0] == symbol
            }
            "linkname" -> dir.args.any { it == symbol }
            "interrupt" -> dir.args.firstOrNull() == symbol
            else -> false
        }
    }

    private fun unwrapGoDecl(decl: PsiElement): PsiElement = when (decl) {
        is GoVarDeclaration -> decl.varSpecList.firstOrNull()?.varDefinitionList?.firstOrNull() ?: decl
        is GoVarSpec -> decl.varDefinitionList.firstOrNull() ?: decl
        else -> decl
    }

    private fun findLocalGoDecl(goFile: GoFile, name: String): PsiElement? {
        goFile.functions.firstOrNull { it.name == name }?.let { return it }
        goFile.vars.firstOrNull { it.name == name }?.let { return it }
        return null
    }

    private fun declarationName(decl: PsiElement): String? = when (decl) {
        is GoFunctionDeclaration -> decl.name
        is GoVarDefinition -> decl.name
        is GoVarSpec -> decl.varDefinitionList.firstOrNull()?.name
        is GoVarDeclaration -> decl.varSpecList.firstOrNull()?.varDefinitionList?.firstOrNull()?.name
        else -> null
    }

    private fun packageMatches(goFile: GoFile, wantPkg: String): Boolean {
        val pkgName = goFile.packageName ?: return false
        if (pkgName == wantPkg) return true
        // Support import-path-prefixed symbols like `net/backend/lwip.foo` or `runtime/arm.bar`
        val dirPath = goFile.virtualFile?.parent?.path?.replace('\\', '/') ?: return false
        return dirPath.endsWith("/$wantPkg") || wantPkg.substringAfterLast('/') == pkgName
    }

    /**
     * When the exact same file exists both in the project workspace and via symlink
     * inside SiGo's staged `sdkRoot`, keep only the project copy.
     */
    private fun deduplicateTargets(targets: List<PsiElement>, project: Project): List<PsiElement> {
        if (targets.size <= 1) return targets
        val projectScope = GlobalSearchScope.projectScope(project)
        val sorted = targets.sortedWith(
            compareByDescending<PsiElement> { el ->
                val vf = el.containingFile?.virtualFile
                vf != null && projectScope.contains(vf)
            }.thenByDescending { el ->
                val nio = el.containingFile?.virtualFile?.let { runCatching { it.toNioPath().toAbsolutePath().normalize() }.getOrNull() }
                val real = nio?.let { runCatching { it.toRealPath() }.getOrNull() }
                nio != null && nio == real
            }
        )
        val seenRealLocations = HashSet<Pair<Path, Int>>()
        val out = mutableListOf<PsiElement>()
        for (el in sorted) {
            val vf = el.containingFile?.virtualFile
            val realPath = vf?.let { runCatching { it.toNioPath().toRealPath() }.getOrNull() }
            if (realPath != null) {
                if (!seenRealLocations.add(realPath to el.textOffset)) continue
            }
            out += el
        }
        return out
    }

    private fun findDirectiveArgAt(text: String, directive: DirectiveComment, localOffset: Int): Pair<Int, String>? {
        var searchFrom = directive.nameEnd
        for ((index, arg) in directive.args.withIndex()) {
            val idx = text.indexOf(arg, searchFrom)
            if (idx < 0) continue
            if (localOffset in idx..(idx + arg.length)) {
                return index to arg
            }
            searchFrom = idx + arg.length
        }
        return null
    }

    private fun wordForIndex(symbol: String): String? = Companion.wordForIndex(symbol)

    private fun collectTokens(file: PsiFile, tokenType: com.intellij.psi.tree.IElementType): List<PsiElement> {
        val out = mutableListOf<PsiElement>()
        val leaves = mutableListOf<PsiElement>()
        collectLeaves(file, leaves)
        for (leaf in leaves) {
            if (leaf.node?.elementType == tokenType) out += leaf
        }
        return out
    }

    private fun nextNonWhitespace(leaves: List<PsiElement>, from: Int): PsiElement? {
        var idx = from
        while (idx < leaves.size) {
            val leaf = leaves[idx]
            val type = leaf.node?.elementType
            if (type != SigoAsmTokenTypes.WHITE_SPACE) return leaf
            if (leaf.text.contains('\n')) return null
            idx++
        }
        return null
    }

    companion object {
        private val NUMERIC_BRANCH_REGEX = Regex("""^([0-9]+)([fFbB])$""")
        private val WORD_SEGMENT_REGEX = Regex("""[A-Za-z_][A-Za-z0-9_]*""")
        internal val VALUE_DEF_DIRECTIVES = setOf(".equ", ".set", ".literal")
        internal val EXPORT_DIRECTIVES = setOf("export", "linkname", "interrupt")
        private val NAVIGABLE_DIRECTIVES = setOf("extern", "export", "linkname", "interrupt")
        private val SHARED = SigoAsmGotoDeclarationHandler()

        internal fun isNumericBranch(text: String): Boolean = NUMERIC_BRANCH_REGEX.matches(text)

        internal fun resolveAsmLeaf(
            leaf: PsiElement,
            file: SigoAsmFile,
            includeBuiltins: Boolean = true,
        ): List<PsiElement> =
            SHARED.resolveInAsmFile(leaf, file, file.project, includeBuiltins)?.toList().orEmpty()

        internal fun wordForIndex(symbol: String): String? =
            WORD_SEGMENT_REGEX.findAll(symbol)
                .map { it.value }
                .maxByOrNull { it.length }
                ?.takeIf { it.isNotEmpty() }

        internal fun collectLeaves(element: PsiElement, out: MutableList<PsiElement>) {
            var child = element.firstChild
            if (child == null) {
                out += element
                return
            }
            while (child != null) {
                collectLeaves(child, out)
                child = child.nextSibling
            }
        }
    }
}

/** Enables word indexing for `.S`/`.s` files so cross-file symbol lookup is instant. */
class SigoAsmFindUsagesProvider : FindUsagesProvider {
    override fun getWordsScanner(): WordsScanner = DefaultWordsScanner(
        SigoAsmLexer(),
        TokenSet.create(SigoAsmTokenTypes.IDENTIFIER, SigoAsmTokenTypes.LABEL_DEF),
        SigoAsmTokenTypes.COMMENTS,
        SigoAsmTokenTypes.STRINGS,
    )

    override fun canFindUsagesFor(psiElement: PsiElement): Boolean =
        psiElement is SigoAsmLabelElement ||
            psiElement is SigoAsmConstDefElement ||
            psiElement is SigoAsmBuiltinDefineElement ||
            (psiElement is SigoAsmRefElement && SigoAsmDefines.builtinByName(psiElement.text) != null) ||
            psiElement.node?.elementType == SigoAsmTokenTypes.LABEL_DEF ||
            psiElement.node?.elementType == SigoAsmTokenTypes.IDENTIFIER

    override fun getHelpId(psiElement: PsiElement): String? = null
    override fun getType(element: PsiElement): String = when {
        element is SigoAsmBuiltinDefineElement -> "macro"
        element is SigoAsmRefElement && SigoAsmDefines.builtinByName(element.text) != null -> "macro"
        element is SigoAsmLabelElement || element.node?.elementType == SigoAsmTokenTypes.LABEL_DEF -> "label"
        element is SigoAsmConstDefElement -> if (isPreprocessorDefine(element)) "macro" else "constant"
        else -> "symbol"
    }

    override fun getDescriptiveName(element: PsiElement): String = when (element) {
        is SigoAsmBuiltinDefineElement -> element.builtin.name
        else -> element.text.removeSuffix(":")
    }

    override fun getNodeText(element: PsiElement, useFullName: Boolean): String = getDescriptiveName(element)
}
