package dev.kobachi.jetbrains.spannercg.ide

import java.io.IOException
import java.nio.file.Path
import com.intellij.openapi.application.PathManager
import dev.kobachi.jetbrains.spannercg.core.BridgeServer
import dev.kobachi.jetbrains.spannercg.core.McpJsonFile
import dev.kobachi.jetbrains.spannercg.core.Relay
import dev.kobachi.jetbrains.spannercg.core.Toolchain

/**
 * Represents an agent that can use SpannerCG.
 *
 * @property label Display label used in the settings UI.
 */
internal enum class AgentTarget(val label: String) {
	/** Adds the tool to the IDE MCP server without editing a settings file. */
	AI_CHAT("AI Chat (JetBrains AI Assistant)"),
	STUDIO("Android Studio agent (Gemini)"),
	AIR("Air (Agent Sessions)"),
	COPILOT("GitHub Copilot"),
	ANTIGRAVITY("Antigravity");

	/** Returns whether this target is available in the current IDE. */
	fun available(): Boolean {
		return this != STUDIO || BridgeService.isAndroidStudio
	}

	/** Returns whether this target requires the local HTTP server. */
	fun usesServer(): Boolean {
		return this == STUDIO || this == AIR || this == COPILOT
	}

	/** Returns the settings file used by this target, or null when none is required. */
	fun file(): Path? {
		val home = Path.of(System.getProperty("user.home"))
		return when (this) {
			AI_CHAT -> null
			STUDIO -> Path.of(PathManager.getConfigPath(), "mcp.json")
			AIR -> home.resolve(".jetbrains").resolve("mcp").resolve("mcp.json")
			COPILOT -> {
				val windows = System.getProperty("os.name").startsWith("Windows")
				val local = System.getenv("LOCALAPPDATA")
				val base = if (windows) {
					// Use the Copilot-specific Windows data directory instead of the Unix configuration directory.
					local?.let(Path::of) ?: home.resolve("AppData").resolve("Local")
				} else {
					home.resolve(".config")
				}
				base.resolve("github-copilot").resolve("intellij").resolve("mcp.json")
			}

			ANTIGRAVITY -> home.resolve(".gemini").resolve("config").resolve("mcp_config.json")
		}
	}

	/** Returns the JSON key containing server definitions. */
	private fun serversKey(): String {
		return if (this == COPILOT) {
			"servers"
		} else {
			"mcpServers"
		}
	}

	/** Returns whether this target is enabled in the supplied settings. */
	fun enabled(d: BridgeSettings.Data): Boolean {
		return when (this) {
			AI_CHAT -> d.aiChat
			STUDIO -> d.studio
			AIR -> d.air
			COPILOT -> d.copilot
			ANTIGRAVITY -> d.antigravity
		}
	}

	/** Updates this target's enabled state. */
	fun setEnabled(d: BridgeSettings.Data, on: Boolean) {
		when (this) {
			AI_CHAT -> d.aiChat = on
			STUDIO -> d.studio = on
			AIR -> d.air = on
			COPILOT -> d.copilot = on
			ANTIGRAVITY -> d.antigravity = on
		}
	}

	/** Registers this target and returns whether its settings file changed. */
	@Throws(IOException::class)
	fun register(tools: Toolchain, relay: Relay?, server: BridgeServer?, key: String): Boolean {
		return when (this) {
			AI_CHAT -> false
			STUDIO -> McpJsonFile.register(requireNotNull(file()), requireNotNull(server).url, key)
			AIR, COPILOT -> stdio(tools, listOf(requireNotNull(relay).script.toString()))
			ANTIGRAVITY -> stdio(tools, listOf(tools.script.toString(), "serve", "--mcp"))
		}
	}

	/** Registers a stdio target and returns whether its settings file changed. */
	@Throws(IOException::class)
	private fun stdio(tools: Toolchain, args: List<String>): Boolean {
		return McpJsonFile.registerStdio(requireNotNull(file()), serversKey(), this == COPILOT, tools.node.toString(), args)
	}

	/** Removes this target's registration and returns whether a file changed. */
	@Throws(IOException::class)
	fun unregister(): Boolean {
		val file = file()
		return file != null && McpJsonFile.unregister(file, serversKey())
	}
}
