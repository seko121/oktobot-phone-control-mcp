package io.github.seko121.oktobot.core

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A normal terminal: runs a shell command as this app's own user inside the
 * app process. This is NOT root and NOT Shizuku/shell — privileged commands
 * (am/pm/dumpsys on other apps, settings put, screencap, input, …) will fail
 * here, exactly like a terminal emulator installed from the store. It is for
 * ordinary shell work: listing and reading the app's own files, piping text,
 * running bundled binaries, and small scripts.
 */
object AppTerminal {
    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val truncated: Boolean,
        val timedOut: Boolean,
    )

    private const val MAX_BYTES = 64 * 1024

    fun run(command: String, timeoutMs: Int): Result {
        require(command.isNotBlank()) { "EMPTY_COMMAND" }
        require('\u0000' !in command) { "INVALID_COMMAND" }
        val process = ProcessBuilder("sh", "-c", command).start()
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val truncated = AtomicBoolean(false)
        val outThread = Thread { drain(process.inputStream, stdout, truncated) }.apply { isDaemon = true; start() }
        val errThread = Thread { drain(process.errorStream, stderr, truncated) }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            outThread.join(500)
            errThread.join(500)
            return Result(-1, stdout.toString(Charsets.UTF_8), stderr.toString(Charsets.UTF_8), truncated.get(), true)
        }
        outThread.join(1000)
        errThread.join(1000)
        return Result(process.exitValue(), stdout.toString(Charsets.UTF_8), stderr.toString(Charsets.UTF_8), truncated.get(), false)
    }

    /** Store at most MAX_BYTES; keep draining (and discarding) so the child never blocks on a full pipe. */
    private fun drain(stream: java.io.InputStream, out: ByteArrayOutputStream, truncated: AtomicBoolean) {
        val buffer = ByteArray(8192)
        try {
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (out.size() >= MAX_BYTES) {
                    truncated.set(true)
                    continue
                }
                val room = MAX_BYTES - out.size()
                if (n > room) truncated.set(true)
                out.write(buffer, 0, minOf(n, room))
            }
        } catch (_: Exception) {
        }
    }
}
