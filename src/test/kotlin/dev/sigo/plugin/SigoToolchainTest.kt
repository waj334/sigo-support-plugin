package dev.sigo.plugin

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.settings.ToolchainMode
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.toolchain.GitHubAsset
import dev.sigo.plugin.toolchain.GitHubRelease
import dev.sigo.plugin.toolchain.HostPlatform
import dev.sigo.plugin.toolchain.InstalledToolchain
import dev.sigo.plugin.toolchain.SigoReleaseClient
import dev.sigo.plugin.toolchain.SigoToolchainManager
import dev.sigo.plugin.toolchain.SigoVersion
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SigoToolchainTest : BasePlatformTestCase() {
    private lateinit var tempDir: Path
    private lateinit var prevToolchainsDir: Path
    private lateinit var prevReleaseClient: SigoReleaseClient
    private lateinit var prevPlatformProvider: () -> HostPlatform?
    private lateinit var prevClock: () -> Long

    override fun setUp() {
        super.setUp()
        tempDir = FileUtil.createTempDirectory("sigo-toolchain-test", null).toPath()
        val mgr = SigoToolchainManager.getInstance()
        prevToolchainsDir = mgr.toolchainsDir
        prevReleaseClient = mgr.releaseClient
        prevPlatformProvider = mgr.hostPlatformProvider
        prevClock = mgr.clock
        mgr.toolchainsDir = tempDir.resolve("toolchains")
        resetSettings()
    }

    override fun tearDown() {
        try {
            resetSettings()
            val mgr = SigoToolchainManager.getInstance()
            mgr.toolchainsDir = prevToolchainsDir
            mgr.releaseClient = prevReleaseClient
            mgr.hostPlatformProvider = prevPlatformProvider
            mgr.clock = prevClock
            FileUtil.delete(tempDir)
        } finally {
            super.tearDown()
        }
    }

    private fun resetSettings() {
        val s = SigoSettings.getInstance()
        s.toolchainMode = ToolchainMode.LOCAL
        s.managedVersion = ""
        s.sigocPath = ""
        s.checkUpdates = true
        s.autoUpdateNightly = false
        s.dismissedUpdateVersion = ""
        s.lastUpdateCheckMillis = 0L
    }

    fun testSemverParsingAndComparison() {
        val v010 = SigoVersion.parse("v0.1.0")!!
        val v020rc1 = SigoVersion.parse("v0.2.0-rc.1")!!
        val v020rc2 = SigoVersion.parse("0.2.0-rc.2")!!
        val v020rc10 = SigoVersion.parse("v0.2.0-rc.10")!!
        val v020 = SigoVersion.parse("v0.2.0")!!
        val v100 = SigoVersion.parse("v1.0.0+meta")!!

        assertTrue(v010 < v020rc1)
        assertTrue(v020rc1 < v020rc2)
        assertTrue(v020rc2 < v020rc10)
        assertTrue(v020rc10 < v020)
        assertTrue(v020 < v100)
        assertTrue(v020rc1.isPrerelease)
        assertFalse(v020.isPrerelease)

        assertNull(SigoVersion.parse("nightly"))
        assertNull(SigoVersion.parse("dev"))
        assertNull(SigoVersion.parse("dev-abc1234"))
        assertNull(SigoVersion.parse(""))
    }

    fun testFindReleaseUpdateRules() {
        val linux = HostPlatform("linux", "amd64")
        val releases = listOf(
            release("nightly", prerelease = true, platform = linux, name = "Nightly (2026-12-26 · abcdef0)"),
            release("v0.3.0-rc.1", prerelease = true, platform = linux),
            release("v0.2.0", prerelease = false, platform = linux),
            release("v0.1.0", prerelease = false, platform = linux),
            release("v0.9.0", prerelease = false, draft = true, platform = linux),
            release("v0.5.0", prerelease = false, platform = HostPlatform("darwin", "arm64")),
        )

        // Stable release v0.1.0 sees v0.2.0 (ignores draft, prerelease, nightly, and wrong-platform v0.5.0).
        assertEquals("v0.2.0", SigoToolchainManager.findReleaseUpdate("v0.1.0", releases, linux)?.tagName)
        assertNull(SigoToolchainManager.findReleaseUpdate("v0.2.0", releases, linux))

        // Prerelease sees newer prerelease or stable, never nightly.
        assertEquals("v0.3.0-rc.1", SigoToolchainManager.findReleaseUpdate("v0.2.0-rc.1", releases, linux)?.tagName)
        assertNull(SigoToolchainManager.findReleaseUpdate("v0.3.0-rc.1", releases, linux))

        // Nightly and dev never produce a release update notification.
        assertNull(SigoToolchainManager.findReleaseUpdate("nightly", releases, linux))
        assertNull(SigoToolchainManager.findReleaseUpdate("dev", releases, linux))
    }

    fun testNightlyUpdateDetection() {
        val linux = HostPlatform("linux", "amd64")
        val installed = InstalledToolchain(
            tag = "nightly",
            name = "Nightly (2026-12-25 · 1111111)",
            nightly = true,
            assetName = "sigo-nightly-linux-amd64.tar.gz",
            assetUpdatedAt = "2026-12-25T04:00:00Z",
        )
        val sameRemote = release(
            "nightly",
            prerelease = true,
            platform = linux,
            name = "Nightly (2026-12-25 · 1111111)",
            updatedAt = "2026-12-25T04:00:00Z",
        )
        val newerRemote = release(
            "nightly",
            prerelease = true,
            platform = linux,
            name = "Nightly (2026-12-26 · 2222222)",
            updatedAt = "2026-12-26T04:00:00Z",
        )

        assertFalse(SigoToolchainManager.isNightlyUpdateAvailable(installed, sameRemote, linux))
        assertTrue(SigoToolchainManager.isNightlyUpdateAvailable(installed, newerRemote, linux))
    }

    fun testInstallFromTarGzAndZipAndChecksumVerification() {
        val mgr = SigoToolchainManager.getInstance()

        // 1. Linux tar.gz with top-level wrapper folder sigo-v0.1.0-linux-amd64/
        val linux = HostPlatform("linux", "amd64")
        mgr.hostPlatformProvider = { linux }
        val tarFile = tempDir.resolve("sigo-v0.1.0-linux-amd64.tar.gz")
        createTarGz(tarFile, mapOf(
            "sigo-v0.1.0-linux-amd64/bin/sigoc" to "#!/bin/sh\necho ok\n",
            "sigo-v0.1.0-linux-amd64/src/index.yaml" to "packages: []\n",
        ))
        val tarSha = SigoToolchainManager.computeSha256(tarFile)
        val linuxRel = release("v0.1.0", prerelease = false, platform = linux)

        // Checksum mismatch must fail and leave nothing installed.
        try {
            mgr.installFromArchive(linuxRel, tarFile, expectedSha256 = "0".repeat(64), activate = true)
            fail("expected checksum mismatch failure")
        } catch (_: IOException) {
            // expected
        }
        assertNull(mgr.executableFor("v0.1.0"))

        // Matching checksum succeeds, unwraps directory, activates managed mode, and sets SIGOROOT.
        val installedLinux = mgr.installFromArchive(linuxRel, tarFile, expectedSha256 = tarSha, activate = true)
        assertEquals("v0.1.0", installedLinux.tag)
        val exe = mgr.executableFor("v0.1.0")
        assertNotNull(exe)
        assertEquals(ToolchainMode.MANAGED, SigoSettings.getInstance().toolchainMode)
        assertEquals("v0.1.0", SigoSettings.getInstance().managedVersion)
        assertEquals(exe, Sigoc.locate())
        assertEquals(exe!!.parent.parent, Sigoc.managedRoot())
        assertEquals(exe.parent.parent.toString(), Sigoc.commandLine(null, "version").environment["SIGOROOT"])
        assertTrue(Files.isRegularFile(exe.parent.parent.resolve("src/index.yaml")))

        // Uninstall removes files and falls back to LOCAL mode.
        mgr.uninstall("v0.1.0")
        assertNull(mgr.executableFor("v0.1.0"))
        assertEquals(ToolchainMode.LOCAL, SigoSettings.getInstance().toolchainMode)
        assertEquals("", SigoSettings.getInstance().managedVersion)

        // 2. Windows zip with bin/sigoc.exe directly at root (no wrapper folder).
        val win = HostPlatform("windows", "amd64")
        mgr.hostPlatformProvider = { win }
        val zipFile = tempDir.resolve("sigo-v0.2.0-windows-amd64.zip")
        createZip(zipFile, mapOf(
            "bin/sigoc.exe" to "MZ-stub",
            "src/index.yaml" to "packages: []\n",
        ))
        val winRel = release("v0.2.0", prerelease = false, platform = win)
        val installedWin = mgr.installFromArchive(winRel, zipFile, expectedSha256 = SigoToolchainManager.computeSha256(zipFile), activate = false)
        assertEquals("v0.2.0", installedWin.tag)
        assertNotNull(mgr.executableFor("v0.2.0"))
        assertTrue(mgr.executableFor("v0.2.0")!!.fileName.toString() == "sigoc.exe")
    }

    fun testEtagCachingAndNightlyNeverNotifies() {
        val linux = HostPlatform("linux", "amd64")
        val tarFile = tempDir.resolve("sigo-nightly-linux-amd64.tar.gz")
        createTarGz(tarFile, mapOf(
            "sigo-nightly-linux-amd64/bin/sigoc" to "#!/bin/sh\necho nightly-v2\n",
        ))
        val tarBytes = Files.readAllBytes(tarFile)
        val tarSha = SigoToolchainManager.computeSha256(tarFile)

        val apiHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val releasesJson = """
            [
              {
                "tag_name": "nightly",
                "name": "Nightly (2026-12-26 · 2222222)",
                "prerelease": true,
                "draft": false,
                "published_at": "2026-12-26T04:00:00Z",
                "html_url": "$baseUrl/releases/nightly",
                "assets": [
                  {
                    "name": "sigo-nightly-linux-amd64.tar.gz",
                    "size": ${tarBytes.size},
                    "browser_download_url": "$baseUrl/download/sigo-nightly-linux-amd64.tar.gz",
                    "updated_at": "2026-12-26T04:00:00Z"
                  },
                  {
                    "name": "sigo-nightly-linux-amd64.tar.gz.sha256",
                    "size": 96,
                    "browser_download_url": "$baseUrl/download/sigo-nightly-linux-amd64.tar.gz.sha256",
                    "updated_at": "2026-12-26T04:00:00Z"
                  }
                ]
              },
              {
                "tag_name": "v0.2.0",
                "name": "v0.2.0",
                "prerelease": false,
                "draft": false,
                "published_at": "2026-12-26T01:00:00Z",
                "html_url": "$baseUrl/releases/v0.2.0",
                "assets": [
                  {
                    "name": "sigo-v0.2.0-linux-amd64.tar.gz",
                    "size": ${tarBytes.size},
                    "browser_download_url": "$baseUrl/download/sigo-nightly-linux-amd64.tar.gz",
                    "updated_at": "2026-12-26T01:00:00Z"
                  }
                ]
              }
            ]
        """.trimIndent()

        server.createContext("/releases") { ex ->
            apiHits.incrementAndGet()
            val ifNoneMatch = ex.requestHeaders.getFirst("If-None-Match")
            if (ifNoneMatch == "\"etag-v1\"") {
                ex.sendResponseHeaders(304, -1)
            } else {
                val bytes = releasesJson.toByteArray()
                ex.responseHeaders.add("ETag", "\"etag-v1\"")
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.createContext("/download/sigo-nightly-linux-amd64.tar.gz") { ex ->
            ex.sendResponseHeaders(200, tarBytes.size.toLong())
            ex.responseBody.use { it.write(tarBytes) }
            ex.close()
        }
        server.createContext("/download/sigo-nightly-linux-amd64.tar.gz.sha256") { ex ->
            val bytes = "$tarSha  sigo-nightly-linux-amd64.tar.gz\n".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        server.start()
        try {
            val client = SigoReleaseClient(releasesUrl = "$baseUrl/releases", cacheTtlMillis = 0L)
            val first = client.fetchReleases(forceRefresh = true)
            assertEquals(2, first.size)
            val second = client.fetchReleases(forceRefresh = true)
            assertEquals(2, second.size)
            assertEquals(2, apiHits.get())

            val mgr = SigoToolchainManager.getInstance()
            mgr.hostPlatformProvider = { linux }
            mgr.releaseClient = client

            // Install an older nightly locally.
            val oldNightlyRel = release(
                "nightly",
                prerelease = true,
                platform = linux,
                name = "Nightly (2026-12-25 · 1111111)",
                updatedAt = "2026-12-25T04:00:00Z",
            )
            mgr.installFromArchive(oldNightlyRel, tarFile, activate = true)

            val received = CopyOnWriteArrayList<Notification>()
            val conn = project.messageBus.connect(testRootDisposable)
            conn.subscribe(Notifications.TOPIC, object : Notifications {
                override fun notify(notification: Notification) {
                    received += notification
                }
            })

            // With autoUpdateNightly = false, background check does NOT notify about new nightly builds.
            SigoSettings.getInstance().autoUpdateNightly = false
            mgr.checkForUpdatesSync(project, manual = false)
            assertTrue("Nightly must not notify on new build, got: ${received.map { it.content }}", received.isEmpty())
            assertEquals("Nightly (2026-12-25 · 1111111)", mgr.installed("nightly")?.name)

            // With autoUpdateNightly = true, background check silently downloads & installs the new nightly without notifying.
            SigoSettings.getInstance().autoUpdateNightly = true
            mgr.checkForUpdatesSync(project, manual = false)
            assertTrue("Nightly auto-update must stay silent, got: ${received.map { it.content }}", received.isEmpty())
            assertEquals("Nightly (2026-12-26 · 2222222)", mgr.installed("nightly")?.name)
            assertEquals("2026-12-26T04:00:00Z", mgr.installed("nightly")?.assetUpdatedAt)

            // Switching to managed stable v0.1.0 DOES notify that v0.2.0 is available.
            val v010Rel = release("v0.1.0", prerelease = false, platform = linux)
            mgr.installFromArchive(v010Rel, tarFile, activate = true)
            mgr.checkForUpdatesSync(project, manual = false)
            assertTrue("Expected release update notification", received.any { "v0.2.0" in it.content })
        } finally {
            server.stop(0)
        }
    }

    private fun release(
        tag: String,
        prerelease: Boolean,
        platform: HostPlatform,
        draft: Boolean = false,
        name: String = tag,
        updatedAt: String = "2026-12-26T00:00:00Z",
    ): GitHubRelease {
        val fileName = "sigo-$tag${platform.suffix}"
        return GitHubRelease(
            tagName = tag,
            name = name,
            prerelease = prerelease,
            draft = draft,
            publishedAt = updatedAt,
            htmlUrl = "https://github.com/waj334/sigo/releases/tag/$tag",
            assets = listOf(
                GitHubAsset(
                    name = fileName,
                    size = 1024L,
                    browserDownloadUrl = "https://example.invalid/$fileName",
                    updatedAt = updatedAt,
                ),
            ),
        )
    }

    private fun createTarGz(out: Path, entries: Map<String, String>) {
        Files.newOutputStream(out).use { fos ->
            GZIPOutputStream(fos).use { gzos ->
                TarArchiveOutputStream(gzos).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    for ((path, content) in entries) {
                        val bytes = content.toByteArray()
                        val entry = TarArchiveEntry(path)
                        entry.size = bytes.size.toLong()
                        if (path.contains("/bin/")) entry.mode = 0b111_101_101 // 0755
                        tar.putArchiveEntry(entry)
                        tar.write(bytes)
                        tar.closeArchiveEntry()
                    }
                }
            }
        }
    }

    private fun createZip(out: Path, entries: Map<String, String>) {
        Files.newOutputStream(out).use { fos ->
            ZipOutputStream(fos).use { zip ->
                for ((path, content) in entries) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
        }
    }
}
