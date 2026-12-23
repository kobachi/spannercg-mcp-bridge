package dev.kobachi.jetbrains.spannercg.core

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Resolves Node.js and SpannerCG and creates their child processes.
 *
 * @property node Node.js executable used to launch SpannerCG.
 * @property script SpannerCG JavaScript entry point.
 */
class Toolchain private constructor(val node: Path, val script: Path) {
	/** Creates a process builder with the configured environment. */
	fun process(cwd: Path?, vararg args: String): ProcessBuilder {
		val cmd = mutableListOf<String>()
		cmd.add(node.toString())
		cmd.add(script.toString())
		cmd.addAll(listOf(*args))
		val pb = ProcessBuilder(cmd)
		if (cwd != null) {
			// Run project-local commands from the requested project directory.
			pb.directory(cwd.toFile())
		}
		val env = pb.environment()
		env.keys.removeIf { k -> k.startsWith("SPANNERCG_SPANNER_") || k.startsWith("SPANNERCG_REGISTRY_") }
		val key = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
		val old = env.getOrDefault(key, "")
		val suffix = if (old.isEmpty()) {
			// Do not add a separator when the inherited PATH is empty.
			""
		} else {
			// Preserve the inherited PATH after the Node.js directory.
			File.pathSeparator + old
		}
		env[key] = node.parent.toString() + suffix
		return pb
	}

	/** Runs a command and returns its trailing output, or throws when it fails. */
	@Throws(IOException::class, InterruptedException::class)
	fun run(cwd: Path?, timeoutSeconds: Long, cancelled: () -> Boolean, vararg args: String): String {
		if (cwd != null) {
			// Local project commands must not run with a remote Spanner configuration.
			requireLocalOnly()
		}
		val p = process(cwd, *args).redirectErrorStream(true).start()
		p.outputStream.close()
		val tail = StringBuilder()
		val reader = Thread({
			try {
				p.inputReader(StandardCharsets.UTF_8).use { r ->
					val buf = CharArray(4096)
					var n: Int
					while ((r.read(buf).also { n = it }) > 0) {
						synchronized(tail) {
							tail.appendRange(buf, 0, n)
							if (tail.length > 8000) {
								// Keep only the most recent output needed for diagnostics.
								tail.delete(0, tail.length - 4000)
							}
						}
					}
				}
			} catch (_: IOException) {
			}
		}, "spannercg-output")
		reader.setDaemon(true)
		reader.start()
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
		try {
			while (!p.waitFor(200, TimeUnit.MILLISECONDS)) {
				if (cancelled()) {
					// Stop waiting when the caller cancels the operation.
					throw InterruptedException("cancelled")
				}
				if (System.nanoTime() > end) {
					// Stop waiting when the configured command timeout expires.
					throw IOException("Timed out: " + args.joinToString(" "))
				}
			}
		} finally {
			if (p.isAlive) {
				// Clean up descendants when cancellation or timeout leaves the process running.
				p.descendants().forEach { it.destroy() }
				p.destroy()
			}
		}
		reader.join(2000)
		val out: String
		synchronized(tail) { out = tail.toString().replace("\u001B\\[[0-9;?]*[A-Za-z]".toRegex(), "").trim() }
		if (p.exitValue() != 0) {
			// Surface the captured output when SpannerCG exits unsuccessfully.
			throw IOException("Exit code " + p.exitValue() + ": " + out)
		}
		return out
	}

	/** Returns the installed Node.js and SpannerCG versions. */
	@Throws(IOException::class, InterruptedException::class)
	fun versions(): String {
		val p = ProcessBuilder(node.toString(), "--version").redirectErrorStream(true).start()
		p.outputStream.close()
		if (!p.waitFor(15, TimeUnit.SECONDS)) {
			// Terminate a Node.js process that does not answer promptly.
			p.destroyForcibly()
			throw IOException("Node.js did not respond: $node")
		}
		val v = String(p.inputStream.readAllBytes(), StandardCharsets.UTF_8).trim()
		if (!supportedNode(v)) {
			// Reject Node.js versions outside SpannerCG's supported range.
			throw IOException("Node.js 22.16 or later in the 22.x line, or 24 or later, is required (found $v).")
		}
		return "Node.js " + v + " / SpannerCG " + run(null, 30, { false }, "--version")
	}

	companion object {
		/** Relative package path used to locate an installed SpannerCG entry point. */
		private const val PACKAGE = "node_modules/@google-cloud/spannercg"
		/** Relative JavaScript entry point used by SpannerCG. */
		private const val ENTRY = "dist/bin/codegraph.js"

		/** Resolves the configured Node.js executable and SpannerCG script. */
		@Throws(IOException::class)
		fun resolve(nodeSetting: String, spannercgSetting: String): Toolchain {
			return Toolchain(realNode(resolveNode(nodeSetting)), resolveScript(spannercgSetting))
		}

		/** Cached mapping from Node.js shims to their selected executables. */
		private val SHIMS = ConcurrentHashMap<Path, Path>()

		/** Resolves a Node.js shim to the executable it currently selects. */
		@Throws(IOException::class)
		fun realNode(node: Path): Path {
			if (!node.toString().replace('\\', '/').contains("/shims/")) {
				// Use ordinary Node.js paths without shim resolution.
				return node
			}
			val cached = SHIMS[node]
			if (cached != null && Files.isRegularFile(cached)) {
				// Reuse a still-valid shim resolution.
				return cached
			}
			val p = ProcessBuilder(node.toString(), "-p", "process.execPath")
				.directory(File(System.getProperty("user.home")))
				.redirectError(ProcessBuilder.Redirect.DISCARD).start()
			p.outputStream.close()
			var out: String
			try {
				if (!p.waitFor(10, TimeUnit.SECONDS)) {
					// Terminate shim resolution when Node.js does not respond.
					throw IOException("Node.js did not respond: $node")
				}
				out = String(p.inputStream.readAllBytes(), StandardCharsets.UTF_8).trim()
			} catch (e: InterruptedException) {
				Thread.currentThread().interrupt()
				throw IOException("Interrupted.", e)
			} finally {
				p.destroy()
			}
			if (p.exitValue() != 0 || out.isEmpty() || !Files.isRegularFile(Path.of(out))) {
				// Reject shims that do not resolve to a regular executable file.
				throw IOException("Cannot find the real Node.js behind this shim. Use the path printed by a command such as nodenv which node: $node")
			}
			SHIMS[node] = Path.of(out)
			return Path.of(out)
		}

		/** Expands a user-home prefix and returns a path. */
		fun expand(raw: String): Path {
			var s = raw.trim { it <= ' ' }
			if (s == "~" || s.startsWith("~/") || s.startsWith("~\\")) {
				// Expand the conventional user-home shorthand before parsing the path.
				s = System.getProperty("user.home") + s.substring(1)
			}
			return Path.of(s)
		}

		/** Resolves a configured Node.js executable. */
		@Throws(IOException::class)
		fun resolveNode(raw: String): Path {
			if (raw.isBlank()) {
				// Fail early when no Node.js path was configured.
				throw IOException("The Node.js path is not set.")
			}
			val p = expand(raw)
			if (Files.isDirectory(p)) {
				for (c in arrayOf("node", "node.exe", "bin/node")) {
					if (Files.isRegularFile(p.resolve(c))) {
						// Accept the first supported executable layout found in the directory.
						return p.resolve(c).toAbsolutePath()
					}
				}
				throw IOException("No node executable in this directory: $p")
			}
			if (!Files.isRegularFile(p)) {
				// Reject paths that do not point to a regular Node.js file.
				throw IOException("Node.js not found: $p")
			}
			return p.toAbsolutePath()
		}

		/** Resolves an installation directory, package, shim, or JavaScript entry point. */
		@Throws(IOException::class)
		fun resolveScript(raw: String): Path {
			if (raw.isBlank()) {
				// Fail early when no SpannerCG path was configured.
				throw IOException("The SpannerCG directory is not set.")
			}
			val p = expand(raw)
			val candidates = mutableListOf<Path>()
			if (Files.isDirectory(p)) {
				// Search the supported package installation layouts.
				candidates.add(p.resolve(PACKAGE).resolve(ENTRY))
				candidates.add(p.resolve("lib").resolve(PACKAGE).resolve(ENTRY))
				candidates.add(p.resolve(ENTRY))
			} else if (Files.isRegularFile(p)) {
				// Accept a JavaScript entry point or a package-manager shim.
				val real = p.toRealPath()
				if (real.fileName.toString().endsWith(".js")) {
					// Use explicitly supplied JavaScript files directly.
					candidates.add(real)
				}
				val bin = p.toAbsolutePath().parent
				if (bin != null && bin.endsWith(".bin")) {
					// Resolve npm-style .bin links back to the installed package.
					candidates.add(bin.parent.parent.resolve(PACKAGE).resolve(ENTRY))
				}
			}
			for (c in candidates) {
				if (Files.isRegularFile(c)) {
					// Return the first existing candidate in the documented order.
					return c.toAbsolutePath()
				}
			}
			throw IOException("SpannerCG not found: $p")
		}

		/** Returns the remote Spanner configuration file when one is present; only the local SQLite index is used. */
		fun remoteConfig(): Path? {
			val windows = System.getProperty("os.name").startsWith("Windows")
			val homeVariable = if (windows) {
				"USERPROFILE"
			} else {
				"HOME"
			}
			var home = System.getenv(homeVariable)
			if (home == null || home.isEmpty()) {
				// Fall back to the JVM home when the platform variable is absent.
				home = System.getProperty("user.home")
			}
			val configVariable = if (windows) {
				"APPDATA"
			} else {
				"XDG_CONFIG_HOME"
			}
			val base = System.getenv(configVariable)
			val dir = if (base != null && base.isNotEmpty()) {
				// Use the configured platform directory when it is available.
				Path.of(base)
			} else {
				if (windows) {
					// Use the conventional Windows roaming configuration directory.
					Path.of(home, "AppData", "Roaming")
				} else {
					// Use the conventional Unix configuration directory.
					Path.of(home, ".config")
				}
			}
			val c = dir.resolve("spannercg").resolve("config.json")
			return if (Files.exists(c)) {
				// Return the configuration only when it exists.
				c
			} else {
				// A missing configuration means local-only mode is available.
				null
			}
		}

		/** Throws when a remote Spanner connection is configured. */
		@Throws(IOException::class)
		fun requireLocalOnly() {
			val c = remoteConfig()
			if (c != null) {
				// Refuse local-only operations while a remote configuration is present.
				throw IOException("Stopped because a Spanner connection is configured. Rename this file to use the local index only: $c")
			}
		}

		/** Returns whether a Node.js version is supported by SpannerCG. */
		fun supportedNode(v: String): Boolean {
			val m = Pattern.compile("^v(\\d+)\\.(\\d+)\\.").matcher(v)
			if (!m.find()) {
				// Reject version strings that do not match Node.js output.
				return false
			}
			val major = m.group(1).toInt()
			val minor = m.group(2).toInt()
			return major >= 24 || (major == 22 && minor >= 16)
		}
	}
}
