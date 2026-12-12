package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.model.hasUnsupportedControlCharacter
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.nio.file.Files

/** Only lists one directory; never reads file contents or changes the filesystem. */
internal class AttachmentDirectoryBrowser(
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val runRoot: (String) -> BoundedRootCommandExecutor.Result = { command ->
        BoundedRootCommandExecutor(AndroidAgentLogger).use {
            it.execute(command, timeoutMillis = 8_000L, maxOutputBytes = 1024 * 1024)
        }
    },
) {
    data class Entry(val path: String, val directory: Boolean) {
        val name: String get() = path.substringAfterLast('/')
    }

    data class Listing(val entries: List<Entry>, val limited: Boolean, val viaRoot: Boolean)

    enum class Error { InvalidPath, AccessDenied, RootRequired, TimedOut, OutputLimit }

    sealed interface Result {
        data class Success(val listing: Listing) : Result
        data class Failure(val error: Error) : Result
    }

    fun list(path: String): Result {
        if (!validPath(path)) return Result.Failure(Error.InvalidPath)
        // App-readable directories do not require or prompt for Root.
        val local = runCatching {
            val directory = File(path).toPath()
            check(Files.isDirectory(directory) && Files.isReadable(directory) && Files.isExecutable(directory))
            val entries = mutableListOf<Entry>()
            var limited = false
            Files.newDirectoryStream(directory).use { stream ->
                for (child in stream) {
                    val childPath = child.toString()
                    if (!validPath(childPath)) continue
                    val isDirectory = Files.isDirectory(child)
                    if (!isDirectory && !Files.isRegularFile(child)) continue
                    if (entries.size == MAX_ENTRIES) { limited = true; break }
                    entries += Entry(childPath, isDirectory)
                }
            }
            Result.Success(Listing(sort(entries), limited, viaRoot = false))
        }.getOrNull()
        if (local != null) return local
        if (!rootAvailable()) return Result.Failure(Error.RootRequired)
        val result = runRoot(listCommand(path))
        return when {
            result.timedOut -> Result.Failure(Error.TimedOut)
            result.truncated -> Result.Failure(Error.OutputLimit)
            !result.ok -> Result.Failure(
                if (result.errorCode in setOf("ROOT_REQUIRED", "ROOT_UNAVAILABLE")) Error.RootRequired
                else Error.AccessDenied,
            )
            else -> parse(path, result.stdout)
        }
    }

    companion object {
        const val MAX_ENTRIES = 2000
        fun validPath(path: String): Boolean = path.startsWith('/') &&
            !path.hasUnsupportedControlCharacter() && path.length <= 4096

        private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        /** NUL-framed names, including hidden entries; no ls parsing, recursion, or eval. */
        internal fun listCommand(path: String): String {
            require(validPath(path))
            return "cd ${quote(path)} || exit 41; " +
                "[ -r . ] && [ -x . ] || exit 42; n=0; " +
                "for p in .[!.]* ..?* *; do " +
                "if [ -d \"\$p\" ]; then k=d; elif [ -f \"\$p\" ]; then k=f; else continue; fi; " +
                "if [ \"\$n\" -ge $MAX_ENTRIES ]; then printf 'limit\\000'; break; fi; " +
                "printf '%s\\000%s\\000' \"\$k\" \"\$p\"; n=\$((n+1)); done; printf 'end\\000'"
        }

        internal fun parse(path: String, output: String): Result {
            if (!validPath(path) || !output.endsWith("end\u0000")) return Result.Failure(Error.OutputLimit)
            val parts = output.split('\u0000')
            val entries = mutableListOf<Entry>()
            var limited = false
            var i = 0
            while (i < parts.lastIndex) {
                when (val kind = parts[i++]) {
                    "end" -> {
                        if (i != parts.lastIndex) return Result.Failure(Error.AccessDenied)
                        return Result.Success(Listing(sort(entries), limited, viaRoot = true))
                    }
                    "limit" -> limited = true
                    "d", "f" -> {
                        if (i >= parts.lastIndex || entries.size >= MAX_ENTRIES) return Result.Failure(Error.OutputLimit)
                        val name = parts[i++]
                        if (name.isEmpty() || name == "." || name == ".." || '/' in name) {
                            return Result.Failure(Error.AccessDenied)
                        }
                        val child = path.trimEnd('/') + "/" + name
                        if (validPath(child)) entries += Entry(child, kind == "d")
                    }
                    else -> return Result.Failure(Error.AccessDenied)
                }
            }
            return Result.Failure(Error.OutputLimit)
        }

        private fun sort(entries: List<Entry>): List<Entry> =
            entries.sortedWith(compareByDescending<Entry> { it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}
