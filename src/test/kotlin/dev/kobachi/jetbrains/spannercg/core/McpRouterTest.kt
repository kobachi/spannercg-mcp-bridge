package dev.kobachi.jetbrains.spannercg.core

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpRouterTest {
	@Test
	fun initializeNegotiatesSupportedProtocolVersion() {
		val response = router().handle(
			buildJsonObject {
				put("jsonrpc", "2.0")
				put("id", 1)
				put("method", "initialize")
				putJsonObject("params") {
					put("protocolVersion", "2025-03-26")
				}
			}
		)

		assertEquals(
			"2025-03-26",
			response!!.getValue("result").jsonObject.getValue("protocolVersion").jsonPrimitive.content
		)
	}

	@Test
	fun notificationDoesNotProduceAResponse() {
		val response = router().handle(
			buildJsonObject {
				put("jsonrpc", "2.0")
				put("method", "ping")
			}
		)

		assertNull(response)
	}

	@Test
	fun toolsListContainsTheRequiredQueryProperty() {
		val response = router().handle(
			buildJsonObject {
				put("jsonrpc", "2.0")
				put("id", 1)
				put("method", "tools/list")
			}
		)
		val schema = response!!.getValue("result").jsonObject
			.getValue("tools").jsonArray.single().jsonObject
			.getValue("inputSchema").jsonObject

		assertTrue("query" in schema.getValue("properties").jsonObject)
		assertEquals("query", schema.getValue("required").jsonArray.single().jsonPrimitive.content)
	}

	@Test
	fun unknownMethodReturnsMethodNotFound() {
		val response = router().handle(
			buildJsonObject {
				put("jsonrpc", "2.0")
				put("id", JsonPrimitive(1))
				put("method", "unknown")
			}
		)

		assertEquals(-32601, response!!.getValue("error").jsonObject.getValue("code").jsonPrimitive.content.toInt())
	}

	private fun router(): McpRouter = McpRouter(
		object : McpRouter.ToolchainSource {
			override fun get(): Toolchain? = null
		}
	)
}
