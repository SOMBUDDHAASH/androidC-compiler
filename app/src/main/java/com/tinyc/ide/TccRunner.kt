package com.tinyc.ide

import android.content.Context
import android.content.res.AssetManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages one-time extraction of the bundled minimal C sysroot and executes
 * C source files via the packaged arm64-v8a TinyCC binary (libtcc.so).
 */
class TccRunner(private val context: Context) {

    private val sysrootDir = File(context.filesDir, "sysroot")
    private val workspaceDir = File(context.filesDir, "workspace")
    private val sourceFile = File(workspaceDir, "current.c")
    private val markerFile = File(sysrootDir, ".sysroot_version")

    private val expectedVersion = "v1-${BuildConfig.VERSION_CODE}"

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var stopRequested = false

    private val bufferLock = Any()
    private val consoleBuffer = StringBuilder(4096)
    private var bufferDirty = false
    private val flushScheduled = AtomicBoolean(false)

    val isRunning: Boolean
        get() = activeProcess != null

    /** Extracts assets/tcc_sysroot into filesDir/sysroot if missing or outdated. */
    suspend fun ensureSysroot(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val ready = markerFile.exists() &&
                markerFile.readText().trim() == expectedVersion &&
                File(sysrootDir, "lib/libtcc1.a").exists() &&
                File(sysrootDir, "lib/runmain.o").exists() &&
                File(sysrootDir, "include/tcc/tccdefs.h").exists() &&
                File(sysrootDir, "include/stdio.h").exists()

            if (ready) return@runCatching

            if (sysrootDir.exists()) {
                sysrootDir.deleteRecursively()
            }
            sysrootDir.mkdirs()

            val copyBuf = ByteArray(8192)
            copyAssetTree(context.assets, "tcc_sysroot", sysrootDir, copyBuf)
            markerFile.writeText(expectedVersion)
        }
    }

    /** Compiles and executes [sourceCode] via libtcc.so -run, streaming output into a 32 KB rolling buffer. */
    suspend fun execute(
        sourceCode: String,
        scope: CoroutineScope,
        onConsoleSnapshot: (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        val tccBin = File(context.applicationInfo.nativeLibraryDir, "libtcc.so")
        if (!tccBin.exists()) {
            withContext(Dispatchers.Main) {
                onConsoleSnapshot("Error: libtcc.so not found at ${tccBin.absolutePath}\n")
            }
            return@withContext
        }

        workspaceDir.mkdirs()
        sourceFile.writeText(sourceCode, Charsets.UTF_8)

        synchronized(bufferLock) {
            consoleBuffer.setLength(0)
            bufferDirty = false
        }
        flushScheduled.set(false)
        stopRequested = false

        val process = try {
            ProcessBuilder(
                tccBin.absolutePath,
                "-B", File(sysrootDir, "lib").absolutePath,
                "-I", File(sysrootDir, "include/tcc").absolutePath,
                "-I", File(sysrootDir, "include").absolutePath,
                "-L", File(sysrootDir, "lib").absolutePath,
                "-run", sourceFile.absolutePath
            ).apply {
                directory(workspaceDir)
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                redirectErrorStream(true)
            }.start()
        } catch (e: IOException) {
            withContext(Dispatchers.Main) {
                onConsoleSnapshot("Failed to launch compiler: ${e.message}\n")
            }
            return@withContext
        }

        activeProcess = process

        try {
            InputStreamReader(process.inputStream, Charsets.UTF_8).use { reader ->
                val chunk = CharArray(1024)
                while (isActive) {
                    val count = reader.read(chunk)
                    if (count < 0) break
                    if (count > 0) {
                        appendBounded(chunk, count)
                        scheduleUiFlush(scope, onConsoleSnapshot)
                    }
                }
            }
            val exitCode = process.waitFor()
            val footer = if (stopRequested) {
                "\n[Process stopped (exit code $exitCode)]"
            } else {
                "\n[Process exited with code $exitCode]"
            }
            appendBounded(footer)
        } catch (e: Exception) {
            if (stopRequested) {
                appendBounded("\n[Process stopped]")
            } else {
                appendBounded("\n[Execution error: ${e.message}]")
            }
        } finally {
            try {
                process.outputStream.close()
            } catch (_: IOException) {
            }
            activeProcess = null
            val finalSnapshot = synchronized(bufferLock) {
                bufferDirty = false
                consoleBuffer.toString()
            }
            withContext(Dispatchers.Main) {
                onConsoleSnapshot(finalSnapshot)
            }
        }
    }

    /** Sends a line of stdin to the running child process and echoes it to the console buffer. */
    suspend fun sendStdin(line: String, scope: CoroutineScope, onConsoleSnapshot: (String) -> Unit) {
        val process = activeProcess ?: return
        val payload = "$line\n"
        withContext(Dispatchers.IO) {
            try {
                process.outputStream.write(payload.toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                appendBounded(payload)
                scheduleUiFlush(scope, onConsoleSnapshot)
            } catch (_: IOException) {
                // Child process already closed stdin or terminated
            }
        }
    }

    /** Terminates the active C process immediately. */
    fun stop() {
        stopRequested = true
        val process = activeProcess ?: return
        try {
            process.outputStream.close()
        } catch (_: IOException) {
        }
        process.destroyForcibly()
    }

    private fun appendBounded(chars: CharArray, count: Int) {
        synchronized(bufferLock) {
            consoleBuffer.append(chars, 0, count)
            trimBufferLocked()
            bufferDirty = true
        }
    }

    private fun appendBounded(text: String) {
        synchronized(bufferLock) {
            consoleBuffer.append(text)
            trimBufferLocked()
            bufferDirty = true
        }
    }

    private fun trimBufferLocked() {
        val excess = consoleBuffer.length - MAX_CONSOLE_CHARS
        if (excess > 0) {
            consoleBuffer.delete(0, excess)
        }
    }

    private fun scheduleUiFlush(scope: CoroutineScope, onConsoleSnapshot: (String) -> Unit) {
        if (!flushScheduled.compareAndSet(false, true)) return
        scope.launch(Dispatchers.Main.immediate) {
            try {
                while (true) {
                    val snapshot = synchronized(bufferLock) {
                        if (!bufferDirty) {
                            flushScheduled.set(false)
                            return@launch
                        }
                        bufferDirty = false
                        consoleBuffer.toString()
                    }
                    onConsoleSnapshot(snapshot)
                    delay(UI_FLUSH_INTERVAL_MS)
                }
            } catch (t: Throwable) {
                flushScheduled.set(false)
                throw t
            }
        }
    }

    private fun copyAssetTree(
        assets: AssetManager,
        assetPath: String,
        targetDir: File,
        buffer: ByteArray
    ) {
        val entries = assets.list(assetPath)
        if (entries.isNullOrEmpty()) {
            // Either a single asset file or an empty directory
            try {
                assets.open(assetPath).use { input ->
                    targetDir.parentFile?.mkdirs()
                    targetDir.outputStream().use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
            } catch (_: IOException) {
                targetDir.mkdirs()
            }
            return
        }

        targetDir.mkdirs()
        for (entry in entries) {
            val childAsset = "$assetPath/$entry"
            val childFile = File(targetDir, entry)
            copyAssetTree(assets, childAsset, childFile, buffer)
        }
    }

    companion object {
        private const val MAX_CONSOLE_CHARS = 32 * 1024
        private const val UI_FLUSH_INTERVAL_MS = 33L
    }
}
