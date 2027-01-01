package dev.sigo.plugin.sigoc

import com.google.gson.annotations.SerializedName

// JSON documents of sigoc's IDE interface. Every property has a default, so
// Kotlin generates the no-argument constructor Gson uses and absent fields
// keep their defaults instead of becoming null.

/** `sigoc ide version --json`. */
data class IdeVersion(
    val sigoc: String = "",
    val ideInterface: Int = 0,
    val capabilities: List<String> = emptyList(),
    val recommendedModules: Map<String, String> = emptyMap(),
) {
    val hasLsp: Boolean get() = "lsp" in capabilities
    val hasFmt: Boolean get() = "fmt" in capabilities
    val hasCImport: Boolean get() = "cimport" in capabilities
    val hasCStubs: Boolean get() = "cstubs" in capabilities
}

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
    val safety: String = "",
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
    val safety: String = "",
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
    val flashBytes: Long = 0,
    val ramBytes: Long = 0,
    /** The CPU's platform package, which a program imports to run on it. */
    @SerializedName("package") val platformPackage: String = "",
    /** The programmers that can flash it, comma-separated. */
    val programmer: String = "",
) {
    val programmers: List<String> get() = programmer.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}

/** One entry of `sigoc boards --json`: a board support package. */
data class BoardSummary(
    /** The board package's import path. */
    @SerializedName("package") val boardPackage: String = "",
    val name: String = "",
    val vendor: String = "",
    /** The target CPUs the board builds for, the usual one first. */
    val cpus: List<String> = emptyList(),
    /** The package's user LED pin; empty when the board has none. */
    val led: String = "",
    /** The HAL pin package the board's pins belong to. */
    val pinPackage: String = "",
    /** The board's usual programmer; empty for the target's default. */
    val programmer: String = "",
    /**
     * The CPUs for which the board package has a USB CDC serial port:
     * USBSerial, started by ConfigureUSBSerial(rxBuf, txBuf).
     */
    @SerializedName("usbSerialCpus") val usbSerialCpus: List<String>? = null,
)

/** `{"error": "..."}`, which a failing JSON command prints. */
data class ErrorDocument(val error: String = "")

/** `sigoc devices --json`. */
data class DeviceList(val devices: List<ConnectedDevice> = emptyList())

data class ConnectedDevice(
    /** What --device-id and --probe accept. */
    val id: String = "",
    val port: String = "",
    val vid: String = "",
    val pid: String = "",
    val serial: String = "",
    val product: String = "",
    /** probe, serial, uf2, halfkay, dfu, … */
    val kind: String = "",
    val programmers: List<String> = emptyList(),
    val debugBackends: List<String> = emptyList(),
    /** Whether the device has a serial port to open as a console. */
    val console: Boolean = false,
) {
    /** "J-Link PLUS (602001721)". */
    val label: String
        get() = when {
            product.isNotEmpty() && id.isNotEmpty() && id != product -> "$product ($id)"
            product.isNotEmpty() -> product
            else -> id
        }
}

/** One check of `sigoc doctor --json`. */
data class DoctorItem(
    val name: String = "",
    /** OK, WARN, INFO or FAIL. */
    val status: String = "",
    val required: Boolean = false,
    val detail: String = "",
)

/** `sigoc ide ownership --json`. */
data class OwnershipReport(
    val ideInterface: Int = 0,
    val safety: String = "",
    @SerializedName("package") val packagePath: String = "",
    val functions: List<FuncOwnership> = emptyList(),
    val types: List<TypeOwnership> = emptyList(),
    val diagnostics: List<OwnershipDiagnostic> = emptyList(),
)

data class FuncOwnership(
    val symbol: String = "",
    val name: String = "",
    @SerializedName("package") val packagePath: String = "",
    val file: String = "",
    val line: Int = 0,
    val column: Int = 0,
    val safe: Boolean = false,
    val trusted: Boolean = false,
    val dropType: String = "",
    val receiver: ReceiverOwnership? = null,
    val lifetime: LifetimeOwnership? = null,
)

data class ReceiverOwnership(
    /** ro, mut, or move. */
    val mode: String = "",
    val explicit: Boolean = false,
)

data class LifetimeOwnership(
    val explicit: Boolean = false,
    val disjoint: Boolean = false,
    val returns: List<ReturnLifetime> = emptyList(),
)

data class ReturnLifetime(
    val index: Int = 0,
    val params: List<String> = emptyList(),
)

data class TypeOwnership(
    val symbol: String = "",
    val name: String = "",
    @SerializedName("package") val packagePath: String = "",
    val file: String = "",
    val line: Int = 0,
    /** affine or copy. */
    val kind: String = "",
    val explicitAffine: Boolean = false,
    val affineReason: String = "",
    val dropMethod: String = "",
)

data class OwnershipDiagnosticNote(
    val file: String = "",
    val line: Int = 0,
    val column: Int = 0,
    val message: String = "",
)

data class OwnershipDiagnostic(
    val file: String = "",
    val line: Int = 0,
    val column: Int = 0,
    val severity: String = "",
    val message: String = "",
    val notes: List<OwnershipDiagnosticNote> = emptyList(),
)

/** One resolved `"c/..."` Go stub package returned by `sigoc ide cstubs --json`. */
data class CStubEntry(
    val importPath: String = "",
    val packageName: String = "",
    val stubDir: String = "",
    val stubFile: String = "",
    val headerFile: String = "",
)

/** `sigoc ide cstubs --json`. */
data class CStubsResult(
    val ideInterface: Int = 0,
    val stubsRoot: String = "",
    val stubs: List<CStubEntry> = emptyList(),
)
