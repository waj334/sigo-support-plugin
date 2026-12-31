package dev.sigo.plugin.settings

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.UIUtil
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.console.SigoConsoleDialogs
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.toolchain.GitHubRelease
import dev.sigo.plugin.toolchain.HostPlatform
import dev.sigo.plugin.toolchain.InstalledToolchain
import dev.sigo.plugin.toolchain.SigoToolchainManager
import dev.sigo.plugin.toolchain.SigoVersion
import java.io.IOException
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton

/** Settings | Languages & Frameworks | SiGo. */
class SigoConfigurable : BoundConfigurable(SigoBundle.message("plugin.name")) {
    private val settings = SigoSettings.getInstance()
    private val manager = SigoToolchainManager.getInstance()
    private val platform: HostPlatform? = HostPlatform.current()

    private val versionCombo = ComboBox<ToolchainChoice>().apply {
        renderer = textListCellRenderer { it?.let(::formatChoice) }
    }
    private val refreshButton = JButton(SigoBundle.message("settings.toolchain.refresh"))
    private val installOrUpdateButton = JButton(SigoBundle.message("settings.toolchain.install"))
    private val uninstallButton = JButton(SigoBundle.message("settings.toolchain.uninstall"))
    private val releaseNotesButton = JButton(SigoBundle.message("settings.toolchain.release.notes"))
    private val toolchainDetail = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val status = JBLabel()

    private var localPathRow: Row? = null
    private var managedActionsRow: Row? = null
    private var managedDetailRow: Row? = null

    private var remoteReleases: List<GitHubRelease> = emptyList()
    private var loadingReleases = false
    private var releasesError: String? = null
    private var updatingCombo = false
    private var lastAppliedSigocPath = settings.sigocPath

    @Volatile
    private var disposed = false

    override fun createPanel(): DialogPanel = panel {
        group(SigoBundle.message("settings.group.toolchain")) {
            row(SigoBundle.message("settings.toolchain.version")) {
                cell(versionCombo).align(AlignX.FILL)
                cell(refreshButton)
            }
            localPathRow = row(SigoBundle.message("settings.sigoc.path")) {
                textFieldWithBrowseButton(
                    FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                        .withTitle(SigoBundle.message("settings.sigoc.path.title")),
                ).bindText(settings::sigocPath)
                    .align(AlignX.FILL)
                    .comment(SigoBundle.message("settings.sigoc.path.comment"))
            }
            managedActionsRow = row("") {
                cell(installOrUpdateButton)
                cell(uninstallButton)
                cell(releaseNotesButton)
            }
            managedDetailRow = row("") {
                cell(toolchainDetail)
            }
            row {
                button(SigoBundle.message("settings.sigoc.test")) { testSigoc() }
                cell(status)
            }
            row {
                checkBox(SigoBundle.message("settings.check.updates"))
                    .bindSelected(settings::checkUpdates)
                    .comment(SigoBundle.message("settings.check.updates.comment"))
            }
            row {
                checkBox(SigoBundle.message("settings.auto.update.nightly"))
                    .bindSelected(settings::autoUpdateNightly)
                    .comment(SigoBundle.message("settings.auto.update.nightly.comment"))
            }
        }
        group(SigoBundle.message("settings.group.project")) {
            row {
                checkBox(SigoBundle.message("settings.auto.configure"))
                    .bindSelected(settings::autoConfigure)
                    .comment(SigoBundle.message("settings.auto.configure.comment"))
            }
            row {
                checkBox(SigoBundle.message("settings.diagnostics.on.save"))
                    .bindSelected(settings::diagnosticsOnSave)
                    .comment(SigoBundle.message("settings.diagnostics.on.save.comment"))
            }
            row {
                checkBox(SigoBundle.message("settings.enable.lsp"))
                    .bindSelected(settings::enableLsp)
                    .comment(SigoBundle.message("settings.enable.lsp.comment"))
            }
            row {
                checkBox(SigoBundle.message("settings.use.sigoc.fmt"))
                    .bindSelected(settings::useSigocFmt)
                    .comment(SigoBundle.message("settings.use.sigoc.fmt.comment"))
            }
        }
        group(SigoBundle.message("settings.group.agents")) {
            lateinit var share: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
            row {
                share = checkBox(SigoBundle.message("settings.share.with.agents"))
                    .bindSelected(settings::shareWithAgents)
                    .comment(SigoBundle.message("settings.share.with.agents.comment"))
            }
            indent {
                row {
                    checkBox(SigoBundle.message("settings.agents.flash"))
                        .bindSelected(settings::agentsMayFlash)
                        .enabledIf(share.selected)
                }
                row {
                    checkBox(SigoBundle.message("settings.agents.write"))
                        .bindSelected(settings::agentsMayWrite)
                        .enabledIf(share.selected)
                        .comment(SigoBundle.message("settings.agents.gates.comment"))
                }
                row {
                    checkBox(SigoBundle.message("settings.keep.probe"))
                        .bindSelected(settings::keepProbeConnected)
                        .enabledIf(share.selected)
                        .comment(SigoBundle.message("settings.keep.probe.comment"))
                }
            }
        }
        group(SigoBundle.message("settings.group.console")) {
            row(SigoBundle.message("settings.console.baud")) {
                comboBox(SigoConsoleDialogs.BAUD_RATES).bindItem(
                    { settings.consoleBaud }, { settings.consoleBaud = it ?: 115200 },
                ).applyToComponent { isEditable = true }
            }
            row(SigoBundle.message("settings.console.eol")) {
                comboBox(SigoConsoleDialogs.EOLS, textListCellRenderer { it?.uppercase() }).bindItem(
                    { settings.consoleEol }, { settings.consoleEol = it ?: "lf" },
                ).comment(SigoBundle.message("settings.console.eol.comment"))
            }
        }

        onIsModified { isToolchainSelectionModified() }
        onApply { applyToolchainSelection() }
        onReset { resetToolchainSelection() }
    }.also {
        wireToolchainControls()
        rebuildChoices(preferredTag = activePreferredTag())
        loadReleases(forceRefresh = false)
    }

    override fun disposeUIResources() {
        disposed = true
        super.disposeUIResources()
    }

    private fun wireToolchainControls() {
        versionCombo.addActionListener {
            if (!updatingCombo) {
                status.text = ""
                updateSelectionUi()
            }
        }
        refreshButton.addActionListener {
            loadReleases(forceRefresh = true)
        }
        installOrUpdateButton.addActionListener {
            val choice = versionCombo.selectedItem as? ToolchainChoice.Release ?: return@addActionListener
            installOrUpdateSelected(choice)
        }
        uninstallButton.addActionListener {
            val choice = versionCombo.selectedItem as? ToolchainChoice.Release ?: return@addActionListener
            uninstallSelected(choice)
        }
        releaseNotesButton.addActionListener {
            val choice = versionCombo.selectedItem as? ToolchainChoice.Release ?: return@addActionListener
            val url = choice.remote?.htmlUrl?.takeIf { it.isNotBlank() }
                ?: choice.installed?.htmlUrl?.takeIf { it.isNotBlank() }
                ?: return@addActionListener
            BrowserUtil.browse(url)
        }
    }

    private fun activePreferredTag(): String? =
        if (settings.toolchainMode == ToolchainMode.MANAGED && settings.managedVersion.isNotEmpty()) {
            settings.managedVersion
        } else {
            null
        }

    private fun isToolchainSelectionModified(): Boolean {
        return when (val sel = versionCombo.selectedItem as? ToolchainChoice) {
            null, ToolchainChoice.Local -> settings.toolchainMode != ToolchainMode.LOCAL
            is ToolchainChoice.Release ->
                settings.toolchainMode != ToolchainMode.MANAGED || settings.managedVersion != sel.tag
        }
    }

    private fun resetToolchainSelection() {
        lastAppliedSigocPath = settings.sigocPath
        rebuildChoices(preferredTag = activePreferredTag())
    }

    private fun applyToolchainSelection() {
        val prevMode = settings.toolchainMode
        val prevVersion = settings.managedVersion
        val prevPath = lastAppliedSigocPath
        lastAppliedSigocPath = settings.sigocPath
        when (val sel = versionCombo.selectedItem as? ToolchainChoice) {
            null, ToolchainChoice.Local -> {
                settings.toolchainMode = ToolchainMode.LOCAL
                settings.managedVersion = ""
                if (prevMode != ToolchainMode.LOCAL || settings.sigocPath != prevPath) {
                    manager.notifyToolchainChanged()
                }
            }
            is ToolchainChoice.Release -> {
                if (manager.executableFor(sel.tag) != null) {
                    settings.toolchainMode = ToolchainMode.MANAGED
                    settings.managedVersion = sel.tag
                    if (prevMode != ToolchainMode.MANAGED || prevVersion != sel.tag) {
                        manager.notifyToolchainChanged()
                    }
                } else if (sel.remote != null) {
                    // User picked an uninstalled release and clicked OK/Apply: download & activate in background.
                    manager.installInBackground(project = null, release = sel.remote, activate = true, quiet = false)
                }
            }
        }
    }

    private fun loadReleases(forceRefresh: Boolean) {
        loadingReleases = true
        releasesError = null
        refreshButton.isEnabled = false
        updateSelectionUi()
        val selectedBefore = (versionCombo.selectedItem as? ToolchainChoice.Release)?.tag
        val wasLocal = versionCombo.selectedItem == ToolchainChoice.Local

        ApplicationManager.getApplication().executeOnPooledThread {
            val (releases, error) = try {
                manager.fetchReleases(forceRefresh = forceRefresh) to null
            } catch (e: IOException) {
                emptyList<GitHubRelease>() to (e.message ?: e.toString())
            }
            ApplicationManager.getApplication().invokeLater({
                if (disposed) return@invokeLater
                loadingReleases = false
                refreshButton.isEnabled = true
                if (error == null) {
                    remoteReleases = releases
                    releasesError = null
                } else {
                    releasesError = error
                }
                val preferred = when {
                    selectedBefore != null -> selectedBefore
                    wasLocal -> null
                    else -> activePreferredTag()
                }
                rebuildChoices(preferredTag = preferred)
            }, ModalityState.any())
        }
    }

    private fun rebuildChoices(preferredTag: String?) {
        val installedByTag = manager.listInstalled().associateBy { it.tag }
        val remoteByTag = remoteReleases.associateBy { it.tagName }
        val latestStableTag = platform?.let { SigoToolchainManager.findLatestStableRelease(remoteReleases, it)?.tagName }
            ?: remoteReleases
                .filter { !it.draft && !it.prerelease && !it.isNightly }
                .mapNotNull { rel -> SigoVersion.parse(rel.tagName)?.let { ver -> ver to rel.tagName } }
                .maxByOrNull { (ver, _) -> ver }
                ?.second

        val allTags = LinkedHashSet<String>()
        if (GitHubRelease.NIGHTLY_TAG in remoteByTag || GitHubRelease.NIGHTLY_TAG in installedByTag) {
            allTags += GitHubRelease.NIGHTLY_TAG
        }
        val otherTags = (remoteByTag.keys + installedByTag.keys)
            .filterNot { it.equals(GitHubRelease.NIGHTLY_TAG, ignoreCase = true) }
            .sortedWith { a, b ->
                val va = SigoVersion.parse(a)
                val vb = SigoVersion.parse(b)
                when {
                    va != null && vb != null -> vb.compareTo(va)
                    va != null -> -1
                    vb != null -> 1
                    else -> b.compareTo(a)
                }
            }
        allTags.addAll(otherTags)
        if (!preferredTag.isNullOrBlank()) {
            allTags += preferredTag
        }

        val items = mutableListOf<ToolchainChoice>(ToolchainChoice.Local)
        for (tag in allTags) {
            items += ToolchainChoice.Release(
                tag = tag,
                remote = remoteByTag[tag],
                installed = installedByTag[tag],
                isLatestStable = tag == latestStableTag,
            )
        }

        updatingCombo = true
        try {
            versionCombo.model = DefaultComboBoxModel(items.toTypedArray())
            val selected = if (preferredTag.isNullOrBlank()) {
                ToolchainChoice.Local
            } else {
                items.firstOrNull { it is ToolchainChoice.Release && it.tag == preferredTag } ?: ToolchainChoice.Local
            }
            versionCombo.selectedItem = selected
        } finally {
            updatingCombo = false
        }
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        val sel = versionCombo.selectedItem as? ToolchainChoice ?: ToolchainChoice.Local
        val isLocal = sel is ToolchainChoice.Local
        localPathRow?.visible(isLocal)
        managedActionsRow?.visible(!isLocal)
        managedDetailRow?.visible(!isLocal)

        if (sel !is ToolchainChoice.Release) {
            if (loadingReleases) {
                toolchainDetail.text = SigoBundle.message("settings.toolchain.loading")
            }
            return
        }

        val asset = platform?.let { p -> sel.remote?.let { p.findArchiveAsset(it) } }
        val isInstalled = sel.installed != null
        val nightlyHasUpdate = sel.isNightly &&
            sel.installed != null &&
            sel.remote != null &&
            platform != null &&
            SigoToolchainManager.isNightlyUpdateAvailable(sel.installed, sel.remote, platform)

        installOrUpdateButton.text = when {
            sel.isNightly && isInstalled -> SigoBundle.message("settings.toolchain.update.nightly")
            isInstalled -> SigoBundle.message("settings.toolchain.reinstall")
            else -> SigoBundle.message("settings.toolchain.install")
        }
        installOrUpdateButton.isEnabled = when {
            sel.isNightly && isInstalled -> platform != null
            else -> asset != null
        }
        uninstallButton.isVisible = isInstalled
        uninstallButton.isEnabled = isInstalled

        val hasNotes = !sel.remote?.htmlUrl.isNullOrBlank() || !sel.installed?.htmlUrl.isNullOrBlank()
        releaseNotesButton.isVisible = hasNotes
        releaseNotesButton.isEnabled = hasNotes

        toolchainDetail.text = when {
            loadingReleases && !isInstalled -> SigoBundle.message("settings.toolchain.loading")
            sel.isNightly && isInstalled && nightlyHasUpdate ->
                SigoBundle.message(
                    "settings.toolchain.detail.nightly.update",
                    sel.installed!!.displayName,
                    sel.remote!!.displayName,
                )
            sel.isNightly && isInstalled ->
                SigoBundle.message(
                    "settings.toolchain.detail.installed.named",
                    sel.installed!!.displayName,
                    sel.installed.installDir,
                )
            isInstalled ->
                SigoBundle.message("settings.toolchain.detail.installed", sel.installed!!.installDir)
            releasesError != null && sel.remote == null ->
                SigoBundle.message("settings.toolchain.detail.fetch.failed", releasesError!!)
            platform == null ->
                SigoBundle.message("settings.toolchain.detail.unsupported.platform")
            sel.remote != null && asset == null ->
                SigoBundle.message("settings.toolchain.detail.no.asset", "${platform.os}-${platform.arch}")
            asset != null ->
                SigoBundle.message(
                    "settings.toolchain.detail.not.installed",
                    StringUtil.formatFileSize(asset.size),
                    "${platform.os}-${platform.arch}",
                )
            else -> SigoBundle.message("settings.toolchain.detail.not.installed.unknown")
        }
    }

    private fun installOrUpdateSelected(choice: ToolchainChoice.Release) {
        val isNightlyUpdate = choice.isNightly && choice.installed != null
        val taskTitle = if (isNightlyUpdate) {
            SigoBundle.message("toolchain.task.updating.nightly")
        } else {
            SigoBundle.message("toolchain.task.installing", choice.displayTitle)
        }

        var installedResult: InstalledToolchain? = null
        var alreadyUpToDate = false
        var errorMessage: String? = null

        object : Task.Modal(null, taskTitle, true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val targetRelease = if (isNightlyUpdate) {
                        indicator.text = SigoBundle.message("toolchain.progress.checking.nightly")
                        indicator.isIndeterminate = true
                        val fresh = manager.fetchReleases(forceRefresh = true)
                        remoteReleases = fresh
                        val remoteNightly = fresh.firstOrNull { it.isNightly }
                            ?: throw IOException(SigoBundle.message("toolchain.nightly.not.found"))
                        val current = manager.installed(GitHubRelease.NIGHTLY_TAG)
                        if (current != null && platform != null &&
                            !SigoToolchainManager.isNightlyUpdateAvailable(current, remoteNightly, platform)
                        ) {
                            alreadyUpToDate = true
                            return
                        }
                        remoteNightly
                    } else {
                        choice.remote
                            ?: throw IOException(SigoBundle.message("toolchain.error.release.unavailable", choice.tag))
                    }
                    installedResult = manager.install(targetRelease, indicator, activate = true)
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (e: Exception) {
                    errorMessage = e.message ?: e.toString()
                }
            }
        }.queue()

        when {
            alreadyUpToDate -> {
                rebuildChoices(preferredTag = choice.tag)
                status.text = SigoBundle.message("toolchain.nightly.up.to.date", choice.installed?.displayName ?: "Nightly")
            }
            installedResult != null -> {
                rebuildChoices(preferredTag = installedResult!!.tag)
                status.text = SigoBundle.message("settings.toolchain.installed.ok", installedResult!!.displayName)
            }
            errorMessage != null -> {
                status.text = SigoBundle.message("toolchain.install.failed", choice.displayTitle, errorMessage!!)
            }
        }
    }

    private fun uninstallSelected(choice: ToolchainChoice.Release) {
        val answer = Messages.showYesNoDialog(
            SigoBundle.message("settings.toolchain.uninstall.confirm", choice.displayTitle, choice.installed?.installDir.orEmpty()),
            SigoBundle.message("settings.toolchain.uninstall.title"),
            Messages.getQuestionIcon(),
        )
        if (answer != Messages.YES) return
        try {
            manager.uninstall(choice.tag)
            status.text = SigoBundle.message("settings.toolchain.uninstalled", choice.displayTitle)
            rebuildChoices(preferredTag = activePreferredTag())
        } catch (e: IOException) {
            status.text = e.message.orEmpty()
        }
    }

    private fun formatChoice(choice: ToolchainChoice): String = when (choice) {
        ToolchainChoice.Local -> SigoBundle.message("settings.toolchain.local")
        is ToolchainChoice.Release -> {
            val base = choice.displayTitle
            val tags = mutableListOf<String>()
            if (choice.isLatestStable) tags += SigoBundle.message("settings.toolchain.badge.latest")
            if (choice.installed != null) {
                tags += SigoBundle.message("settings.toolchain.badge.installed")
                if (choice.isNightly && choice.remote != null && platform != null &&
                    SigoToolchainManager.isNightlyUpdateAvailable(choice.installed, choice.remote, platform)
                ) {
                    tags += SigoBundle.message("settings.toolchain.badge.update.available")
                }
            }
            if (tags.isEmpty()) base else "$base  (${tags.joinToString(", ")})"
        }
    }

    /** Applies the current settings, then reports what sigoc it finds and its version. */
    private fun testSigoc() {
        val sel = versionCombo.selectedItem as? ToolchainChoice
        if (sel is ToolchainChoice.Release && manager.executableFor(sel.tag) == null) {
            status.text = SigoBundle.message("settings.toolchain.test.not.installed", sel.displayTitle)
            return
        }
        apply()
        status.text = SigoBundle.message("settings.sigoc.testing")
        ApplicationManager.getApplication().executeOnPooledThread {
            val text = try {
                val path = Sigoc.requireSigoc()
                val version = Sigoc.ideVersion()
                if (version.ideInterface < Sigoc.MIN_IDE_INTERFACE) {
                    SigoBundle.message("settings.sigoc.too.old", path, version.sigoc, version.ideInterface, Sigoc.MIN_IDE_INTERFACE)
                } else {
                    SigoBundle.message("settings.sigoc.ok", path, version.sigoc)
                }
            } catch (e: SigocException) {
                e.message.orEmpty()
            }
            ApplicationManager.getApplication().invokeLater({
                if (!disposed) status.text = text
            }, ModalityState.any())
        }
    }

    private sealed class ToolchainChoice {
        data object Local : ToolchainChoice()

        data class Release(
            val tag: String,
            val remote: GitHubRelease?,
            val installed: InstalledToolchain?,
            val isLatestStable: Boolean = false,
        ) : ToolchainChoice() {
            val isNightly: Boolean get() = tag.equals(GitHubRelease.NIGHTLY_TAG, ignoreCase = true)

            val displayTitle: String
                get() = when {
                    isNightly -> remote?.displayName ?: installed?.displayName ?: "Nightly"
                    remote != null -> remote.displayName
                    installed != null -> installed.displayName
                    else -> tag
                }
        }
    }
}
