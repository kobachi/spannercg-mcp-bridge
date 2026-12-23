package dev.kobachi.jetbrains.spannercg.ide

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.application.ApplicationManager

/** Starts the bridge after the IDE frame is created without starting SpannerCG itself. */
class StartupListener : AppLifecycleListener {
	/** Starts bridge registration after the application frame is created. */
	override fun appFrameCreated(commandLineArgs: List<String>) {
		ApplicationManager.getApplication().executeOnPooledThread { BridgeService.instance.start() }
	}
}
