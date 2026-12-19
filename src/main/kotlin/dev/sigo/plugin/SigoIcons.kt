package dev.sigo.plugin

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object SigoIcons {
    /** The SiGo logo, 16×16. */
    @JvmField
    val SIGO: Icon = IconLoader.getIcon("/icons/sigo.svg", SigoIcons::class.java)
}
