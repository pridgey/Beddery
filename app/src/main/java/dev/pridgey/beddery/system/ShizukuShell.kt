package dev.pridgey.beddery.system

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Runs a few shell commands through Shizuku, a separate app that gives other apps the same
 * permissions as a computer connected over USB debugging. Beddery uses it for one thing: asking a
 * foldable to keep both screens on, which phones don't let ordinary apps do.
 */
object ShizukuShell {
    private const val TAG = "BedderyShizuku"
    private const val PACKAGE = "moe.shizuku.privileged.api"
    const val REQUEST_CODE = 4021

    enum class Status { NOT_INSTALLED, NOT_RUNNING, NEEDS_PERMISSION, READY }

    fun status(context: Context): Status = when {
        !installed(context) -> Status.NOT_INSTALLED
        !running() -> Status.NOT_RUNNING
        !granted() -> Status.NEEDS_PERMISSION
        else -> Status.READY
    }

    private fun installed(context: Context) =
        runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess

    private fun running() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun granted() = runCatching {
        !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Shows Shizuku's "allow Beddery?" prompt. */
    fun requestPermission() {
        runCatching { if (running() && !granted()) Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { Log.w(TAG, "couldn't ask for Shizuku permission: $it") }
    }

    /**
     * Waits up to 5 s for [process] to exit, then gives up on it. Not `waitFor(timeout)`: that polls
     * `exitValue()` expecting IllegalThreadStateException, but Shizuku's remote process throws
     * IllegalArgumentException while still running, so a command that worked looked like a failure.
     */
    private fun awaitExit(process: Process) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (runCatching { process.exitValue() }.isSuccess) return
            Thread.sleep(20)
        }
        process.destroy()
    }

    /** Runs [command] as the shell and returns its output, or null if Shizuku isn't ready or it failed. */
    fun run(vararg command: String): String? {
        if (!running() || !granted()) return null
        return runCatching {
            // Shizuku's process API is private in its library; it's the simplest way to run a command.
            val newProcess = Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
            ).apply { isAccessible = true }
            val process = newProcess.invoke(null, arrayOf(*command), null, null) as Process
            val out = process.inputStream.bufferedReader().readText()
            awaitExit(process)
            out
        }.onFailure { Log.w(TAG, "${command.joinToString(" ")} failed: ${it.cause ?: it}") }.getOrNull()
    }
}
