package dev.sigo.plugin.asm

import com.goide.psi.GoFile
import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoVarDeclaration
import com.goide.psi.GoVarDefinition
import com.goide.psi.GoVarSpec
import com.intellij.find.findUsages.FindUsagesHandler
import com.intellij.find.findUsages.FindUsagesHandlerFactory
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.UseScopeEnlarger
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import dev.sigo.plugin.lang.DirectiveComment
import dev.sigo.plugin.lang.DirectivePlacement
import java.nio.file.Path

/**
 * Enlarges the use scope of top-level Go functions/variables (which may be
 * unexported in Go yet called from assembly via `bl runtime.currentCPUSlot` or
 * `bl runtime.schedule`) to include SiGo assembly files (`.S` and GNU `.s`),
 * without enlarging Go-to-Go reference searches.
 *
 * Also enlarges non-local assembly labels so Find Usages spans across `.S`/`.s`
 * and Go `//sigo:extern` declarations.
 */
class SigoAsmUseScopeEnlarger : UseScopeEnlarger() {
    override fun getAdditionalUseScope(element: PsiElement): SearchScope? {
        val project = element.project
        if (isTopLevelGoDecl(element) ||
            element is SigoAsmBuiltinDefineElement ||
            (element is SigoAsmRefElement && SigoAsmDefines.builtinByName(element.text) != null) ||
            (element is PsiComment && SigoAsmDefines.extractGoDefine(element) != null) ||
            SigoAsmDefines.extractTargetYamlDefine(element) != null
        ) {
            return GlobalSearchScope.getScopeRestrictedByFileTypes(
                GlobalSearchScope.allScope(project),
                SigoAsmFileType,
            )
        }
        val asmLabel = when {
            element is SigoAsmLabelElement -> element.name
            element.containingFile is SigoAsmFile && element.node?.elementType == SigoAsmTokenTypes.LABEL_DEF ->
                element.text.removeSuffix(":")
            else -> null
        }
        if (asmLabel != null && !asmLabel.startsWith(".L") && !asmLabel.all { it.isDigit() }) {
            return GlobalSearchScope.allScope(project)
        }
        return null
    }
}

/**
 * Reports usages inside SiGo assembly files (`.S` and GNU `.s`) when running
 * Find Usages / Show Usages on:
 * - Go functions and variables (e.g. `func currentCPUSlot()` -> `bl runtime.currentCPUSlot`)
 * - Assembly labels (same-file `.L*`, numeric `1:` -> `1f`/`1b`, and cross-file global labels)
 * - Assembly `.equ` / `.set` / `.literal` / `#define` constants
 */
class SigoAsmReferencesSearcher : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
    override fun processQuery(
        queryParameters: ReferencesSearch.SearchParameters,
        consumer: Processor<in PsiReference>,
    ) {
        val target = queryParameters.elementToSearch
        val scope = queryParameters.effectiveSearchScope
        val project = queryParameters.project

        // 1. Go function or package-level variable -> usages in `.S` / `.s` files
        if (isTopLevelGoDecl(target)) {
            val symbols = assemblySymbolsForGoDecl(target)
            if (symbols.isEmpty()) return
            val seen = HashSet<Pair<Path?, Int>>()
            for (symbol in symbols) {
                if (!findAsmSymbolUsages(project, symbol, target, scope, seen, consumer)) return
            }
            return
        }

        // 1b. Compiler/toolchain built-in define (`SIGO_SMP`, `__thumb2__`, ...) -> usages in `.S` / `.s` files
        if (target is SigoAsmBuiltinDefineElement) {
            val seen = HashSet<Pair<Path?, Int>>()
            findAsmSymbolUsages(project, target.builtin.name, target, scope, seen, consumer)
            return
        }
        if (target is SigoAsmRefElement && SigoAsmDefines.builtinByName(target.text) != null) {
            val seen = HashSet<Pair<Path?, Int>>()
            findAsmSymbolUsages(project, target.text, target, scope, seen, consumer)
            return
        }

        // 1c. Go `//sigo:define NAME [VALUE]` or `target.yaml` `linkerDefines:` -> usages in `.S` / `.s` files
        if (target is PsiComment) {
            val goDef = SigoAsmDefines.extractGoDefine(target)
            if (goDef != null) {
                val seen = HashSet<Pair<Path?, Int>>()
                findAsmSymbolUsages(project, goDef.first, target, scope, seen, consumer)
                return
            }
        }
        SigoAsmDefines.extractTargetYamlDefine(target)?.let { (macroName, _) ->
            val seen = HashSet<Pair<Path?, Int>>()
            findAsmSymbolUsages(project, macroName, target, scope, seen, consumer)
            return
        }

        val asmFile = target.containingFile as? SigoAsmFile ?: return
        val leaf = when (target) {
            is SigoAsmLabelElement -> target.firstChild ?: return
            is SigoAsmConstDefElement -> target.firstChild ?: return
            else -> target
        }
        val type = leaf.node?.elementType ?: return

        // 2. Assembly label definition (`PendSvHandler:`, `.Lrestore:`, `1:`, `runtime.exec:`)
        if (type == SigoAsmTokenTypes.LABEL_DEF) {
            val labelName = leaf.text.removeSuffix(":")
            if (labelName.isEmpty()) return
            when {
                labelName.all { it.isDigit() } ->
                    findNumericLabelUsages(asmFile, labelName, target, leaf.textOffset, consumer)
                labelName.startsWith(".L") ->
                    findAsmUsagesInFile(asmFile, labelName, target, excludeOffset = leaf.textOffset, seen = null, consumer = consumer)
                else -> {
                    val seen = HashSet<Pair<Path?, Int>>()
                    if (!findAsmSymbolUsages(project, labelName, target, scope, seen, consumer)) return
                    findGoDirectiveUsagesOfAsmLabel(project, labelName, target, scope, consumer)
                }
            }
            return
        }

        // 3. Assembly `.equ` / `.set` / `.literal` / `#define` constant definition
        if (type == SigoAsmTokenTypes.IDENTIFIER && (target is SigoAsmConstDefElement || isAsmConstantDefinition(leaf))) {
            findAsmUsagesInFile(asmFile, leaf.text, target, excludeOffset = leaf.textOffset, seen = null, consumer = consumer)
        }
    }

    private fun findAsmSymbolUsages(
        project: Project,
        symbol: String,
        target: PsiElement,
        scope: SearchScope,
        seen: MutableSet<Pair<Path?, Int>>,
        consumer: Processor<in PsiReference>,
    ): Boolean {
        when (scope) {
            is LocalSearchScope -> {
                val visited = HashSet<PsiFile>()
                for (el in scope.scope) {
                    ProgressManager.checkCanceled()
                    val file = el.containingFile as? SigoAsmFile ?: continue
                    if (visited.add(file)) {
                        if (!findAsmUsagesInFile(file, symbol, target, excludeOffset = -1, seen = seen, consumer = consumer)) {
                            return false
                        }
                    }
                }
                return true
            }
            is GlobalSearchScope -> {
                val searchWord = SigoAsmGotoDeclarationHandler.wordForIndex(symbol) ?: return true
                val helper = PsiSearchHelper.getInstance(project)
                val visited = HashSet<PsiFile>()
                var stopped = false
                var foundAny = false

                helper.processAllFilesWithWord(searchWord, scope, { psiFile ->
                    ProgressManager.checkCanceled()
                    if (psiFile is SigoAsmFile && visited.add(psiFile) && psiFile.viewProvider.contents.contains(symbol)) {
                        val before = seen.size
                        val keepGoing = findAsmUsagesInFile(
                            file = psiFile,
                            symbol = symbol,
                            target = target,
                            excludeOffset = -1,
                            seen = seen,
                            consumer = consumer,
                        )
                        if (seen.size > before) foundAny = true
                        if (!keepGoing) {
                            stopped = true
                            return@processAllFilesWithWord false
                        }
                    }
                    true
                }, true)
                if (stopped) return false

                // Light test fixtures may not have flushed word indexes yet; never scan every .S/.s
                // file in real workspaces (which can contain thousands of unrelated LLVM test files).
                if (!foundAny && ApplicationManager.getApplication().isUnitTestMode) {
                    val psiManager = PsiManager.getInstance(project)
                    for (ext in listOf("S", "s")) {
                        for (vf in FilenameIndex.getAllFilesByExt(project, ext, scope)) {
                            ProgressManager.checkCanceled()
                            val psiFile = psiManager.findFile(vf) as? SigoAsmFile ?: continue
                            if (visited.add(psiFile) && psiFile.viewProvider.contents.contains(symbol)) {
                                if (!findAsmUsagesInFile(psiFile, symbol, target, excludeOffset = -1, seen = seen, consumer = consumer)) {
                                    return false
                                }
                            }
                        }
                    }
                }
                return true
            }
            else -> return true
        }
    }

    private fun findAsmUsagesInFile(
        file: SigoAsmFile,
        symbol: String,
        target: PsiElement,
        excludeOffset: Int,
        seen: MutableSet<Pair<Path?, Int>>?,
        consumer: Processor<in PsiReference>,
    ): Boolean {
        val leaves = mutableListOf<PsiElement>()
        SigoAsmGotoDeclarationHandler.collectLeaves(file, leaves)
        val realPath = file.virtualFile?.let { runCatching { it.toNioPath().toRealPath() }.getOrNull() }
        for (i in leaves.indices) {
            ProgressManager.checkCanceled()
            val leaf = leaves[i]
            if (leaf.node?.elementType != SigoAsmTokenTypes.IDENTIFIER) continue
            if (leaf.text != symbol) continue
            if (leaf.textOffset == excludeOffset) continue
            // Skip `.equ NAME, ...` / `#define NAME ...` definition sites when searching for usages of another target.
            if (isConstantDefAt(leaves, i)) continue
            if (seen != null && !seen.add(realPath to leaf.textOffset)) continue
            val host = leaf.parent as? SigoAsmRefElement ?: leaf
            if (!consumer.process(SigoAsmPsiReference(host, target))) return false
        }
        return true
    }

    private fun findNumericLabelUsages(
        file: SigoAsmFile,
        digits: String,
        target: PsiElement,
        targetOffset: Int,
        consumer: Processor<in PsiReference>,
    ) {
        val leaves = mutableListOf<PsiElement>()
        SigoAsmGotoDeclarationHandler.collectLeaves(file, leaves)
        val labelText = "$digits:"
        val prevLabelOffset = leaves
            .filter { it.node?.elementType == SigoAsmTokenTypes.LABEL_DEF && it.text == labelText && it.textOffset < targetOffset }
            .maxOfOrNull { it.textOffset } ?: -1
        val nextLabelOffset = leaves
            .filter { it.node?.elementType == SigoAsmTokenTypes.LABEL_DEF && it.text == labelText && it.textOffset > targetOffset }
            .minOfOrNull { it.textOffset } ?: Int.MAX_VALUE

        for (leaf in leaves) {
            ProgressManager.checkCanceled()
            if (leaf.node?.elementType != SigoAsmTokenTypes.NUMBER) continue
            val text = leaf.text
            val isFwd = text.equals("${digits}f", ignoreCase = true)
            val isBwd = text.equals("${digits}b", ignoreCase = true)
            if (!isFwd && !isBwd) continue
            val off = leaf.textOffset
            val matches = (isFwd && off in (prevLabelOffset + 1) until targetOffset) ||
                (isBwd && off in (targetOffset + 1) until nextLabelOffset)
            if (matches) {
                val host = leaf.parent as? SigoAsmRefElement ?: leaf
                if (!consumer.process(SigoAsmPsiReference(host, target))) return
            }
        }
    }

    private fun findGoDirectiveUsagesOfAsmLabel(
        project: Project,
        labelName: String,
        target: PsiElement,
        scope: SearchScope,
        consumer: Processor<in PsiReference>,
    ) {
        val globalScope = scope as? GlobalSearchScope ?: return
        val searchWord = SigoAsmGotoDeclarationHandler.wordForIndex(labelName) ?: return
        val helper = PsiSearchHelper.getInstance(project)
        val seen = HashSet<Pair<Path?, Int>>()
        helper.processAllFilesWithWordInComments(searchWord, globalScope) { psiFile ->
            ProgressManager.checkCanceled()
            if (psiFile is GoFile) {
                val contents = psiFile.viewProvider.contents
                if (contents.contains(labelName) && (contents.contains(":extern") || contents.contains(":interrupt"))) {
                    val realPath = psiFile.virtualFile?.let { runCatching { it.toNioPath().toRealPath() }.getOrNull() }
                    for (comment in PsiTreeUtil.findChildrenOfType(psiFile, PsiComment::class.java)) {
                        val dir = DirectiveComment.parse(comment) ?: continue
                        if (dir.name != "extern" && dir.name != "interrupt") continue
                        if (labelName !in dir.args) continue
                        val start = comment.text.indexOf(labelName, dir.nameEnd)
                        if (start < 0) continue
                        if (!seen.add(realPath to (comment.textOffset + start))) continue
                        val ref = SigoAsmPsiReference(comment, target, TextRange(start, start + labelName.length))
                        if (!consumer.process(ref)) return@processAllFilesWithWordInComments false
                    }
                }
            }
            true
        }
    }
}

/** Enables Find Usages (`Alt+F7`) directly on assembly labels, `.equ`/`#define` constants, built-in defines, and `//sigo:define` comments. */
class SigoAsmFindUsagesHandlerFactory : FindUsagesHandlerFactory() {
    override fun canFindUsages(element: PsiElement): Boolean {
        if (element is SigoAsmBuiltinDefineElement) return true
        if (element is PsiComment && SigoAsmDefines.extractGoDefine(element) != null) return true
        if (SigoAsmDefines.extractTargetYamlDefine(element) != null) return true
        if (element.containingFile !is SigoAsmFile) return false
        if (element is SigoAsmLabelElement || element is SigoAsmConstDefElement) return true
        if (element is SigoAsmRefElement && SigoAsmDefines.builtinByName(element.text) != null) return true
        val leaf = if (element is SigoAsmRefElement) element.firstChild ?: element else element
        val type = leaf.node?.elementType ?: return false
        return type == SigoAsmTokenTypes.LABEL_DEF ||
            (type == SigoAsmTokenTypes.IDENTIFIER && isAsmConstantDefinition(leaf))
    }

    override fun createFindUsagesHandler(element: PsiElement, forHighlightUsages: Boolean): FindUsagesHandler =
        object : FindUsagesHandler(element) {}
}

private class SigoAsmPsiReference(
    element: PsiElement,
    private val target: PsiElement,
    rangeInElement: TextRange = TextRange(0, element.textLength),
) : PsiReferenceBase<PsiElement>(element, rangeInElement, false) {
    override fun resolve(): PsiElement = target

    override fun isReferenceTo(element: PsiElement): Boolean =
        element == target || element.manager.areElementsEquivalent(target, element)

    override fun handleElementRename(newElementName: String): PsiElement = myElement
}

private fun isTopLevelGoDecl(element: PsiElement): Boolean = when (element) {
    is GoFunctionDeclaration -> element.parent is GoFile
    is GoVarDefinition -> element.parent is GoVarSpec && element.parent.parent is GoVarDeclaration &&
        element.parent.parent.parent is GoFile
    else -> false
}

internal fun assemblySymbolsForGoDecl(decl: PsiElement): Set<String> {
    val goFile = decl.containingFile as? GoFile ?: return emptySet()
    val pkgName = goFile.packageName?.takeIf { it.isNotEmpty() }
    val name = when (decl) {
        is GoFunctionDeclaration -> decl.name
        is GoVarDefinition -> decl.name
        else -> null
    } ?: return emptySet()

    val symbols = LinkedHashSet<String>()
    if (pkgName != null) {
        symbols += "$pkgName.$name"
    }

    // Directives directly above the declaration (or enclosing GoVarSpec / GoVarDeclaration).
    val directTargets = buildList {
        add(decl)
        if (decl is GoVarDefinition) {
            (decl.parent as? GoVarSpec)?.let { spec ->
                add(spec)
                (spec.parent as? GoVarDeclaration)?.let { add(it) }
            }
        }
    }
    for (anchor in directTargets) {
        for (dir in DirectivePlacement.directivesOf(anchor)) {
            collectDirectiveSymbols(dir, name, pkgName, attached = true, out = symbols)
        }
    }

    // File-scoped 2-arg directives (e.g. grouped `//sigo:extern localName asmSym` or `//go:export localName linkName`).
    val text = goFile.viewProvider.contents
    if (text.contains(name) &&
        (text.contains(":export") || text.contains(":extern") || text.contains(":linkname") || text.contains(":interrupt"))
    ) {
        for (comment in PsiTreeUtil.findChildrenOfType(goFile, PsiComment::class.java)) {
            val dir = DirectiveComment.parse(comment) ?: continue
            collectDirectiveSymbols(dir, name, pkgName, attached = false, out = symbols)
        }
    }

    return symbols
}

private fun collectDirectiveSymbols(
    dir: DirectiveComment,
    declName: String,
    pkgName: String?,
    attached: Boolean,
    out: MutableSet<String>,
) {
    when (dir.name) {
        "export" -> when (dir.args.size) {
            0 -> if (attached) {
                out += declName
                if (pkgName != null) out += "$pkgName.$declName"
            }
            1 -> if (attached) out += dir.args[0]
            else -> if (dir.args[0] == declName) out += dir.args[1]
        }
        "extern" -> when (dir.args.size) {
            1 -> if (attached) out += dir.args[0]
            else -> if (dir.args.size >= 2 && dir.args[0] == declName) out += dir.args[1]
        }
        "linkname" -> when (dir.args.size) {
            1 -> if (attached) out += dir.args[0]
            else -> if (dir.args.size >= 2 && dir.args[0] == declName) out += dir.args[1]
        }
        "interrupt" -> if (attached && dir.args.isNotEmpty()) out += dir.args[0]
    }
}

internal fun isAsmConstantDefinition(element: PsiElement): Boolean {
    if (element is SigoAsmConstDefElement || element.parent is SigoAsmConstDefElement) return true
    val file = element.containingFile as? SigoAsmFile ?: return false
    val leaves = mutableListOf<PsiElement>()
    SigoAsmGotoDeclarationHandler.collectLeaves(file, leaves)
    val idx = leaves.indexOfFirst { it === element }
    return idx > 0 && isConstantDefAt(leaves, idx)
}

internal fun isPreprocessorDefine(element: PsiElement): Boolean {
    val leaf = if (element is SigoAsmConstDefElement) element.firstChild ?: element else element
    val file = leaf.containingFile as? SigoAsmFile ?: return false
    val leaves = mutableListOf<PsiElement>()
    SigoAsmGotoDeclarationHandler.collectLeaves(file, leaves)
    val idx = leaves.indexOfFirst { it === leaf }
    if (idx <= 0) return false
    var i = idx - 1
    while (i >= 0) {
        val prev = leaves[i]
        val type = prev.node?.elementType
        if (type == SigoAsmTokenTypes.WHITE_SPACE) {
            if (prev.text.contains('\n')) return false
            i--
            continue
        }
        return type == SigoAsmTokenTypes.PREPROCESSOR && prev.text.trimStart('#', ' ', '\t') == "define"
    }
    return false
}

private fun isConstantDefAt(leaves: List<PsiElement>, idx: Int): Boolean {
    var i = idx - 1
    while (i >= 0) {
        val prev = leaves[i]
        val type = prev.node?.elementType
        if (type == SigoAsmTokenTypes.WHITE_SPACE) {
            if (prev.text.contains('\n')) return false
            i--
            continue
        }
        if (type == SigoAsmTokenTypes.DIRECTIVE && prev.text.lowercase() in SigoAsmGotoDeclarationHandler.VALUE_DEF_DIRECTIVES) {
            return true
        }
        if (type == SigoAsmTokenTypes.PREPROCESSOR && prev.text.trimStart('#', ' ', '\t') == "define") {
            return true
        }
        return false
    }
    return false
}
