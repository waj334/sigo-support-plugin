package dev.sigo.plugin.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.messages.Topic

/** How the active sigoc executable is selected. */
enum class ToolchainMode(val id: String) {
    /** A local sigoc binary (explicit path, PATH, or $SIGOROOT/bin). */
    LOCAL("local"),
    /** A SiGo release or nightly downloaded and managed by the plugin. */
    MANAGED("managed"),
    ;

    companion object {
        fun fromId(id: String?): ToolchainMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: LOCAL
    }
}

/** Application-wide SiGo settings. */
@Service(Service.Level.APP)
@State(name = "SigoSettings", storages = [Storage("sigo.xml")])
class SigoSettings : SimplePersistentStateComponent<SigoSettings.State>(State()) {
    class State : BaseState() {
        /** Whether to use a local sigoc ("local") or a plugin-managed download ("managed"). */
        var toolchainMode by string(ToolchainMode.LOCAL.id)

        /** Tag of the active managed toolchain (e.g. "v0.1.0" or "nightly"). */
        var managedVersion by string("")

        /** Path of the sigoc executable when in local mode; empty to find it on PATH or under $SIGOROOT/bin. */
        var sigocPath by string("")

        /** Notify when a newer stable SiGo release is available (does not notify for nightly). */
        var checkUpdates by property(true)

        /** When Nightly is selected, silently download and install newer nightly builds. */
        var autoUpdateNightly by property(false)

        /** Release tag the user chose to skip update notifications for. */
        var dismissedUpdateVersion by string("")

        /** Epoch millis of the last background release/nightly check. */
        var lastUpdateCheckMillis by property(0L)

        /** Configure detected SiGo projects (SDK and build tags) without asking. */
        var autoConfigure by property(true)

        /** Build the active target after .go files are saved and show its diagnostics in the editor. */
        var diagnosticsOnSave by property(false)

        /** Run `sigoc lsp` for live SiGo C interop, completion, hover, navigation, and diagnostics. */
        var enableLsp by property(true)

        /** Route Reformat Code / Format on Save in SiGo packages through `sigoc fmt`. */
        var useSigocFmt by property(true)

        /** Default state of the "Run sigoc fmt" VCS commit check. */
        var runSigocFmtOnCommit by property(false)

        /** Serial console defaults: baud rate and the line ending Enter sends (lf, cr or crlf). */
        var consoleBaud by property(115200)
        var consoleEol by string("lf")

        /** Debug through `sigoc dap --connect`, sharing sessions with AI agents. */
        var shareWithAgents by property(false)

        /** In shared sessions, agents may program boards (`--allow-flash`). */
        var agentsMayFlash by property(true)

        /** In shared sessions, agents may write target memory (`--allow-writes`). */
        var agentsMayWrite by property(false)

        /** In shared sessions, keep each board's GDB server between debug sessions (`--keep-servers`). */
        var keepProbeConnected by property(true)
    }

    var toolchainMode: ToolchainMode
        get() = ToolchainMode.fromId(state.toolchainMode)
        set(value) {
            state.toolchainMode = value.id
        }

    var managedVersion: String
        get() = state.managedVersion.orEmpty()
        set(value) {
            state.managedVersion = value.trim()
        }

    var checkUpdates: Boolean
        get() = state.checkUpdates
        set(value) {
            state.checkUpdates = value
        }

    var autoUpdateNightly: Boolean
        get() = state.autoUpdateNightly
        set(value) {
            state.autoUpdateNightly = value
        }

    var dismissedUpdateVersion: String
        get() = state.dismissedUpdateVersion.orEmpty()
        set(value) {
            state.dismissedUpdateVersion = value.trim()
        }

    var lastUpdateCheckMillis: Long
        get() = state.lastUpdateCheckMillis
        set(value) {
            state.lastUpdateCheckMillis = value
        }

    var keepProbeConnected: Boolean
        get() = state.keepProbeConnected
        set(value) {
            state.keepProbeConnected = value
        }

    var agentsMayFlash: Boolean
        get() = state.agentsMayFlash
        set(value) {
            state.agentsMayFlash = value
        }

    var agentsMayWrite: Boolean
        get() = state.agentsMayWrite
        set(value) {
            state.agentsMayWrite = value
        }

    var shareWithAgents: Boolean
        get() = state.shareWithAgents
        set(value) {
            if (value == state.shareWithAgents) return
            state.shareWithAgents = value
            ApplicationManager.getApplication().messageBus.syncPublisher(SHARING_TOPIC).changed(value)
        }

    var sigocPath: String
        get() = state.sigocPath.orEmpty()
        set(value) {
            state.sigocPath = value.trim()
        }

    var autoConfigure: Boolean
        get() = state.autoConfigure
        set(value) {
            state.autoConfigure = value
        }

    var diagnosticsOnSave: Boolean
        get() = state.diagnosticsOnSave
        set(value) {
            state.diagnosticsOnSave = value
        }

    var enableLsp: Boolean
        get() = state.enableLsp
        set(value) {
            state.enableLsp = value
        }

    var useSigocFmt: Boolean
        get() = state.useSigocFmt
        set(value) {
            state.useSigocFmt = value
        }

    var runSigocFmtOnCommit: Boolean
        get() = state.runSigocFmtOnCommit
        set(value) {
            state.runSigocFmtOnCommit = value
        }

    var consoleBaud: Int
        get() = state.consoleBaud
        set(value) {
            state.consoleBaud = value
        }

    var consoleEol: String
        get() = state.consoleEol ?: "lf"
        set(value) {
            state.consoleEol = value
        }

    /** Hears debug sharing with AI agents turned on or off. */
    fun interface SharingListener {
        fun changed(shared: Boolean)
    }

    /** Hears the active SiGo toolchain version or path change. */
    fun interface ToolchainListener {
        fun changed()
    }

    companion object {
        @JvmField
        val SHARING_TOPIC: Topic<SharingListener> = Topic.create("SiGo sharing", SharingListener::class.java)

        @JvmField
        val TOOLCHAIN_TOPIC: Topic<ToolchainListener> = Topic.create("SiGo toolchain", ToolchainListener::class.java)

        fun getInstance(): SigoSettings = service()
    }
}
