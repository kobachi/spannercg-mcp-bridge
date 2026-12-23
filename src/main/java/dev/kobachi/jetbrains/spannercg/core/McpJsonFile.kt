package dev.kobachi.jetbrains.spannercg.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Reads and writes only the plugin entry in MCP configuration files. */
object McpJsonFile {
	/** JSON key used for this plugin's server entry. */
	const val NAME = "spannercg"

	/** Formatter used for persisted configuration files. */
	@OptIn(ExperimentalSerializationApi::class)
	private val JSON = Json {
		prettyPrint = true
		prettyPrintIndent = "  "
	}

	/** Registers the HTTP server and returns whether the file changed. */
	@Throws(IOException::class)
	fun register(file: Path, url: String, key: String): Boolean {
		return edit(file, "mcpServers") { entry -> apply(entry, url, key) }
	}

	/** Registers a stdio server and returns whether the file changed. */
	@Throws(IOException::class)
	fun registerStdio(
		file: Path,
		serversKey: String,
		writeType: Boolean,
		command: String,
		arguments: List<String>,
	): Boolean {
		return edit(file, serversKey) { entry ->
			val clean = entry.toMutableMap().apply {
				arrayOf("url", "httpUrl", "serverUrl", "headers", "type").forEach(::remove)
				put("command", JsonPrimitive(command))
				put("args", buildJsonArray { arguments.forEach { add(JsonPrimitive(it)) } })
				if (writeType) {
					// Add the explicit stdio type required by targets using that schema.
					put("type", JsonPrimitive("stdio"))
				}
			}
			JsonObject(clean)
		}
	}

	/** Applies a change to one MCP server entry and reports whether the file changed. */
	@Throws(IOException::class)
	private fun edit(file: Path, key: String, change: (JsonObject) -> JsonObject): Boolean {
		val root = read(file)
		val servers = if (key in root) {
			// Preserve the existing server section when it has the expected shape.
			servers(file, root, key)
		} else {
			// Create the server section when the settings file has no such section.
			buildJsonObject {}
		}
		val before = servers[NAME]
		val after = change(
			if (before is JsonObject) {
				// Copy the existing entry before applying the requested update.
				JsonObject(before)
			} else {
				// Start with an empty entry when the existing value is absent or malformed.
				buildJsonObject {}
			}
		)
		if (after == before) {
			// Avoid rewriting the file when the requested registration is already current.
			return false
		}
		val updatedServers = servers.toMutableMap().apply { put(NAME, after) }
		val updatedRoot = root.toMutableMap().apply { put(key, JsonObject(updatedServers)) }
		write(file, JsonObject(updatedRoot))
		return true
	}

	/** Removes this plugin's registration and returns whether a file changed. */
	@JvmOverloads
	@Throws(IOException::class)
	fun unregister(file: Path, key: String = "mcpServers"): Boolean {
		if (!Files.exists(file)) {
			// Nothing can be removed when the settings file does not exist.
			return false
		}
		val root = read(file)
		if (key !in root) {
			// Report no change when the target section or entry is absent.
			return false
		}
		val servers = servers(file, root, key)
		if (NAME !in servers) {
			// Report no change when the target entry is absent.
			return false
		}
		val updatedServers = servers.toMutableMap().apply { remove(NAME) }
		val updatedRoot = root.toMutableMap().apply { put(key, JsonObject(updatedServers)) }
		write(file, JsonObject(updatedRoot))
		return true
	}

	/** Updates an entry with the bridge HTTP URL and authentication header. */
	private fun apply(entry: JsonObject, url: String, key: String): JsonObject {
		val headers = if (entry["headers"] is JsonObject) {
			// Preserve existing headers while updating the bridge key.
			entry.getValue("headers").jsonObject
		} else {
			// Create headers when the entry has none.
			buildJsonObject {}
		}
		return buildJsonObject {
			entry.forEach { (name, value) ->
				if (name != "url" && name != "headers") {
					// Preserve all unrelated server settings.
					put(name, value)
				}
			}
			put("httpUrl", url)
			put("headers", buildJsonObject {
				headers.forEach { (name, value) -> put(name, value) }
				put(BridgeServer.KEY_HEADER, key)
			})
		}
	}

	/** Returns a server section or rejects an unexpected configuration shape. */
	private fun servers(file: Path, root: JsonObject, key: String): JsonObject {
		val value = root[key]
		if (value !is JsonObject) {
			// Refuse to overwrite a settings file with an unexpected server section.
			throw IOException("Unexpected format in this MCP settings file, so it was left unchanged: $file")
		}
		return value
	}

	/** Reads a configuration file or returns an empty object when it is absent. */
	@Throws(IOException::class)
	private fun read(file: Path): JsonObject {
		if (!Files.exists(file)) {
			// Treat a missing settings file as an empty configuration.
			return buildJsonObject {}
		}
		val text = Files.readString(file)
		if (text.isBlank()) {
			// Treat an empty settings file as an empty configuration.
			return buildJsonObject {}
		}
		try {
			return when (val parsed = JSON.parseToJsonElement(text)) {
				is JsonObject -> parsed
				else -> throw IOException(
					"Unexpected format in this MCP settings file, so it was left unchanged: $file"
				)
			}
		} catch (e: RuntimeException) {
			throw IOException("Cannot read this MCP settings file, so it was left unchanged: $file", e)
		}
	}

	/** Writes a configuration file through a temporary file. */
	@Throws(IOException::class)
	private fun write(file: Path, root: JsonObject) {
		var target = file
		Files.createDirectories(target.parent)
		if (Files.isSymbolicLink(target)) {
			// Preserve the link target instead of replacing the link itself.
			target = target.toRealPath()
		}

		if (Files.exists(target)) {
			// Keep the previous configuration as a recovery backup.
			Files.copy(
				target,
				target.resolveSibling(target.fileName.toString() + ".spannercg-backup"),
				StandardCopyOption.REPLACE_EXISTING
			)
		}
		val tmp = Files.createTempFile(target.parent, "mcp", ".tmp")
		try {
			Files.writeString(tmp, JSON.encodeToString(JsonElement.serializer(), root) + "\n")
			Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
		} finally {
			Files.deleteIfExists(tmp)
		}
	}
}
