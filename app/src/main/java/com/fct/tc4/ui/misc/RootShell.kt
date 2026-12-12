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

import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 透過 su 以 root 執行指令。
 *
 * 一律直接執行 `su`，不先檢查 su 檔案是否存在：KernelSU 的 su 是核心攔截 execve，
 * 磁碟上沒有任何 su 檔案，File.exists()、which、command -v 都會判斷錯誤。
 * ProcessBuilder 依 App 的 PATH 逐一呼叫 execve，不會先 stat。
 *
 * root 可能是臨時的（例如重開機後就沒了），所以每次都重新執行 su，不快取結果。
 * 會阻塞呼叫端，不要在主執行緒呼叫。
 */
object RootShell {
    private const val TAG = "ChrootBackend"

    /** 偵測的逾時；第一次呼叫時可能要等使用者在 root 管理工具授權 */
    const val DETECT_TIMEOUT_MS = 5_000L

    data class Result(val exitCode: Int, val stdout: String, val stderr: String) {
        val isSuccess get() = exitCode == 0
    }

    /** `su -c id` 的偵測結果，設定頁的「檢查 root」會顯示這些欄位 */
    data class Check(
        val available: Boolean,
        /** su 的結束碼；無法執行或逾時時是 null */
        val exitCode: Int?,
        val stdout: String,
        val stderr: String,
        /** 無法執行 su 時的錯誤訊息，例如 `error=2, No such file or directory` */
        val error: String?,
        val timedOut: Boolean,
        val elapsedMs: Long
    )

    private sealed interface Outcome {
        class Finished(val exitCode: Int, val stdout: String, val stderr: String) : Outcome
        class TimedOut(val stdout: String, val stderr: String) : Outcome
        class CannotStart(val message: String) : Outcome
    }

    /**
     * 直接執行 `su -c id`，stdout 含 uid=0 才算有 root。
     * 失敗時把結束碼、stdout、stderr 寫進 logcat（tag ChrootBackend）。
     */
    fun check(timeoutMs: Long = DETECT_TIMEOUT_MS): Check {
        val start = SystemClock.elapsedRealtime()
        val outcome = execute("id", timeoutMs)
        val elapsed = SystemClock.elapsedRealtime() - start
        val check = when (outcome) {
            is Outcome.Finished -> Check(
                available = outcome.exitCode == 0 && outcome.stdout.contains("uid=0"),
                exitCode = outcome.exitCode,
                stdout = outcome.stdout,
                stderr = outcome.stderr,
                error = null,
                timedOut = false,
                elapsedMs = elapsed
            )
            is Outcome.TimedOut -> Check(false, null, outcome.stdout, outcome.stderr, null, true, elapsed)
            is Outcome.CannotStart -> Check(false, null, "", "", outcome.message, false, elapsed)
        }
        if (check.available) {
            Log.i(TAG, "su -c id: ${check.stdout.trim()} (${elapsed}ms)")
        } else {
            Log.w(
                TAG,
                "su -c id failed: exit=${check.exitCode}, timedOut=${check.timedOut}, error=${check.error}, " +
                    "stdout=${check.stdout.trim().take(500)}, stderr=${check.stderr.trim().take(500)} (${elapsed}ms)"
            )
        }
        return check
    }

    fun isAvailable(): Boolean = check().available

    /**
     * 以 root 執行一段 shell 指令。
     * 無法執行 su 或逾時時傳回 null；su 被拒絕時通常是非零的結束碼。
     */
    fun run(command: String, timeoutMs: Long = 30_000): Result? {
        val name = command.lineSequence().first().take(120)
        return when (val outcome = execute(command, timeoutMs)) {
            is Outcome.Finished -> Result(outcome.exitCode, outcome.stdout, outcome.stderr).also {
                if (!it.isSuccess) {
                    Log.w(TAG, "su -c '$name' failed: exit=${it.exitCode}, stderr=${it.stderr.trim().take(500)}")
                }
            }
            is Outcome.TimedOut -> {
                Log.w(TAG, "su -c '$name' timed out after ${timeoutMs}ms, stderr=${outcome.stderr.trim().take(500)}")
                null
            }
            is Outcome.CannotStart -> {
                Log.w(TAG, "Cannot execute su for '$name': ${outcome.message}")
                null
            }
        }
    }

    private fun execute(command: String, timeoutMs: Long): Outcome {
        val process = try {
            ProcessBuilder("su", "-c", command).start()
        } catch (e: IOException) {
            return Outcome.CannotStart(e.message ?: e.toString())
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
            readers.forEach { it.join(200) }
            return Outcome.TimedOut(snapshot(stdout), snapshot(stderr))
        }
        readers.forEach { it.join(1_000) }
        return Outcome.Finished(process.exitValue(), snapshot(stdout), snapshot(stderr))
    }

    private fun snapshot(builder: StringBuilder) = synchronized(builder) { builder.toString() }

    /** 逐行讀取，逾時時也拿得到已經輸出的部分 */
    private fun readAsync(stream: InputStream, into: StringBuilder) = thread(isDaemon = true) {
        runCatching {
            stream.bufferedReader().useLines { lines ->
                lines.forEach { line -> synchronized(into) { into.append(line).append('\n') } }
            }
        }
    }
}
