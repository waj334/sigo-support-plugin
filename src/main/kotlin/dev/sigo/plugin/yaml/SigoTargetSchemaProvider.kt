package dev.sigo.plugin.yaml

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.jsonSchema.extension.JsonSchemaFileProvider
import com.jetbrains.jsonSchema.extension.JsonSchemaProviderFactory
import com.jetbrains.jsonSchema.extension.SchemaType
import com.jetbrains.jsonSchema.ide.JsonSchemaService
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Registers the target.yaml JSON Schema for target.yaml, target.yml and *.target.yaml files. */
class SigoTargetSchemaProviderFactory : JsonSchemaProviderFactory {
    override fun getProviders(project: Project): List<JsonSchemaFileProvider> = listOf(SigoTargetSchemaProvider(project))
}

class SigoTargetSchemaProvider(private val project: Project) : JsonSchemaFileProvider {
    override fun isAvailable(file: VirtualFile): Boolean = isTargetYaml(file.name)

    override fun getName(): String = "SiGo target.yaml"

    override fun getSchemaFile(): VirtualFile? =
        SigoTargetSchemas.generated(project)
            ?: JsonSchemaProviderFactory.getResourceFile(SigoTargetSchemaProvider::class.java, "/sigo/target.schema.json")

    override fun getSchemaType(): SchemaType = SchemaType.embeddedSchema

    companion object {
        fun isTargetYaml(name: String): Boolean =
            name == "target.yaml" || name == "target.yml" || name.endsWith(".target.yaml") || name.endsWith(".target.yml")
    }
}

/**
 * The schema `sigoc schema target` prints for a project (its cpu examples
 * are the CPUs the project's modules can build for), cached in the IDE's
 * system directory.
 */
object SigoTargetSchemas {
    private val LOG = logger<SigoTargetSchemas>()

    private fun path(project: Project): Path =
        Paths.get(PathManager.getSystemPath(), "sigo", "schemas", "${project.locationHash}.target.schema.json")

    fun generated(project: Project): VirtualFile? =
        path(project).takeIf { Files.isRegularFile(it) }?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }

    /** Regenerates the project's schema in the background and reloads it. */
    fun refresh(project: Project, workDir: Path) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val text = Sigoc.targetSchema(workDir)
                val file = path(project)
                Files.createDirectories(file.parent)
                if (Files.isRegularFile(file) && Files.readString(file) == text) return@executeOnPooledThread
                Files.writeString(file, text)
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)?.refresh(false, false)
                ApplicationManager.getApplication().invokeLater({
                    JsonSchemaService.Impl.get(project).reset()
                }, project.disposed)
            } catch (e: SigocException) {
                LOG.info("Using the bundled target.yaml schema: ${e.message}")
            }
        }
    }
}
