package dev.kobachi.jetbrains.spannercg.ide.mcpserver

import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolCategory
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolSchema
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.mcpserver.project
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import dev.kobachi.jetbrains.spannercg.core.McpRouter
import dev.kobachi.jetbrains.spannercg.ide.BridgeService
import dev.kobachi.jetbrains.spannercg.ide.BridgeSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Adds the SpannerCG exploration tool to the IDE's built-in MCP server. */
class ExploreToolsProvider : McpToolsProvider {
	/** Cached tool list created when the MCP server first requests it. */
	private var tools: List<McpTool>? = null

	/** Returns the tool list, which reflects settings after the next IDE restart. */
	@Synchronized
	override fun getTools(): List<McpTool> {
		if (!BridgeSettings.instance.getState().aiChat) {
			// Hide the provider when AI Chat integration is disabled.
			return emptyList()
		}
		if (tools == null) {
			// Create the tool lazily because the MCP API may be unavailable at load time.
			try {
				tools = listOf(ExploreTool())
			} catch (e: LinkageError) {
				LOG.warn(e)
				tools = emptyList()
			}
		}
		return tools.orEmpty()
	}

	/** Exposes the SpannerCG exploration tool through the MCP API. */
	private class ExploreTool : McpTool {
		/** MCP descriptor generated from the bridge tool schema. */
		override val descriptor: McpToolDescriptor = descriptor()

		/** Executes a search for the project associated with the MCP coroutine. */
		override suspend fun call(args: JsonObject): McpToolCallResult {
			val project = currentCoroutineContext().project
			val arguments = Json.parseToJsonElement(args.toString()).jsonObject
			return withContext(Dispatchers.IO) { run(project, arguments) }
		}

		companion object {
			/** Builds the MCP descriptor for the exploration tool. */
			private fun descriptor(): McpToolDescriptor {
				val def = requireNotNull(McpRouter.toolDefinition())
				val owner = ExploreToolsProvider::class.java.name
				val properties = Json.parseToJsonElement(
					def.getValue("inputSchema").jsonObject.getValue("properties").toString()
				).jsonObject
				return McpToolDescriptor(
					McpRouter.TOOL, "SpannerCG", def.getValue("description").jsonPrimitive.content,
					McpToolCategory("SpannerCG", owner, isExperimental = false, alwaysIncluded = true), "$owner.${McpRouter.TOOL}",
					McpToolSchema(
						properties,
						setOf("query"),
						emptyMap(),
						"definitions"
					), null, null
				)
			}

			/** Executes the bridge request and converts its result to an MCP result. */
			private fun run(project: Project, arguments: JsonObject): McpToolCallResult {
				try {
					val r = BridgeService.instance.explore(project, arguments)
					val content = text(r.getValue("content").jsonArray)
					return if (r["isError"]?.jsonPrimitive?.booleanOrNull == true) {
						// Mark bridge failures as MCP tool errors.
						McpToolCallResult.error(content, null)
					} else {
						// Return successful searches as ordinary MCP text content.
						McpToolCallResult.text(content, null)
					}
				} catch (e: RuntimeException) {
					return McpToolCallResult.error(e.message.orEmpty(), null)
				}
			}

			/** Extracts text blocks from an MCP content array. */
			private fun text(content: JsonArray): String {
				val b = StringBuilder()
				for (e in content) {
					val o = e.jsonObject
					if ("text" in o) {
						// Preserve only textual MCP content blocks.
						val separator = if (b.isEmpty()) {
							""
						} else {
							"\n"
						}
						b.append(separator).append(o.getValue("text").jsonPrimitive.content)
					}
				}
				return b.toString()
			}
		}
	}

	companion object {
		/** Logger for provider compatibility failures. */
		private val LOG = Logger.getInstance(ExploreToolsProvider::class.java)
	}
}
