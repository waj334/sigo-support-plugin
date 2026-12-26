package dev.sigo.plugin.asm

import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoVarDefinition
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiPolyVariantReferenceBase
import com.intellij.psi.PsiReference
import com.intellij.psi.ResolveResult
import com.intellij.psi.impl.source.resolve.ResolveCache
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import dev.sigo.plugin.SigoIcons
import javax.swing.Icon

class SigoAsmFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, SigoAsmLanguage) {
    override fun getFileType(): FileType = SigoAsmFileType
    override fun toString(): String = "SiGo Assembly File"
}

/**
 * Declaration PSI node for an assembly label (`PendSvHandler:`, `.Lrun_scheduler:`, `1:`).
 * Implementing [PsiNameIdentifierOwner] lets IntelliJ underline declarations on
 * `Ctrl+Hover`, open Show Usages on `Ctrl+Click`, and support `Alt+F7` Find Usages.
 */
class SigoAsmLabelElement(node: ASTNode) : ASTWrapperPsiElement(node), PsiNameIdentifierOwner {
    override fun getName(): String? = firstChild?.text?.removeSuffix(":")

    override fun setName(name: String): PsiElement = this

    override fun getNameIdentifier(): PsiElement? = firstChild

    override fun getTextOffset(): Int = firstChild?.textOffset ?: super.getTextOffset()

    override fun getUseScope(): SearchScope {
        val labelName = name.orEmpty()
        if (labelName.startsWith(".L") || labelName.all { it.isDigit() }) {
            return LocalSearchScope(containingFile)
        }
        return GlobalSearchScope.allScope(project)
    }

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String? = name
        override fun getLocationString(): String? = containingFile?.name
        override fun getIcon(unused: Boolean): Icon = SigoIcons.SIGO
    }
}

/**
 * Declaration PSI node for an assembly `.equ` / `.set` / `.literal` / `#define`
 * constant name (`FRAME_SIZE`, `CPU_CURRENT_GOROUTINE_OFFSET`, etc.).
 */
class SigoAsmConstDefElement(node: ASTNode) : ASTWrapperPsiElement(node), PsiNameIdentifierOwner {
    override fun getName(): String? = firstChild?.text

    override fun setName(name: String): PsiElement = this

    override fun getNameIdentifier(): PsiElement? = firstChild

    override fun getTextOffset(): Int = firstChild?.textOffset ?: super.getTextOffset()

    override fun getUseScope(): SearchScope = LocalSearchScope(containingFile)

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String? = name
        override fun getLocationString(): String? = containingFile?.name
        override fun getIcon(unused: Boolean): Icon = SigoIcons.SIGO
    }
}

/**
 * Composite PSI node wrapping an assembly identifier, numeric local branch
 * target (`1f`/`2b`), or `asm.Inline` template placeholder (`{{alias}}`/`$0`)
 * so IntelliJ natively provides Ctrl+Hover hyperlink underlining, hover/Quick
 * Documentation, and reference resolution.
 *
 * Also implements [PsiNameIdentifierOwner] conditionally for compiler/toolchain
 * built-in preprocessor defines (`SIGO_SMP`, `__thumb2__`, `__ARM_FP`, ...) so
 * that when no user `#define`/`//sigo:define`/`target.yaml` override exists,
 * IntelliJ treats the built-in macro as a non-navigatable symbol declaration:
 * `Ctrl+Hover` underlines it with its active/inactive status tooltip and
 * `Ctrl+Click` / `Alt+F7` opens Show Usages across `.S`/`.s` files.
 */
class SigoAsmRefElement(node: ASTNode) : ASTWrapperPsiElement(node), PsiNameIdentifierOwner {
    override fun getNameIdentifier(): PsiElement? {
        val leaf = firstChild ?: return null
        if (leaf.node?.elementType != SigoAsmTokenTypes.IDENTIFIER) return null
        return if (SigoAsmDefines.builtinByName(leaf.text) != null) leaf else null
    }

    override fun getName(): String? = nameIdentifier?.text

    override fun setName(name: String): PsiElement = this

    override fun getTextOffset(): Int = firstChild?.textOffset ?: super.getTextOffset()

    override fun getUseScope(): SearchScope =
        if (nameIdentifier != null) {
            GlobalSearchScope.getScopeRestrictedByFileTypes(GlobalSearchScope.allScope(project), SigoAsmFileType)
        } else {
            super.getUseScope()
        }

    override fun getPresentation(): ItemPresentation? {
        val builtin = nameIdentifier?.let { SigoAsmDefines.builtinByName(it.text) } ?: return null
        return object : ItemPresentation {
            override fun getPresentableText(): String = builtin.name
            override fun getLocationString(): String = builtin.source
            override fun getIcon(unused: Boolean): Icon = SigoIcons.SIGO
        }
    }

    override fun getReference(): PsiReference? {
        firstChild ?: return null
        return SigoAsmElementReference(this)
    }
}

private class SigoAsmElementReference(
    element: SigoAsmRefElement,
) : PsiPolyVariantReferenceBase<SigoAsmRefElement>(element, TextRange(0, element.textLength), false) {
    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> {
        return ResolveCache.getInstance(myElement.project)
            .resolveWithCaching(this, RESOLVER, false, incompleteCode)
    }

    override fun isReferenceTo(element: PsiElement): Boolean {
        // Fast reject for Go declarations whose exported symbols do not match this token's text.
        if (element is GoFunctionDeclaration || element is GoVarDefinition) {
            if (myElement.text !in assemblySymbolsForGoDecl(element)) return false
        }
        if (element is SigoAsmLabelElement) {
            val labelName = element.name ?: return false
            val text = myElement.text
            if (labelName.all { it.isDigit() }) {
                if (!text.equals("${labelName}f", true) && !text.equals("${labelName}b", true)) return false
            } else if (text != labelName) {
                return false
            }
        }
        if (element is SigoAsmConstDefElement && myElement.text != element.name) {
            return false
        }
        if (element is SigoAsmBuiltinDefineElement && myElement.text != element.builtin.name) {
            return false
        }
        if (element is PsiComment) {
            val goDef = SigoAsmDefines.extractGoDefine(element)
            if (goDef != null && myElement.text != goDef.first) return false
        }
        return super.isReferenceTo(element)
    }

    override fun handleElementRename(newElementName: String): PsiElement = myElement

    companion object {
        private val RESOLVER = ResolveCache.PolyVariantResolver<SigoAsmElementReference> { ref, _ ->
            val asmFile = ref.myElement.containingFile as? SigoAsmFile ?: return@PolyVariantResolver ResolveResult.EMPTY_ARRAY
            val leaf = ref.myElement.firstChild ?: return@PolyVariantResolver ResolveResult.EMPTY_ARRAY
            val targets = SigoAsmGotoDeclarationHandler.resolveAsmLeaf(leaf, asmFile, includeBuiltins = false)
            if (targets.isEmpty()) ResolveResult.EMPTY_ARRAY
            else Array(targets.size) { i -> PsiElementResolveResult(targets[i]) }
        }
    }
}

class SigoAsmParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val rootMarker = builder.mark()
        var expectConstDef = false
        while (!builder.eof()) {
            val type = builder.tokenType
            when (type) {
                SigoAsmTokenTypes.LABEL_DEF -> {
                    expectConstDef = false
                    val labelMarker = builder.mark()
                    builder.advanceLexer()
                    labelMarker.done(SigoAsmTokenTypes.LABEL_ELEMENT)
                }
                SigoAsmTokenTypes.DIRECTIVE -> {
                    val text = builder.tokenText?.lowercase()
                    expectConstDef = text in SigoAsmGotoDeclarationHandler.VALUE_DEF_DIRECTIVES
                    builder.advanceLexer()
                }
                SigoAsmTokenTypes.PREPROCESSOR -> {
                    val text = builder.tokenText?.trimStart('#', ' ', '\t')
                    expectConstDef = text == "define"
                    builder.advanceLexer()
                }
                SigoAsmTokenTypes.IDENTIFIER -> {
                    val marker = builder.mark()
                    val targetType = if (expectConstDef) {
                        SigoAsmTokenTypes.CONST_DEF_ELEMENT
                    } else {
                        SigoAsmTokenTypes.REF_ELEMENT
                    }
                    expectConstDef = false
                    builder.advanceLexer()
                    marker.done(targetType)
                }
                SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER -> {
                    expectConstDef = false
                    val refMarker = builder.mark()
                    builder.advanceLexer()
                    refMarker.done(SigoAsmTokenTypes.REF_ELEMENT)
                }
                SigoAsmTokenTypes.NUMBER -> {
                    expectConstDef = false
                    val text = builder.tokenText
                    if (text != null && SigoAsmGotoDeclarationHandler.isNumericBranch(text)) {
                        val refMarker = builder.mark()
                        builder.advanceLexer()
                        refMarker.done(SigoAsmTokenTypes.REF_ELEMENT)
                    } else {
                        builder.advanceLexer()
                    }
                }
                else -> {
                    expectConstDef = false
                    builder.advanceLexer()
                }
            }
        }
        rootMarker.done(root)
        return builder.treeBuilt
    }
}

class SigoAsmParserDefinition : ParserDefinition {
    override fun createLexer(project: Project?): Lexer = SigoAsmLexer()
    override fun createParser(project: Project?): PsiParser = SigoAsmParser()
    override fun getFileNodeType(): IFileElementType = SigoAsmTokenTypes.FILE
    override fun getCommentTokens(): TokenSet = SigoAsmTokenTypes.COMMENTS
    override fun getStringLiteralElements(): TokenSet = SigoAsmTokenTypes.STRINGS
    override fun getWhitespaceTokens(): TokenSet = SigoAsmTokenTypes.WHITESPACES
    override fun createElement(node: ASTNode): PsiElement = when (node.elementType) {
        SigoAsmTokenTypes.LABEL_ELEMENT -> SigoAsmLabelElement(node)
        SigoAsmTokenTypes.CONST_DEF_ELEMENT -> SigoAsmConstDefElement(node)
        SigoAsmTokenTypes.REF_ELEMENT -> SigoAsmRefElement(node)
        else -> ASTWrapperPsiElement(node)
    }
    override fun createFile(viewProvider: FileViewProvider): PsiFile = SigoAsmFile(viewProvider)
}
