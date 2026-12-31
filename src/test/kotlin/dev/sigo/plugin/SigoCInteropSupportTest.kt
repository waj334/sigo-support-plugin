package dev.sigo.plugin

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.lang.SigoCInteropHighlightFilter
import dev.sigo.plugin.lang.SigoDirectiveInspection
import dev.sigo.plugin.lang.SigoDirectives
import dev.sigo.plugin.lsp.SigoLspServerSupportProvider
import dev.sigo.plugin.sigoc.IdeVersion
import dev.sigo.plugin.sigoc.Sigoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SigoCInteropUnitTest {
    @Test
    fun decodesIdeVersionCapabilities() {
        val withCaps = Sigoc.decodeOrNull(
            IdeVersion::class.java,
            """{"sigoc":"0.2.0","ideInterface":1,"capabilities":["lsp","fmt","cimport"]}""",
        )!!
        assertTrue(withCaps.hasLsp)
        assertTrue(withCaps.hasFmt)
        assertTrue(withCaps.hasCImport)

        val legacy = Sigoc.decodeOrNull(
            IdeVersion::class.java,
            """{"sigoc":"0.1.0","ideInterface":1}""",
        )!!
        assertFalse(legacy.hasLsp)
        assertFalse(legacy.hasFmt)
        assertFalse(legacy.hasCImport)
    }

    @Test
    fun buildsLspCommandArgs() {
        assertEquals(
            listOf("lsp", "--config", "/work/target.yaml", "--core", "cm7"),
            SigoLspServerSupportProvider.buildLspArgs("/work/target.yaml", "cm7", null, null),
        )
        assertEquals(
            listOf("lsp", "--cpu", "mps2an500", "--float", "hardfp"),
            SigoLspServerSupportProvider.buildLspArgs(null, null, "mps2an500", "hardfp"),
        )
        assertEquals(
            listOf("lsp"),
            SigoLspServerSupportProvider.buildLspArgs(null, null, null, null),
        )
    }

    @Test
    fun extractsNativeCImportAliases() {
        val src = """
            package main

            import (
                "c/stdio"
                lwipc "c/./lwip_headers.h"
                _ "c/stdint"
            )
        """.trimIndent()
        assertTrue(SigoCInteropHighlightFilter.hasNativeCImport(src))
        assertEquals(setOf("stdio", "lwipc"), SigoCInteropHighlightFilter.nativeCImportAliases(src))
    }

    @Test
    fun suppressesCInteropFalsePositivesOnly() {
        val cSrc = """
            package main

            import (
                "c/stdio"
                pkt "c/./packet.h"
            )

            func use(p *pkt.header) {
                _ = p.type
                h := pkt.header{type: 1}
                n, err := stdio.snprintf(nil, 0, "hi")
                _, _ = h, n
                _ = err
            }
        """.trimIndent()

        // Unresolved virtual c/ import
        val importOffset = cSrc.indexOf("\"c/stdio\"")
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Cannot resolve file 'c/stdio'",
                cSrc,
                importOffset,
            ),
        )

        // Keyword C selector `p.type`
        val dotTypeOffset = cSrc.indexOf("p.type") + 2
        assertTrue(SigoCInteropHighlightFilter.isKeywordCAccessorAt(cSrc, dotTypeOffset))
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "<identifier> expected, got 'type'",
                cSrc,
                dotTypeOffset,
            ),
        )

        // Keyword C composite literal field `type: 1`
        val litTypeOffset = cSrc.indexOf("type: 1")
        assertTrue(SigoCInteropHighlightFilter.isKeywordCAccessorAt(cSrc, litTypeOffset))
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Unexpected 'type'",
                cSrc,
                litTypeOffset,
            ),
        )

        // 2-value errno call on C function
        val callOffset = cSrc.indexOf("stdio.snprintf")
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Assignment count mismatch: 2 = 1",
                cSrc,
                callOffset,
            ),
        )

        // Unexported C symbol
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Cannot refer to unexported name stdio.snprintf",
                cSrc,
                callOffset,
            ),
        )

        // Regular Go file without `"c/..."` import: must NOT suppress normal errors.
        val regularGo = """
            package main

            func bad() {
                x := unknownVar
                _ = x
            }
        """.trimIndent()
        val unknownOffset = regularGo.indexOf("unknownVar")
        assertFalse(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Unresolved reference 'unknownVar'",
                regularGo,
                unknownOffset,
            ),
        )
    }

    @Test
    fun bundledSchemaIncludesCModules() {
        val stream = javaClass.getResourceAsStream("/sigo/target.schema.json")
        assertTrue("target.schema.json resource missing", stream != null)
        val text = stream!!.bufferedReader().use { it.readText() }
        assertTrue(text.contains("\"cModules\""))
        assertTrue(text.contains("\"includeDirs\""))
        assertTrue(text.contains("\"cflags\""))
        assertTrue(text.contains("\"libs\""))
    }
}

class SigoCInteropDirectiveTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        myFixture.enableInspections(SigoDirectiveInspection())
    }

    fun testClibAndCflagDirectivesLoadedAndAccepted() {
        val directives = SigoDirectives.getInstance()
        assertNotNull("clib directive missing from directives.json", directives.find("sigo", "clib"))
        assertNotNull("cflag directive missing from directives.json", directives.find("sigo", "cflag"))

        myFixture.configureByText(
            "c_pkg.go",
            """
            package net

            //sigo:clib lwip mbedtls
            //sigo:cflag -DLWIP_IPV4=1

            func initNet() {}
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, true)
    }
}
