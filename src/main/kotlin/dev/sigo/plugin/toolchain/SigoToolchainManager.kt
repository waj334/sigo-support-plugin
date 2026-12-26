package dev.sigo.plugin.toolchain

import com.google.gson.GsonBuilder
import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.io.Decompressor
import com.intellij.util.io.HttpRequests
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.project.wizard.SigoNewProjectPanel
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.settings.ToolchainMode
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages downloaded SiGo toolchains (releases and nightly builds) under
 * `~/.sigo/toolchains/`, checks for stable release updates, and handles manual
 * or automatic nightly updates.
 */
@Service(Service.Level.APP)
class SigoToolchainManager {
    private val gson = GsonBuilder().setPrettyPrinting().create()

    /** Overridable for tests. */
    @Volatile
    internal var toolchainsDir: Path = defaultToolchainsDir()

    /** Overridable for tests. */
    @Volatile
    internal var releaseClient: SigoReleaseClient = SigoReleaseClient()

    /** Overridable for tests. */
    @Volatile
    internal var hostPlatformProvider: () -> HostPlatform? = HostPlatform::current

    /** Overridable for tests. */
    @Volatile
    internal var clock: () -> Long = System::currentTimeMillis

    private val installingTags = ConcurrentHashMap.newKeySet<String>()
    private val checkInFlight = AtomicBoolean(false)

    /** Returns all managed toolchains currently present under [toolchainsDir]. */
    fun listInstalled(): List<InstalledToolchain> {
        val dir = toolchainsDir
        if (!Files.isDirectory(dir)) return emptyList()
        val platform = hostPlatformProvider()
        val exeName = platform?.executableName ?: if (SystemInfo.isWindows) "sigoc.exe" else "sigoc"
        return try {
            Files.list(dir).use { stream ->
                stream.toList()
                    .filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }
                    .mapNotNull { readInstalled(it, exeName) }
                    .sortedWith(INSTALLED_COMPARATOR)
            }
        } catch (e: IOException) {
            LOG.warn("Failed to scan managed toolchains in $dir", e)
            emptyList()
        }
    }

    /** Returns metadata for the installed managed toolchain with [tag], or null. */
    fun installed(tag: String): InstalledToolchain? {
        val dir = directoryFor(tag) ?: return null
        val exeName = hostPlatformProvider()?.executableName ?: if (SystemInfo.isWindows) "sigoc.exe" else "sigoc"
        return readInstalled(dir, exeName)
    }

    /** Returns the managed toolchain root directory for [tag] if installed, or null. */
    fun rootFor(tag: String): Path? {
        val exe = executableFor(tag) ?: return null
        return exe.parent?.parent
    }

    /** Returns `<toolchainsDir>/<tag>/bin/sigoc(.exe)` if installed, or null. */
    fun executableFor(tag: String): Path? {
        val dir = directoryFor(tag) ?: return null
        val exeName = hostPlatformProvider()?.executableName ?: if (SystemInfo.isWindows) "sigoc.exe" else "sigoc"
        val exe = dir.resolve("bin").resolve(exeName)
        return exe.takeIf { Files.isRegularFile(it) }
    }

    /** Returns the directory path where [tag] is (or would be) installed. */
    fun directoryFor(tag: String): Path? {
        val safe = sanitizeDirName(tag) ?: return null
        return toolchainsDir.resolve(safe)
    }

    /** Fetches published releases from GitHub. */
    @Throws(IOException::class)
    fun fetchReleases(forceRefresh: Boolean = false): List<GitHubRelease> =
        releaseClient.fetchReleases(forceRefresh)

    /** Best-effort cleanup of stale `.tmp-*` / `.old-*` directories left by interrupted or Windows-locked updates. */
    fun cleanupStaleDirectories() {
        val dir = toolchainsDir
        if (!Files.isDirectory(dir)) return
        try {
            Files.list(dir).use { stream ->
                stream.toList().forEach { entry ->
                    val name = entry.fileName.toString()
                    if (name.startsWith(".old-") || name.startsWith(".tmp-")) {
                        deleteQuietly(entry)
                    }
                }
            }
        } catch (e: IOException) {
            LOG.debug("Cleanup of stale toolchain directories skipped", e)
        }
    }

    /**
     * Downloads, verifies (SHA-256), extracts, and installs [release] under
     * [toolchainsDir]. If [activate] is true, switches [SigoSettings] to this
     * managed toolchain and notifies listeners / open projects.
     */
    @Throws(IOException::class)
    fun install(
        release: GitHubRelease,
        indicator: ProgressIndicator?,
        activate: Boolean = true,
    ): InstalledToolchain {
        val tag = release.tagName.trim()
        val targetDir = directoryFor(tag)
            ?: throw IOException("Invalid release tag: $tag")
        val platform = hostPlatformProvider()
            ?: throw IOException("Unsupported host platform for managed SiGo downloads")
        val archiveAsset = platform.findArchiveAsset(release)
            ?: throw IOException(
                SigoBundle.message("toolchain.error.no.asset", release.displayName, "${platform.os}-${platform.arch}")
            )
        if (!installingTags.add(tag)) {
            throw IOException(SigoBundle.message("toolchain.error.already.installing", release.displayName))
        }

        val tmpDir = Files.createDirectories(toolchainsDir).resolve(".tmp-${sanitizeDirName(tag)}-${System.currentTimeMillis()}")
        try {
            Files.createDirectories(tmpDir)
            indicator?.checkCanceled()

            val archiveFile = tmpDir.resolve(archiveAsset.name)
            indicator?.text = SigoBundle.message("toolchain.progress.downloading", release.displayName)
            indicator?.isIndeterminate = false
            HttpRequests.request(archiveAsset.browserDownloadUrl)
                .userAgent(SigoReleaseClient.USER_AGENT)
                .connectTimeout(20_000)
                .readTimeout(60_000)
                .saveToFile(archiveFile, indicator)

            indicator?.checkCanceled()
            val expectedSha = platform.findChecksumAsset(release, archiveAsset)?.let { checksumAsset ->
                indicator?.text = SigoBundle.message("toolchain.progress.verifying", release.displayName)
                indicator?.isIndeterminate = true
                downloadExpectedSha256(checksumAsset.browserDownloadUrl)
            }
            val actualSha = computeSha256(archiveFile)
            if (expectedSha != null && !expectedSha.equals(actualSha, ignoreCase = true)) {
                throw IOException(SigoBundle.message("toolchain.error.checksum", archiveAsset.name, expectedSha, actualSha))
            }

            indicator?.checkCanceled()
            indicator?.text = SigoBundle.message("toolchain.progress.extracting", release.displayName)
            indicator?.isIndeterminate = true
            val extractedDir = tmpDir.resolve("extracted")
            Files.createDirectories(extractedDir)
            extractArchive(archiveFile, extractedDir, platform)

            val rootDir = resolveExtractedRoot(extractedDir, platform.executableName)
                ?: throw IOException(SigoBundle.message("toolchain.error.missing.binary", platform.executableName))
            ensureExecutables(rootDir, platform)

            val metadata = InstalledToolchain(
                tag = tag,
                name = release.name.ifBlank { tag },
                prerelease = release.prerelease,
                nightly = release.isNightly,
                assetName = archiveAsset.name,
                assetUpdatedAt = archiveAsset.updatedAt,
                publishedAt = release.publishedAt,
                htmlUrl = release.htmlUrl,
                sha256 = actualSha,
                installedAt = Instant.now().toString(),
                installDir = targetDir.toString(),
            )
            Files.writeString(rootDir.resolve(METADATA_FILE), gson.toJson(metadata))

            indicator?.text = SigoBundle.message("toolchain.progress.finalizing", release.displayName)
            swapIntoPlace(rootDir, targetDir, tag)

            val installed = readInstalled(targetDir, platform.executableName) ?: metadata
            if (activate) {
                activateManaged(tag)
            }
            return installed
        } finally {
            deleteQuietly(tmpDir)
            installingTags.remove(tag)
        }
    }

    /** Installs [release] from a local archive file (used by tests and offline installs). */
    @Throws(IOException::class)
    internal fun installFromArchive(
        release: GitHubRelease,
        archiveFile: Path,
        expectedSha256: String? = null,
        activate: Boolean = true,
    ): InstalledToolchain {
        val tag = release.tagName.trim()
        val targetDir = directoryFor(tag) ?: throw IOException("Invalid release tag: $tag")
        val platform = hostPlatformProvider() ?: throw IOException("Unsupported host platform")
        val actualSha = computeSha256(archiveFile)
        if (expectedSha256 != null && !expectedSha256.equals(actualSha, ignoreCase = true)) {
            throw IOException(SigoBundle.message("toolchain.error.checksum", archiveFile.fileName.toString(), expectedSha256, actualSha))
        }
        val tmpDir = Files.createDirectories(toolchainsDir).resolve(".tmp-${sanitizeDirName(tag)}-${System.currentTimeMillis()}")
        try {
            val extractedDir = tmpDir.resolve("extracted")
            Files.createDirectories(extractedDir)
            extractArchive(archiveFile, extractedDir, platform)
            val rootDir = resolveExtractedRoot(extractedDir, platform.executableName)
                ?: throw IOException(SigoBundle.message("toolchain.error.missing.binary", platform.executableName))
            ensureExecutables(rootDir, platform)

            val asset = platform.findArchiveAsset(release)
            val metadata = InstalledToolchain(
                tag = tag,
                name = release.name.ifBlank { tag },
                prerelease = release.prerelease,
                nightly = release.isNightly,
                assetName = asset?.name ?: archiveFile.fileName.toString(),
                assetUpdatedAt = asset?.updatedAt.orEmpty(),
                publishedAt = release.publishedAt,
                htmlUrl = release.htmlUrl,
                sha256 = actualSha,
                installedAt = Instant.now().toString(),
                installDir = targetDir.toString(),
            )
            Files.writeString(rootDir.resolve(METADATA_FILE), gson.toJson(metadata))
            swapIntoPlace(rootDir, targetDir, tag)
            val installed = readInstalled(targetDir, platform.executableName) ?: metadata
            if (activate) activateManaged(tag)
            return installed
        } finally {
            deleteQuietly(tmpDir)
        }
    }

    /** Uninstalls the managed toolchain for [tag]. If it was active, falls back to local mode. */
    @Throws(IOException::class)
    fun uninstall(tag: String) {
        val dir = directoryFor(tag) ?: return
        if (Files.exists(dir)) {
            deleteRecursively(dir)
            if (Files.exists(dir)) {
                throw IOException(SigoBundle.message("toolchain.error.uninstall", dir.toString()))
            }
        }
        val settings = SigoSettings.getInstance()
        if (settings.toolchainMode == ToolchainMode.MANAGED && settings.managedVersion == tag) {
            settings.toolchainMode = ToolchainMode.LOCAL
            settings.managedVersion = ""
            notifyToolchainChanged()
        }
    }

    /** Activates an already-installed managed toolchain and refreshes open SiGo projects. */
    fun activateManaged(tag: String) {
        val settings = SigoSettings.getInstance()
        settings.toolchainMode = ToolchainMode.MANAGED
        settings.managedVersion = tag
        notifyToolchainChanged()
    }

    /** Installs [release] asynchronously in a background task with progress UI. */
    fun installInBackground(
        project: Project?,
        release: GitHubRelease,
        activate: Boolean = true,
        quiet: Boolean = false,
        onComplete: ((InstalledToolchain?, Throwable?) -> Unit)? = null,
    ) {
        val title = if (release.isNightly && installed(release.tagName) != null) {
            SigoBundle.message("toolchain.task.updating.nightly")
        } else {
            SigoBundle.message("toolchain.task.installing", release.displayName)
        }
        object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val result = install(release, indicator, activate = activate)
                    if (!quiet) {
                        SigoNotifications.info(
                            project,
                            SigoBundle.message("toolchain.installed.notification", result.displayName),
                        )
                    }
                    onComplete?.invoke(result, null)
                } catch (e: com.intellij.openapi.progress.ProcessCanceledException) {
                    onComplete?.invoke(null, e)
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Failed to install SiGo ${release.tagName}", e)
                    if (!quiet) {
                        SigoNotifications.error(
                            project,
                            SigoBundle.message("toolchain.install.failed", release.displayName, e.message.orEmpty()),
                        )
                    }
                    onComplete?.invoke(null, e)
                }
            }
        }.queue()
    }

    /**
     * Runs a throttled background update check (or silent nightly auto-update).
     * Never shows an update-available notification for nightly builds.
     */
    fun checkForUpdatesInBackground(project: Project?, manual: Boolean = false) {
        val settings = SigoSettings.getInstance()
        val now = clock()
        if (!manual) {
            val isManagedNightly = settings.toolchainMode == ToolchainMode.MANAGED &&
                settings.managedVersion.equals(GitHubRelease.NIGHTLY_TAG, ignoreCase = true)
            if (isManagedNightly && !settings.autoUpdateNightly) return
            if (!isManagedNightly && !settings.checkUpdates) return
            if (now - settings.lastUpdateCheckMillis < UPDATE_CHECK_INTERVAL_MILLIS) return
        }
        if (!checkInFlight.compareAndSet(false, true)) return

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                cleanupStaleDirectories()
                checkForUpdatesSync(project, manual)
            } finally {
                checkInFlight.set(false)
            }
        }
    }

    internal fun checkForUpdatesSync(project: Project?, manual: Boolean) {
        val settings = SigoSettings.getInstance()
        val platform = hostPlatformProvider() ?: return
        val releases = try {
            fetchReleases(forceRefresh = manual)
        } catch (e: IOException) {
            LOG.info("SiGo release check failed: ${e.message}")
            if (manual) {
                SigoNotifications.warning(project, SigoBundle.message("toolchain.check.failed", e.message.orEmpty()))
            }
            return
        }
        settings.lastUpdateCheckMillis = clock()

        val isManagedNightly = settings.toolchainMode == ToolchainMode.MANAGED &&
            settings.managedVersion.equals(GitHubRelease.NIGHTLY_TAG, ignoreCase = true)

        if (isManagedNightly) {
            handleNightlyCheck(project, releases, platform, manual, settings.autoUpdateNightly)
            return
        }

        val currentTag = when (settings.toolchainMode) {
            ToolchainMode.MANAGED -> settings.managedVersion
            ToolchainMode.LOCAL -> detectLocalVersion()
        }

        if (currentTag.isNullOrBlank()) {
            if (manual) {
                val latest = findLatestStableRelease(releases, platform)
                if (latest != null) {
                    notifyReleaseAvailable(project, currentVersion = null, update = latest)
                } else {
                    SigoNotifications.info(project, SigoBundle.message("toolchain.check.no.releases"))
                }
            }
            return
        }

        val update = findReleaseUpdate(currentTag, releases, platform)
        if (update == null) {
            if (manual) {
                SigoNotifications.info(project, SigoBundle.message("toolchain.check.up.to.date", currentTag))
            }
            return
        }
        if (!manual && update.tagName == settings.dismissedUpdateVersion) return

        notifyReleaseAvailable(project, currentVersion = currentTag, update = update)
    }

    /**
     * Nightly never produces a "new build available" notification:
     * - When [manual] is true, downloads and installs the new nightly build (or says already up to date).
     * - When [autoUpdate] is true in background, silently downloads and installs the new nightly build.
     * - Otherwise does nothing.
     */
    private fun handleNightlyCheck(
        project: Project?,
        releases: List<GitHubRelease>,
        platform: HostPlatform,
        manual: Boolean,
        autoUpdate: Boolean,
    ) {
        val remoteNightly = releases.firstOrNull { it.isNightly && platform.findArchiveAsset(it) != null }
        if (remoteNightly == null) {
            if (manual) {
                SigoNotifications.warning(project, SigoBundle.message("toolchain.nightly.not.found"))
            }
            return
        }
        val current = installed(GitHubRelease.NIGHTLY_TAG)
        val hasNewer = current == null || isNightlyUpdateAvailable(current, remoteNightly, platform)
        if (!hasNewer) {
            if (manual) {
                SigoNotifications.info(project, SigoBundle.message("toolchain.nightly.up.to.date", current?.displayName ?: "Nightly"))
            }
            return
        }
        if (manual || autoUpdate) {
            installInBackground(project, remoteNightly, activate = true, quiet = !manual)
        }
    }

    private fun notifyReleaseAvailable(project: Project?, currentVersion: String?, update: GitHubRelease) {
        val message = if (currentVersion.isNullOrBlank()) {
            SigoBundle.message("toolchain.update.available.uninstalled", update.tagName)
        } else {
            SigoBundle.message("toolchain.update.available", update.tagName, currentVersion)
        }
        val notification = SigoNotifications.create(message, NotificationType.INFORMATION)
            .addAction(
                NotificationAction.createSimpleExpiring(SigoBundle.message("toolchain.update.action.install", update.tagName)) {
                    installInBackground(project, update, activate = true, quiet = false)
                }
            )
        if (update.htmlUrl.isNotBlank()) {
            notification.addAction(
                NotificationAction.createSimple(SigoBundle.message("toolchain.update.action.notes")) {
                    BrowserUtil.browse(update.htmlUrl)
                }
            )
        }
        notification.addAction(
            NotificationAction.createSimpleExpiring(SigoBundle.message("toolchain.update.action.skip", update.tagName)) {
                SigoSettings.getInstance().dismissedUpdateVersion = update.tagName
            }
        )
        notification.notify(project)
    }

    private fun detectLocalVersion(): String? {
        if (Sigoc.locate() == null) return null
        return try {
            Sigoc.ideVersion().sigoc.trim().takeIf { it.isNotEmpty() }
        } catch (e: SigocException) {
            LOG.debug("Could not query local sigoc version for update check", e)
            null
        }
    }

    /** Clears caches, notifies listeners, and reconfigures open configured SiGo projects. */
    fun notifyToolchainChanged() {
        SigoNewProjectPanel.invalidateCache()
        ApplicationManager.getApplication().messageBus
            .syncPublisher(SigoSettings.TOOLCHAIN_TOPIC)
            .changed()
        ProjectManager.getInstance().openProjects.forEach { project ->
            if (!project.isDisposed) {
                val svc = SigoProjectService.getInstance(project)
                svc.resetDoctorCheck()
                if (svc.isConfigured) {
                    svc.configure(quiet = true)
                }
            }
        }
    }

    private fun readInstalled(dir: Path, exeName: String): InstalledToolchain? {
        val exe = dir.resolve("bin").resolve(exeName)
        if (!Files.isRegularFile(exe)) return null
        val metaFile = dir.resolve(METADATA_FILE)
        if (Files.isRegularFile(metaFile)) {
            try {
                val parsed = gson.fromJson(Files.readString(metaFile), InstalledToolchain::class.java)
                if (parsed != null && parsed.tag.isNotBlank()) {
                    return parsed.copy(installDir = dir.toString())
                }
            } catch (e: Exception) {
                LOG.debug("Could not parse $metaFile", e)
            }
        }
        val tag = dir.fileName.toString()
        return InstalledToolchain(
            tag = tag,
            name = tag,
            nightly = tag.equals(GitHubRelease.NIGHTLY_TAG, ignoreCase = true),
            installDir = dir.toString(),
        )
    }

    private fun downloadExpectedSha256(url: String): String? {
        val text = HttpRequests.request(url)
            .userAgent(SigoReleaseClient.USER_AGENT)
            .connectTimeout(15_000)
            .readTimeout(20_000)
            .readString()
        return parseSha256(text)
    }

    private fun extractArchive(archiveFile: Path, destination: Path, platform: HostPlatform) {
        val name = archiveFile.fileName.toString().lowercase()
        when {
            name.endsWith(".zip") -> Decompressor.Zip(archiveFile).extract(destination)
            name.endsWith(".tar.gz") || name.endsWith(".tgz") -> Decompressor.Tar(archiveFile).extract(destination)
            platform.archiveExtension == "zip" -> Decompressor.Zip(archiveFile).extract(destination)
            else -> Decompressor.Tar(archiveFile).extract(destination)
        }
    }

    private fun resolveExtractedRoot(extractedDir: Path, exeName: String): Path? {
        if (Files.isRegularFile(extractedDir.resolve("bin").resolve(exeName))) {
            return extractedDir
        }
        val children = Files.list(extractedDir).use { it.toList() }
        val dirs = children.filter { Files.isDirectory(it) }
        if (dirs.size == 1 && Files.isRegularFile(dirs[0].resolve("bin").resolve(exeName))) {
            return dirs[0]
        }
        return null
    }

    private fun ensureExecutables(rootDir: Path, platform: HostPlatform) {
        if (platform.os == "windows") return
        val binDir = rootDir.resolve("bin")
        if (!Files.isDirectory(binDir)) return
        Files.list(binDir).use { stream ->
            stream.forEach { file ->
                if (Files.isRegularFile(file)) {
                    file.toFile().setExecutable(true, false)
                }
            }
        }
    }

    private fun swapIntoPlace(sourceDir: Path, targetDir: Path, tag: String) {
        var backupDir: Path? = null
        if (Files.exists(targetDir)) {
            backupDir = targetDir.parent.resolve(".old-${sanitizeDirName(tag)}-${System.currentTimeMillis()}")
            try {
                Files.move(targetDir, backupDir, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                throw IOException(SigoBundle.message("toolchain.error.replace.busy", targetDir.toString()), e)
            }
        }
        try {
            Files.move(sourceDir, targetDir, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            if (backupDir != null && Files.exists(backupDir) && !Files.exists(targetDir)) {
                runCatching { Files.move(backupDir, targetDir) }
            }
            throw e
        }
        if (backupDir != null) {
            deleteQuietly(backupDir)
        }
    }

    private fun deleteQuietly(path: Path) {
        runCatching { deleteRecursively(path) }
    }

    private fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    companion object {
        private val LOG = logger<SigoToolchainManager>()
        const val METADATA_FILE = ".sigo-managed.json"
        const val UPDATE_CHECK_INTERVAL_MILLIS = 6 * 60 * 60 * 1000L

        private val SHA256_REGEX = Regex("""\b([0-9a-fA-F]{64})\b""")

        private val INSTALLED_COMPARATOR = Comparator<InstalledToolchain> { a, b ->
            when {
                a.isNightly && !b.isNightly -> -1
                !a.isNightly && b.isNightly -> 1
                else -> {
                    val va = SigoVersion.parse(a.tag)
                    val vb = SigoVersion.parse(b.tag)
                    when {
                        va != null && vb != null -> vb.compareTo(va)
                        va != null -> -1
                        vb != null -> 1
                        else -> a.tag.compareTo(b.tag)
                    }
                }
            }
        }

        fun getInstance(): SigoToolchainManager = service()

        fun defaultToolchainsDir(): Path =
            Paths.get(System.getProperty("user.home"), ".sigo", "toolchains")

        internal fun sanitizeDirName(tag: String): String? {
            val trimmed = tag.trim()
            if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
            if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) return null
            return trimmed
        }

        internal fun parseSha256(text: String): String? =
            SHA256_REGEX.find(text.trim())?.groupValues?.get(1)?.lowercase()

        internal fun computeSha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * Returns whether [remote] nightly is a newer build than [installed].
         * Compares the host platform asset's `updated_at` timestamp (falling
         * back to release title when timestamps are absent).
         */
        fun isNightlyUpdateAvailable(
            installed: InstalledToolchain,
            remote: GitHubRelease,
            platform: HostPlatform,
        ): Boolean {
            val asset = platform.findArchiveAsset(remote) ?: return false
            if (asset.updatedAt.isNotBlank() && installed.assetUpdatedAt.isNotBlank()) {
                return asset.updatedAt != installed.assetUpdatedAt
            }
            if (remote.name.isNotBlank() && installed.name.isNotBlank()) {
                return remote.name != installed.name
            }
            return false
        }

        /**
         * Returns the highest release newer than [currentTag] for [platform],
         * or null if [currentTag] is `nightly`, `dev`, unparseable, or already
         * at the latest release.
         *
         * Stable installs are only offered stable releases; non-nightly
         * pre-release installs (e.g. `v0.2.0-rc.1`) are offered newer stable
         * or pre-release builds (never `nightly`).
         */
        fun findReleaseUpdate(
            currentTag: String,
            releases: List<GitHubRelease>,
            platform: HostPlatform,
        ): GitHubRelease? {
            if (currentTag.equals(GitHubRelease.NIGHTLY_TAG, ignoreCase = true)) return null
            val current = SigoVersion.parse(currentTag) ?: return null
            return releases
                .asSequence()
                .filter { !it.draft && !it.isNightly }
                .filter { current.isPrerelease || !it.prerelease }
                .filter { platform.findArchiveAsset(it) != null }
                .mapNotNull { rel -> SigoVersion.parse(rel.tagName)?.let { ver -> ver to rel } }
                .filter { (ver, _) -> ver > current }
                .maxByOrNull { (ver, _) -> ver }
                ?.second
        }

        /** Returns the highest stable release available for [platform], or null. */
        fun findLatestStableRelease(
            releases: List<GitHubRelease>,
            platform: HostPlatform,
        ): GitHubRelease? = releases
            .asSequence()
            .filter { !it.draft && !it.prerelease && !it.isNightly }
            .filter { platform.findArchiveAsset(it) != null }
            .mapNotNull { rel -> SigoVersion.parse(rel.tagName)?.let { ver -> ver to rel } }
            .maxByOrNull { (ver, _) -> ver }
            ?.second
    }
}
