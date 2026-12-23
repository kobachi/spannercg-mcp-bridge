package dev.kobachi.jetbrains.spannercg.core

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Provides a relay script for agents that support only stdio.
 *
 * @property script Installed relay script path.
 */
class Relay private constructor(val script: Path) {
	companion object {
		/** Installs the relay script and connection data, then returns the installed script. */
		@Throws(IOException::class)
		fun install(directory: Path, port: Int, key: String): Relay {
			Files.createDirectories(directory)
			val source: ByteArray
			Relay::class.java.getResourceAsStream("/spannercg-mcp-bridge/relay.mjs").use { input ->
				if (input == null) {
					// Installation cannot continue without the bundled relay resource.
					throw IOException("The relay script is missing from the plugin.")
				}
				source = input.readAllBytes()
			}
			val connection = buildJsonObject {
				put("port", port)
				put("key", key)
			}
			replace(directory.resolve("connection.json"), connection.toString().toByteArray(StandardCharsets.UTF_8))
			val script = directory.resolve("relay.mjs")
			replace(script, source)
			return Relay(script)
		}

		/** Replaces a file atomically with the supplied content. */
		@Throws(IOException::class)
		private fun replace(file: Path, content: ByteArray) {
			val tmp = Files.createTempFile(file.parent, "bridge", ".tmp")
			try {
				Files.write(tmp, content)
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
			} finally {
				Files.deleteIfExists(tmp)
			}
		}
	}
}
