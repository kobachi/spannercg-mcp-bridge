package dev.kobachi.jetbrains.spannercg.ide

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware

/** Adds an action for creating or updating the SpannerCG index. */
class IndexAction : AnAction(), DumbAware {
	/** Runs the action on the background thread. */
	override fun getActionUpdateThread(): ActionUpdateThread {
		return ActionUpdateThread.BGT
	}

	/** Enables the action when a project is selected. */
	override fun update(e: AnActionEvent) {
		e.presentation.setEnabled(e.project != null)
	}

	/** Starts indexing for the selected project. */
	override fun actionPerformed(e: AnActionEvent) {
		e.project?.let { BridgeService.instance.index(it) }
	}
}
