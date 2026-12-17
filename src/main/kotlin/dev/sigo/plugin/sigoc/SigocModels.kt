package dev.sigo.plugin.sigoc

// JSON documents of sigoc's IDE interface. Every property has a default, so
// Kotlin generates the no-argument constructor Gson uses and absent fields
// keep their defaults instead of becoming null.

/** `sigoc ide version --json`. */
data class IdeVersion(
    val sigoc: String = "",
    val ideInterface: Int = 0,
)

/** `sigoc ide info --json`. */
data class IdeInfo(
    val ideInterface: Int = 0,
    val sigoc: String = "",
    val sigoRoot: String = "",
    val hostGoRoot: String = "",
    val sdkRoot: String = "",
    /** ok, missing or stale. */
    val sdkStatus: String = "",
    val targetConfig: String = "",
    val core: String = "",
    val activeTags: List<String> = emptyList(),
    /** The selected core's GOOS and GOARCH, which select _arm.go-style files. */
    val goos: String = "",
    val goarch: String = "",
    val cores: List<CoreInfo> = emptyList(),
    val targetError: String = "",
)

data class CoreInfo(
    val name: String = "",
    val packageDir: String = "",
    val cpu: String = "",
    val series: String = "",
    val arch: String = "",
    val goos: String = "",
    val goarch: String = "",
    val float: String = "",
    val activeTags: List<String> = emptyList(),
    val outputElf: String = "",
    val programmer: String = "",
    val gdbBackends: List<GdbBackend> = emptyList(),
)

data class GdbBackend(
    val name: String = "",
    val configured: Boolean = false,
    val installed: Boolean = false,
)

/** `sigoc root --json`. */
data class RootResult(
    val root: String = "",
    val sigoRoot: String = "",
    val goRoot: String = "",
    /** staged or unchanged. */
    val action: String = "",
)

/** `sigoc ide directives --json`. */
data class DirectiveList(val directives: List<Directive> = emptyList())

data class Directive(
    val name: String = "",
    /** sigo and/or go: the comment prefixes the compiler accepts. */
    val prefixes: List<String> = emptyList(),
    val syntax: String = "",
    val minArgs: Int = 0,
    /** -1: no limit. */
    val maxArgs: Int = 0,
    /** func, bodyless-func, var, go-statement or file. */
    val appliesTo: List<String> = emptyList(),
    val doc: String = "",
)

/** One entry of `sigoc targets --json`. */
data class TargetSummary(
    val cpu: String = "",
    val series: String = "",
    val arch: String = "",
    val core: String = "",
    val fpu: String = "",
    val numCores: Int = 0,
)

/** `{"error": "..."}`, which a failing JSON command prints. */
data class ErrorDocument(val error: String = "")
