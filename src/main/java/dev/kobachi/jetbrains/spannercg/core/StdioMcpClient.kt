package dev.kobachi.jetbrains.spannercg.core

import java.io.BufferedWriter
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Exchanges JSON-RPC messages with one project's `spannercg serve --mcp` process. */
internal class StdioMcpClient(tools: Toolchain, project: Path) : AutoCloseable {
	/** SpannerCG child process. */
	private val process: Process
	/** UTF-8 writer connected to the child process. */
	private val out: BufferedWriter
	/** Requests waiting for responses. */
	private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
	/** Generator for request identifiers. */
	private val ids = AtomicLong()

	/** Whether the client has been closed. */
	@Volatile
	private var closed = false

	init {
		Toolchain.requireLocalOnly()
		process = tools.process(project, "serve", "--mcp", "--path", project.toString())
			.redirectError(ProcessBuilder.Redirect.DISCARD).start()
		out = process.outputWriter(StandardCharsets.UTF_8)
		Thread({ readLoop() }, "spannercg-mcp-" + project.fileName).apply {
			isDaemon = true
			start()
		}
		try {
			val params = buildJsonObject {
				put("protocolVersion", "2025-06-18")
				putJsonObject("capabilities") {}
				putJsonObject("clientInfo") {
					put("name", "spannercg-mcp-bridge")
					put("version", "1.3.0")
				}
			}
			val reply = request("initialize", params, 60)
			if ("error" in reply) {
				// Abort startup when the child rejects MCP initialization.
				throw IOException("SpannerCG failed to initialize: " + reply.getValue("error"))
			}
			val note = buildJsonObject {
				put("jsonrpc", "2.0")
				put("method", "notifications/initialized")
			}
			send(note)
		} catch (e: IOException) {
			close()
			throw e
		} catch (e: RuntimeException) {
			close()
			throw e
		}
	}

	/** Whether the child process is running. */
	val isAlive: Boolean
		get() = !closed && process.isAlive

	/** Sends a request and returns its complete result or error message. */
	@Throws(IOException::class)
	fun request(method: String, params: JsonObject, timeoutSeconds: Long): JsonObject {
		val id = ids.incrementAndGet()
		val f = CompletableFuture<JsonObject>()
		pending[id] = f
		try {
			if (closed) {
				// Do not enqueue work after the client has been closed.
				throw IOException("SpannerCG is not running.")
			}
			val m = buildJsonObject {
				put("jsonrpc", "2.0")
				put("id", id)
				put("method", method)
				put("params", params)
			}
			send(m)
			return f.get(timeoutSeconds, TimeUnit.SECONDS)
		} catch (e: TimeoutException) {
			throw IOException("SpannerCG did not respond in time.", e)
		} catch (e: InterruptedException) {
			Thread.currentThread().interrupt()
			throw IOException("Interrupted.", e)
		} catch (e: ExecutionException) {
			throw IOException(e.cause?.message, e.cause)
		} finally {
			pending.remove(id)
		}
	}

	/** Sends one JSON-RPC message. */
	@Throws(IOException::class)
	private fun send(m: JsonObject) {
		synchronized(out) {
			out.write(m.toString())
			out.write('\n'.code)
			out.flush()
		}
	}

	/** Reads responses until the child process exits. */
	private fun readLoop() {
		try {
			process.inputReader(StandardCharsets.UTF_8).use { input ->
				var line = input.readLine()
				while (line != null) {
					if (line.isBlank()) {
						// Ignore framing-only lines emitted by the child process.
						line = input.readLine()
						continue
					}
					try {
						val m = Json.parseToJsonElement(line).jsonObject
						val id = m["id"]
						if (id == null || id is JsonNull) {
							// Ignore notifications because this client tracks responses by identifier.
							line = input.readLine()
							continue
						}
						if ("method" in m) {
							// Reject unsolicited requests because the bridge is response-only.
							val r = buildJsonObject {
								put("jsonrpc", "2.0")
								put("id", id)
								putJsonObject("error") {
									put("code", -32601)
									put("message", "Method not found")
								}
							}
							send(r)
						} else {
							// Complete the request waiting for this response identifier.
							pending[id.jsonPrimitive.content.toLong()]?.complete(m)
						}
					} catch (_: RuntimeException) {
					}
					line = input.readLine()
				}
			}
		} catch (_: IOException) {
		} catch (_: RuntimeException) {
		} finally {
			closed = true
			pending.values.forEach { it.completeExceptionally(IOException("SpannerCG exited.")) }
		}
	}

	/** Closes the input and stops the process if it does not exit promptly. */
	override fun close() {
		closed = true
		try {
			out.close()
		} catch (_: IOException) {
		}
		process.onExit().orTimeout(3, TimeUnit.SECONDS).exceptionally {
			process.destroy()
			null
		}
	}
}
