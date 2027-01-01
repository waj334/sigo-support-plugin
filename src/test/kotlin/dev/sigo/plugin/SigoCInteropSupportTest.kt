package dev.sigo.plugin

import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoTypeReferenceExpression
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.lang.SigoCInteropHighlightFilter
import dev.sigo.plugin.lang.SigoCStubGotoDeclarationHandler
import dev.sigo.plugin.lang.SigoCStubService
import dev.sigo.plugin.lang.SigoDirectiveInspection
import dev.sigo.plugin.lang.SigoDirectives
import dev.sigo.plugin.lsp.SigoLspServerSupportProvider
import dev.sigo.plugin.sigoc.CStubEntry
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
            """{"sigoc":"0.2.0","ideInterface":1,"capabilities":["lsp","fmt","cimport","cstubs"]}""",
        )!!
        assertTrue(withCaps.hasLsp)
        assertTrue(withCaps.hasFmt)
        assertTrue(withCaps.hasCImport)
        assertTrue(withCaps.hasCStubs)

        val legacy = Sigoc.decodeOrNull(
            IdeVersion::class.java,
            """{"sigoc":"0.1.0","ideInterface":1}""",
        )!!
        assertFalse(legacy.hasLsp)
        assertFalse(legacy.hasFmt)
        assertFalse(legacy.hasCImport)
        assertFalse(legacy.hasCStubs)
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
                lwipc "c/./lwip_headers.h"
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

        // Unresolved virtual c/ import (real GoLand GoBundle messages)
        val importOffset = cSrc.indexOf("lwip_headers.h")
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Cannot resolve symbol 'lwip_headers.h'",
                cSrc,
                importOffset,
            ),
        )
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Unused import",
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

        // Unexported C symbols (real GoLand GoBundle messages)
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Cannot use the unexported function 'snprintf' in the current package",
                cSrc,
                callOffset,
            ),
        )
        assertTrue(
            SigoCInteropHighlightFilter.shouldSuppress(
                "Cannot assign a value to the unexported field 'mtu'",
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

class SigoCInteropHighlightingTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            SigoCStubService.getInstance(project).clearTestStubs()
        } finally {
            super.tearDown()
        }
    }

    private fun registerLwipTestStub(): com.intellij.psi.PsiFile {
        val headerPsi = myFixture.addFileToProject(
            "lwip/lwip_headers.h",
            """
            #ifndef LWIP_HEADERS_H
            #define LWIP_HEADERS_H
            /* line 3: struct pbuf */
            struct pbuf { unsigned short tot_len; unsigned char type; };
            /* line 5: pbuf_alloc */
            struct pbuf *pbuf_alloc(int layer, unsigned short len, int typ);
            #endif
            """.trimIndent(),
        )
        val headerUrl = headerPsi.virtualFile.url

        val stubPsi = myFixture.addFileToProject(
            "cstubs/lwip_headers/cstub_generated.go",
            """
            // Code generated by sigoc ide cstubs; DO NOT EDIT.
            //sigo:ckeyword field pbuf.type uint8 | $headerUrl:4
            package lwip_headers

            import "unsafe"

            var _ unsafe.Pointer

            type err_t = int8
            type pbuf_layer = int32
            type pbuf_type = int32

            type ip4_addr struct {
            	addr uint32
            }

            type ip4_addr_t = ip4_addr
            type ip_addr_t = ip4_addr_t

            // C struct pbuf · size=16 B, align=4 B
            //sigo:cheader $headerUrl:4
            type pbuf struct {
            	tot_len uint16
            }

            type netif struct {
            	ip_addr    ip_addr_t
            	mtu        uint16
            	flags      uint8
            	hwaddr_len uint8
            	hwaddr     [6]uint8
            	state      unsafe.Pointer
            }

            type tcp_pcb struct {
            	local_ip   ip_addr_t
            	local_port uint16
            	snd_buf    uint16
            }

            type tcp_recv_fn = func(arg unsafe.Pointer, tpcb *tcp_pcb, p *pbuf, err err_t) err_t

            const PBUF_TRANSPORT = 0
            const PBUF_RAM = 0
            const NETIF_FLAG_UP = 1
            const sizeof_struct_netif = 64

            //sigo:cheader $headerUrl:6
            func pbuf_alloc(layer pbuf_layer, length uint16, typ pbuf_type) *pbuf {
            	var _sigo_ret *pbuf
            	return _sigo_ret
            }

            func tcp_recv(pcb *tcp_pcb, recv tcp_recv_fn) {}

            func calloc(nmemb uintptr, size uintptr) unsafe.Pointer {
            	var _sigo_ret unsafe.Pointer
            	return _sigo_ret
            }
            """.trimIndent(),
        )

        SigoCStubService.getInstance(project).registerStubForTests(
            importerDir = null,
            entry = CStubEntry(
                importPath = "c/./lwip_headers.h",
                packageName = "lwip_headers",
                stubDir = stubPsi.virtualFile.parent.url,
                stubFile = stubPsi.virtualFile.url,
                headerFile = headerUrl,
            ),
        )
        return headerPsi
    }

    fun testLwipStyleCInteropHasZeroFalseErrorsAndKeepsRealGoErrors() {
        registerLwipTestStub()

        val lwipFile = myFixture.addFileToProject(
            "lwip/lwip.go",
            """
            package lwip

            //sigo:clib lwip

            import (
            	lwipc "c/./lwip_headers.h"
            	"unsafe"
            )

            type netif lwipc.netif
            type packetBuffer lwipc.pbuf
            type tcpControlBlock lwipc.tcp_pcb
            type netifFlag uint8

            const (
            	pbufTransport = lwipc.PBUF_TRANSPORT
            	pbufRam       = lwipc.PBUF_RAM
            	flagUp        = lwipc.NETIF_FLAG_UP
            )

            func (n *netif) raw() *lwipc.netif { return (*lwipc.netif)(n) }

            func (n *netif) IP4Addr() [4]byte {
            	addr := n.raw().ip_addr.addr
            	return [4]byte{byte(addr), byte(addr >> 8), byte(addr >> 16), byte(addr >> 24)}
            }

            func (n *netif) Setup(mac [6]byte) {
            	r := n.raw()
            	r.mtu = 1500
            	r.flags = flagUp
            	r.hwaddr_len = 6
            	for i := 0; i < 6; i++ {
            		r.hwaddr[i] = mac[i]
            	}
            }

            func newBuf(n uint16) *packetBuffer {
            	return (*packetBuffer)(lwipc.pbuf_alloc(lwipc.pbuf_layer(pbufTransport), n, lwipc.pbuf_type(pbufRam)))
            }

            func (p *packetBuffer) TotalLen() uint16 { return (*lwipc.pbuf)(p).tot_len }

            func (pcb *tcpControlBlock) SetRecv(fn unsafe.Pointer) {
            	lwipc.tcp_recv((*lwipc.tcp_pcb)(pcb), fn)
            }

            func allocNetif() *netif {
            	return (*netif)(lwipc.calloc(1, lwipc.sizeof_struct_netif))
            }

            func useErrno(n uint16) (*lwipc.pbuf, error) {
            	p, err := lwipc.pbuf_alloc(0, n, 0)
            	return p, err
            }

            func realGoErrorCheck() {
            	<error descr="The 'break' statement is outside 'for', 'select', or 'switch' statements">break</error>
            }
            """.trimIndent(),
        )
        myFixture.configureFromExistingVirtualFile(lwipFile.virtualFile)
        myFixture.checkHighlighting(true, false, false)

        // Verify GoLand's PSI genuinely resolved C types, funcs, consts, and nested fields into cstub_generated.go.
        val stubService = SigoCStubService.getInstance(project)
        val typeRefs = PsiTreeUtil.findChildrenOfType(myFixture.file, GoTypeReferenceExpression::class.java)
        val netifTypeRef = typeRefs.firstOrNull { it.text == "lwipc.netif" }
        assertNotNull("Expected lwipc.netif type reference", netifTypeRef)
        assertTrue("lwipc.netif should resolve to cstub_generated.go", stubService.isCStubElement(netifTypeRef!!.resolve()))

        val exprRefs = PsiTreeUtil.findChildrenOfType(myFixture.file, GoReferenceExpression::class.java)
        for (exprText in listOf("lwipc.PBUF_TRANSPORT", "lwipc.pbuf_alloc", "r.mtu", "n.raw().ip_addr.addr")) {
            val ref = exprRefs.firstOrNull { it.text == exprText }
            assertNotNull("Expected reference $exprText", ref)
            assertTrue("$exprText should resolve to cstub_generated.go", stubService.isCStubElement(ref!!.resolve()))
        }

        // Cross-file usage in sibling tcp.go without its own "c/..." import.
        val tcpFile = myFixture.addFileToProject(
            "lwip/tcp.go",
            """
            package lwip

            func readTotal(p *packetBuffer, n *netif) (uint16, [4]byte) {
            	return p.TotalLen(), n.IP4Addr()
            }
            """.trimIndent(),
        )
        myFixture.configureFromExistingVirtualFile(tcpFile.virtualFile)
        myFixture.checkHighlighting(true, false, false)
    }

    fun testGotoDeclarationJumpsToCHeaderLine() {
        val headerPsi = registerLwipTestStub()
        val goFile = myFixture.addFileToProject(
            "lwip/nav.go",
            """
            package lwip

            import lwipc "c/./lwip_headers.h"

            func alloc() *lwipc.pbuf {
            	return lwipc.pbuf_<caret>alloc(0, 64, 0)
            }
            """.trimIndent(),
        )
        myFixture.configureFromExistingVirtualFile(goFile.virtualFile)
        val elem = myFixture.file.findElementAt(myFixture.caretOffset)
        assertNotNull(elem)

        val handler = SigoCStubGotoDeclarationHandler()
        val targets = handler.getGotoDeclarationTargets(elem, myFixture.caretOffset, myFixture.editor)
        assertNotNull("Expected goto-declaration handler to redirect to C header", targets)
        assertTrue(targets!!.isNotEmpty())
        assertEquals(headerPsi.virtualFile, targets[0].containingFile.virtualFile)
        val doc = myFixture.getDocument(headerPsi)!!
        val line1Based = doc.getLineNumber(targets[0].textOffset) + 1
        assertEquals(6, line1Based)
    }
}
