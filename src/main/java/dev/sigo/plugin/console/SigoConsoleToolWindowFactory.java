package dev.sigo.plugin.console;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import dev.sigo.plugin.project.SigoProjectDetector;
import java.util.List;
import org.jetbrains.annotations.NotNull;

/**
 * The SiGo Console tool window: serial consoles, one tab per port. Written
 * in Java: a Kotlin class would override every default method of
 * ToolWindowFactory, internal ones included.
 */
public final class SigoConsoleToolWindowFactory implements ToolWindowFactory, DumbAware {
    @Override
    public boolean shouldBeAvailable(@NotNull Project project) {
        return SigoProjectDetector.INSTANCE.isSigoProject(project);
    }

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        toolWindow.setTitleActions(List.of(new SigoOpenPortAction()));
    }
}
