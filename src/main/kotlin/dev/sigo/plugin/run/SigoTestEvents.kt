package dev.sigo.plugin.run

import com.google.gson.JsonObject
import com.intellij.execution.testframework.sm.ServiceMessageBuilder
import dev.sigo.plugin.sigoc.double
import dev.sigo.plugin.sigoc.str

/**
 * Translates `sigoc test --json` events into TeamCity service messages for
 * an id-based test tree: a suite per package, a node per test, subtests
 * under their parents. Output without a test goes to the package, or the
 * root before any package starts.
 */
class SigoTestEvents {
    private var currentPackage: String? = null
    private val started = mutableSetOf<String>()

    fun translate(e: JsonObject): List<String> = when (e.str("event")) {
        "testPackage" -> pkg(e)
        "test" -> test(e)
        "log" -> output(currentPackage?.let(::pkgId) ?: ROOT, e.str("line") + "\n", stderr = false)
        "diagnostic" -> output(
            currentPackage?.let(::pkgId) ?: ROOT,
            "${e.str("file")}:${e.str("line")}${e.str("column").let { if (it.isEmpty() || it == "0") "" else ":$it" }}: ${e.str("message")}\n",
            stderr = true,
        )
        "progress" -> if (e.str("status") == "failed") {
            output(currentPackage?.let(::pkgId) ?: ROOT, "${e.str("phase")} failed\n", stderr = true)
        } else emptyList()
        "done" -> {
            val error = e.str("error")
            // "FAIL" only repeats what the tree shows.
            if (error.isNotEmpty() && error != "FAIL") output(ROOT, error + "\n", stderr = true) else emptyList()
        }
        else -> emptyList()
    }

    private fun pkg(e: JsonObject): List<String> {
        val pkg = e.str("package")
        val id = pkgId(pkg)
        val dir = e.str("dir")
        return when (e.str("action")) {
            "start" -> {
                currentPackage = pkg
                if (dir.isNotEmpty()) dirs[pkg] = dir
                started += id
                listOf(
                    ServiceMessageBuilder.testSuiteStarted(pkg)
                        .addAttribute("nodeId", id).addAttribute("parentNodeId", ROOT)
                        .addAttribute("locationHint", SigoTestLocator.url(dir, null)).toString(),
                )
            }
            "pass", "fail" -> buildList {
                if (id !in started) return@buildList
                val reason = e.str("reason")
                if (e.str("action") == "fail" && reason.isNotEmpty()) {
                    // A package that didn't build or run: a failed node says why.
                    val nodeId = "$id/[$reason]"
                    add(ServiceMessageBuilder.testStarted("[$reason]").addAttribute("nodeId", nodeId).addAttribute("parentNodeId", id).toString())
                    add(ServiceMessageBuilder.testFailed("[$reason]").addAttribute("nodeId", nodeId).addAttribute("message", reason).toString())
                    add(ServiceMessageBuilder.testFinished("[$reason]").addAttribute("nodeId", nodeId).toString())
                }
                add(ServiceMessageBuilder.testSuiteFinished(pkg).addAttribute("nodeId", id).toString())
                started -= id
                currentPackage = null
            }
            "skip" -> output(ROOT, "?\t$pkg\t[${e.str("reason").ifEmpty { "no test files" }}]\n", stderr = false)
            else -> emptyList()
        }
    }

    private fun test(e: JsonObject): List<String> {
        val pkg = e.str("package")
        val name = e.str("test")
        if (name.isEmpty()) {
            return if (e.str("action") == "output") output(pkgId(pkg), e.str("output"), stderr = false) else emptyList()
        }
        val id = "${pkgId(pkg)}/$name"
        val shown = name.substringAfterLast('/')
        return when (e.str("action")) {
            "run" -> {
                val parent = if ('/' in name) "${pkgId(pkg)}/${name.substringBeforeLast('/')}" else pkgId(pkg)
                started += id
                listOf(
                    ServiceMessageBuilder.testStarted(shown)
                        .addAttribute("nodeId", id).addAttribute("parentNodeId", parent)
                        .addAttribute("locationHint", SigoTestLocator.url(dirOf(pkg), name)).toString(),
                )
            }
            "output" -> output(id, e.str("output"), stderr = false)
            "pass" -> finish(id, shown, e)
            "fail" -> listOf(
                ServiceMessageBuilder.testFailed(shown).addAttribute("nodeId", id).addAttribute("message", "").toString(),
            ) + finish(id, shown, e)
            "skip" -> listOf(
                ServiceMessageBuilder.testIgnored(shown).addAttribute("nodeId", id).addAttribute("message", "").toString(),
            ) + finish(id, shown, e)
            else -> emptyList()
        }
    }

    private fun finish(id: String, shown: String, e: JsonObject): List<String> {
        started -= id
        return listOf(
            ServiceMessageBuilder.testFinished(shown).addAttribute("nodeId", id)
                .addAttribute("duration", (e.double("elapsed") * 1000).toLong().toString()).toString(),
        )
    }

    private fun output(nodeId: String, text: String, stderr: Boolean): List<String> {
        if (text.isEmpty()) return emptyList()
        val builder = if (stderr) ServiceMessageBuilder.testStdErr("") else ServiceMessageBuilder.testStdOut("")
        return listOf(builder.addAttribute("nodeId", nodeId).addAttribute("out", text).toString())
    }

    /** Package directories, from their start events, for test locations. */
    private val dirs = mutableMapOf<String, String>()

    private fun dirOf(pkg: String): String = dirs[pkg].orEmpty()

    /** A package's node id: its import path. */
    private fun pkgId(pkg: String): String = pkg

    companion object {
        const val ROOT = "0"
    }
}
