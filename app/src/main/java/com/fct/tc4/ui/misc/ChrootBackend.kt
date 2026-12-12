// ChrootBackend.kt -- This file is part of tiny_container.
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

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.fct.tc4.R
import com.fct.tc4.ui.misc.ProotCommandTranslator.Mount
import com.fct.tc4.ui.misc.ProotCommandTranslator.MountKind
import com.fct.tc4.ui.misc.ProotCommandTranslator.shellQuote
import kotlinx.coroutines.delay
import java.io.File

/**
 * 已 root 的裝置用真正的 chroot 跑容器，失敗時改用 proot。
 *
 * App 端負責把 boot_command 轉成掛載清單、寫好狀態目錄（filesDir/chroot/<容器代號>），
 * 再產生開機腳本給終端機 source；掛載和 chroot 由 assets/chroot/supervisor.sh 以 root 執行。
 * 開機腳本在 chroot 沒有啟動時直接執行原本的 proot 指令，所以終端機不會卡住。
 */
object ChrootBackend {
    private const val TAG = "ChrootBackend"
    private const val START_TIMEOUT_MS = 45_000L
    private const val FALLBACK_TIMEOUT_MS = 10_000L

    /** 這次啟動要用的後端；[notice] 是要提示使用者的訊息 */
    data class Decision(val useChroot: Boolean, val notice: String? = null)

    sealed interface Preparation {
        /** [bootScript] 取代原本的 `exec <boot_command>` */
        class Ready(val dir: File, val bootScript: String) : Preparation
        class Failed(val notice: String) : Preparation
    }

    sealed interface StartResult {
        data object Started : StartResult
        class FellBack(val notice: String) : StartResult
    }

    fun stateDir(context: Context, code: String) = File(context.filesDir, "chroot/$code")

    /**
     * 依設定決定用哪個後端。設定是 proot 時完全不呼叫 su；其他情況每次都重新檢查 root。
     * 會阻塞（等待 su 授權），不要在主執行緒呼叫。
     */
    fun choose(context: Context): Decision {
        val setting = Global.containerBackend
        if (setting == Global.BACKEND_PROOT) return Decision(false)
        val root = RootShell.isAvailable()
        Log.i(TAG, "Backend setting: $setting, root: $root")
        if (root) return Decision(true)
        val notice = if (setting == Global.BACKEND_CHROOT) context.getString(R.string.tc4_chroot_no_root) else null
        return Decision(false, notice)
    }

    /**
     * 轉換 boot_command 並寫好狀態目錄。轉換不了時傳回 [Preparation.Failed]，呼叫端改用 proot。
     * @param bootCommand 已經換掉 $EXTRA_ARGS 等變數的 boot_command
     */
    fun prepare(context: Context, code: String, bootCommand: String): Preparation {
        return try {
            prepareOrThrow(context, code, bootCommand)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot prepare chroot: ${e.message}", e)
            Preparation.Failed(fallbackNotice(context, R.string.tc4_chroot_reason_command))
        }
    }

    private fun prepareOrThrow(context: Context, code: String, bootCommand: String): Preparation {
        val filesDir = context.filesDir.absolutePath
        val variables = mapOf(
            "BIN_DIR" to "$filesDir/bootstrap/bin",
            "CONTAINER_DIR" to "${context.dataDir.absolutePath}/$code",
            "CACHE_DIR" to filesDir,
            "PUBLIC_DIR" to "$filesDir/public"
        )
        val plan = ProotCommandTranslator.translate(bootCommand, variables) { rootfs, target ->
            ProotCommandTranslator.resolveInRoot(File(rootfs), target)
        }
        Log.i(TAG, "rootfs ${plan.rootfs}, cwd ${plan.cwd}, change-id ${plan.changeId}")
        if (plan.dropped.isNotEmpty()) Log.i(TAG, "Dropped for chroot: ${plan.dropped.joinToString(" ")}")

        val root = File(plan.rootfs)
        if (!File(root, "etc").isDirectory) throw IllegalStateException("${plan.rootfs} is not a rootfs")
        val program = plan.guestCommand.first()
        if (program.startsWith("/") && !File(root, ProotCommandTranslator.resolveInRoot(root, program)).exists()) {
            throw IllegalStateException("$program does not exist in the rootfs")
        }

        val dir = stateDir(context, code)
        dir.mkdirs()
        resetState(dir)

        val appUid = Process.myUid()
        val appGid = Os.getgid()
        val groups = readGroups().filter { it != appGid }
        val extraMounts = mutableListOf<Mount>()

        // 把 --change-id 的使用者對應到 App 的 uid，並加入 Android 的網路群組
        val guestUid = plan.changeId?.first ?: 0
        val guestGid = plan.changeId?.second ?: 0
        val passwdTarget = ProotCommandTranslator.resolveInRoot(root, "/etc/passwd")
        val passwdText = File(root, passwdTarget).takeIf { it.isFile }?.readText() ?: ""
        val (passwd, user) = ProotCommandTranslator.mapPasswd(passwdText, guestUid, appUid, appGid)
        File(dir, "passwd").writeText(passwd)
        extraMounts += Mount(MountKind.BIND_RO, "$dir/passwd", passwdTarget)

        val groupTarget = ProotCommandTranslator.resolveInRoot(root, "/etc/group")
        val groupText = File(root, groupTarget).takeIf { it.isFile }?.readText() ?: ""
        File(dir, "group").writeText(ProotCommandTranslator.mapGroup(groupText, guestGid, user.name, appGid, groups))
        extraMounts += Mount(MountKind.BIND_RO, "$dir/group", groupTarget)

        // App 的 uid 拿不到 root，sudo 換成提示腳本
        val sudoTarget = ProotCommandTranslator.resolveInRoot(root, "/usr/bin/sudo")
        if (File(root, sudoTarget).isFile) {
            File(dir, "sudo").apply {
                writeText(SUDO_SHIM)
                setExecutable(true, false)
            }
            extraMounts += Mount(MountKind.BIND_RO, "$dir/sudo", sudoTarget)
        }

        // rootfs 沒有可用的 DNS 設定時補一份
        val resolvTarget = ProotCommandTranslator.resolveInRoot(root, "/etc/resolv.conf")
        val resolv = File(root, resolvTarget)
        val hasNameserver = resolv.isFile && resolv.readLines().any { it.trim().startsWith("nameserver") }
        if (!hasNameserver) {
            File(dir, "resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
            extraMounts += Mount(MountKind.BIND_RO, "$dir/resolv.conf", resolvTarget)
            Log.i(TAG, "No nameserver in $resolvTarget, providing one")
        }

        val mounts = ProotCommandTranslator.ordered(plan.mounts + extraMounts)
        File(dir, "mounts").writeText(mounts.joinToString("") {
            "${it.kind.name.lowercase()}\t${it.source}\t${it.target}\n"
        })
        File(dir, "guest.sh").writeText("set -- ${plan.guestCommand.joinToString(" ") { shellQuote(it) }}\n")

        val config = linkedMapOf(
            "ROOT" to plan.rootfs,
            "MODE" to "normal",
            "APP_UID" to appUid.toString(),
            "APP_GID" to appGid.toString(),
            "APP_GROUPS" to groups.joinToString(","),
            "APP_LEVEL" to selinuxLevel(),
            "FILE_CTX" to fileContext(root),
            "BB" to "$filesDir/bootstrap/bin/busybox",
            "LIB" to "$filesDir/bootstrap/lib",
            "GUEST_CWD" to (plan.cwd ?: "/"),
            "GUEST_HOME" to user.home,
            "GUEST_USER" to user.name
        )
        File(dir, "config.sh").writeText(config.entries.joinToString("") { "${it.key}=${shellQuote(it.value)}\n" })

        context.assets.open("chroot/supervisor.sh").use { input ->
            File(dir, "supervisor.sh").outputStream().use { input.copyTo(it) }
        }
        Log.i(TAG, "Prepared ${mounts.size} mounts in $dir")
        return Preparation.Ready(dir, bootScript(dir, bootCommand))
    }

    /**
     * 開機腳本：以 root 執行 supervisor；它沒有開始執行 chroot 時，改用原本的 proot 指令。
     * `$$` 是終端機 shell 的 pid，supervisor 用它進入 App 的 mount namespace。
     * 改用 proot 時寫 fallback 檔（不寫 state，因為 state 是 root 建立的）。
     */
    private fun bootScript(dir: File, bootCommand: String): String {
        val supervisor = "/system/bin/sh ${shellQuote("$dir/supervisor.sh")} ${shellQuote(dir.path)} start "
        // boot_command 可能有多行，不能套 trimIndent
        return listOf(
            "TC4_DIR=${shellQuote(dir.path)}",
            "TC4_CMD=${shellQuote(supervisor)}\"\$\$\"",
            "PATH=\"\$PATH:/system/bin:/system/xbin\" su -c \"\$TC4_CMD\"",
            "if [ ! -e \"\$TC4_DIR/started\" ]; then",
            "echo fallback > \"\$TC4_DIR/fallback\"",
            "echo \"[chroot] chroot did not start, using proot\" >&2",
            "exec $bootCommand",
            "fi",
            "exit"
        ).joinToString("\n", postfix = "\n")
    }

    /**
     * 等 supervisor 回報結果。逾時就取消：結束 supervisor 和 su，讓開機腳本改用 proot。
     */
    suspend fun awaitStart(context: Context, prepared: Preparation.Ready): StartResult {
        val dir = prepared.dir
        val started = waitForState(context, dir, START_TIMEOUT_MS)
        if (started != null) return started

        Log.w(TAG, "chroot did not start in ${START_TIMEOUT_MS}ms, cancelling")
        File(dir, "cancel").createNewFile()
        val state = readState(dir)
        val pid = state.getOrNull(1)
        if (state.firstOrNull() in setOf("starting", "mounting") && pid != null && pid.all { it.isDigit() }) {
            RootShell.run("grep -q supervisor.sh /proc/$pid/cmdline && kill -TERM $pid", 10_000)
        }
        // su 的用戶端以 App 的 uid 執行時，直接結束它，開機腳本就會繼續往下改用 proot
        Global.terminalSession?.pid?.let { shell ->
            childrenOf(shell).forEach { runCatching { Os.kill(it, OsConstants.SIGKILL) } }
        }
        return when (val result = waitForState(context, dir, FALLBACK_TIMEOUT_MS)) {
            null, is StartResult.FellBack -> StartResult.FellBack(fallbackNotice(context, R.string.tc4_chroot_reason_timeout))
            else -> result
        }
    }

    private suspend fun waitForState(context: Context, dir: File, timeoutMs: Long): StartResult? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = readState(dir).firstOrNull()
            when {
                state == "ready" || (state == "stopped" && File(dir, "started").exists()) -> {
                    Log.i(TAG, "chroot started")
                    return StartResult.Started
                }
                File(dir, "fallback").exists() -> {
                    val reason = File(dir, "reason").takeIf { it.exists() }?.readText()?.trim()
                    Log.w(TAG, "chroot did not start (${reason ?: "su failed"}), using proot")
                    return StartResult.FellBack(reasonNotice(context, reason))
                }
            }
            delay(200)
        }
        return null
    }

    private fun readState(dir: File): List<String> =
        runCatching { File(dir, "state").readText().trim().split(" ") }.getOrDefault(emptyList())

    /** 上一次的 state 留給 supervisor 判斷是否要先結束舊的程序 */
    private fun resetState(dir: File) {
        val state = File(dir, "state")
        if (state.exists()) state.renameTo(File(dir, "state.old"))
        listOf("started", "cancel", "reason", "fallback").forEach { File(dir, it).delete() }
        val log = File(dir, "log")
        if (log.exists()) log.renameTo(File(dir, "log.old"))
    }

    // ---------- 提示訊息 ----------

    private fun reasonNotice(context: Context, reason: String?): String {
        val res = when (reason) {
            "namespace" -> R.string.tc4_chroot_reason_namespace
            "mount" -> R.string.tc4_chroot_reason_mount
            "identity" -> R.string.tc4_chroot_reason_identity
            "cancelled" -> R.string.tc4_chroot_reason_timeout
            else -> R.string.tc4_chroot_reason_su
        }
        return fallbackNotice(context, res)
    }

    private fun fallbackNotice(context: Context, reasonRes: Int) =
        context.getString(R.string.tc4_chroot_fallback, context.getString(reasonRes))

    // ---------- App 的身分 ----------

    /** App 所屬的群組（/proc/self/status 的 Groups） */
    private fun readGroups(): List<Int> = runCatching {
        File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith("Groups:") }
            ?.removePrefix("Groups:")
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.mapNotNull { it.toIntOrNull() }
    }.getOrNull() ?: emptyList()

    /** App 的 SELinux 層級，例如 s0:c226,c256,c512,c768 */
    private fun selinuxLevel(): String = runCatching {
        File("/proc/self/attr/current").readText().trim('\u0000', '\n', ' ')
            .split(':').drop(3).joinToString(":")
    }.getOrDefault("")

    /** rootfs 的 SELinux 標籤，supervisor 建立的檔案會套用它 */
    private fun fileContext(root: File): String = runCatching {
        String(Os.getxattr(root.path, "security.selinux")).trim('\u0000', '\n', ' ')
    }.getOrDefault("")

    private fun childrenOf(pid: Int): List<Int> =
        File("/proc").listFiles().orEmpty().filter { f -> f.name.all { it.isDigit() } }.mapNotNull { proc ->
            val stat = runCatching { File(proc, "stat").readText() }.getOrNull() ?: return@mapNotNull null
            val ppid = stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull()
            proc.name.toInt().takeIf { ppid == pid }
        }

    private const val SUDO_SHIM = """#!/bin/sh
echo "sudo is not available with the chroot backend." >&2
echo "chroot 後端不能使用 sudo。" >&2
exit 1
"""
}
