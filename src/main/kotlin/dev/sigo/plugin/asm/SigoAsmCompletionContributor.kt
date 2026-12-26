package dev.sigo.plugin.asm

import com.goide.psi.GoFile
import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoStringLiteral
import com.goide.psi.GoVarDefinition
import com.goide.stubs.index.GoPackagesIndex
import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionProvider
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.completion.InsertHandler
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.stubs.StubIndex
import com.intellij.util.ProcessingContext
import dev.sigo.plugin.lang.DirectiveComment
import dev.sigo.plugin.project.SigoProjectService
import java.nio.file.Path

/**
 * Context-aware code completion for [SigoAsmLanguage]:
 * - Dotted Go / assembly package symbols (`bl runtime.<caret>`, `ldr r3, =runtime.<caret>`):
 *   offers explicitly exported (`//go:export`/`//sigo:export`), package-level Go functions and
 *   variables, and cross-file assembly labels (`runtime.exec`, etc.).
 * - Local labels (`.L<caret>`), same-file labels, and `.equ`/`.set`/`.literal`/`#define`
 *   constants (including ARM immediate `#<caret>`).
 * - Architecture-aware instructions and registers (ARM/Thumb, RISC-V, Xtensa), GAS/LLVM
 *   directives (`.thumb_func`, `.cfi_*`, etc.), and C preprocessor directives.
 * - Inside `asm.Inline(...)`: offers declared `{{alias}}` placeholders, instructions, and registers.
 */
class SigoAsmCompletionContributor : CompletionContributor() {
    init {
        extend(
            CompletionType.BASIC,
            PlatformPatterns.psiElement().withLanguage(SigoAsmLanguage),
            Provider(),
        )
    }

    private enum class Arch { ARM, RISCV, XTENSA, ALL }

    private class Provider : CompletionProvider<CompletionParameters>() {
        override fun addCompletions(
            parameters: CompletionParameters,
            context: ProcessingContext,
            result: CompletionResultSet,
        ) {
            val file = parameters.originalFile
            val project = file.project
            val host = InjectedLanguageManager.getInstance(project).getInjectionHost(file)

            val docText = parameters.editor.document.charsSequence
            val offset = parameters.offset.coerceIn(0, docText.length)
            val lineStart = findLineStart(docText, offset)
            val linePrefix = docText.subSequence(lineStart, offset).toString()

            // Skip completion inside line comments.
            if (isInsideLineComment(linePrefix)) return

            // 1. Inline assembly `asm.Inline(...)`
            if (host is GoStringLiteral) {
                val insideBraces = linePrefix.endsWith("{{") ||
                    (linePrefix.lastIndexOf("{{") > linePrefix.lastIndexOf("}}"))
                val call = SigoInlineAsmUtil.findEnclosingInlineAsmCall(host)
                if (call != null) {
                    val constraints = SigoInlineAsmUtil.extractConstraints(call)
                    val aliasPrefix = if (insideBraces) linePrefix.substringAfterLast("{{") else null
                    val aliasResult = if (aliasPrefix != null) result.withPrefixMatcher(aliasPrefix) else result
                    val seen = HashSet<String>()
                    for (c in constraints.declared) {
                        if (!seen.add(c.alias)) continue
                        val insert = if (insideBraces) "${c.alias}}}" else "{{${c.alias}}}"
                        val item = LookupElementBuilder.create(insert)
                            .withPresentableText("{{${c.alias}}}")
                            .withLookupString(c.alias)
                            .withIcon(AllIcons.Nodes.Parameter)
                            .withTypeText(c.direction.label, true)
                            .bold()
                        aliasResult.addElement(PrioritizedLookupElement.withPriority(item, 120.0))
                    }
                    if (insideBraces) return
                }
                val arch = detectArch(file, host.containingFile, project)
                if (isStatementStart(linePrefix)) {
                    addInstructions(result, arch, priority = 75.0)
                }
                addRegisters(result, arch, priority = 50.0)
                return
            }

            val asmFile = file as? SigoAsmFile ?: return

            // 2. Dotted package symbol completion: `bl runtime.<caret>`, `ldr r3, =runtime.cur<caret>`, `.global runtime.<caret>`
            val dottedMatch = DOTTED_SYMBOL_REGEX.find(linePrefix)
            if (dottedMatch != null) {
                val pkgName = dottedMatch.groupValues[1]
                val memberPrefix = dottedMatch.groupValues[2]
                val memberResult = result.withPrefixMatcher(memberPrefix)
                addDottedPackageMembers(project, pkgName, memberResult)
                return
            }

            // 3. C preprocessor directive at start of line: `#if<caret>`, `#de<caret>`
            val preprocMatch = PREPROCESSOR_LINE_REGEX.matchEntire(linePrefix)
            if (preprocMatch != null) {
                val preResult = result.withPrefixMatcher(preprocMatch.groupValues[1])
                for (pp in PREPROCESSOR_DIRECTIVES) {
                    preResult.addElement(
                        PrioritizedLookupElement.withPriority(
                            LookupElementBuilder.create(pp).withTypeText("preprocessor", true),
                            90.0,
                        )
                    )
                }
                return
            }

            // 3b. Preprocessor condition / undef line: `#ifdef <caret>`, `#ifndef <caret>`, `#if defined(<caret>)`, `#elif <caret>`, `#undef <caret>`
            val preprocCondMatch = PREPROC_CONDITION_REGEX.matchEntire(linePrefix)
            if (preprocCondMatch != null) {
                val kw = preprocCondMatch.groupValues[1].lowercase()
                val rest = preprocCondMatch.groupValues[2]
                val identPrefix = TRAILING_IDENT_REGEX.find(rest)?.value.orEmpty()
                val condResult = result.withPrefixMatcher(identPrefix)
                val arch = detectArch(asmFile, asmFile, project)
                addPreprocessorDefines(asmFile, project, arch, kw, rest, condResult)
                return
            }

            // 4. ARM immediate `#<caret>` constant completion mid-line: `ldr r3, [r1, #CPU_<caret>]`
            val immMatch = IMMEDIATE_CONST_REGEX.find(linePrefix)
            if (immMatch != null) {
                val immResult = result.withPrefixMatcher(immMatch.groupValues[1])
                addSameFileConstants(asmFile, immResult, priority = 100.0)
                addProjectDefines(project, immResult, seen = HashSet(), priority = 90.0)
                return
            }

            // 5. Dot-prefixed token: `.L<caret>` (local label) or `.th<caret>` / `.cfi_<caret>` (directive)
            val dotMatch = DOT_TOKEN_REGEX.find(linePrefix)
            if (dotMatch != null) {
                val dotPrefix = dotMatch.groupValues[1]
                val dotResult = result.withPrefixMatcher(dotPrefix)
                val beforeDot = linePrefix.substring(0, dotMatch.range.first)
                if (isStatementStart(beforeDot)) {
                    addDirectives(dotResult, priority = 90.0)
                    addSameFileLabels(asmFile, dotResult, onlyLocal = true, priority = 70.0)
                } else {
                    addSameFileLabels(asmFile, dotResult, onlyLocal = true, priority = 100.0)
                }
                return
            }

            // 6. General position: statement start vs operand position
            val arch = detectArch(asmFile, asmFile, project)
            if (isStatementStart(linePrefix)) {
                addInstructions(result, arch, priority = 80.0)
                addDirectives(result, priority = 60.0)
                for (pp in PREPROCESSOR_DIRECTIVES) {
                    result.addElement(
                        PrioritizedLookupElement.withPriority(
                            LookupElementBuilder.create(pp).withTypeText("preprocessor", true),
                            45.0,
                        )
                    )
                }
            } else {
                addSameFileConstants(asmFile, result, priority = 95.0)
                addProjectDefines(project, result, seen = HashSet(), priority = 88.0)
                addSameFileLabels(asmFile, result, onlyLocal = false, priority = 90.0)
                addPackagePrefixes(asmFile, result, priority = 80.0)
                addSiblingAsmLabels(asmFile, result, priority = 70.0)
                addRegisters(result, arch, priority = 50.0)
            }
        }

        private fun addDottedPackageMembers(
            project: Project,
            pkgName: String,
            result: CompletionResultSet,
        ) {
            val seenNames = HashSet<String>()
            val seenRealFiles = HashSet<Path>()
            val projectScope = GlobalSearchScope.projectScope(project)
            var goFiles = StubIndex.getElements(GoPackagesIndex.KEY, pkgName, project, projectScope, GoFile::class.java)
            if (goFiles.isEmpty()) {
                goFiles = StubIndex.getElements(
                    GoPackagesIndex.KEY,
                    pkgName,
                    project,
                    GlobalSearchScope.allScope(project),
                    GoFile::class.java,
                )
            }

            // Collect all explicitly exported linknames (e.g. `//go:export currentCPUSlot runtime.currentCPUSlot`)
            // and Go declarations from package `pkgName`.
            val exportedTargets = HashMap<String, String>() // linkShortName -> localGoName
            val candidateFiles = mutableListOf<GoFile>()
            for (goFile in goFiles) {
                ProgressManager.checkCanceled()
                if (goFile.name.endsWith("_test.go")) continue
                val realPath = goFile.virtualFile?.let { runCatching { it.toNioPath().toRealPath() }.getOrNull() }
                if (realPath != null && !seenRealFiles.add(realPath)) continue
                candidateFiles += goFile
                scanExportsForPackage(goFile.viewProvider.contents, pkgName, exportedTargets)
            }

            val prefixDot = "$pkgName."
            for (goFile in candidateFiles) {
                ProgressManager.checkCanceled()
                for (fn in goFile.functions) {
                    val fnName = fn.name ?: continue
                    val isExported = exportedTargets.values.any { it == fnName } || fnName in exportedTargets
                    // Skip bodyless extern declarations unless exported
                    if (fn.block == null && !isExported) continue
                    val memberName = exportedTargets.entries.firstOrNull { it.value == fnName }?.key ?: fnName
                    if (!seenNames.add(memberName)) continue
                    val item = buildGoFuncLookup(memberName, fn, pkgName, isExported)
                    result.addElement(PrioritizedLookupElement.withPriority(item, if (isExported) 120.0 else 100.0))
                }
                for (v in goFile.vars) {
                    val varName = v.name ?: continue
                    val isExported = exportedTargets.values.any { it == varName } || varName in exportedTargets
                    val memberName = exportedTargets.entries.firstOrNull { it.value == varName }?.key ?: varName
                    if (!seenNames.add(memberName)) continue
                    val item = buildGoVarLookup(memberName, v, pkgName, isExported)
                    result.addElement(PrioritizedLookupElement.withPriority(item, if (isExported) 115.0 else 95.0))
                }
            }

            // Any exported symbol whose linkname wasn't matched to a Go func/var above
            for (linkShort in exportedTargets.keys) {
                if (seenNames.add(linkShort)) {
                    val item = LookupElementBuilder.create(linkShort)
                        .withIcon(AllIcons.Nodes.Function)
                        .withTypeText("$pkgName export", true)
                        .bold()
                    result.addElement(PrioritizedLookupElement.withPriority(item, 110.0))
                }
            }

            // Cross-file assembly labels starting with `<pkgName>.` (e.g. `runtime.exec`, `runtime.coroswitch_inner`)
            val helper = PsiSearchHelper.getInstance(project)
            val visitedAsm = HashSet<PsiFile>()
            helper.processAllFilesWithWord(pkgName, projectScope, { psiFile ->
                ProgressManager.checkCanceled()
                if (psiFile is SigoAsmFile && visitedAsm.add(psiFile) && psiFile.viewProvider.contents.contains(prefixDot)) {
                    val leaves = mutableListOf<PsiElement>()
                    SigoAsmGotoDeclarationHandler.collectLeaves(psiFile, leaves)
                    for (leaf in leaves) {
                        if (leaf.node?.elementType != SigoAsmTokenTypes.LABEL_DEF) continue
                        val labelName = leaf.text.removeSuffix(":")
                        if (labelName.startsWith(prefixDot)) {
                            val short = labelName.removePrefix(prefixDot)
                            if (short.isNotEmpty() && seenNames.add(short)) {
                                val item = LookupElementBuilder.create(short)
                                    .withIcon(AllIcons.Nodes.Method)
                                    .withTypeText("asm label (${psiFile.name})", true)
                                result.addElement(PrioritizedLookupElement.withPriority(item, 95.0))
                            }
                        }
                    }
                }
                true
            }, true)
        }

        private fun scanExportsForPackage(
            contents: CharSequence,
            pkgName: String,
            out: MutableMap<String, String>,
        ) {
            if (!contents.contains(":export") && !contents.contains(":linkname")) return
            val prefixDot = "$pkgName."
            for (rawLine in contents.lineSequence()) {
                val trimmed = rawLine.trim()
                if (!trimmed.startsWith("//go:") && !trimmed.startsWith("//sigo:")) continue
                val dir = DirectiveComment.parse(trimmed) ?: continue
                if (dir.name != "export" && dir.name != "linkname") continue
                when (dir.args.size) {
                    1 -> {
                        val link = dir.args[0]
                        if (link.startsWith(prefixDot)) {
                            val short = link.removePrefix(prefixDot)
                            out[short] = short
                        }
                    }
                    else -> if (dir.args.size >= 2) {
                        val local = dir.args[0]
                        val link = dir.args[1]
                        if (link.startsWith(prefixDot)) {
                            out[link.removePrefix(prefixDot)] = local
                        }
                    }
                }
            }
        }

        private fun buildGoFuncLookup(
            memberName: String,
            fn: GoFunctionDeclaration,
            pkgName: String,
            isExported: Boolean,
        ): LookupElementBuilder {
            val sig = fn.signature
            val params = sig?.parameters?.text ?: "()"
            val ret = sig?.result?.text.orEmpty()
            var builder = LookupElementBuilder.create(fn, memberName)
                .withIcon(AllIcons.Nodes.Function)
                .withTailText(params, true)
                .withTypeText(ret.ifEmpty { if (isExported) "$pkgName export" else pkgName }, true)
            if (isExported) builder = builder.bold()
            return builder
        }

        private fun buildGoVarLookup(
            memberName: String,
            v: GoVarDefinition,
            pkgName: String,
            isExported: Boolean,
        ): LookupElementBuilder {
            val typeText = v.getGoType(null)?.presentationText ?: if (isExported) "$pkgName export" else pkgName
            var builder = LookupElementBuilder.create(v, memberName)
                .withIcon(AllIcons.Nodes.Variable)
                .withTypeText(typeText, true)
            if (isExported) builder = builder.bold()
            return builder
        }

        private fun addSameFileLabels(
            file: SigoAsmFile,
            result: CompletionResultSet,
            onlyLocal: Boolean,
            priority: Double,
        ) {
            val seen = HashSet<String>()
            val leaves = mutableListOf<PsiElement>()
            SigoAsmGotoDeclarationHandler.collectLeaves(file, leaves)
            for (leaf in leaves) {
                if (leaf.node?.elementType != SigoAsmTokenTypes.LABEL_DEF) continue
                val name = leaf.text.removeSuffix(":")
                if (name.isEmpty() || name[0].isDigit()) continue
                if (onlyLocal && !name.startsWith(".")) continue
                if (!seen.add(name)) continue
                val item = LookupElementBuilder.create(name)
                    .withIcon(AllIcons.Nodes.Method)
                    .withTypeText("label", true)
                result.addElement(PrioritizedLookupElement.withPriority(item, priority))
            }
        }

        private fun addPreprocessorDefines(
            file: SigoAsmFile,
            project: Project,
            arch: Arch,
            keyword: String,
            rest: String,
            result: CompletionResultSet,
        ) {
            val seen = HashSet<String>()
            val svc = SigoProjectService.getInstance(project)
            val activeDefines = SigoAsmDefines.activeTargetDefines(project)
            val hasTarget = activeDefines.isNotEmpty() || svc.appliedTags.isNotEmpty()

            // 1. Same-file `#define` macros
            val text = file.text
            val leaves = mutableListOf<PsiElement>()
            SigoAsmGotoDeclarationHandler.collectLeaves(file, leaves)
            for (leaf in leaves) {
                val constDef = leaf.parent as? SigoAsmConstDefElement ?: continue
                if (!isPreprocessorDefine(constDef)) continue
                val name = leaf.text
                if (name.isEmpty() || !seen.add(name)) continue
                val valueHint = extractConstantValueHint(text, leaf.textOffset)
                val item = LookupElementBuilder.create(constDef, name)
                    .withIcon(AllIcons.Nodes.Constant)
                    .withTypeText(valueHint ?: "#define (${file.name})", true)
                    .bold()
                result.addElement(PrioritizedLookupElement.withPriority(item, 110.0))
            }

            // 2. Project `//sigo:define` and active `target.yaml` `linkerDefines`
            addProjectDefines(project, result, seen, priority = 105.0)

            // 3. Compiler & toolchain built-in defines filtered by architecture
            val archKey = when (arch) {
                Arch.ARM -> "arm"
                Arch.RISCV -> "riscv"
                Arch.XTENSA -> "xtensa"
                Arch.ALL -> null
            }
            for (builtin in SigoAsmDefines.BUILTINS) {
                if (builtin.arch != null && archKey != null && builtin.arch != archKey) continue
                if (!seen.add(builtin.name)) continue
                val activeVal = activeDefines[builtin.name]
                val typeText = when {
                    activeVal != null -> "= $activeVal (active)"
                    hasTarget -> "inactive (${builtin.source})"
                    else -> builtin.source
                }
                var builder = LookupElementBuilder.create(SigoAsmBuiltinDefineElement(file, builtin), builtin.name)
                    .withIcon(AllIcons.Nodes.Constant)
                    .withTypeText(typeText, true)
                if (activeVal != null) builder = builder.bold()
                val priority = if (activeVal != null) 100.0 else 90.0
                result.addElement(PrioritizedLookupElement.withPriority(builder, priority))
            }

            // 4. `defined(...)` operator in `#if` / `#elif` when not already inside `defined(`
            val insideDefined = INSIDE_DEFINED_REGEX.containsMatchIn(rest)
            if ((keyword == "if" || keyword == "elif") && !insideDefined) {
                val definedItem = LookupElementBuilder.create("defined")
                    .withPresentableText("defined(...)")
                    .withTypeText("preprocessor operator", true)
                    .withInsertHandler(DEFINED_INSERT_HANDLER)
                result.addElement(PrioritizedLookupElement.withPriority(definedItem, 85.0))
            }
        }

        private fun addProjectDefines(
            project: Project,
            result: CompletionResultSet,
            seen: MutableSet<String>,
            priority: Double,
        ) {
            val svc = SigoProjectService.getInstance(project)
            for ((name, value) in SigoAsmDefines.activeTargetYamlDefines(svc)) {
                if (!seen.add(name)) continue
                val hint = if (value.isNotEmpty()) "= $value (target.yaml)" else "target.yaml"
                val item = LookupElementBuilder.create(name)
                    .withIcon(AllIcons.Nodes.Constant)
                    .withTypeText(hint, true)
                    .bold()
                result.addElement(PrioritizedLookupElement.withPriority(item, priority))
            }
            for (def in SigoAsmDefines.findAllGoDefines(project)) {
                if (!seen.add(def.name)) continue
                val hint = if (def.value.isNotEmpty()) "= ${def.value} (${def.sourceLabel})" else "//sigo:define (${def.sourceLabel})"
                val builder = if (def.element != null) {
                    LookupElementBuilder.create(def.element, def.name)
                } else {
                    LookupElementBuilder.create(def.name)
                }
                val item = builder
                    .withIcon(AllIcons.Nodes.Constant)
                    .withTypeText(hint, true)
                    .bold()
                result.addElement(PrioritizedLookupElement.withPriority(item, priority))
            }
        }

        private fun addSameFileConstants(
            file: SigoAsmFile,
            result: CompletionResultSet,
            priority: Double,
        ) {
            val seen = HashSet<String>()
            val text = file.text
            val leaves = mutableListOf<PsiElement>()
            SigoAsmGotoDeclarationHandler.collectLeaves(file, leaves)
            for (leaf in leaves) {
                if (leaf.parent !is SigoAsmConstDefElement) continue
                val name = leaf.text
                if (name.isEmpty() || !seen.add(name)) continue
                val valueHint = extractConstantValueHint(text, leaf.textOffset)
                val item = LookupElementBuilder.create(name)
                    .withIcon(AllIcons.Nodes.Constant)
                    .withTypeText(valueHint ?: "constant", true)
                result.addElement(PrioritizedLookupElement.withPriority(item, priority))
            }
        }

        private fun addPackagePrefixes(
            file: SigoAsmFile,
            result: CompletionResultSet,
            priority: Double,
        ) {
            val pkgs = LinkedHashSet<String>()
            pkgs += "runtime"
            // Also pick up any package prefixes already used in this file (e.g. `pkg.sym`).
            for (m in FILE_PKG_PREFIX_REGEX.findAll(file.text)) {
                val p = m.groupValues[1]
                if (!p.startsWith(".")) pkgs += p
            }
            for (pkg in pkgs) {
                val item = LookupElementBuilder.create("$pkg.")
                    .withPresentableText("$pkg.")
                    .withLookupString(pkg)
                    .withIcon(AllIcons.Nodes.Package)
                    .withTypeText("package", true)
                    .withInsertHandler(AUTO_POPUP_AFTER_INSERT)
                result.addElement(PrioritizedLookupElement.withPriority(item, priority))
            }
        }

        private fun addSiblingAsmLabels(
            file: SigoAsmFile,
            result: CompletionResultSet,
            priority: Double,
        ) {
            val dir = file.containingDirectory ?: return
            val seen = HashSet<String>()
            for (sibling in dir.files) {
                if (sibling === file || sibling !is SigoAsmFile) continue
                ProgressManager.checkCanceled()
                val leaves = mutableListOf<PsiElement>()
                SigoAsmGotoDeclarationHandler.collectLeaves(sibling, leaves)
                for (leaf in leaves) {
                    if (leaf.node?.elementType != SigoAsmTokenTypes.LABEL_DEF) continue
                    val name = leaf.text.removeSuffix(":")
                    if (name.isEmpty() || name[0].isDigit() || name.startsWith(".L")) continue
                    if (!seen.add(name)) continue
                    val item = LookupElementBuilder.create(name)
                        .withIcon(AllIcons.Nodes.Method)
                        .withTypeText("asm label (${sibling.name})", true)
                    result.addElement(PrioritizedLookupElement.withPriority(item, priority))
                }
            }
        }

        private fun addDirectives(result: CompletionResultSet, priority: Double) {
            for (dir in COMMON_DIRECTIVES) {
                result.addElement(
                    PrioritizedLookupElement.withPriority(
                        LookupElementBuilder.create(dir).withTypeText("directive", true),
                        priority,
                    )
                )
            }
        }

        private fun addInstructions(result: CompletionResultSet, arch: Arch, priority: Double) {
            val mnemonics = when (arch) {
                Arch.ARM -> ARM_INSTRUCTIONS
                Arch.RISCV -> RISCV_INSTRUCTIONS
                Arch.XTENSA -> XTENSA_INSTRUCTIONS
                Arch.ALL -> ARM_INSTRUCTIONS + RISCV_INSTRUCTIONS + XTENSA_INSTRUCTIONS
            }
            for (mnemonic in mnemonics.distinct()) {
                result.addElement(
                    PrioritizedLookupElement.withPriority(
                        LookupElementBuilder.create(mnemonic).withTypeText("instruction", true),
                        priority,
                    )
                )
            }
        }

        private fun addRegisters(result: CompletionResultSet, arch: Arch, priority: Double) {
            val regs = when (arch) {
                Arch.ARM -> ARM_REGISTERS
                Arch.RISCV -> RISCV_REGISTERS
                Arch.XTENSA -> XTENSA_REGISTERS
                Arch.ALL -> ARM_REGISTERS + RISCV_REGISTERS + XTENSA_REGISTERS
            }
            for (reg in regs.distinct()) {
                result.addElement(
                    PrioritizedLookupElement.withPriority(
                        LookupElementBuilder.create(reg).withTypeText("register", true),
                        priority,
                    )
                )
            }
        }

        private fun detectArch(asmFile: PsiFile, hostFile: PsiFile?, project: Project): Arch {
            val path = (hostFile?.virtualFile?.path ?: asmFile.virtualFile?.path).orEmpty().lowercase()
            when {
                "/arm/" in path || "/cortexm/" in path -> return Arch.ARM
                "/riscv/" in path || "/rv32/" in path -> return Arch.RISCV
                "/xtensa/" in path -> return Arch.XTENSA
            }
            val text = asmFile.text
            when {
                ".thumb" in text || ".syntax unified" in text -> return Arch.ARM
                ".literal_position" in text || "entry sp," in text -> return Arch.XTENSA
                ".option " in text -> return Arch.RISCV
            }
            val goarch = SigoProjectService.getInstance(project).state.appliedGoarch.orEmpty().lowercase()
            return when {
                goarch == "arm" -> Arch.ARM
                goarch.startsWith("riscv") -> Arch.RISCV
                goarch == "xtensa" -> Arch.XTENSA
                else -> Arch.ALL
            }
        }

        private fun findLineStart(text: CharSequence, offset: Int): Int {
            var i = offset - 1
            while (i >= 0 && text[i] != '\n') i--
            return i + 1
        }

        private fun isInsideLineComment(linePrefix: String): Boolean {
            if ("//" in linePrefix || ";" in linePrefix) return true
            val trimmed = linePrefix.trimStart()
            if (trimmed.startsWith("@")) return true
            return false
        }

        private fun isStatementStart(linePrefix: String): Boolean {
            // Strip optional leading label (`label: `) and check if only 0 or 1 identifier token is being typed.
            val afterLabel = linePrefix.substringAfterLast(':')
            val trimmed = afterLabel.trimStart()
            if (trimmed.isEmpty()) return true
            return !trimmed.any { it == ' ' || it == '\t' || it == ',' }
        }

        private fun extractConstantValueHint(text: String, offset: Int): String? {
            val start = text.lastIndexOf('\n', (offset - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
            val end = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
            val line = text.substring(start, end).substringBefore("//").trim()
            val afterComma = line.substringAfter(',', "").trim()
            if (afterComma.isNotEmpty()) return "= $afterComma"
            val parts = line.split(Regex("""\s+"""), limit = 3)
            return if (parts.size == 3 && parts[0].startsWith("#define")) "= ${parts[2]}" else null
        }
    }

    companion object {
        private val DOTTED_SYMBOL_REGEX = Regex("""(?:^|[\s,=+\-*/()\[\]{}])([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z0-9_]*)$""")
        private val DOT_TOKEN_REGEX = Regex("""(?:^|[\s,=+\-*/()\[\]{}])(\.[A-Za-z0-9_]*)$""")
        private val PREPROCESSOR_LINE_REGEX = Regex("""^\s*(#[A-Za-z]*)$""")
        private val PREPROC_CONDITION_REGEX = Regex("""^\s*#\s*(ifdef|ifndef|if|elif|undef)\s+(.*)$""")
        private val TRAILING_IDENT_REGEX = Regex("""[A-Za-z0-9_]*$""")
        private val INSIDE_DEFINED_REGEX = Regex("""\bdefined\s*\(\s*[A-Za-z0-9_]*$""")
        private val IMMEDIATE_CONST_REGEX = Regex("""[\s,\[+\-]#([A-Za-z0-9_]*)$""")
        private val FILE_PKG_PREFIX_REGEX = Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\.[A-Za-z_][A-Za-z0-9_]*""")

        private val AUTO_POPUP_AFTER_INSERT = InsertHandler<LookupElement> { ctx, _ ->
            AutoPopupController.getInstance(ctx.project).scheduleAutoPopup(ctx.editor)
        }

        private val DEFINED_INSERT_HANDLER = InsertHandler<LookupElement> { ctx, _ ->
            val doc = ctx.document
            val tail = ctx.tailOffset
            val hasParen = tail < doc.textLength && doc.charsSequence[tail] == '('
            if (!hasParen) {
                doc.insertString(tail, "()")
            }
            ctx.editor.caretModel.moveToOffset(tail + 1)
            AutoPopupController.getInstance(ctx.project).scheduleAutoPopup(ctx.editor)
        }

        private val PREPROCESSOR_DIRECTIVES = listOf(
            "#ifdef", "#ifndef", "#if", "#else", "#elif", "#endif", "#define", "#undef", "#include",
        )

        private val COMMON_DIRECTIVES = listOf(
            ".syntax unified", ".thumb", ".thumb_func", ".arm",
            ".global", ".globl", ".extern", ".weak", ".local",
            ".type", ".size", ".section", ".text", ".data", ".rodata", ".bss",
            ".align", ".balign", ".p2align", ".equ", ".set",
            ".word", ".long", ".short", ".hword", ".byte", ".quad", ".asciz", ".ascii", ".string",
            ".space", ".zero", ".rept", ".endr", ".macro", ".endm",
            ".option", ".literal", ".literal_position", ".ltorg", ".cpu", ".fpu", ".arch",
            ".cfi_sections", ".cfi_startproc", ".cfi_endproc",
            ".cfi_def_cfa_offset", ".cfi_offset", ".cfi_restore", ".cfi_register",
        )

        private val ARM_INSTRUCTIONS = listOf(
            "mov", "movs", "movw", "movt", "mvn", "ldr", "ldrb", "ldrh", "ldrd", "ldmia", "ldmdb",
            "str", "strb", "strh", "strd", "stmia", "stmdb", "push", "pop",
            "add", "adds", "adc", "sub", "subs", "sbc", "rsb", "mul", "and", "ands", "orr", "eor", "bic",
            "lsl", "lsr", "asr", "ror", "cmp", "cmn", "tst", "teq",
            "b", "bl", "bx", "blx", "beq", "bne", "blt", "ble", "bgt", "bge", "blo", "bhs", "bhi", "bls",
            "cbz", "cbnz", "it", "ite", "itt", "mrs", "msr", "cpsid", "cpsie",
            "dsb", "dmb", "isb", "wfi", "wfe", "sev", "nop", "bkpt", "svc", "udf",
            "vpush", "vpop", "vldmia", "vstmia", "vmov", "vmrs", "vmsr",
        )

        private val RISCV_INSTRUCTIONS = listOf(
            "mv", "li", "la", "lui", "auipc", "lw", "lh", "lhu", "lb", "lbu", "sw", "sh", "sb",
            "add", "addi", "sub", "and", "andi", "or", "ori", "xor", "xori", "sll", "slli", "srl", "srli", "sra", "srai",
            "slt", "slti", "sltu", "sltiu", "mul", "div", "rem",
            "j", "jr", "jal", "jalr", "call", "tail", "ret",
            "beq", "bne", "blt", "bge", "bltu", "bgeu", "beqz", "bnez", "bltz", "bgez",
            "csrr", "csrw", "csrs", "csrc", "csrrw", "csrrs", "csrrc", "csrrwi", "csrrsi", "csrrci",
            "mret", "sret", "wfi", "ebreak", "ecall", "fence", "nop",
            "flw", "fsw", "fld", "fsd",
        )

        private val XTENSA_INSTRUCTIONS = listOf(
            "mov", "mov.n", "movi", "movi.n", "l32r", "l32i", "l32i.n", "s32i", "s32i.n",
            "l16ui", "l16si", "l8ui", "s16i", "s8i",
            "add", "add.n", "addi", "addi.n", "addmi", "sub", "and", "or", "xor",
            "slli", "srli", "srai", "sll", "srl", "sra", "extui",
            "j", "jx", "call0", "call4", "call8", "call12", "callx0", "callx4", "callx8", "callx12",
            "entry", "ret", "ret.n", "retw", "retw.n", "rfe", "rfi",
            "beq", "bne", "blt", "bge", "bltu", "bgeu", "beqz", "bnez", "beqz.n", "bnez.n", "bbsi", "bbci",
            "rsr", "wsr", "xsr", "rsil", "waiti", "isync", "dsync", "esync", "rsync", "memw", "nop", "ill", "break",
        )

        private val ARM_REGISTERS = listOf(
            "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7",
            "r8", "r9", "r10", "r11", "r12", "sp", "lr", "pc",
            "msp", "psp", "primask", "basepri", "faultmask", "control", "ipsr", "xpsr", "fpscr",
            "s0", "s1", "s2", "s3", "s16", "s31", "d0", "d8", "d15",
        )

        private val RISCV_REGISTERS = listOf(
            "zero", "ra", "sp", "gp", "tp",
            "t0", "t1", "t2", "t3", "t4", "t5", "t6",
            "s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "s10", "s11",
            "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7",
            "mstatus", "mtvec", "mepc", "mcause", "mscratch", "mhartid", "mie", "mip",
        )

        private val XTENSA_REGISTERS = listOf(
            "a0", "a1", "sp", "a2", "a3", "a4", "a5", "a6", "a7",
            "a8", "a9", "a10", "a11", "a12", "a13", "a14", "a15",
            "sar", "ps", "windowbase", "windowstart", "vecbase", "ccount", "epc1", "exccause", "excvaddr",
        )
    }
}
