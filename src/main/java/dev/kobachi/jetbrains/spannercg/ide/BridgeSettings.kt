package dev.kobachi.jetbrains.spannercg.ide

import java.security.SecureRandom
import java.util.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/** Stores IDE-wide settings for the bridge. */
@State(
	name = "SpannerCgMcpBridge",
	storages = [Storage(value = "spannercg-mcp-bridge.xml", roamingType = RoamingType.DISABLED)]
)
class BridgeSettings : PersistentStateComponent<BridgeSettings.Data> {
	/** Contains persisted bridge settings. */
	class Data {
		/** Path to the Node.js executable. */
		var nodePath = ""
		/** Path to the SpannerCG installation. */
		var spannercgPath = ""
		/** Whether to create an index automatically when a project opens. */
		var autoIndex = false
		/** Whether to expose the tool through JetBrains AI Chat. */
		var aiChat = true
		/** Whether to expose the tool through Android Studio Agent. */
		var studio = true
		/** Whether to expose the tool through Air. */
		var air = false
		/** Whether to expose the tool through GitHub Copilot. */
		var copilot = false
		/** Whether to expose the tool through Antigravity. */
		var antigravity = false
		/** Preferred local HTTP port. */
		var port = 38765
		/** Authentication key for the local bridge. */
		var apiKey = ""
	}

	/** Current persisted settings. */
	private var data = Data()

	/** Returns the settings, generating an authentication key when necessary. */
	@Synchronized
	override fun getState(): Data {
		if (data.apiKey.isEmpty()) {
			// Generate the key lazily so old settings files remain valid.
			val b = ByteArray(24)
			SecureRandom().nextBytes(b)
			data.apiKey = HexFormat.of().formatHex(b)
		}
		return data
	}

	/** Replaces the persisted settings with the supplied state. */
	@Synchronized
	override fun loadState(state: Data) {
		data = state
	}

	/** Whether the required Node.js and SpannerCG paths are configured. */
	val isConfigured: Boolean
		get() {
			val d = getState()
			return d.nodePath.isNotBlank() && d.spannercgPath.isNotBlank()
		}

	companion object {
		/** Application-level settings service. */
		val instance: BridgeSettings
			get() = requireNotNull(ApplicationManager.getApplication().getService(BridgeSettings::class.java))
	}
}
