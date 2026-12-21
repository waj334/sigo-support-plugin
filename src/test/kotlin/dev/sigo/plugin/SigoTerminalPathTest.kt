package dev.sigo.plugin

import dev.sigo.plugin.project.SigoTerminalPath
import dev.sigo.plugin.project.SigoTerminalPath.Companion.FORCE_PREPEND_PATH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SigoTerminalPathTest {
    @Test
    fun recognizesShellsWithIntegration() {
        assertTrue(SigoTerminalPath.hasShellIntegration("/bin/bash"))
        assertTrue(SigoTerminalPath.hasShellIntegration("/usr/bin/zsh"))
        assertTrue(SigoTerminalPath.hasShellIntegration("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"))
        assertTrue(SigoTerminalPath.hasShellIntegration("pwsh.exe"))
        assertFalse(SigoTerminalPath.hasShellIntegration("/bin/sh"))
        assertFalse(SigoTerminalPath.hasShellIntegration("cmd.exe"))
        assertFalse(SigoTerminalPath.hasShellIntegration(null))
    }

    @Test
    fun prependsThroughShellIntegration() {
        // What the Go plugin put there (GOPATH/bin) stays, after sigoc's directory.
        val envs = mutableMapOf(FORCE_PREPEND_PATH to "/home/u/go/bin:", "PATH" to "/usr/bin")
        SigoTerminalPath.prependToPath("/opt/sigo/bin", "/bin/bash", envs, emptyMap(), ":")
        assertEquals("/opt/sigo/bin:/home/u/go/bin", envs[FORCE_PREPEND_PATH])
        assertEquals("/usr/bin", envs["PATH"])

        val fresh = mutableMapOf<String, String>()
        SigoTerminalPath.prependToPath("/opt/sigo/bin", "/bin/zsh", fresh, emptyMap(), ":")
        assertEquals("/opt/sigo/bin", fresh[FORCE_PREPEND_PATH])
    }

    @Test
    fun prependsToPathOtherwise() {
        val envs = mutableMapOf("PATH" to "/usr/bin:/opt/sigo/bin:/bin")
        SigoTerminalPath.prependToPath("/opt/sigo/bin", "/bin/sh", envs, emptyMap(), ":")
        assertEquals("/opt/sigo/bin:/usr/bin:/bin", envs["PATH"])
        assertNull(envs[FORCE_PREPEND_PATH])

        // No PATH in the terminal's environment yet: the IDE's own.
        val bare = mutableMapOf<String, String>()
        SigoTerminalPath.prependToPath("/opt/sigo/bin", "/bin/sh", bare, mapOf("PATH" to "/usr/bin"), ":")
        assertEquals("/opt/sigo/bin:/usr/bin", bare["PATH"])

        // Windows spells it Path.
        val windows = mutableMapOf("Path" to "C:\\Windows")
        SigoTerminalPath.prependToPath("C:\\sigo\\bin", "cmd.exe", windows, emptyMap(), ";")
        assertEquals("C:\\sigo\\bin;C:\\Windows", windows["Path"])
    }
}
