package dev.kobachi.jetbrains.spannercg.core

import java.io.IOException
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpJsonFileTest {
	@get:Rule
	val temporaryFolder = TemporaryFolder()

	@Test
	fun registerCreatesHttpEntryAndPreservesUnrelatedSettings() {
		val file = write(
			"""
			{
			  "mcpServers": {
			    "other": {"command": "other"}
			  }
			}
			""".trimIndent()
		)

		assertTrue(McpJsonFile.register(file, "http://127.0.0.1:38765/mcp", "secret"))

		val entry = readEntry(file, "mcpServers")
		assertEquals("http://127.0.0.1:38765/mcp", entry.getValue("httpUrl").jsonPrimitive.content)
		assertEquals("secret", entry.getValue("headers").jsonObject.getValue("X-API-Key").jsonPrimitive.content)
		assertFalse("url" in entry)
		assertTrue("other" in read(file).getValue("mcpServers").jsonObject)
		assertFalse(McpJsonFile.register(file, "http://127.0.0.1:38765/mcp", "secret"))
	}

	@Test
	fun registerStdioRemovesHttpSettingsAndWritesArguments() {
		val file = write(
			"""
			{
			  "servers": {
			    "spannercg": {
			      "httpUrl": "http://old",
			      "headers": {"X-API-Key": "old"},
			      "command": "old"
			    }
			  }
			}
			""".trimIndent()
		)

		assertTrue(McpJsonFile.registerStdio(file, "servers", true, "node", listOf("relay.mjs")))

		val entry = readEntry(file, "servers")
		assertEquals("node", entry.getValue("command").jsonPrimitive.content)
		assertEquals("relay.mjs", entry.getValue("args").jsonArray.single().jsonPrimitive.content)
		assertEquals("stdio", entry.getValue("type").jsonPrimitive.content)
		assertFalse("httpUrl" in entry)
		assertFalse("headers" in entry)
	}

	@Test
	fun unregisterRemovesOnlyThePluginEntry() {
		val file = write(
			"""
			{
			  "mcpServers": {
			    "spannercg": {"httpUrl": "http://127.0.0.1"},
			    "other": {"command": "other"}
			  }
			}
			""".trimIndent()
		)
		assertTrue(McpJsonFile.unregister(file))
		assertFalse("spannercg" in read(file).getValue("mcpServers").jsonObject)
		assertTrue("other" in read(file).getValue("mcpServers").jsonObject)
		assertTrue(file.resolveSibling("${file.fileName}.spannercg-backup").toFile().exists())
		assertFalse(McpJsonFile.unregister(file))
	}

	@Test(expected = IOException::class)
	fun malformedServerSectionIsRejected() {
		val file = write("""{"mcpServers": []}""")
		McpJsonFile.register(file, "http://127.0.0.1/mcp", "secret")
	}

	private fun write(content: String): Path {
		val file = temporaryFolder.newFile("mcp-${System.nanoTime()}.json").toPath()
		file.toFile().writeText(content)
		return file
	}

	private fun read(file: Path): JsonObject {
		return Json.parseToJsonElement(file.toFile().readText()).jsonObject
	}

	private fun readEntry(file: Path, key: String): JsonObject {
		return read(file).getValue(key).jsonObject.getValue(McpJsonFile.NAME).jsonObject
	}
}
