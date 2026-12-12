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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    private const val STOP_TIMEOUT_MS = 15_000L
    /** log 保留幾代（log.1 是上一次） */
    private const val LOG_GENERATIONS = 3

    private val PID = Regex("\\d+")
    private val NAMESPACE = Regex("mnt:\\[\\d+]")

    /** 停止要在離開容器頁之後繼續進行，不能跟著 ViewModel 取消 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 這次啟動要用的後端；[maintenance] 是 root 維護模式；[notice] 是要提示使用者的訊息 */
    data class Decision(val useChroot: Boolean, val maintenance: Boolean = false, val notice: String? = null)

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
     * 依設定決定用哪個後端。設定是 proot、也沒有維護模式或待修復的擁有者時，完全不呼叫 su；
     * 其他情況每次都重新檢查 root。會阻塞（等待 su 授權或修復擁有者），不要在主執行緒呼叫。
     */
    fun choose(context: Context, code: String): Decision {
        val maintenance = Global.rootMaintenancePending
        if (maintenance) Global.rootMaintenancePending = false // 一次性
        val ownerFixPending = File(stateDir(context, code), "owner-fix").exists()
        val setting = Global.containerBackend
        if (setting == Global.BACKEND_PROOT && !maintenance && !ownerFixPending) return Decision(false)

        val root = RootShell.isAvailable()
        Log.i(TAG, "Backend setting: $setting, maintenance: $maintenance, owner fix: $ownerFixPending, root: $root")
        val notices = mutableListOf<String>()
        if (ownerFixPending && !(root && fixOwner(context, code))) {
            notices += context.getString(R.string.tc4_chroot_owner_fix_pending)
        }
        fun notice() = notices.joinToString("\n").ifEmpty { null }

        if (maintenance) {
            if (root) return Decision(true, maintenance = true, notice = notice())
            notices += context.getString(R.string.tc4_chroot_maintenance_no_root)
        }
        if (setting != Global.BACKEND_PROOT && root) return Decision(true, notice = notice())
        if (setting == Global.BACKEND_CHROOT) notices += context.getString(R.string.tc4_chroot_no_root)
        return Decision(false, notice = notice())
    }

    /**
     * root 維護模式結束後沒有完成的擁有者修復，在這裡補做（私有 namespace 之外，以 root 執行）。
     * 只接受 rootfs 是這個容器預設的目錄，避免照著被改過的 config.sh 改到別的地方。
     */
    private fun fixOwner(context: Context, code: String): Boolean {
        val dir = stateDir(context, code)
        val root = runCatching {
            File(dir, "config.sh").readLines().first { it.startsWith("ROOT=") }
                .removePrefix("ROOT=").removeSurrounding("'")
        }.getOrNull()
        val expected = File(context.dataDir, code).canonicalPath
        if (root == null || File(root).canonicalPath != expected) {
            Log.w(TAG, "Not fixing owners: rootfs $root is not $expected")
            return false
        }
        copySupervisor(context, dir)
        Log.i(TAG, "Giving $root back to the app")
        val result = RootShell.run(
            "/system/bin/sh ${shellQuote("$dir/supervisor.sh")} ${shellQuote(dir.path)} fix-owner",
            10 * 60_000L
        )
        return result?.isSuccess == true && !File(dir, "owner-fix").exists()
    }

    /**
     * 轉換 boot_command 並寫好狀態目錄。轉換不了時傳回 [Preparation.Failed]，呼叫端改用 proot。
     * @param bootCommand 已經換掉 $EXTRA_ARGS 等變數的 boot_command
     * @param maintenance root 維護模式：以 root 只開終端機，結束後把擁有者改回 App
     */
    fun prepare(context: Context, code: String, bootCommand: String, maintenance: Boolean): Preparation {
        return try {
            prepareOrThrow(context, code, bootCommand, maintenance)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot prepare chroot: ${e.message}", e)
            Preparation.Failed(fallbackNotice(context, R.string.tc4_chroot_reason_command))
        }
    }

    private fun prepareOrThrow(context: Context, code: String, bootCommand: String, maintenance: Boolean): Preparation {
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
        var user = ProotCommandTranslator.GuestUser("root", "/root")

        // 維護模式以 root 執行，看到的是 rootfs 原本的帳號和 sudo
        if (!maintenance) {
            // 把 --change-id 的使用者對應到 App 的 uid，並加入 Android 的網路群組
            val guestUid = plan.changeId?.first ?: 0
            val guestGid = plan.changeId?.second ?: 0
            val passwdTarget = ProotCommandTranslator.resolveInRoot(root, "/etc/passwd")
            val passwdText = File(root, passwdTarget).takeIf { it.isFile }?.readText() ?: ""
            val (passwd, guestUser) = ProotCommandTranslator.mapPasswd(passwdText, guestUid, appUid, appGid)
            user = guestUser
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
            "MODE" to if (maintenance) "maintenance" else "normal",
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

        copySupervisor(context, dir)
        Log.i(TAG, "Prepared ${mounts.size} mounts in $dir" + if (maintenance) " for root maintenance" else "")
        return Preparation.Ready(dir, bootScript(dir, bootCommand, maintenance))
    }

    /**
     * 從 assets 複製 supervisor.sh。先寫到暫存檔再改名：還在執行的舊 supervisor 開著舊的檔案，
     * 直接覆寫的話，shell 讀到後面時會讀到新內容的中間，以 root 執行錯誤的指令。
     * 每次以 root 執行前都重新複製，不沿用狀態目錄裡可能被改過的版本。
     */
    private fun copySupervisor(context: Context, dir: File) {
        val temp = File(dir, "supervisor.sh.tmp")
        context.assets.open("chroot/supervisor.sh").use { input ->
            temp.outputStream().use { input.copyTo(it) }
        }
        if (!temp.renameTo(File(dir, "supervisor.sh"))) throw IllegalStateException("cannot install supervisor.sh")
    }

    /**
     * 開機腳本：以 root 執行 supervisor；它沒有開始執行 chroot 時，改用原本的 proot 指令。
     * `$$` 是終端機 shell 的 pid，supervisor 用它進入 App 的 mount namespace。
     * 改用 proot 時寫 fallback 檔（不寫 state，因為 state 是 root 建立的）。
     * 維護模式在私有 namespace 結束後，用同一個 su 執行 fix-owner 把擁有者改回 App。
     *
     * 不在 shell 裡直接寫 `su`：mksh 找指令時會先 stat PATH 裡的每個候選檔案，
     * KernelSU 的 su 只是核心攔截 execve，磁碟上沒有檔案。改交給 toybox 的 env，
     * 它用 execvp 逐一直接呼叫 execve（和 ProcessBuilder 一樣用 App 的 PATH），不先找檔案。
     */
    private fun bootScript(dir: File, bootCommand: String, maintenance: Boolean): String {
        val sh = "/system/bin/sh ${shellQuote("$dir/supervisor.sh")} ${shellQuote(dir.path)}"
        val fixOwner = if (maintenance) shellQuote("; $sh fix-owner") else ""
        val appPath = System.getenv("PATH")?.takeIf { it.isNotBlank() } ?: "/system/bin:/system/xbin"
        // boot_command 可能有多行，不能套 trimIndent
        return listOf(
            "TC4_DIR=${shellQuote(dir.path)}",
            "TC4_CMD=${shellQuote("$sh start ")}\"\$\$\"$fixOwner",
            "PATH=${shellQuote(appPath)} /system/bin/env su -c \"\$TC4_CMD\"",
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

    /**
     * 停止 chroot：以 root 對 supervisor 送 SIGTERM，它會結束 namespace 裡的程序並卸載。
     * root 已經失效時改對 guest 送 SIGHUP 再 SIGKILL（同一個 uid），guest 結束後 supervisor 一樣會清理。
     * 在背景執行，不阻塞呼叫端。
     */
    fun stop(context: Context, code: String) {
        val dir = stateDir(context, code)
        scope.launch {
            val state = readState(dir)
            if (state.firstOrNull() !in setOf("mounting", "ready")) return@launch
            val pid = state.getOrNull(1)
            val ns = state.getOrNull(2)
            // state 檔在 App 的目錄裡，guest 也寫得到，送進 root shell 前先檢查格式
            if (pid == null || ns == null || !PID.matches(pid) || !NAMESPACE.matches(ns)) {
                Log.w(TAG, "Unexpected state: ${state.joinToString(" ")}")
                return@launch
            }
            Log.i(TAG, "Stopping supervisor $pid")
            val command = "if [ \"\$(readlink /proc/$pid/ns/mnt)\" = '$ns' ]; then kill -TERM $pid; fi; exit 0"
            if (RootShell.run(command, 20_000)?.isSuccess != true) {
                Log.w(TAG, "Cannot stop the supervisor as root, signalling the guest instead")
                state.getOrNull(3)?.takeIf { PID.matches(it) }?.toInt()?.let { guest ->
                    if (parentOf(guest) == pid.toInt()) {
                        runCatching { Os.kill(guest, OsConstants.SIGHUP) }
                        delay(1_000)
                        runCatching { Os.kill(guest, OsConstants.SIGKILL) }
                    } else {
                        Log.w(TAG, "Guest $guest is not a child of $pid, leaving it alone")
                    }
                }
            }
            val deadline = System.currentTimeMillis() + STOP_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline && readState(dir).firstOrNull() != "stopped") {
                delay(200)
            }
            Log.i(TAG, "State after stopping: ${readState(dir).joinToString(" ")}")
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

    /**
     * 上一次的 state 留給 supervisor 判斷是否要先結束舊的程序。
     * log 保留 [LOG_GENERATIONS] 代：log.1 是上一次，依序往後推。
     */
    private fun resetState(dir: File) {
        val state = File(dir, "state")
        if (state.exists()) state.renameTo(File(dir, "state.old"))
        listOf("started", "cancel", "reason", "fallback", "log.old").forEach { File(dir, it).delete() }
        for (i in LOG_GENERATIONS downTo 1) {
            val from = File(dir, if (i == 1) "log" else "log.${i - 1}")
            if (from.exists()) from.renameTo(File(dir, "log.$i"))
        }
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
            proc.name.toInt().takeIf { parentOf(it) == pid }
        }

    /** 讀不到（程序不存在或沒有權限）時傳回 null */
    private fun parentOf(pid: Int): Int? = runCatching {
        File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull()
    }.getOrNull()

    private const val SUDO_SHIM = """#!/bin/sh
echo "sudo is not available with the chroot backend." >&2
echo "Use root maintenance mode in Tiny Container settings to run commands as root." >&2
echo "chroot 後端不能使用 sudo，請到小小容器設定頁的「root 維護模式」以 root 執行指令。" >&2
exit 1
"""
}
