// ProotCommandTranslator.kt -- This file is part of tiny_container.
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

import java.io.File
import java.nio.file.Files

/**
 * 把 `/.tiny.yaml` 的 proot 啟動指令轉成 chroot 要做的掛載和要執行的指令。
 *
 * 只做字串和路徑處理，不用 Android API，方便寫 JVM 單元測試。
 */
object ProotCommandTranslator {

    class TranslateException(message: String) : Exception(message)

    enum class MountKind { PROC, SYS, DEV, DEVPTS, BIND, BIND_RO }

    /** [target] 是 guest 裡的路徑 */
    data class Mount(val kind: MountKind, val source: String, val target: String)

    data class Plan(
        val rootfs: String,
        val cwd: String?,
        /** `--change-id` 的 uid 和 gid；`-0` 是 0:0；沒寫是 null */
        val changeId: Pair<Int, Int>?,
        /** 已排好順序，依序掛載 */
        val mounts: List<Mount>,
        val guestCommand: List<String>,
        /** chroot 下不需要、被剝掉的參數，寫進 log 用 */
        val dropped: List<String>
    )

    private val PROOT_NAMES = setOf("proot", "proot-latest", "proot-classic", "proot-classic-debug")

    /**
     * proot 自己的功能，chroot 下沒有對應或不需要，直接剝掉：
     * 隱藏 .proot 檔、符號連結相關的修正、硬連結模擬、SysV IPC 模擬、ashmem、儲存感知的監聽、離開時結束程序等。
     * proot-latest 的 bwrap / netlink 模擬沒有命令列參數，換成 chroot 自然就沒有了。
     */
    private val DROPPED_FLAGS = setOf(
        "-H", "-L", "-l", "-n", "--link2symlink", "--kill-on-exit", "--sysvipc",
        "--ashmem-memfd", "--tiny-storage", "--netcoop"
    )

    /** 要帶值、但 chroot 下不需要的參數 */
    private val DROPPED_WITH_VALUE = setOf(
        "-k", "--kernel-release", "--assured-path", "--wine", "-p", "--port", "-v", "--verbose"
    )

    private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")
    private val NAME_START = Regex("[A-Za-z_]")
    private val NAME_CHAR = Regex("[A-Za-z0-9_]")

    /**
     * @param variables boot_command 裡會用到的變數，例如 CONTAINER_DIR、CACHE_DIR
     * @param resolveTarget 用 rootfs 路徑把 bind 的目的地解析符號連結，見 [resolveInRoot]
     */
    fun translate(
        command: String,
        variables: Map<String, String>,
        resolveTarget: (rootfs: String, target: String) -> String = { _, target -> target }
    ): Plan {
        val tokens = tokenize(command, variables)
        val dropped = mutableListOf<String>()
        var i = 0

        // proot 前面的環境變數設定（例如 PROOT_NO_SECCOMP=1）只影響 proot
        while (i < tokens.size && ASSIGNMENT.matches(tokens[i])) dropped += tokens[i++]
        if (tokens.getOrNull(i) == "exec") i++
        val proot = tokens.getOrNull(i) ?: throw TranslateException("boot_command is empty")
        if (File(proot).name !in PROOT_NAMES) {
            throw TranslateException("boot_command does not start with proot: $proot")
        }
        i++

        var rootfs: String? = null
        var cwd: String? = null
        var changeId: Pair<Int, Int>? = null
        var standardBinds = false
        val binds = mutableListOf<Pair<String, String>>()

        while (i < tokens.size) {
            val token = tokens[i]
            if (token == "--") {
                i++
                break
            }
            if (!token.startsWith("-") || token == "-") break

            val (name, inlineValue) = splitOption(token)
            fun value(): String =
                inlineValue ?: tokens.getOrNull(++i) ?: throw TranslateException("$name needs a value")

            when (name) {
                "-r", "--rootfs" -> rootfs = value()
                "-R", "-S" -> {
                    rootfs = value()
                    standardBinds = true
                    dropped += name
                }
                "-b", "--bind", "-m", "--mount" -> binds += parseBind(value())
                "-w", "--cwd", "--pwd" -> cwd = value()
                "-i", "--change-id" -> changeId = parseId(value())
                "-0", "--root-id" -> changeId = 0 to 0
                "-q", "--qemu" -> throw TranslateException("proot runs a foreign architecture through qemu")
                in DROPPED_WITH_VALUE -> dropped += "$name=${value()}"
                in DROPPED_FLAGS -> dropped += name
                else -> {
                    // 看不懂的長參數多半是 proot 分支自己加的功能，剝掉；短參數可能要帶值，猜錯會吃掉 guest 指令，所以放棄轉換
                    if (!name.startsWith("--")) throw TranslateException("unknown proot option $token")
                    dropped += token
                }
            }
            i++
        }

        val root = rootfs ?: throw TranslateException("boot_command has no --rootfs")
        val guest = tokens.drop(i).ifEmpty { listOf("/bin/sh", "-l") }
        val mounts = planMounts(root, binds, standardBinds, { resolveTarget(root, it) }, dropped)
        return Plan(root, cwd, changeId, mounts, guest, dropped)
    }

    /**
     * 把 bind 清單轉成真正的掛載：
     * - /proc 用 Android 的 /proc（bind，保留 hidepid）；目的地在 /proc 底下的（假 /proc 檔）略過，chroot 讀得到真的 /proc。
     * - /sys 唯讀 bind，不含子掛載，所以 /sys/fs/selinux 自然是空的。
     * - /dev 由腳本做成私有的 /dev，另外掛 /dev/pts。
     * - 來源是 /proc/self/... 的 magic link 略過：掛載當下會解析成執行 mount 的那個程序。
     * - 來源在 rootfs 的 /proc、/sys、/dev 底下的略過（例如給 /sys/fs/selinux 的空目錄）：
     *   掛上真的 /proc、/sys、/dev 之後這些來源就被蓋住了，而 chroot 本來就看得到真的檔案。
     * 系統掛載先做，其餘照目的地的深度排序，讓上層目錄先掛，跟 proot 「越具體的綁定越優先」一致。
     */
    private fun planMounts(
        rootfs: String,
        binds: List<Pair<String, String>>,
        standardBinds: Boolean,
        resolveTarget: (String) -> String,
        dropped: MutableList<String>
    ): List<Mount> {
        val system = linkedMapOf<MountKind, Mount>()
        val others = linkedMapOf<String, Mount>()

        fun addSystem(kind: MountKind) {
            when (kind) {
                MountKind.PROC -> system[kind] = Mount(kind, "proc", "/proc")
                MountKind.SYS -> system[kind] = Mount(kind, "/sys", "/sys")
                MountKind.DEV -> {
                    system[kind] = Mount(kind, "/dev", "/dev")
                    system[MountKind.DEVPTS] = Mount(MountKind.DEVPTS, "/dev/pts", "/dev/pts")
                }
                else -> {}
            }
        }

        if (standardBinds) {
            addSystem(MountKind.PROC)
            addSystem(MountKind.SYS)
            addSystem(MountKind.DEV)
        }

        for ((source, rawTarget) in binds) {
            val target = normalize(rawTarget)
            when {
                target == "/proc" -> addSystem(MountKind.PROC)
                target == "/sys" -> addSystem(MountKind.SYS)
                target == "/dev" -> addSystem(MountKind.DEV)
                isUnder(target, "/proc") -> dropped += "--bind=$source:$target"
                source.startsWith("/proc/self/") -> dropped += "--bind=$source:$target"
                listOf("/proc", "/sys", "/dev").any { isUnder(normalize(source), normalize(rootfs) + it) } ->
                    dropped += "--bind=$source:$target"
                else -> {
                    val resolved = if (isUnder(target, "/dev") || isUnder(target, "/sys")) target
                    else normalize(resolveTarget(target))
                    // 同一個目的地出現兩次時以後面的為準，不要疊兩層
                    others.remove(resolved)
                    others[resolved] = Mount(MountKind.BIND, source, resolved)
                }
            }
        }

        return ordered(system.values + others.values)
    }

    /** 系統掛載先做，其餘照目的地的深度排序（穩定排序，同深度保持原本順序） */
    fun ordered(mounts: List<Mount>): List<Mount> {
        val systemOrder = listOf(MountKind.PROC, MountKind.SYS, MountKind.DEV, MountKind.DEVPTS)
        val system = systemOrder.mapNotNull { kind -> mounts.firstOrNull { it.kind == kind } }
        return system + mounts.filter { it.kind !in systemOrder }.sortedBy { depth(it.target) }
    }

    // ---------- 身分 ----------

    /**
     * 從 guest 指令開頭的 `env` 參數拿掉指定名稱的環境變數，傳回新的指令和被拿掉的項目。
     * 只看 env 和要執行的程式之間的 `名稱=值`，程式本身的參數不動；開頭不是 env 時原樣傳回。
     * 例如 chroot 沒有 ptrace，Firefox 的沙箱可以運作，就拿掉 boot_command 為 proot 設的 MOZ_FAKE_NO_SANDBOX。
     */
    fun withoutEnv(command: List<String>, names: Set<String>): Pair<List<String>, List<String>> {
        if (command.firstOrNull()?.substringAfterLast('/') != "env") return command to emptyList()
        val kept = mutableListOf(command[0])
        val removed = mutableListOf<String>()
        var i = 1
        while (i < command.size) {
            val arg = command[i]
            when {
                arg == "--" -> { kept += command.subList(i, command.size); return kept to removed }
                arg == "-u" || arg == "--unset" -> { kept += command.subList(i, minOf(i + 2, command.size)); i += 2; continue }
                arg.startsWith("-") -> kept += arg
                '=' in arg -> if (arg.substringBefore('=') in names) removed += arg else kept += arg
                else -> { kept += command.subList(i, command.size); return kept to removed }
            }
            i++
        }
        return kept to removed
    }

    /**
     * 在 guest 指令開頭的 `env` 參數裡，把 [extra] 加到冒號分隔的路徑變數 [name] 後面；
     * 原本沒有設定時用 [default]（規範的預設值）再加上 [extra]。開頭不是 env 時原樣傳回。
     * 例如桌面 root 權限把 /run/tc4/share 加進 XDG_DATA_DIRS，選單就有「Root 終端機」，不用寫進 rootfs。
     */
    fun withEnvPath(command: List<String>, name: String, default: String, extra: String): List<String> {
        if (command.firstOrNull()?.substringAfterLast('/') != "env") return command
        val result = command.toMutableList()
        var options = true
        var i = 1
        while (i < result.size) {
            val arg = result[i]
            when {
                options && arg == "--" -> options = false
                options && (arg == "-u" || arg == "--unset") -> i++
                options && arg.startsWith("-") -> {}
                arg.startsWith("$name=") -> {
                    result[i] = if (arg.length > name.length + 1) "$arg:$extra" else "$name=$default:$extra"
                    return result
                }
                '=' in arg -> {}
                else -> break
            }
            i++
        }
        // 放在要執行的程式前面；有 -- 時放在它後面，env 才不會把它當成程式
        result.add(minOf(i, result.size), "$name=$default:$extra")
        return result
    }

    data class GuestUser(val name: String, val home: String)

    /**
     * 產生 /etc/passwd 的副本：把 uid 為 [guestUid] 的使用者對應到 App 的 uid/gid。
     * guest 是 root 或找不到這個使用者時，另外加一個使用者，避免程式查不到自己的帳號。
     */
    fun mapPasswd(passwd: String, guestUid: Int, appUid: Int, appGid: Int): Pair<String, GuestUser> {
        var user: GuestUser? = null
        val lines = passwd.lines().map { line ->
            val fields = line.split(':')
            if (guestUid != 0 && user == null && fields.size >= 7 && fields[2].toIntOrNull() == guestUid) {
                user = GuestUser(fields[0], fields[5])
                (listOf(fields[0], fields[1], appUid.toString(), appGid.toString()) + fields.drop(4)).joinToString(":")
            } else line
        }.toMutableList()

        val found = user ?: GuestUser("tc4", "/root").also {
            if (lines.lastOrNull() == "") lines.removeAt(lines.lastIndex)
            lines += "${it.name}:x:$appUid:$appGid:Tiny Container:${it.home}:/bin/sh"
            lines += ""
        }
        return lines.joinToString("\n") to found
    }

    /**
     * 產生 /etc/group 的副本：gid 為 [guestGid] 的群組對應到 App 的 gid，
     * 並把使用者加進 App 所屬的 Android 群組（沒有 inet 群組就不能用網路）。
     */
    fun mapGroup(group: String, guestGid: Int, user: String, appGid: Int, androidGroups: List<Int>): String {
        val pending = androidGroups.filter { it != appGid }.toMutableSet()
        val lines = group.lines().map { line ->
            val fields = line.split(':').toMutableList()
            if (fields.size < 4) return@map line
            val gid = fields[2].toIntOrNull()
            if (guestGid != 0 && gid == guestGid) fields[2] = appGid.toString()
            if (gid != null && gid in pending) {
                pending -= gid
                val members = fields[3].split(',').filter { it.isNotEmpty() }
                if (user !in members) fields[3] = (members + user).joinToString(",")
            }
            fields.joinToString(":")
        }.toMutableList()

        if (lines.lastOrNull() == "") lines.removeAt(lines.lastIndex)
        for (gid in pending.sorted()) lines += "${androidGroupName(gid)}:x:$gid:$user"
        lines += ""
        return lines.joinToString("\n")
    }

    private fun androidGroupName(gid: Int) = when (gid) {
        3003 -> "aid_inet"
        3004 -> "aid_net_raw"
        3005 -> "aid_net_admin"
        9997 -> "aid_everybody"
        else -> "aid_$gid"
    }

    // ---------- 路徑 ----------

    /**
     * 在 [root] 裡解析 guest 路徑上的符號連結，傳回解析後的 guest 路徑。
     * 絕對連結從 rootfs 的根算起，不會指到 rootfs 外面；`..` 到根為止。
     */
    fun resolveInRoot(root: File, guestPath: String, maxLinks: Int = 40): String {
        val pending = ArrayDeque(splitPath(guestPath))
        val resolved = ArrayList<String>()
        var links = 0
        while (pending.isNotEmpty()) {
            val part = pending.removeFirst()
            if (part == "..") {
                resolved.removeLastOrNull()
                continue
            }
            val host = File(root, (resolved + part).joinToString("/")).toPath()
            if (Files.isSymbolicLink(host)) {
                if (++links > maxLinks) throw TranslateException("too many symbolic links in $guestPath")
                val link = Files.readSymbolicLink(host).toString()
                if (link.startsWith("/")) resolved.clear()
                splitPath(link).asReversed().forEach { pending.addFirst(it) }
            } else {
                resolved += part
            }
        }
        return "/" + resolved.joinToString("/")
    }

    private fun splitPath(path: String) = path.split('/').filter { it.isNotEmpty() && it != "." }

    private fun normalize(path: String): String {
        val parts = ArrayList<String>()
        for (part in splitPath(path)) {
            if (part == "..") parts.removeLastOrNull() else parts += part
        }
        return "/" + parts.joinToString("/")
    }

    private fun depth(path: String) = splitPath(path).size

    private fun isUnder(path: String, dir: String) = path.startsWith("$dir/")

    // ---------- 參數 ----------

    private fun splitOption(token: String): Pair<String, String?> = when {
        token.startsWith("--") -> {
            val eq = token.indexOf('=')
            if (eq < 0) token to null else token.substring(0, eq) to token.substring(eq + 1)
        }
        token.length > 2 -> token.substring(0, 2) to token.substring(2)
        else -> token to null
    }

    private fun parseBind(spec: String): Pair<String, String> {
        if (spec.any { it == '\t' || it == '\n' }) throw TranslateException("bind path contains a tab or newline")
        val colon = spec.indexOf(':')
        return if (colon < 0) spec to spec else spec.substring(0, colon) to spec.substring(colon + 1)
    }

    private fun parseId(spec: String): Pair<Int, Int> {
        val parts = spec.split(':')
        val uid = parts[0].toIntOrNull() ?: throw TranslateException("bad --change-id $spec")
        val gid = parts.getOrNull(1)?.toIntOrNull() ?: uid
        return uid to gid
    }

    // ---------- 斷詞 ----------

    /**
     * 照 shell 的規則斷詞：處理單引號、雙引號、反斜線和 $VAR / ${VAR}。
     * 遇到管線、重導向、多個指令等 shell 語法就放棄，交給 proot。
     */
    fun tokenize(command: String, variables: Map<String, String>): List<String> {
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var inToken = false
        var i = 0
        val n = command.length

        fun expand(at: Int): Int {
            // command[at] == '$'
            if (at + 1 < n && command[at + 1] == '{') {
                val end = command.indexOf('}', at + 2)
                if (end < 0) throw TranslateException("unterminated \${")
                val name = command.substring(at + 2, end)
                current.append(variables[name] ?: throw TranslateException("unknown variable \$$name"))
                return end + 1
            }
            if (at + 1 < n && NAME_START.matches(command[at + 1].toString())) {
                var end = at + 2
                while (end < n && NAME_CHAR.matches(command[end].toString())) end++
                val name = command.substring(at + 1, end)
                current.append(variables[name] ?: throw TranslateException("unknown variable \$$name"))
                return end
            }
            if (at + 1 < n && command[at + 1] == '(') throw TranslateException("command substitution is not supported")
            current.append('$')
            return at + 1
        }

        while (i < n) {
            val c = command[i]
            when {
                c == '\\' -> {
                    if (i + 1 < n && command[i + 1] != '\n') {
                        current.append(command[i + 1])
                        inToken = true
                    }
                    i += 2
                }
                c == '\'' -> {
                    val end = command.indexOf('\'', i + 1)
                    if (end < 0) throw TranslateException("unterminated quote")
                    current.append(command, i + 1, end)
                    inToken = true
                    i = end + 1
                }
                c == '"' -> {
                    inToken = true
                    i++
                    while (true) {
                        if (i >= n) throw TranslateException("unterminated quote")
                        val d = command[i]
                        when {
                            d == '"' -> break
                            d == '\\' && i + 1 < n && command[i + 1] in "\"\\$`" -> {
                                current.append(command[i + 1])
                                i += 2
                            }
                            d == '$' -> i = expand(i)
                            d == '`' -> throw TranslateException("command substitution is not supported")
                            else -> {
                                current.append(d)
                                i++
                            }
                        }
                    }
                    i++
                }
                c == '$' -> {
                    inToken = true
                    i = expand(i)
                }
                c.isWhitespace() -> {
                    if (inToken) {
                        tokens += current.toString()
                        current.clear()
                        inToken = false
                    }
                    i++
                }
                c == '#' && !inToken -> break
                c in ";&|<>()`" -> throw TranslateException("shell syntax '$c' is not supported")
                else -> {
                    current.append(c)
                    inToken = true
                    i++
                }
            }
        }
        if (inToken) tokens += current.toString()
        return tokens
    }

    /** 用單引號包起來，給 shell 腳本用 */
    fun shellQuote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
