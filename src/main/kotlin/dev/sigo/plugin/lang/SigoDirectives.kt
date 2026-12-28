package dev.sigo.plugin.lang

import com.goide.psi.GoConstDeclaration
import com.goide.psi.GoFile
import com.goide.psi.GoFunctionLit
import com.goide.psi.GoFunctionOrMethodDeclaration
import com.goide.psi.GoGoStatement
import com.goide.psi.GoMethodSpec
import com.goide.psi.GoTypeDeclaration
import com.goide.psi.GoTypeSpec
import com.goide.psi.GoVarDeclaration
import com.goide.psi.GoVarSpec
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import dev.sigo.plugin.sigoc.Directive
import dev.sigo.plugin.sigoc.DirectiveList
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The compiler's directive table, from `sigoc ide directives`. Until sigoc
 * answers (or when it can't be found) it is the copy bundled with the plugin.
 */
@Service(Service.Level.APP)
class SigoDirectives {
    @Volatile
    var directives: List<Directive> = bundled()
        private set

    private val loading = AtomicBoolean(false)

    /** Reloads the table from sigoc in the background. */
    fun refresh() {
        if (!loading.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                Sigoc.directives().directives.takeIf { it.isNotEmpty() }?.let { directives = it }
            } catch (e: SigocException) {
                LOG.info("Using the bundled directive table: ${e.message}")
            } finally {
                loading.set(false)
            }
        }
    }

    /** The directive [name] written with [prefix] (sigo or go), if the compiler knows it. */
    fun find(prefix: String, name: String): Directive? =
        directives.firstOrNull { it.name == name && prefix in it.prefixes }

    companion object {
        private val LOG = logger<SigoDirectives>()

        fun getInstance(): SigoDirectives = service()

        private fun bundled(): List<Directive> =
            SigoDirectives::class.java.getResourceAsStream("/sigo/directives.json")?.reader()?.use {
                Sigoc.gson.fromJson(it, DirectiveList::class.java)?.directives
            }.orEmpty()
    }
}

/** A `//sigo:name args` or `//go:name args` comment. */
data class DirectiveComment(val prefix: String, val name: String, val args: List<String>, val nameStart: Int) {
    val nameEnd: Int get() = nameStart + name.length

    companion object {
        private val PATTERN = Regex("""^//(sigo|go):([A-Za-z_][A-Za-z0-9_]*)(.*)$""")

        fun parse(text: String): DirectiveComment? {
            val m = PATTERN.matchEntire(text.trimEnd()) ?: return null
            val args = m.groupValues[3].trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
            return DirectiveComment(m.groupValues[1], m.groupValues[2], args, 3 + m.groupValues[1].length)
        }

        fun parse(comment: PsiComment): DirectiveComment? = parse(comment.text)
    }
}

/** Where directives attach in Go PSI. */
object DirectivePlacement {
    /**
     * The declaration or statement the directive [comment] precedes, skipping
     * other comments. Null when a blank line or nothing follows it.
     */
    fun target(comment: PsiComment): PsiElement? {
        var next = comment.nextSibling
        while (next != null) {
            when {
                next is PsiWhiteSpace -> if (next.text.count { it == '\n' } > 1) return null
                next is PsiComment -> {}
                else -> return next
            }
            next = next.nextSibling
        }
        return null
    }

    /**
     * The kinds [element] counts as, in the directive table's terms: func,
     * bodyless-func, var, go-statement, type, interface-method, closure; or
     * local-var, const, other.
     */
    fun kinds(element: PsiElement?): Set<String> {
        val base = when (element) {
            is GoFunctionOrMethodDeclaration ->
                if (element.block == null) setOf("func", "bodyless-func") else setOf("func")
            is GoMethodSpec -> setOf("interface-method")
            is GoVarDeclaration -> if (element.parent is GoFile) setOf("var") else setOf("local-var")
            is GoVarSpec -> if (element.parent is GoVarDeclaration && element.parent.parent is GoFile) setOf("var") else setOf("local-var")
            is GoGoStatement -> setOf("go-statement")
            is GoConstDeclaration -> setOf("const")
            is GoTypeDeclaration, is GoTypeSpec -> setOf("type")
            is GoFunctionLit -> setOf("closure")
            else -> {
                // A statement wrapper around a go statement or local var.
                val child = element?.firstChild
                if (child is GoGoStatement || child is GoVarDeclaration) kinds(child) else setOf("other")
            }
        }
        if (element != null && "closure" !in base && PsiTreeUtil.findChildOfType(element, GoFunctionLit::class.java) != null) {
            return base + "closure"
        }
        return base
    }

    /** The directive comments directly above [declaration]. */
    fun directivesOf(declaration: PsiElement): List<DirectiveComment> {
        val found = mutableListOf<DirectiveComment>()
        var prev = declaration.prevSibling
        while (prev != null) {
            when {
                prev is PsiWhiteSpace -> if (prev.text.count { it == '\n' } > 1) break
                prev is PsiComment -> DirectiveComment.parse(prev)?.let { found += it }
                else -> break
            }
            prev = prev.prevSibling
        }
        return found
    }
}
