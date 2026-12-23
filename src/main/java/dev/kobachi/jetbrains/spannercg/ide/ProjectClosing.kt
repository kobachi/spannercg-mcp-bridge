package dev.kobachi.jetbrains.spannercg.ide

import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManagerListener

/** Removes a project from the bridge when it closes. */
class ProjectClosing : ProjectManagerListener {
	/** Handles a closing project. */
	override fun projectClosing(project: Project) {
		BridgeService.instance.projectClosing(project)
	}
}
