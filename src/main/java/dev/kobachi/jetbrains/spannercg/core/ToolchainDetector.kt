package dev.kobachi.jetbrains.spannercg.core

import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Detects executables and the global npm installation of SpannerCG.
 *
 * @property windows Whether Windows command conventions are used.
 * @property run Executes an external command and returns its output.
 */
internal class ToolchainDetector(
	private val windows: Boolean = System.getProperty("os.name").startsWith("Windows"),
	private val run: (List<String>) -> Output = ::execute,
) {
	/**
	 * Command exit status and output.
	 *
	 * @property status Process exit code.
	 * @property text Standard output.
	 * @property error Standard error.
	 */
	internal data class Output(val status: Int, val text: String, val error: String = "")

	/**
	 * Detected paths and explanations for missing components.
	 *
	 * @property node Node.js executable, when found.
	 * @property spannercg Global SpannerCG package directory, when found.
	 * @property errors Detection failures to show to the user.
	 */
	internal data class Result(val node: Path?, val spannercg: Path?, val errors: List<String>)

	/** Detects Node.js and the global SpannerCG installation independently. */
	@Throws(InterruptedException::class)
	fun detect(): Result {
		val errors = mutableListOf<String>()
		val node = try {
			find("node") ?: throw IOException("Node.js was not found.")
		} catch (e: IOException) {
			errors.add(e.message ?: "Unable to detect Node.js.")
			null
		}
		val spannercg = try {
			find("spannercg") ?: throw IOException("SpannerCG was not found.")
			val npm = find("npm") ?: throw IOException("npm was not found.")
			val output = run(npmCommand(npm))
			if (output.status != 0 || output.text.isBlank()) {
				// Reject failed or empty npm prefix results.
				throw IOException("Unable to get the npm prefix: ${output.error.ifBlank { output.text }.trim()}")
			}
			val prefix = try {
				Path.of(output.text.trim())
			} catch (e: InvalidPathException) {
				throw IOException("Invalid npm prefix.", e)
			}
			val base = if (windows) {
				// npm installs global packages directly below the prefix on Windows.
				prefix
			} else {
				prefix.resolve("lib")
			}
			val packageDir = base.resolve("node_modules").resolve("@google-cloud").resolve("spannercg")
			if (!Files.isDirectory(packageDir)) {
				// A command elsewhere on PATH does not establish a global installation.
				throw IOException("SpannerCG was not found in the npm global directory: $packageDir")
			}
			Toolchain.resolveScript(packageDir.toString())
			packageDir
		} catch (e: IOException) {
			errors.add(e.message ?: "Unable to detect SpannerCG.")
			null
		}
		return Result(node, spannercg, errors)
	}

	/** Finds a program with where.exe or whereis, returning null when it is absent. */
	@Throws(IOException::class, InterruptedException::class)
	private fun find(name: String): Path? {
		val command = if (windows) {
			// Use the executable rather than the PowerShell alias named where.
			listOf("where.exe", name)
		} else {
			listOf("whereis", name)
		}
		val output = run(command)
		if (output.status != 0) {
			// where.exe uses exit code 1 when no matching program exists.
			if (windows && output.status == 1) {
				// Treat an ordinary missing executable as an absent result.
				return null
			}
			throw IOException("Unable to find $name: ${output.error.ifBlank { output.text }.trim()}")
		}
		val candidates = if (windows) {
			// Windows reports one complete path per line, including paths with spaces.
			output.text.lineSequence().map { it.trim() }.toList()
		} else {
			unixCandidates(output.text.substringAfter(':', ""))
		}
		val paths = candidates.mapNotNull { candidate ->
			try {
				Path.of(candidate)
			} catch (_: InvalidPathException) {
				null
			}
		}.filter { Files.isRegularFile(it) && (windows || Files.isExecutable(it)) }
		if (windows && name == "npm") {
			// Prefer a Windows executable or command script over npm's Unix shell script.
			return paths.firstOrNull {
				it.fileName.toString().endsWith(".exe", true) || it.fileName.toString().endsWith(".cmd", true) ||
					it.fileName.toString().endsWith(".bat", true)
			}
		}
		return paths.firstOrNull()
	}

	/** Extracts existing paths from whereis output, including paths containing spaces. */
	private fun unixCandidates(output: String): List<String> {
		val result = mutableListOf<String>()
		var start = 0
		while (start < output.length) {
			while (start < output.length && output[start].isWhitespace()) {
				start++
			}
			var end = start
			var found = false
			while (end < output.length) {
				end++
				if (end == output.length || output[end].isWhitespace()) {
					// A whitespace boundary may be inside a path, so check the filesystem.
					val candidate = output.substring(start, end)
					val exists = try {
						Files.isRegularFile(Path.of(candidate))
					} catch (_: InvalidPathException) {
						false
					}
					if (exists) {
						// Continue with the next whereis result after a complete path.
						result.add(candidate)
						start = end
						found = true
						break
					}
				}
			}
			if (!found) {
				// Skip an unrecognized result before looking for another path.
				while (start < output.length && !output[start].isWhitespace()) {
					start++
				}
			}
		}
		return result
	}

	/** Creates the npm prefix command for the detected executable. */
	private fun npmCommand(npm: Path): List<String> {
		val file = npm.fileName.toString()
		if (windows && (file.endsWith(".cmd", true) || file.endsWith(".bat", true))) {
			// Windows batch files require the command processor.
			return listOf("cmd.exe", "/d", "/s", "/c", "\"\"$npm\" config get prefix\"")
		}
		return listOf(npm.toString(), "config", "get", "prefix")
	}

	/** Runs detection commands with bounded time and output. */
	private companion object {
		/** Executes a command and reports its output. */
		@Throws(IOException::class, InterruptedException::class)
		fun execute(command: List<String>): Output {
			val process = ProcessBuilder(command).start()
			process.outputStream.close()
			val output = StringBuilder()
			val error = StringBuilder()
			val failure = AtomicReference<IOException>()
			val charset = if (command.first() == "where.exe") {
				// Native Windows utilities use the platform encoding for redirected output.
				Charset.forName(System.getProperty("native.encoding", StandardCharsets.UTF_8.name()))
			} else {
				StandardCharsets.UTF_8
			}
			val readers = listOf(process.inputStream to output, process.errorStream to error).map { (stream, target) ->
				Thread {
					try {
						stream.bufferedReader(charset).use { input ->
							val buffer = CharArray(4096)
							var count = input.read(buffer)
							while (count >= 0) {
								if (target.length < 16384) {
									// Drain all output while limiting the stored diagnostic text.
									target.append(buffer, 0, minOf(count, 16384 - target.length))
								}
								count = input.read(buffer)
							}
						}
					} catch (e: IOException) {
						failure.set(e)
					}
				}.apply {
					isDaemon = true
					start()
				}
			}
			try {
				if (!process.waitFor(15, TimeUnit.SECONDS)) {
					// Stop a command that fails to finish promptly.
					throw IOException("Detection timed out: ${command.first()}")
				}
				readers.forEach { it.join(2000) }
				if (readers.any { it.isAlive }) {
					// Do not return incomplete output if a descendant keeps the pipe open.
					throw IOException("Detection output did not close: ${command.first()}")
				}
				val readFailure = failure.get()
				if (readFailure != null) {
					// Surface errors encountered while collecting command output.
					throw IOException("Unable to read detection output: ${command.first()}", readFailure)
				}
				return Output(process.exitValue(), output.toString(), error.toString())
			} finally {
				if (process.isAlive) {
					// Clean up processes that outlive a timeout or interruption.
					process.descendants().forEach { it.destroy() }
					process.destroyForcibly()
				}
			}
		}
	}
}
