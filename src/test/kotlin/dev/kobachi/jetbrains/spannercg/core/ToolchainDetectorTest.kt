package dev.kobachi.jetbrains.spannercg.core

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Tests detection of Node.js and global SpannerCG installations. */
class ToolchainDetectorTest {
	/** Temporary executable and package locations. */
	@get:Rule
	val temporaryFolder = TemporaryFolder()

	@Test
	fun detectsWindowsPathsWithSpacesAndRunsNpmCommandFile() {
		val directory = temporaryFolder.newFolder("Program Files").toPath()
		val node = executable(directory, "node.exe")
		val npm = executable(directory, "npm.cmd")
		val spannercg = executable(directory, "spannercg.cmd")
		val packageDir = packageDirectory(directory)
		val commands = mutableListOf<List<String>>()
		val detector = ToolchainDetector(true) { command ->
			commands.add(command)
			when (command) {
				listOf("where.exe", "node") -> {
					// Return the detected Node.js path.
					ToolchainDetector.Output(0, "$node\n")
				}
				listOf("where.exe", "npm") -> {
					// Return the detected npm command script.
					ToolchainDetector.Output(0, "$npm\n")
				}
				listOf("where.exe", "spannercg") -> {
					// Return the detected SpannerCG command.
					ToolchainDetector.Output(0, "$spannercg\n")
				}
				else -> {
					// npm warnings on stderr do not change the prefix.
					ToolchainDetector.Output(0, "$directory\n", "npm warning")
				}
			}
		}

		val result = detector.detect()

		assertEquals(node, result.node)
		assertEquals(packageDir, result.spannercg)
		assertTrue(result.errors.isEmpty())
		assertEquals(listOf("cmd.exe", "/d", "/s", "/c", "\"\"$npm\" config get prefix\""), commands.last())
	}

	@Test
	fun detectsUnixGlobalPackageAndWhereisPathsWithSpaces() {
		val directory = temporaryFolder.newFolder("unix tools").toPath()
		val node = executable(directory, "node")
		val npm = executable(directory, "npm")
		val spannercg = executable(directory, "spannercg")
		val packageDir = packageDirectory(directory.resolve("lib"))
		val detector = ToolchainDetector(false) { command ->
			when (command) {
				listOf("whereis", "node") -> {
					// Return the Node.js result.
					ToolchainDetector.Output(0, "node: $node\n")
				}
				listOf("whereis", "npm") -> {
					// Return the npm result.
					ToolchainDetector.Output(0, "npm: $npm\n")
				}
				listOf("whereis", "spannercg") -> {
					// Return the SpannerCG result.
					ToolchainDetector.Output(0, "spannercg: $spannercg\n")
				}
				else -> {
					// Return npm's prefix.
					ToolchainDetector.Output(0, "$directory\n")
				}
			}
		}

		val result = detector.detect()

		assertEquals(node, result.node)
		assertEquals(packageDir, result.spannercg)
		assertTrue(result.errors.isEmpty())
	}

	@Test
	fun retainsNodeWhenSpannercgIsNotFound() {
		val node = executable(temporaryFolder.root.toPath(), "node.exe")
		val detector = ToolchainDetector(true) { command ->
			if (command.last() == "node") {
				// Return Node.js even though SpannerCG is missing.
				ToolchainDetector.Output(0, "$node\n")
			} else {
				ToolchainDetector.Output(1, "", "not found")
			}
		}

		val result = detector.detect()

		assertEquals(node, result.node)
		assertNull(result.spannercg)
		assertEquals(listOf("SpannerCG was not found."), result.errors)
	}

	@Test
	fun detectsSpannercgWhenNodeIsNotFound() {
		val directory = temporaryFolder.root.toPath()
		val npm = executable(directory, "npm.exe")
		val spannercg = executable(directory, "spannercg.exe")
		val packageDir = packageDirectory(directory)
		val responses = mapOf(
			listOf("where.exe", "node") to ToolchainDetector.Output(1, ""),
			listOf("where.exe", "npm") to ToolchainDetector.Output(0, "$npm\n"),
			listOf("where.exe", "spannercg") to ToolchainDetector.Output(0, "$spannercg\n"),
			listOf(npm.toString(), "config", "get", "prefix") to ToolchainDetector.Output(0, "$directory\n"),
		)
		val detector = ToolchainDetector(true) { command -> responses.getValue(command) }

		val result = detector.detect()

		assertNull(result.node)
		assertEquals(packageDir, result.spannercg)
		assertEquals(listOf("Node.js was not found."), result.errors)
	}

	@Test
	fun reportsNpmFailureWithoutDiscardingNode() {
		val directory = temporaryFolder.root.toPath()
		val node = executable(directory, "node.exe")
		val npm = executable(directory, "npm.exe")
		val spannercg = executable(directory, "spannercg.exe")
		val responses = mapOf(
			listOf("where.exe", "node") to ToolchainDetector.Output(0, "$node\n"),
			listOf("where.exe", "npm") to ToolchainDetector.Output(0, "$npm\n"),
			listOf("where.exe", "spannercg") to ToolchainDetector.Output(0, "$spannercg\n"),
			listOf(npm.toString(), "config", "get", "prefix") to ToolchainDetector.Output(1, "", "npm failed"),
		)
		val detector = ToolchainDetector(true) { command -> responses.getValue(command) }

		val result = detector.detect()

		assertEquals(node, result.node)
		assertNull(result.spannercg)
		assertTrue(result.errors.single().contains("npm failed"))
	}

	@Test
	fun rejectsMissingGlobalPackageDespiteCommandsBeingAvailable() {
		val directory = temporaryFolder.root.toPath()
		val node = executable(directory, "node.exe")
		val npm = executable(directory, "npm.exe")
		val spannercg = executable(directory, "spannercg.exe")
		val detector = ToolchainDetector(true) { command ->
			when (command) {
				listOf("where.exe", "node") -> {
					// Return the Node.js executable.
					ToolchainDetector.Output(0, "$node\n")
				}
				listOf("where.exe", "npm") -> {
					// Return the npm executable.
					ToolchainDetector.Output(0, "$npm\n")
				}
				listOf("where.exe", "spannercg") -> {
					// Return the SpannerCG executable.
					ToolchainDetector.Output(0, "$spannercg\n")
				}
				else -> {
					// Return a prefix without the package.
					ToolchainDetector.Output(0, "$directory\n")
				}
			}
		}

		val result = detector.detect()

		assertEquals(node, result.node)
		assertNull(result.spannercg)
		assertTrue(result.errors.single().contains("npm global directory"))
	}

	@Test
	fun executesWindowsNpmCommandFileInDirectoryWithSpaces() {
		assumeTrue(System.getProperty("os.name").startsWith("Windows"))
		val directory = temporaryFolder.newFolder("npm directory").toPath()
		val node = executable(directory, "node.exe")
		val npm = executable(directory, "npm.cmd")
		Files.writeString(npm, "@echo off\r\necho %~dp0\r\n")
		val spannercg = executable(directory, "spannercg.cmd")
		val packageDir = packageDirectory(directory)
		val detector = ToolchainDetector(true) { command ->
			when (command) {
				listOf("where.exe", "node") -> {
					// Return the fake Node.js location.
					ToolchainDetector.Output(0, "$node\n")
				}
				listOf("where.exe", "npm") -> {
					// Return the real command file used by this test.
					ToolchainDetector.Output(0, "$npm\n")
				}
				listOf("where.exe", "spannercg") -> {
					// Return the fake SpannerCG location.
					ToolchainDetector.Output(0, "$spannercg\n")
				}
				else -> {
					// Execute the command as constructed by the detector.
					val process = ProcessBuilder(command).redirectErrorStream(true).start()
					process.outputStream.close()
					val output = process.inputStream.bufferedReader().readText()
					ToolchainDetector.Output(process.waitFor(), output)
				}
			}
		}

		assertEquals(packageDir, detector.detect().spannercg)
	}

	/** Creates an executable candidate in the temporary directory. */
	private fun executable(directory: Path, name: String): Path {
		val path = Files.createFile(directory.resolve(name))
		assertTrue(path.toFile().setExecutable(true))
		return path
	}

	/** Creates a valid SpannerCG package under an npm installation root. */
	private fun packageDirectory(base: Path): Path {
		val directory = base.resolve("node_modules").resolve("@google-cloud").resolve("spannercg")
		val entry = directory.resolve("dist").resolve("bin").resolve("codegraph.js")
		Files.createDirectories(entry.parent)
		Files.createFile(entry)
		return directory
	}
}
