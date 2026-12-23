package dev.kobachi.jetbrains.spannercg.ide

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject
import com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import dev.kobachi.jetbrains.spannercg.core.BridgeServer
import dev.kobachi.jetbrains.spannercg.core.McpRouter
import dev.kobachi.jetbrains.spannercg.core.McpRouter.Companion.canonical
import dev.kobachi.jetbrains.spannercg.core.McpRouter.Companion.isIndexed
import dev.kobachi.jetbrains.spannercg.core.McpRouter.ToolchainSource
import dev.kobachi.jetbrains.spannercg.core.Relay.Companion.install
import dev.kobachi.jetbrains.spannercg.core.Toolchain
import dev.kobachi.jetbrains.spannercg.core.Toolchain.Companion.resolve

/** Coordinates the MCP endpoint, project registration, and index creation. */
@Service
class BridgeService : Disposable {
	/** Routes requests to project-local SpannerCG clients. */
	private val router = McpRouter(object: ToolchainSource {
		/** Returns the currently configured toolchain. */
		override fun get(): Toolchain {
			return toolchain()
		}
	})
	/** Projects currently being indexed. */
	private val indexing = ConcurrentHashMap.newKeySet<Path>()
	/** Local HTTP server, when an HTTP-based target is enabled. */
	private var server: BridgeServer? = null

	/** Starts the bridge and registers enabled agent targets when configured. */
	@Synchronized
	fun start() {
		val settings = BridgeSettings.instance
		val d = settings.getState()
		if (server != null || !settings.isConfigured || !anyEnabled(d)) {
			// Do not start the bridge until it is configured and at least one target is enabled.
			return
		}
		try {
			openServer(d)
			registerTargets()
		} catch (e: IOException) {
			LOG.warn(e)
			notify(null, "SpannerCG MCP setup failed", e.message, NotificationType.ERROR)
		}
	}

	/** Opens the HTTP endpoint only when an enabled target requires it. */
	@Throws(IOException::class)
	private fun openServer(d: BridgeSettings.Data) {
		val needed = AgentTarget.entries.any { it.available() && it.enabled(d) && it.usesServer() }
		if (!needed) {
			// Stop an obsolete HTTP endpoint when only stdio targets remain enabled.
			stopServer()
			return
		}
		if (server != null) {
			// Reuse the existing endpoint during repeated settings or project events.
			return
		}
		val running = BridgeServer(router, d.apiKey, d.port)
		server = running
		d.port = running.port
		LOG.info("SpannerCG MCP bridge: " + running.url)
	}

	/** Registers enabled targets and reports configuration-file failures. */
	@Synchronized
	@Throws(IOException::class)
	private fun registerTargets() {
		val d = BridgeSettings.instance.getState()
		if (!anyEnabled(d)) {
			// There is nothing to register when every target is disabled.
			return
		}
		val relay = server?.let {
			install(Path.of(PathManager.getConfigPath(), "spannercg-mcp-bridge"), it.port, d.apiKey)
		}
		val tools = toolchain()
		val changed = mutableListOf<String>()
		var failure: IOException? = null
		for (t in AgentTarget.entries) {
			try {
				if (t.available() && t.enabled(d) && t.register(
						tools,
						relay,
						server,
						d.apiKey
					)) {
					// Record targets whose settings entry was changed.
					changed.add(t.label)
				}
			} catch (e: IOException) {
				if (failure == null) {
					// Keep the first failure as the primary exception.
					failure = e
				} else {
					// Preserve later failures without stopping other registrations.
					failure.addSuppressed(e)
				}
			}
		}
		if (changed.isNotEmpty()) {
			// Inform the user only when at least one settings file changed.
			LOG.info("Registered SpannerCG for $changed")
			notify(
				null, "SpannerCG registered", ("Registered for " + changed.joinToString(", ")
						+ ". Restart the IDE to start using it there."), NotificationType.INFORMATION
			)
		}
		if (failure != null) {
			// Surface all registration failures after attempting every enabled target.
			throw failure
		}
	}

	/** Searches through the IDE MCP server without using the local HTTP endpoint. */
	fun explore(project: Project, arguments: JsonObject): JsonObject {
		val root = root(project)
		checkNotNull(root) { "The project has no directory." }
		check(BridgeSettings.instance.getState().aiChat) { "SpannerCG is turned off for AI Chat in Settings > Tools > SpannerCG MCP." }
		check(BridgeSettings.instance.isConfigured) { "SpannerCG is not configured. Ask the user to open Settings > Tools > SpannerCG MCP." }
		check(isProjectTrusted(project)) { "The project is not trusted." }
		router.addProject(root)
		return router.callTool(root, arguments)
	}

	/** Applies settings changes and updates all open projects. */
	@Throws(IOException::class)
	fun settingsChanged() {
		router.restartAll()
		synchronized(this) {
			openServer(BridgeSettings.instance.getState())
			registerTargets()
		}
		for (p in ProjectManager.getInstance().openProjects) projectOpened(p)
	}

	/** Handles a newly opened project. */
	fun projectOpened(project: Project) {
		val root = root(project)
		if (root == null || !anyEnabled(BridgeSettings.instance.getState())) {
			// Ignore projects without roots or without an enabled integration target.
			return
		}
		if (!BridgeSettings.instance.isConfigured) {
			// Ask the user to configure the executable paths before starting the bridge.
			notify(
				project,
				"SpannerCG paths are not set",
				"Set the Node.js path and the SpannerCG install directory to get started.",
				NotificationType.INFORMATION,
				NotificationAction.createSimpleExpiring("Open settings") { openSettings(project) }
			)
			return
		}
		if (!isProjectTrusted(project)) {
			// Defer all project processing until the IDE trusts the project.
			return
		}
		start()
		router.addProject(root)
		if (isIndexed(root)) {
			// Validate the configured toolchain before using an existing index.
			try {
				toolchain()
			} catch (e: IOException) {
				notify(
					project, "SpannerCG is unavailable", e.message, NotificationType.ERROR,
					NotificationAction.createSimpleExpiring("Open settings") { openSettings(project) }
				)
			}
		} else if (BridgeSettings.instance.getState().autoIndex) {
			// Build an index automatically when the setting requests it.
			index(project)
		} else {
			// Offer manual indexing when automatic indexing is disabled.
			notify(
				project,
				"No SpannerCG index for this project",
				"Create one so that agents can search this project.",
				NotificationType.INFORMATION,
				NotificationAction.createSimpleExpiring("Create index") { index(project) }
			)
		}
	}

	/** Handles a project that is closing. */
	fun projectClosing(project: Project) {
		val root = root(project)
		if (root != null) {
			// Remove the project so later requests cannot start its client.
			router.removeProject(root)
		}
	}

	/** Starts indexing for a project. */
	fun index(project: Project) {
		val root = root(project)
		if (root == null) {
			// Ignore indexing requests for projects without a filesystem root.
			return
		}
		if (!BridgeSettings.instance.isConfigured) {
			// Reuse the normal setup notification when paths are not configured.
			projectOpened(project)
			return
		}
		if (!isProjectTrusted(project)) {
			// Do not access project files until the IDE trusts the project.
			notify(project, "Cannot create the SpannerCG index", "Trust this project first.", NotificationType.WARNING)
			return
		}
		if (!indexing.add(root)) {
			// Avoid starting a second background index for the same project.
			return
		}
		start()
		router.addProject(root)
		val exists = isIndexed(root)
		if (!exists) {
			// Mark new projects as indexing until the first index completes.
			router.setIndexing(root, true)
		}
		object : Task.Backgroundable(
			project,
			if (exists) {
				"SpannerCG: updating index"
			} else {
				"SpannerCG: creating index"
			},
			true
		) {
			override fun run(indicator: ProgressIndicator) {
				indicator.isIndeterminate = true
				try {
					toolchain().run(
						root,
						3600,
						{ indicator.isCanceled },
						if (exists) {
							"sync"
						} else {
							"index"
						}
					)
					notify(
						project, "SpannerCG is ready", "Agents can now search " + project.name + ".",
						NotificationType.INFORMATION
					)
				} catch (_: InterruptedException) {
					LOG.info("SpannerCG indexing cancelled: $root")
				} catch (e: IOException) {
					LOG.warn(e)
					notify(project, "SpannerCG indexing failed", e.message, NotificationType.ERROR)
				} finally {
					// Clear the routing and local bookkeeping regardless of the outcome.
					router.setIndexing(root, false)
					indexing.remove(root)
				}
			}
		}.queue()
	}

	/** Stops the HTTP endpoint and releases project resources. */
	private fun stopServer() {
		server?.close()
		server = null
	}

	/** Releases the bridge resources. */
	@Synchronized
	override fun dispose() {
		stopServer()
		router.close()
	}

	companion object {
		/** Logger used for bridge lifecycle and indexing failures. */
		private val LOG = Logger.getInstance(BridgeService::class.java)

		/** Application-level bridge service. */
		val instance: BridgeService
			get() = requireNotNull(ApplicationManager.getApplication().getService(BridgeService::class.java))

		/** Resolves the configured toolchain. */
		@Throws(IOException::class)
		fun toolchain(): Toolchain {
			val d = BridgeSettings.instance.getState()
			return resolve(d.nodePath, d.spannercgPath)
		}

		/** Returns whether the current IDE is Android Studio. */
		val isAndroidStudio: Boolean
			get() = "AI" == ApplicationInfo.getInstance().build.productCode

		/** Returns whether at least one available target is enabled. */
		private fun anyEnabled(d: BridgeSettings.Data): Boolean {
			return AgentTarget.entries.any { it.available() && it.enabled(d) }
		}

		/** Opens the bridge settings page for a project. */
		fun openSettings(project: Project) {
			ShowSettingsUtil.getInstance()
				.showSettingsDialog(project, BridgeConfigurable::class.java)
		}

		/** Returns the canonical project root, or null when the project has no path. */
		private fun root(project: Project): Path? {
			val base = project.basePath
			return if (base == null) {
				null
			} else {
				canonical(Path.of(base))
			}
		}

		/** Shows a notification after escaping user-provided text for HTML rendering. */
		fun notify(
			project: Project?,
			title: String,
			text: String?,
			type: NotificationType,
			vararg actions: NotificationAction
		) {
			if (project != null && project.isDisposed) {
				// Avoid posting notifications to a project that is already disposed.
				return
			}
			val safe = (text ?: "").replace("&", "&amp;").replace("<", "&lt;").replace("\n", "<br>")
			val n = NotificationGroupManager.getInstance().getNotificationGroup("SpannerCG MCP Bridge")
				.createNotification(title, safe, type)
			for (a in actions) {
				n.addAction(a)
			}
			n.notify(project)
		}
	}
}
