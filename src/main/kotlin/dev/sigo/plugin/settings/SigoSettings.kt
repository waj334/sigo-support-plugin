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

    companion object {
        fun getInstance(): SigoSettings = service()
    }
}
