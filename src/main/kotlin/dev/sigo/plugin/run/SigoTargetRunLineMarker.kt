package dev.sigo.plugin.run

import com.intellij.execution.lineMarker.ExecutorAction
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.yaml.YAMLTokenTypes
import org.jetbrains.yaml.psi.YAMLDocument
import org.jetbrains.yaml.psi.YAMLKeyValue

/** A run icon on a target.yaml's top-level `cpu:` or `cores:` key: Flash (and Build) it. */
class SigoTargetRunLineMarker : RunLineMarkerContributor() {
    override fun getInfo(element: PsiElement): Info? {
        if (element.node?.elementType != YAMLTokenTypes.SCALAR_KEY) return null
        val file = element.containingFile ?: return null
        if (file.name != "target.yaml" && file.name != "target.yml") return null
        val keyValue = element.parent as? YAMLKeyValue ?: return null
        if (keyValue.keyText != "cpu" && keyValue.keyText != "cores") return null
        // Top level only: the key's mapping belongs to the document.
        if (keyValue.parentMapping?.parent !is YAMLDocument) return null
        if (PsiTreeUtil.getParentOfType(keyValue, YAMLKeyValue::class.java, true) != null) return null
        return Info(AllIcons.RunConfigurations.TestState.Run, ExecutorAction.getActions(0)) { "Flash" }
    }
}
