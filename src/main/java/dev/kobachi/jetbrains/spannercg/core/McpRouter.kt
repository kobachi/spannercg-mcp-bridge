package dev.kobachi.jetbrains.spannercg.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Handles MCP requests and routes them to SpannerCG clients for open projects.
 *
 * @property tools Source used to resolve the configured SpannerCG toolchain.
 */
class McpRouter(private val tools: ToolchainSource) : AutoCloseable {
	/** Supplies the toolchain used to start project clients. */
	interface ToolchainSource {
		/** Returns the configured toolchain, or null when it is unavailable. */
		@Throws(IOException::class)
		fun get(): Toolchain?
	}

	/**
	 * Tracks one open project and its lazily started client.
	 *
	 * @property root Canonical project root.
	 */
	private class Entry(val root: Path) {
		/** Project-local MCP client. */
		var client: StdioMcpClient? = null

		/** Whether indexing is currently running. */
		@Volatile
		var indexing = false
		/** Whether the project has been removed. */
		var removed = false
	}

	/** Open projects indexed by canonical path. */
	private val projects = ConcurrentHashMap<Path, Entry>()

	/** Adds a project to the routing table. */
	fun addProject(root: Path) {
		projects.computeIfAbsent(canonical(root)) { Entry(root) }
	}

	/** Removes a project and closes its client. */
	fun removeProject(root: Path) {
		val e = projects.remove(canonical(root))
		if (e != null) {
			// Close the client while the entry is marked as removed.
			synchronized(e) {
				e.removed = true
				stop(e)
			}
		}
	}

	/** Marks whether a project's index is being built. */
	fun setIndexing(root: Path, on: Boolean) {
		val e = projects[canonical(root)]
		if (e != null) {
			// Update only projects that are still registered.
			e.indexing = on
		}
	}

	/** Stops all clients so the next request uses current settings. */
	fun restartAll() {
		for (e in projects.values) {
			synchronized(e) {
				stop(e)
			}
		}
	}

	/** Returns a live project client, starting it lazily when necessary. */
	@Throws(IOException::class)
	private fun client(e: Entry): StdioMcpClient {
		synchronized(e) {
			if (e.removed) {
				// Reject requests that race with project closure.
				throw IOException("The project was closed.")
			}
			val current = e.client
			if (current == null || !current.isAlive) {
				// Restart a missing or exited client before serving the request.
				stop(e)
				val toolchain = tools.get()
				if (toolchain == null) {
					// Fail explicitly when the IDE has no configured toolchain.
					throw IOException("The toolchain is unavailable.")
				}
				e.client = StdioMcpClient(toolchain, e.root)
			}
			return requireNotNull(e.client)
		}
	}

	/** Calls the exposed tool and returns its MCP tool result. */
	fun callTool(project: Path, arguments: JsonObject): JsonObject {
		val args = buildJsonObject {
			arguments.forEach { (name, value) -> put(name, value) }
			put("projectPath", project.toString())
		}
		val params = buildJsonObject {
			put("name", TOOL)
			put("arguments", args)
		}
		val reply = call(JsonPrimitive(0), params, null)
		if ("result" in reply) {
			// Return the successful tool result without its JSON-RPC envelope.
			return reply.getValue("result").jsonObject
		}
		// Preserve the error as the tool result shape expected by callers.
		return failure(JsonPrimitive(0), reply.getValue("error").toString()).getValue("result").jsonObject
	}

	/** Handles an MCP request and returns null for notifications without responses. */
	@JvmOverloads
	fun handle(req: JsonObject, cwd: String? = null): JsonObject? {
		val id = req["id"]
		if ("method" !in req) {
			// Ignore objects that are not MCP requests.
			return null
		}
		val methodElement = req.getValue("method")
		if (!isString(methodElement)) {
			// Reject requests whose method is not a JSON string.
			return error(id, -32600, "Invalid Request")
		}
		if (id == null || id is JsonNull) {
			// Notifications do not receive response envelopes.
			return null
		}
		val params = if (req["params"] is JsonObject) {
			// Use the supplied object parameters when they are well formed.
			req.getValue("params").jsonObject
		} else {
			// Treat missing or non-object parameters as an empty object.
			buildJsonObject {}
		}
		return when (methodElement.jsonPrimitive.content) {
			"initialize" -> result(id, initialize(params))
			"ping" -> result(id, buildJsonObject {})
			"tools/list" -> result(id, toolList())
			"tools/call" -> call(id, params, cwd)
			else -> error(id, -32601, "Method not found")
		}
	}

	/** Routes a tools/call request to the selected project client. */
	private fun call(id: JsonElement, params: JsonObject, cwd: String?): JsonObject {
		val name = params["name"]
		if (!isString(name) || TOOL != name?.jsonPrimitive?.content) {
			// Reject calls for tools that are not exposed by this bridge.
			return error(id, -32602, "Unknown tool")
		}
		val args = if (params["arguments"] is JsonObject) {
			// Preserve the caller's object arguments for the child process.
			params.getValue("arguments").jsonObject
		} else {
			// Allow tools/call requests without arguments.
			buildJsonObject {}
		}
		val mutableArgs = args.toMutableMap()
		val path = mutableArgs.remove("projectPath")
		val asked = if (isString(path)) {
			path?.jsonPrimitive?.content.orEmpty()
		} else {
			""
		}
		var e = if (asked.isBlank() && cwd != null) {
			// Prefer the request working directory when no project path was supplied.
			find(cwd)
		} else {
			// Defer to explicit project-path lookup below.
			null
		}
		if (e == null) {
			// Resolve an explicitly supplied project path when necessary.
			e = find(asked)
		}
		if (e == null) {
			// Explain whether the IDE has no candidates or needs an explicit project path.
			val message = if (projects.isEmpty()) {
				"No project is open in the IDE."
			} else {
				"Pass projectPath as one of the open projects: " + projects.keys.sorted()
			}
			return failure(id, message)
		}
		if (e.indexing) {
			// Defer searches until the project's index is stable.
			return failure(id, "The index for " + e.root + " is being built. Read files directly for now.")
		}
		if (!isIndexed(e.root)) {
			// Require an index before starting the project-local MCP client.
			return failure(
				id,
				e.root.toString() + " has no index yet. Ask the user to run Tools > SpannerCG: Create or Update Index."
			)
		}
		val p = buildJsonObject {
			put("name", TOOL)
			put("arguments", JsonObject(mutableArgs))
		}
		try {
			val reply = client(e).request("tools/call", p, 120)
			return if ("error" in reply) {
				envelope(id, "error", reply.getValue("error"))
			} else {
				envelope(id, "result", reply.getValue("result"))
			}
		} catch (ex: IOException) {
			// Convert child-process failures into an MCP tool error.
			return failure(id, "SpannerCG error: " + ex.message)
		}
	}

	/** Finds the most specific open project containing a path. */
	private fun find(raw: String?): Entry? {
		if (raw.isNullOrBlank()) {
			return if (projects.size == 1) {
				// Infer the project only when exactly one project is open.
				projects.values.iterator().next()
			} else {
				// Require an explicit path when multiple projects are open.
				null
			}
		}
		val p = try {
			canonical(Path.of(raw.trim()))
		} catch (_: InvalidPathException) {
			// Invalid paths cannot identify an open project.
			return null
		}
		var best: Entry? = null
		for (e in projects.values) {
			if (p.startsWith(e.root) && (best == null || e.root.nameCount > best.root.nameCount)) {
				// Prefer the deepest open project containing the requested path.
				best = e
			}
		}
		return best
	}

	/** Closes all project clients. */
	override fun close() {
		for (p in projects.keys.toSet()) removeProject(p)
	}

	companion object {
		/** Name of the single exploration tool exposed by the bridge. */
		const val TOOL = "spannercg_explore"
		/** Protocol versions supported by the bridge. */
		private val VERSIONS = listOf("2025-06-18", "2025-03-26")

		/** Returns a canonical path even when the path does not exist yet. */
		fun canonical(p: Path): Path {
			return try {
				p.toRealPath()
			} catch (_: IOException) {
				p.toAbsolutePath().normalize()
			}
		}

		/** Returns whether the project has a local SpannerCG index. */
		fun isIndexed(root: Path): Boolean {
			return Files.isRegularFile(root.resolve(".spannercg").resolve("spannercg.db"))
		}

		/** Stops a project client and clears its reference. */
		private fun stop(e: Entry) {
			// Closing is idempotent and releases the process before clearing the reference.
			e.client?.close()
			e.client = null
		}

		/** Returns the exposed tool definition. */
		fun toolDefinition(): JsonObject {
			return toolList()["tools"]!!.jsonArray.first().jsonObject
		}

		/** Builds the MCP initialize response. */
		private fun initialize(params: JsonObject): JsonObject {
			val asked = params["protocolVersion"]
			return buildJsonObject {
				put(
					"protocolVersion",
					if (isString(asked) && VERSIONS.contains(asked?.jsonPrimitive?.content)) {
						// Echo a protocol version supported by both peers.
						asked?.jsonPrimitive?.content.orEmpty()
					} else {
						// Fall back to the newest protocol version supported here.
						VERSIONS[0]
					}
				)
				putJsonObject("capabilities") {
					putJsonObject("tools") {}
				}
				putJsonObject("serverInfo") {
					put("name", "spannercg")
					put("version", "1.3.0")
				}
				put(
					"instructions",
					"Code search over the projects open in this IDE. "
							+ "Always pass projectPath: the absolute path of the project you are working in."
				)
			}
		}

		/** Builds the MCP tools/list response. */
		private fun toolList(): JsonObject {
			val props = buildJsonObject {
				put(
					"query", prop(
						"string",
						"Symbol names, file names, short code terms, or a question about how the code works."
					)
				)
				put("maxFiles", prop("number", "Maximum number of files to return source from. Default 12."))
				put(
					"projectPath", prop(
						"string",
						"Absolute path of the project you are working in. May be omitted only when one project is open in the IDE."
					)
				)
			}
			val schema = buildJsonObject {
				put("type", "object")
				put("properties", props)
				put("required", buildJsonArray { add(JsonPrimitive("query")) })
			}
			val hints = buildJsonObject {
				put("readOnlyHint", true)
				put("destructiveHint", false)
				put("idempotentHint", true)
				put("openWorldHint", false)
			}
			val tool = buildJsonObject {
				put("name", TOOL)
				put(
					"description", "Search the project's code index. Returns the source of matching symbols "
							+ "grouped by file, with callers and call paths. Use it first to understand code or before editing it."
				)
				put("inputSchema", schema)
				put("annotations", hints)
			}
			return buildJsonObject {
				put("tools", buildJsonArray { add(tool) })
			}
		}

		/** Builds one JSON schema property definition. */
		private fun prop(type: String, description: String): JsonObject {
			return buildJsonObject {
				put("type", type)
				put("description", description)
			}
		}

		/** Returns whether a JSON element is a string primitive. */
		private fun isString(e: JsonElement?): Boolean =
			e is JsonPrimitive && e.isString

		/** Wraps a result in a JSON-RPC response envelope. */
		private fun result(id: JsonElement, r: JsonObject): JsonObject {
			return envelope(id, "result", r)
		}

		/** Builds a tool failure result. */
		private fun failure(id: JsonElement, text: String?): JsonObject {
			val content = buildJsonObject {
				put("type", "text")
				put("text", text)
			}
			return result(
				id,
				buildJsonObject {
					put("content", buildJsonArray { add(content) })
					put("isError", JsonPrimitive(true))
				}
			)
		}

		/** Builds a JSON-RPC error response. */
		fun error(id: JsonElement?, code: Int, message: String): JsonObject {
			return envelope(
				id,
				"error",
				buildJsonObject {
					put("code", code)
					put("message", message)
				}
			)
		}

		/** Wraps a value in a JSON-RPC response envelope. */
		private fun envelope(id: JsonElement?, key: String, value: JsonElement?): JsonObject {
			return buildJsonObject {
				put("jsonrpc", "2.0")
				put("id", id ?: JsonNull)
				put(key, value ?: JsonNull)
			}
		}
	}
}
