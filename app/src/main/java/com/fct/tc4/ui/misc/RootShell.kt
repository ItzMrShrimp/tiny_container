// RootShell.kt -- This file is part of tiny_container.
//
// Copyright (C) 2026 Tiny Container contributors
//
// Tiny Container is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published
// by the Free Software Foundation, either version 3 of the License,
// or any later version.
//
// Tiny Container is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty
// of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
// See the GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see http://www.gnu.org/licenses/.

package com.fct.tc4.ui.misc

import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 透過 su 以 root 執行指令。
 *
 * root 可能是臨時的（例如重開機後就沒了），所以每次都重新執行 su，不快取結果。
 * 會阻塞呼叫端，不要在主執行緒呼叫。
 */
object RootShell {
    private const val TAG = "ChrootBackend"

    data class Result(val exitCode: Int, val stdout: String, val stderr: String) {
        val isSuccess get() = exitCode == 0
    }

    /**
     * `su -c id` 回傳 uid=0 才算有 root。
     * 第一次執行時 root 管理工具可能會跳出授權視窗，所以逾時要留給使用者回應的時間。
     */
    fun isAvailable(timeoutMs: Long = 20_000): Boolean {
        val result = run("id", timeoutMs)
        val available = result != null && result.isSuccess && result.stdout.contains("uid=0")
        Log.i(TAG, "Root available: $available" + (result?.let { " (exit ${it.exitCode}: ${it.stdout.trim()})" } ?: ""))
        return available
    }

    /**
     * 以 root 執行一段 shell 指令。
     * 沒有 su、執行失敗或逾時時傳回 null；su 被拒絕時通常是非零的結束碼。
     */
    fun run(command: String, timeoutMs: Long = 30_000): Result? {
        val process = try {
            ProcessBuilder("su", "-c", command).start()
        } catch (e: IOException) {
            Log.i(TAG, "su is not available: ${e.message}")
            return null
        }
        runCatching { process.outputStream.close() }

        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val readers = listOf(
            readAsync(process.inputStream, stdout),
            readAsync(process.errorStream, stderr)
        )

        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            process.destroyForcibly()
            Log.w(TAG, "su timed out after ${timeoutMs}ms: ${command.lineSequence().first()}")
            return null
        }
        readers.forEach { it.join(1_000) }

        val result = Result(process.exitValue(), stdout.toString(), stderr.toString())
        if (!result.isSuccess) {
            Log.w(TAG, "su exited with ${result.exitCode}: ${result.stderr.trim().take(500)}")
        }
        return result
    }

    private fun readAsync(stream: InputStream, into: StringBuilder) = thread(isDaemon = true) {
        runCatching {
            stream.bufferedReader().use { reader ->
                val text = reader.readText()
                synchronized(into) { into.append(text) }
            }
        }
    }
}
