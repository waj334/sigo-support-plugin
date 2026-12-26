package dev.sigo.plugin.build

import com.intellij.build.BuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.BuildEvent
import com.intellij.build.events.EventResult
import com.intellij.build.events.FileMessageEvent
import com.intellij.build.events.FileMessageEventResult
import com.intellij.build.events.FinishBuildEvent
import com.intellij.build.events.FinishEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.MessageEventResult
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.StartBuildEvent
import com.intellij.build.events.StartEvent
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.pom.Navigatable
import java.io.File
import java.nio.file.Path

// Build tool window events. The platform's own implementations
// (com.intellij.build.events.impl) are internal from 2026.3, and their
// replacement (BuildEvents) doesn't exist in 2025.1, so these implement the
// public interfaces directly, in a form both releases accept.

internal abstract class SigoEvent(
    private val id: Any,
    private val parentId: Any?,
    private val message: String,
) : BuildEvent {
    private val time = System.currentTimeMillis()

    override fun getId(): Any = id
    override fun getParentId(): Any? = parentId
    override fun getEventTime(): Long = time
    override fun getMessage(): String = message
    override fun getHint(): String? = null
    override fun getDescription(): String? = null
}

internal class SigoStartBuildEvent(private val descriptor: BuildDescriptor, message: String) :
    SigoEvent(descriptor.id, null, message), StartBuildEvent {
    override fun getBuildDescriptor(): BuildDescriptor = descriptor
}

internal class SigoFinishBuildEvent(buildId: Any, message: String, private val result: EventResult) :
    SigoEvent(buildId, null, message), FinishBuildEvent {
    override fun getResult(): EventResult = result
}

internal class SigoStartEvent(id: Any, parentId: Any, message: String) :
    SigoEvent(id, parentId, message), StartEvent

internal class SigoFinishEvent(id: Any, parentId: Any, message: String, private val result: EventResult) :
    SigoEvent(id, parentId, message), FinishEvent {
    override fun getResult(): EventResult = result
}

/** Console output. 2025.1 reads isStdOut, 2026.3 getOutputType. */
internal class SigoOutputEvent(parentId: Any, message: String, private val stdout: Boolean) :
    SigoEvent(Any(), parentId, message), OutputBuildEvent {
    override fun isStdOut(): Boolean = stdout
    @Suppress("unused") // An interface method from 2026.3.
    fun getOutputType(): ProcessOutputType = if (stdout) ProcessOutputType.STDOUT else ProcessOutputType.STDERR
}

internal open class SigoMessageEvent(
    parentId: Any,
    private val kind: MessageEvent.Kind,
    private val group: String,
    message: String,
    private val details: String,
) : SigoEvent(Any(), parentId, message), MessageEvent {
    override fun getKind(): MessageEvent.Kind = kind
    override fun getGroup(): String = group
    override fun getNavigatable(project: Project): Navigatable? = null
    override fun getResult(): MessageEventResult = object : MessageEventResult {
        override fun getKind(): MessageEvent.Kind = kind
        override fun getDetails(): String = details
    }
    override fun getDescription(): String = details
}

/**
 * Constructs a [FilePosition] using the `Path` constructor added in 2025.3+,
 * falling back to the `File` constructor on 2025.1–2025.2.
 */
internal fun createFilePosition(file: Path, line: Int, column: Int): FilePosition {
    return try {
        FilePosition::class.java
            .getConstructor(Path::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(file, line, column)
    } catch (_: NoSuchMethodException) {
        FilePosition::class.java
            .getConstructor(File::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(file.toFile(), line, column)
    }
}

/** A message at a file position; it navigates to the position. */
internal class SigoFileMessageEvent(
    parentId: Any,
    private val kind: MessageEvent.Kind,
    group: String,
    message: String,
    private val file: Path,
    private val position: FilePosition,
) : SigoMessageEvent(parentId, kind, group, message, message), FileMessageEvent {
    override fun getFilePosition(): FilePosition = position

    override fun getNavigatable(project: Project): Navigatable? {
        val vfile = LocalFileSystem.getInstance().findFileByNioFile(file) ?: return null
        return OpenFileDescriptor(project, vfile, position.startLine, position.startColumn.coerceAtLeast(0))
    }

    override fun getResult(): FileMessageEventResult = object : FileMessageEventResult {
        override fun getKind(): MessageEvent.Kind = kind
        override fun getDetails(): String = message
        override fun getFilePosition(): FilePosition = position
    }
}
