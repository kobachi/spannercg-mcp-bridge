package dev.kobachi.jetbrains.spannercg.core

import java.io.IOException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * A JSON object whose comments and unchanged text are retained when it is edited.
 *
 * @property text Original JSONC source.
 * @property masked Source with comments masked as whitespace.
 * @property root Parsed root object.
 */
internal class JsoncDocument private constructor(
	private val text: String,
	private val masked: String,
	val root: JsonObject,
) {
	/**
	 * A property and the positions of its value and following comma.
	 *
	 * @property name Parsed property name.
	 * @property start Beginning of the property name.
	 * @property valueStart Beginning of the value.
	 * @property valueEnd Position after the value.
	 * @property comma Position of the following comma, if present.
	 */
	private data class Property(
		val name: String,
		val start: Int,
		val valueStart: Int,
		val valueEnd: Int,
		val comma: Int?,
	)

	/**
	 * A replacement in the original document.
	 *
	 * @property start Beginning of the replaced range.
	 * @property end Position after the replaced range.
	 * @property replacement Text replacing the range.
	 */
	private data class Edit(val start: Int, val end: Int, val replacement: String)

	/** Returns this document with the specified object changes applied. */
	fun update(updated: JsonObject): String {
		val edits = mutableListOf<Edit>()
		updateObject(skipWhitespace(0), root, updated, edits)
		val result = StringBuilder(text)
		for (edit in edits.sortedByDescending { it.start }) {
			result.replace(edit.start, edit.end, edit.replacement)
		}
		val updatedText = result.toString()
		val parsed = try {
			parse(updatedText).root
		} catch (e: RuntimeException) {
			throw IOException("Cannot safely update this MCP settings file.", e)
		}
		if (parsed != updated) {
			// Refuse to persist an edit that does not represent the requested configuration.
			throw IOException("Cannot safely update this MCP settings file.")
		}
		return updatedText
	}

	/** Adds changes needed to update an object while retaining its comments. */
	private fun updateObject(start: Int, before: JsonObject, after: JsonObject, edits: MutableList<Edit>) {
		val properties = properties(start)
		val remaining = properties.filter { it.name in after }
		for (property in properties) {
			val old = before.getValue(property.name)
			val new = after[property.name]
			if (new == null) {
				// Keep comments belonging to removed properties.
				edits.add(Edit(property.start, property.valueEnd, commentsAndWhitespace(property.start, property.valueEnd)))
			} else if (old != new) {
				// Keep the surrounding object intact when only its contents change.
				if (old is JsonObject && new is JsonObject) {
					// Update nested properties without rewriting their surrounding comments.
					updateObject(property.valueStart, old, new, edits)
				} else {
					// Preserve comments within a replaced value.
					val comments = commentsAndWhitespace(property.valueStart, property.valueEnd)
					edits.add(Edit(property.valueStart, property.valueEnd, comments + encode(new)))
				}
			}
			if (property.comma != null) {
				// Keep commas only between properties that remain.
				val keep = property.name in after && remaining.lastOrNull()?.name != property.name
				if (!keep) {
					// Drop redundant and trailing commas before inserting new properties.
					edits.add(Edit(property.comma, property.comma + 1, ""))
				}
			}
		}
		val added = after.keys.filter { it !in before }
		if (added.isNotEmpty()) {
			// Add new properties after existing comments and properties.
			val end = valueEnd(start) - 1
			val prefix = if (remaining.isEmpty()) {
				// No separator is needed in an empty object.
				""
			} else {
				","
			}
			val newline = if ("\r\n" in text) {
				// Follow the existing Windows line-ending style.
				"\r\n"
			} else {
				"\n"
			}
			val lineStart = text.lastIndexOf('\n', start - 1) + 1
			val parentIndent = text.substring(lineStart, start).takeWhile { it == ' ' || it == '\t' }
			val indent = "$parentIndent  "
			val values = added.joinToString(",$newline$indent") { name ->
				val value = encode(after.getValue(name)).replace("\n", newline + indent)
				"${encodeString(name)}: $value"
			}
			edits.add(Edit(end, end, "$prefix$newline$indent$values$newline$parentIndent"))
		}
	}

	/** Returns object properties in source order. */
	private fun properties(start: Int): List<Property> {
		val result = mutableListOf<Property>()
		val names = mutableSetOf<String>()
		var index = skipWhitespace(start + 1)
		while (masked[index] != '}') {
			val keyStart = index
			val keyEnd = stringEnd(keyStart)
			val name = JSON.parseToJsonElement(masked.substring(keyStart, keyEnd)).jsonPrimitive.content
			if (!names.add(name)) {
				// Reject ambiguous objects instead of changing the wrong duplicate property.
				throw IOException("Duplicate property in MCP settings: $name")
			}
			val valueStart = skipWhitespace(skipWhitespace(keyEnd) + 1)
			val valueEnd = valueEnd(valueStart)
			index = skipWhitespace(valueEnd)
			val comma = if (masked[index] == ',') {
				// Record the separator for later removal if needed.
				index++
			} else {
				null
			}
			result.add(Property(name, keyStart, valueStart, valueEnd, comma))
			index = skipWhitespace(index)
		}
		return result
	}

	/** Returns the end of a validated JSON value. */
	private fun valueEnd(start: Int): Int {
		if (masked[start] == '"') {
			// String delimiters inside escaped text do not terminate the value.
			return stringEnd(start)
		}
		if (masked[start] == '{' || masked[start] == '[') {
			// Skip nested arrays and objects without treating strings as delimiters.
			var depth = 1
			var index = start + 1
			while (depth > 0) {
				when (masked[index]) {
					'"' -> {
						// Skip delimiters inside strings.
						index = stringEnd(index)
					}
					'{', '[' -> {
						// Enter a nested value.
						depth++
						index++
					}
					'}', ']' -> {
						// Leave the current nested value.
						depth--
						index++
					}
					else -> {
						// Continue through other value content.
						index++
					}
				}
			}
			return index
		}
		var index = start
		while (index < masked.length && !masked[index].isWhitespace() && masked[index] !in ",]}") {
			index++
		}
		return index
	}

	/** Returns the position after a validated JSON string. */
	private fun stringEnd(start: Int): Int {
		var index = start + 1
		while (masked[index] != '"') {
			if (masked[index] == '\\') {
				// Escaped characters cannot end the string.
				index++
			}
			index++
		}
		return index + 1
	}

	/** Skips whitespace and masked comments. */
	private fun skipWhitespace(start: Int): Int {
		var index = start
		while (index < masked.length && masked[index].isWhitespace()) {
			index++
		}
		return index
	}

	/** Retains comments and whitespace from a removed source range. */
	private fun commentsAndWhitespace(start: Int, end: Int): String {
		return buildString {
			for (index in start until end) {
				if (masked[index].isWhitespace()) {
					// Masked comment characters and original whitespace remain in place.
					append(text[index])
				}
			}
		}
	}

	/** Parses and formats JSONC documents. */
	companion object {
		/** Parser and formatter for JSON values. */
		@OptIn(ExperimentalSerializationApi::class)
		private val JSON = Json {
			prettyPrint = true
			prettyPrintIndent = "  "
			allowTrailingComma = true
		}

		/** Parses a JSON object with line and block comments. */
		fun parse(source: String): JsoncDocument {
			val text = if (source.isBlank()) {
				// Treat an empty file as an empty configuration.
				"{}"
			} else {
				source
			}
			val masked = maskComments(text)
			val root = JSON.parseToJsonElement(masked)
			if (root !is JsonObject) {
				// MCP settings must be a JSON object.
				throw IOException("Unexpected format in this MCP settings file.")
			}
			return JsoncDocument(text, masked, root)
		}

		/** Encodes a JSON value. */
		private fun encode(value: JsonElement): String {
			return JSON.encodeToString(JsonElement.serializer(), value)
		}

		/** Encodes a JSON property name. */
		private fun encodeString(value: String): String {
			return encode(JsonPrimitive(value))
		}

		/** Masks comments without changing source offsets or content inside strings. */
		private fun maskComments(text: String): String {
			val result = StringBuilder(text)
			var index = 0
			var inString = false
			while (index < text.length) {
				if (inString && text[index] == '\\') {
					// Escaped quotes do not end a string.
					index += 2
				} else if (text[index] == '"') {
					// Comment markers inside strings are ordinary characters.
					inString = !inString
					index++
				} else if (!inString && text.startsWith("//", index)) {
					// Replace a line comment with whitespace while preserving its line ending.
					while (index < text.length && text[index] != '\n' && text[index] != '\r') {
						result.setCharAt(index++, ' ')
					}
				} else if (!inString && text.startsWith("/*", index)) {
					// Replace a complete block comment without changing source offsets.
					val end = text.indexOf("*/", index + 2)
					if (end < 0) {
						// Refuse malformed comments rather than modifying the file.
						throw IOException("Unterminated comment in MCP settings.")
					}
					while (index < end + 2) {
						if (text[index] != '\n' && text[index] != '\r') {
							// Preserve line endings for both parsing and retained comments.
							result.setCharAt(index, ' ')
						}
						index++
					}
				} else {
					index++
				}
			}
			return result.toString()
		}
	}
}
