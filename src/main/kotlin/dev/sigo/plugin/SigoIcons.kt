package dev.sigo.plugin

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object SigoIcons {
    /** The SiGo logo, 16×16. */
    @JvmField
    val SIGO: Icon = IconLoader.getIcon("/icons/sigo.svg", SigoIcons::class.java)

    /** An AI agent's line breakpoint in a shared debug session, and disabled. */
    @JvmField
    val AGENT_BREAKPOINT: Icon = IconLoader.getIcon("/icons/agentBreakpoint.svg", SigoIcons::class.java)

    @JvmField
    val AGENT_BREAKPOINT_DISABLED: Icon = IconLoader.getIcon("/icons/agentBreakpointDisabled.svg", SigoIcons::class.java)

    /** The SiGo logo with the shared debug sessions' state: no board debugged, running, halted, faulted. */
    @JvmField
    val SIGO_IDLE: Icon = IconLoader.getIcon("/icons/sigoIdle.svg", SigoIcons::class.java)

    @JvmField
    val SIGO_RUNNING: Icon = IconLoader.getIcon("/icons/sigoRunning.svg", SigoIcons::class.java)

    @JvmField
    val SIGO_HALTED: Icon = IconLoader.getIcon("/icons/sigoHalted.svg", SigoIcons::class.java)

    @JvmField
    val SIGO_FAULTED: Icon = IconLoader.getIcon("/icons/sigoFaulted.svg", SigoIcons::class.java)
}
