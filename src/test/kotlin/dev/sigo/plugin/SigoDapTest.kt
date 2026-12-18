package dev.sigo.plugin

import com.google.gson.JsonObject
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.debug.DapClient
import dev.sigo.plugin.debug.peripherals.PeripheralMap
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.int
import dev.sigo.plugin.sigoc.str
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Debugs a QEMU example through `sigoc dap` with the plugin's DAP client.
 * Runs when SIGOC names the executable and SIGO_EXAMPLE a project whose
 * target.yaml programs QEMU; otherwise it passes trivially.
 */
class SigoDapTest : BasePlatformTestCase() {
    private val sigoc = System.getenv("SIGOC")?.takeIf { Files.isRegularFile(Paths.get(it)) }
    private val example = System.getenv("SIGO_EXAMPLE")?.let { Paths.get(it) }
        ?.takeIf { Files.readString(it.resolve("target.yaml")).contains("programmer: qemu") }

    override fun setUp() {
        super.setUp()
        sigoc?.let { SigoSettings.getInstance().sigocPath = it }
    }

    override fun tearDown() {
        try {
            SigoSettings.getInstance().sigocPath = ""
        } finally {
            super.tearDown()
        }
    }

    fun testLaunchStopAndInspect() {
        sigoc ?: return
        val dir = example ?: return
        val process = Sigoc.commandLine(dir, "dap").createProcess()
        val events = LinkedBlockingQueue<Pair<String, JsonObject>>()
        val client = DapClient(process.inputStream, process.outputStream, { e, b -> events.put(e to b) })
        client.start()
        try {
            fun await(name: String): JsonObject {
                val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3)
                while (System.nanoTime() < deadline) {
                    val (event, body) = events.poll(1, TimeUnit.SECONDS) ?: continue
                    if (event == name) return body
                }
                fail("no $name event")
                error("unreachable")
            }

            client.request("initialize", mapOf("adapterID" to "sigo", "linesStartAt1" to true)).get(30, TimeUnit.SECONDS)
            val launch = client.request("launch", mapOf("args" to listOf("target.yaml"), "cwd" to dir.toString()))
            await("initialized")
            val fbp = client.request("setFunctionBreakpoints", mapOf("breakpoints" to listOf(mapOf("name" to "main.main"))))
                .get(30, TimeUnit.SECONDS)
            assertTrue(fbp.toString(), fbp.getAsJsonArray("breakpoints")[0].asJsonObject.get("verified").asBoolean)
            client.request("configurationDone").get(30, TimeUnit.SECONDS)
            launch.get(60, TimeUnit.SECONDS)

            val stop = await("stopped")
            assertEquals("breakpoint", stop.str("reason"))
            val frames = client.request("stackTrace", mapOf("threadId" to stop.int("threadId"), "levels" to 1))
                .get(30, TimeUnit.SECONDS).getAsJsonArray("stackFrames")
            assertEquals("main.main", frames[0].asJsonObject.str("name"))
            val threads = client.request("threads").get(30, TimeUnit.SECONDS).getAsJsonArray("threads")
            assertTrue(threads.toString(), threads.any { it.asJsonObject.str("name").startsWith("main.main [") })

            // The peripheral register map, and a core register read through it.
            val map = PeripheralMap.parse(client.request("sigo/peripherals").get(120, TimeUnit.SECONDS))
            val scb = map.peripherals.first { it.name == "SCB" }
            assertTrue(scb.core)
            val cpuid = scb.registers.first { it.name == "CPUID" }
            val values = client.request("sigo/readRegisters", mapOf("registers" to listOf(mapOf("address" to cpuid.address, "size" to cpuid.size))))
                .get(30, TimeUnit.SECONDS).getAsJsonArray("values")
            val value = values[0].asJsonObject
            assertTrue(value.toString(), value.has("value"))
            // ARM's implementer code.
            assertEquals(value.toString(), 0x41L, value.get("value").asLong ushr 24)

            client.request("disconnect", mapOf("terminateDebuggee" to true)).get(30, TimeUnit.SECONDS)
        } finally {
            process.outputStream.close()
            if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }
}
