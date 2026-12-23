package dev.kobachi.jetbrains.spannercg.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray

/**
 * Serves the MCP endpoint on loopback using streamable HTTP.
 *
 * @property router Request router used by the endpoint.
 */
class BridgeServer(private val router: McpRouter, key: String, preferredPort: Int) : AutoCloseable {
	/** HTTP server bound to the selected local port. */
	private val server: HttpServer
	/** Executor used for HTTP requests. */
	private val pool = Executors.newCachedThreadPool { r ->
		Thread(r, "spannercg-http").apply { isDaemon = true }
	}
	/** Authentication key encoded as UTF-8 bytes. */
	private val key = key.toByteArray(StandardCharsets.UTF_8)

	/** Binds the preferred port or one of the next twenty ports. */
	init {
		var s: HttpServer? = null
		var p = preferredPort
		while (s == null) {
			try {
				s = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), p), 0)
			} catch (e: BindException) {
				if (p >= preferredPort + 20 || p >= 65535) {
					// Stop searching after the allowed port range is exhausted.
					throw e
				}
			}
			p++
		}
		server = s
		server.executor = pool
		server.createContext("/mcp") { serve(it) }
		server.start()
	}

	/** Port selected for the local server. */
	val port get() = server.address.port

	/** URL clients use to reach the local MCP endpoint. */
	val url = "http://127.0.0.1:$port/mcp"

	/** Validates and serves one HTTP request. */
	@Throws(IOException::class)
	private fun serve(x: HttpExchange) {
		x.use {
			if (!localHost(x.requestHeaders.getFirst("Host")) || x.requestHeaders.containsKey("Origin")) {
				// Reject non-loopback or browser-originated requests.
				reply(x, 403, null)
				return
			}
			val given = x.requestHeaders.getFirst(KEY_HEADER)
			if (given == null || !MessageDigest.isEqual(key, given.toByteArray(StandardCharsets.UTF_8))) {
				// Reject requests without the configured authentication key.
				reply(x, 401, null)
				return
			}
			if (x.requestURI.getPath() != "/mcp") {
				// Reject paths other than the registered MCP endpoint.
				reply(x, 404, null)
				return
			}
			if (x.requestMethod != "POST") {
				// The streamable HTTP endpoint accepts only POST requests.
				x.responseHeaders.set("Allow", "POST")
				reply(x, 405, null)
				return
			}
			val body = x.requestBody.readNBytes(MAX_BODY + 1)
			if (body.size > MAX_BODY) {
				// Reject oversized request bodies before parsing them.
				reply(x, 413, null)
				return
			}
			val input = try {
				Json.parseToJsonElement(String(body, StandardCharsets.UTF_8))
			} catch (_: RuntimeException) {
				// Return the JSON-RPC parse error required for invalid JSON.
				reply(x, 400, McpRouter.error(null, -32700, "Parse error"))
				return
			}
			val cwd = decode(x.requestHeaders.getFirst("X-SpannerCG-Cwd"))
			var output: JsonElement? = null
			if (input is JsonObject) {
				// Route a single JSON-RPC request.
				output = router.handle(input, cwd)
			} else if (input is JsonArray && input.isNotEmpty()) {
				// Route each request in a non-empty JSON-RPC batch.
				val replies = buildJsonArray {
					for (e in input) {
						val r = if (e is JsonObject) {
							// Route valid batch members and reject invalid members individually.
							router.handle(e, cwd)
						} else {
							McpRouter.error(null, -32600, "Invalid Request")
						}
						if (r != null) {
							// Notifications do not contribute a response to the batch.
							add(r)
						}
					}
				}
				if (replies.isNotEmpty()) {
					// Return a batch only when at least one request produced a response.
					output = replies
				}
			} else {
				// Reject empty batches and values that are not JSON-RPC requests.
				reply(x, 400, McpRouter.error(null, -32600, "Invalid Request"))
				return
			}
			val status = if (output == null) {
				202
			} else {
				200
			}
			reply(x, status, output)
		}
	}

	/** Returns whether the request host is this server's loopback address. */
	private fun localHost(host: String?): Boolean {
		return ("127.0.0.1:$port") == host || ("localhost:$port").equals(host, ignoreCase = true)
	}

	/** Stops the HTTP server and its executor. */
	override fun close() {
		server.stop(0)
		pool.shutdownNow()
	}

	companion object {
		/** Header carrying the shared secret for bridge requests. */
		const val KEY_HEADER = "X-API-Key"
		/** Maximum accepted request body size in bytes. */
		private const val MAX_BODY = 4 * 1024 * 1024

		/** Decodes an optional request header. */
		private fun decode(header: String?): String? {
			if (header == null) {
				// Preserve the absence of an optional header.
				return null
			}
			return try {
				URLDecoder.decode(header.replace("+", "%2B"), StandardCharsets.UTF_8)
			} catch (_: IllegalArgumentException) {
				null
			}
		}

		/** Sends an HTTP response with an optional JSON body. */
		@Throws(IOException::class)
		private fun reply(x: HttpExchange, status: Int, body: JsonElement?) {
			if (body == null) {
				// Use a zero-length response when no JSON body is available.
				x.sendResponseHeaders(status, -1)
				return
			}
			val b = body.toString().toByteArray(StandardCharsets.UTF_8)
			x.responseHeaders.set("Content-Type", "application/json")
			x.sendResponseHeaders(status, b.size.toLong())
			x.responseBody.write(b)
		}
	}
}
