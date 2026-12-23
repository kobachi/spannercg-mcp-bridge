package dev.kobachi.jetbrains.spannercg.ide

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/** Starts bridge handling when a project opens. */
class ProjectOpened : ProjectActivity {
	/** Handles an opened project. */
	override suspend fun execute(project: Project) {
		BridgeService.instance.projectOpened(project)
	}
}
