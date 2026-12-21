package dev.sigo.plugin.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

/** Application-wide SiGo settings. */
@Service(Service.Level.APP)
@State(name = "SigoSettings", storages = [Storage("sigo.xml")])
class SigoSettings : SimplePersistentStateComponent<SigoSettings.State>(State()) {
    class State : BaseState() {
        /** Path of the sigoc executable; empty to find it on PATH or under $SIGOROOT/bin. */
        var sigocPath by string("")

        /** Configure detected SiGo projects (SDK and build tags) without asking. */
        var autoConfigure by property(true)

        /** Build the active target after .go files are saved and show its diagnostics in the editor. */
        var diagnosticsOnSave by property(false)

        /** Serial console defaults: baud rate and the line ending Enter sends (lf, cr or crlf). */
        var consoleBaud by property(115200)
        var consoleEol by string("lf")

        /** Debug through `sigoc dap --connect`, sharing sessions with AI agents. */
        var shareWithAgents by property(false)
    }

    var shareWithAgents: Boolean
        get() = state.shareWithAgents
        set(value) {
            state.shareWithAgents = value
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

    companion object {
        fun getInstance(): SigoSettings = service()
    }
}
