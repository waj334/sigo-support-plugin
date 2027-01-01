package dev.sigo.plugin.sigoc

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.settings.ToolchainMode
import dev.sigo.plugin.toolchain.SigoToolchainManager
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** A sigoc failure: it could not be run, failed, or printed something unexpected. */
class SigocException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Runs sigoc commands and decodes their JSON output. */
object Sigoc {
    /** The IDE interface version this plugin needs (`sigoc ide version`). */
    const val MIN_IDE_INTERFACE = 1

    private val LOG = logger<Sigoc>()
    internal val gson = Gson()

    /**
     * The active managed toolchain's root directory (used as SIGOROOT), or
     * null when using a local installation.
     */
    fun managedRoot(): Path? {
        val settings = SigoSettings.getInstance()
        if (settings.toolchainMode != ToolchainMode.MANAGED || settings.managedVersion.isEmpty()) return null
        return SigoToolchainManager.getInstance().rootFor(settings.managedVersion)
    }

    /**
     * The sigoc executable: the active managed version, or in local mode the
     * configured path, else sigoc on PATH, else $SIGOROOT/bin/sigoc. Null when
     * none exists.
     */
    fun locate(): Path? {
        val settings = SigoSettings.getInstance()
        if (settings.toolchainMode == ToolchainMode.MANAGED && settings.managedVersion.isNotEmpty()) {
            return SigoToolchainManager.getInstance().executableFor(settings.managedVersion)
        }
        val exe = if (SystemInfo.isWindows) "sigoc.exe" else "sigoc"
        val configured = settings.sigocPath
        if (configured.isNotEmpty()) {
            return Paths.get(configured).takeIf { Files.isRegularFile(it) }
        }
        System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).filter { it.isNotBlank() }.forEach { dir ->
            val candidate = Paths.get(dir, exe)
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate
        }
        System.getenv("SIGOROOT")?.takeIf { it.isNotBlank() }?.let { root ->
            val candidate = Paths.get(root, "bin", exe)
            if (Files.isRegularFile(candidate)) return candidate
        }
        return null
    }

    fun requireSigoc(): Path = locate() ?: run {
        val settings = SigoSettings.getInstance()
        if (settings.toolchainMode == ToolchainMode.MANAGED && settings.managedVersion.isNotEmpty()) {
            throw SigocException(
                "Managed SiGo ${settings.managedVersion} is not installed: install it or choose another version in Settings | Languages & Frameworks | SiGo"
            )
        }
        throw SigocException(
            "sigoc not found: install a release or set its path in Settings | Languages & Frameworks | SiGo, add it to PATH, or set SIGOROOT"
        )
    }

    /** A command line running sigoc with [args] in [workDir]. */
    fun commandLine(workDir: Path?, vararg args: String): GeneralCommandLine =
        GeneralCommandLine(requireSigoc().toString())
            .withParameters(*args)
            .withCharset(Charsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .also { cmd ->
                workDir?.let { cmd.withWorkingDirectory(it) }
                managedRoot()?.let { cmd.withEnvironment("SIGOROOT", it.toString()) }
            }

    /**
     * Runs sigoc to completion and decodes its stdout as [T]. A non-zero exit
     * becomes a [SigocException] carrying the command's `{"error": ...}`
     * message or its stderr.
     */
    fun <T> runJson(type: Class<T>, workDir: Path?, vararg args: String, timeoutMs: Int = 60_000): T {
        val cmd = commandLine(workDir, *args)
        val output = try {
            CapturingProcessHandler(cmd).runProcess(timeoutMs)
        } catch (e: Exception) {
            throw SigocException("cannot run ${cmd.commandLineString}: ${e.message}", e)
        }
        if (output.isTimeout) {
            throw SigocException("sigoc ${args.joinToString(" ")} timed out")
        }
        val stdout = output.stdout.trim()
        if (output.exitCode != 0) {
            val error = decodeOrNull(ErrorDocument::class.java, stdout)?.error?.takeIf { it.isNotEmpty() }
                ?: output.stderr.trim().ifEmpty { stdout }.ifEmpty { "exit status ${output.exitCode}" }
            throw SigocException(error)
        }
        if (output.stderr.isNotBlank()) {
            LOG.debug("sigoc ${args.joinToString(" ")}: ${output.stderr.trim()}")
        }
        try {
            return gson.fromJson(stdout, type)
                ?: throw SigocException("sigoc ${args.joinToString(" ")} printed nothing")
        } catch (e: JsonSyntaxException) {
            throw SigocException("sigoc ${args.joinToString(" ")} printed unexpected JSON: ${e.message}", e)
        }
    }

    inline fun <reified T> runJson(workDir: Path?, vararg args: String, timeoutMs: Int = 60_000): T =
        runJson(T::class.java, workDir, *args, timeoutMs = timeoutMs)

    /** Runs sigoc and returns its stdout as text. */
    fun runText(workDir: Path?, vararg args: String, timeoutMs: Int = 60_000): String {
        val cmd = commandLine(workDir, *args)
        val output = CapturingProcessHandler(cmd).runProcess(timeoutMs)
        if (output.isTimeout || output.exitCode != 0) {
            throw SigocException(output.stderr.trim().ifEmpty { output.stdout.trim() }.ifEmpty { "sigoc failed" })
        }
        return output.stdout
    }

    fun <T> decodeOrNull(type: Class<T>, text: String): T? = try {
        if (text.isEmpty()) null else gson.fromJson(text, type)
    } catch (e: JsonSyntaxException) {
        null
    }

    // Convenience wrappers for the IDE interface.

    fun ideVersion(): IdeVersion = runJson(null, "ide", "version", "--json")

    /**
     * `sigoc ide info`: the SDK and the active target. [configFile] is a
     * target.yaml; without one, [cpu] and [float] choose a bare CPU.
     */
    fun ideInfo(workDir: Path, configFile: String?, core: String?, cpu: String?, float: String?): IdeInfo {
        val args = mutableListOf("ide", "info", "--json")
        if (!configFile.isNullOrEmpty()) args += configFile
        if (!core.isNullOrEmpty()) args += listOf("--core", core)
        if (!cpu.isNullOrEmpty()) args += listOf("--cpu", cpu)
        if (!float.isNullOrEmpty()) args += listOf("--float", float)
        return runJson(workDir, *args.toTypedArray())
    }

    /** Stages the SDK at [sdkRoot] unless its stamp is current. */
    fun stageRoot(sdkRoot: String): RootResult =
        runJson(null, "root", "--if-stale", "--json", "-o", sdkRoot, timeoutMs = 10 * 60_000)

    fun directives(): DirectiveList = runJson(null, "ide", "directives", "--json")

    /**
     * `sigoc ide cstubs`: generates Go stub packages for `"c/..."` imports in
     * [packageDir] using the active target's Clang and sysroot configuration.
     */
    fun cstubs(
        workDir: Path,
        configFile: String? = null,
        core: String? = null,
        cpu: String? = null,
        float: String? = null,
        packageDir: String,
        importPaths: List<String> = emptyList(),
    ): CStubsResult {
        val args = mutableListOf("ide", "cstubs", "--json", "--dir", packageDir)
        if (!configFile.isNullOrEmpty()) {
            args += listOf("--config", configFile)
            if (!core.isNullOrEmpty()) args += listOf("--core", core)
        } else {
            if (!cpu.isNullOrEmpty()) args += listOf("--cpu", cpu)
            if (!float.isNullOrEmpty()) args += listOf("--float", float)
        }
        args += importPaths
        return runJson(workDir, *args.toTypedArray(), timeoutMs = 60_000)
    }

    /**
     * `sigoc ide ownership`: inferred and explicit lifetimes, pointer-receiver
     * mutability, and affine/drop type classifications for [packageDir].
     */
    fun ownership(
        workDir: Path,
        configFile: String? = null,
        core: String? = null,
        cpu: String? = null,
        float: String? = null,
        packageDir: String? = null,
    ): OwnershipReport {
        val args = mutableListOf("ide", "ownership", "--json")
        if (!configFile.isNullOrEmpty()) args += listOf("--config", configFile)
        if (!core.isNullOrEmpty()) args += listOf("--core", core)
        if (!cpu.isNullOrEmpty()) args += listOf("--cpu", cpu)
        if (!float.isNullOrEmpty()) args += listOf("--float", float)
        if (!packageDir.isNullOrEmpty()) args += packageDir
        return runJson(workDir, *args.toTypedArray())
    }

    fun targets(workDir: Path?): List<TargetSummary> {
        val text = runText(workDir, "targets", "--json", timeoutMs = 120_000)
        return gson.fromJson(text, Array<TargetSummary>::class.java)?.toList().orEmpty()
    }

    /** The board support packages; sigoc before `sigoc boards` fails with SigocException. */
    fun boards(workDir: Path?): List<BoardSummary> {
        val text = runText(workDir, "boards", "--json", timeoutMs = 60_000)
        return gson.fromJson(text, Array<BoardSummary>::class.java)?.toList().orEmpty()
    }

    /** The target.yaml JSON Schema, as text. */
    fun targetSchema(workDir: Path?): String = runText(workDir, "schema", "target")

    /** Attached boards, serial ports, bootloaders and probes. */
    fun devices(): List<ConnectedDevice> = runJson<DeviceList>(null, "devices", "--json", timeoutMs = 20_000).devices

    /** The installation checks; FAIL items break builds. */
    fun doctor(): List<DoctorItem> {
        val text = runText(null, "doctor", "--json", timeoutMs = 60_000)
        return gson.fromJson(text, Array<DoctorItem>::class.java)?.toList().orEmpty()
    }
}
