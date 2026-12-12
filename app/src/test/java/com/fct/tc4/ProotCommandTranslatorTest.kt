package com.fct.tc4

import com.fct.tc4.ui.misc.ProotCommandTranslator
import com.fct.tc4.ui.misc.ProotCommandTranslator.Mount
import com.fct.tc4.ui.misc.ProotCommandTranslator.MountKind
import com.fct.tc4.ui.misc.ProotCommandTranslator.TranslateException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProotCommandTranslatorTest {

    private val vars = mapOf(
        "BIN_DIR" to "/data/user/0/com.fct.tc4/files/bootstrap/bin",
        "CONTAINER_DIR" to "/data/user/0/com.fct.tc4/trixie",
        "CACHE_DIR" to "/data/user/0/com.fct.tc4/files",
        "PUBLIC_DIR" to "/data/user/0/com.fct.tc4/files/public"
    )
    private val c = "/data/user/0/com.fct.tc4/trixie"
    private val cache = "/data/user/0/com.fct.tc4/files"

    /** tiny-computer/images 的 proot-distro.tiny.yaml，$EXTRA_* 已經照 ContainerMainViewModel 的方式換掉 */
    private val template = listOf(
        "\$BIN_DIR/proot --assured-path=\$CONTAINER_DIR/usr/bin --assured-path=/a\\ b --tiny-storage",
        "--bind=/storage/1234-ABCD:/mnt/USB -H --kill-on-exit --link2symlink --sysvipc",
        "--kernel-release=\"Linux localhost 6.17.0-PRoot-Distro #1 SMP PREEMPT_DYNAMIC Fri, 10 Oct 2025 00:00:00 +0000 aarch64 localdomain -1\"",
        "-L --change-id=1000:1000 --rootfs=\$CONTAINER_DIR --cwd=/home/tiny",
        "--bind=/data --bind=/dev --bind=/proc --bind=/sys --bind=/dev/urandom:/dev/random",
        "--bind=/proc/self/fd:/dev/fd --bind=/proc/self/fd/0:/dev/stdin --bind=/proc/self/fd/1:/dev/stdout --bind=/proc/self/fd/2:/dev/stderr",
        "--bind=\$CONTAINER_DIR/sys/.empty:/sys/fs/selinux",
        "--bind=\$CONTAINER_DIR/proc/.loadavg:/proc/loadavg",
        "--bind=\$CONTAINER_DIR/proc/.stat:/proc/stat",
        "--bind=\$CONTAINER_DIR/proc/.sysctl_inotify_max_user_watches:/proc/sys/fs/inotify/max_user_watches",
        "--bind=\$CACHE_DIR/tmp:/dev/shm",
        "--bind=\$CACHE_DIR/tmp:/tmp",
        "--bind=\$CACHE_DIR/run:/run",
        "--mount=\$PUBLIC_DIR:/home/tiny/公共",
        "--mount=/storage/self/primary:/mnt/sdcard",
        "/usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:",
        "LD_LIBRARY_PATH= LD_PRELOAD=",
        "DISPLAY=:6 LANG=zh_CN.UTF-8",
        "MOZ_FAKE_NO_SANDBOX=1 QTWEBENGINE_DISABLE_SANDBOX=1 ELECTRON_DISABLE_SANDBOX=1",
        "HOME=/home/tiny USER=tiny GDK_SCALE=2",
        "TERM=xterm-256color COLORTERM=truecolor /bin/bash -l"
    ).joinToString(" ")

    @Test
    fun translatesTheTemplate() {
        val plan = ProotCommandTranslator.translate(template, vars)

        assertEquals(c, plan.rootfs)
        assertEquals("/home/tiny", plan.cwd)
        assertEquals(1000 to 1000, plan.changeId)
        assertEquals(listOf("/usr/bin/env", "-i"), plan.guestCommand.take(2))
        assertEquals(listOf("/bin/bash", "-l"), plan.guestCommand.takeLast(2))
        assertTrue("HOME=/home/tiny" in plan.guestCommand)

        assertEquals(
            listOf(
                Mount(MountKind.PROC, "proc", "/proc"),
                Mount(MountKind.SYS, "/sys", "/sys"),
                Mount(MountKind.DEV, "/dev", "/dev"),
                Mount(MountKind.DEVPTS, "/dev/pts", "/dev/pts")
            ),
            plan.mounts.take(4)
        )
        val binds = plan.mounts.drop(4)
        assertTrue(binds.all { it.kind == MountKind.BIND })
        assertEquals(
            listOf(
                "/data", "/tmp", "/run", "/dev/random", "/dev/shm", "/mnt/USB", "/mnt/sdcard",
                "/home/tiny/公共"
            ).sorted(),
            binds.map { it.target }.sorted()
        )
        // 上層目錄先掛
        val depths = binds.map { it.target.count { ch -> ch == '/' } }
        assertEquals(depths.sorted(), depths)
        assertEquals("/dev/urandom", binds.single { it.target == "/dev/random" }.source)
        assertEquals("$cache/tmp", binds.single { it.target == "/dev/shm" }.source)

        // 假 /proc 檔和 /proc/self/fd 都不掛
        assertFalse(plan.mounts.any { it.target.startsWith("/proc/") })
        assertFalse(plan.mounts.any { it.source.startsWith("/proc/self") })
        // 來源在 rootfs 的 /sys 底下，chroot 掛上真的 /sys 之後就看不到了
        assertTrue("--bind=$c/sys/.empty:/sys/fs/selinux" in plan.dropped)
        assertTrue(plan.dropped.any { it.startsWith("--kernel-release=Linux localhost") })
        assertTrue("--tiny-storage" in plan.dropped)
        assertTrue("--assured-path=/a b" in plan.dropped)
        assertTrue("--link2symlink" in plan.dropped)
    }

    @Test
    fun resolvesBindTargetsThroughTheResolver() {
        val plan = ProotCommandTranslator.translate(
            "proot -r /r --bind=/x:/etc/resolv.conf --bind=/dev/null:/dev/tty0 sh",
            emptyMap()
        ) { root, target ->
            assertEquals("/r", root)
            if (target == "/etc/resolv.conf") "/run/resolv.conf" else target
        }
        assertEquals(listOf("/run/resolv.conf", "/dev/tty0"), plan.mounts.map { it.target })
    }

    @Test
    fun ordersExtraMountsWithThePlan() {
        val ordered = ProotCommandTranslator.ordered(
            listOf(
                Mount(MountKind.BIND, "/a", "/x/y/z"),
                Mount(MountKind.DEVPTS, "/dev/pts", "/dev/pts"),
                Mount(MountKind.BIND_RO, "/b", "/etc/passwd"),
                Mount(MountKind.PROC, "proc", "/proc"),
                Mount(MountKind.BIND, "/c", "/tmp")
            )
        )
        assertEquals(listOf("/proc", "/dev/pts", "/tmp", "/etc/passwd", "/x/y/z"), ordered.map { it.target })
    }

    @Test
    fun laterBindToTheSameTargetWins() {
        val plan = ProotCommandTranslator.translate("proot -r /r -b /a:/m -b /b:/m sh", emptyMap())
        assertEquals(listOf(Mount(MountKind.BIND, "/b", "/m")), plan.mounts)
    }

    @Test
    fun acceptsShortOptionsAndDefaultsTheGuestCommand() {
        val plan = ProotCommandTranslator.translate("/x/proot-latest -0 -r /r -w /root -b /sdcard", emptyMap())
        assertEquals("/r", plan.rootfs)
        assertEquals("/root", plan.cwd)
        assertEquals(0 to 0, plan.changeId)
        assertEquals(listOf(Mount(MountKind.BIND, "/sdcard", "/sdcard")), plan.mounts)
        assertEquals(listOf("/bin/sh", "-l"), plan.guestCommand)
    }

    @Test(expected = TranslateException::class)
    fun refusesCommandsThatAreNotProot() {
        ProotCommandTranslator.translate("bash -l", emptyMap())
    }

    @Test(expected = TranslateException::class)
    fun refusesShellSyntax() {
        ProotCommandTranslator.translate("proot -r /r sh; rm -rf /", emptyMap())
    }

    @Test(expected = TranslateException::class)
    fun refusesUnknownVariables() {
        ProotCommandTranslator.translate("proot -r \$SOMEWHERE sh", emptyMap())
    }

    @Test(expected = TranslateException::class)
    fun refusesQemu() {
        ProotCommandTranslator.translate("proot -q qemu-x86_64 -r /r sh", emptyMap())
    }

    @Test(expected = TranslateException::class)
    fun refusesUnknownShortOptions() {
        ProotCommandTranslator.translate("proot -Z 3 -r /r sh", emptyMap())
    }

    @Test
    fun tokenizesQuotesAndEscapes() {
        val tokens = ProotCommandTranslator.tokenize(
            "a 'b c' \"d \$X\" e\\ f \${X}g # comment",
            mapOf("X" to "x y")
        )
        assertEquals(listOf("a", "b c", "d x y", "e f", "x yg"), tokens)
    }

    @Test
    fun resolvesSymlinksInsideTheRootfs() {
        val root = Files.createTempDirectory("rootfs").toFile()
        try {
            File(root, "etc").mkdirs()
            File(root, "run/systemd").mkdirs()
            Files.createSymbolicLink(File(root, "etc/resolv.conf").toPath(), File("/run/systemd/stub").toPath())
            Files.createSymbolicLink(File(root, "home").toPath(), File("usr/home").toPath())
            // 連結指向不存在的名稱，就算清理出錯也不會碰到真的系統目錄
            Files.createSymbolicLink(File(root, "escape").toPath(), File("../../../../tc4-no-such-dir").toPath())

            assertEquals("/run/systemd/stub", ProotCommandTranslator.resolveInRoot(root, "/etc/resolv.conf"))
            assertEquals("/usr/home/tiny", ProotCommandTranslator.resolveInRoot(root, "/home/tiny"))
            assertEquals("/tc4-no-such-dir/x", ProotCommandTranslator.resolveInRoot(root, "/escape/x"))
            assertEquals("/a/b", ProotCommandTranslator.resolveInRoot(root, "/a/./b/"))
        } finally {
            deleteWithoutFollowingLinks(root)
        }
    }

    /**
     * 不要用 File.deleteRecursively()：它會跟著指向目錄的符號連結，把連結目標的內容一起刪掉。
     * Files.walk 預設不跟著符號連結，只刪連結本身。
     */
    private fun deleteWithoutFollowingLinks(dir: File) {
        Files.walk(dir.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun mapsTheGuestUserToTheAppUid() {
        val passwd = "root:x:0:0:root:/root:/bin/bash\ntiny:x:1000:1000:,,,:/home/tiny:/bin/bash\n"
        val (mapped, user) = ProotCommandTranslator.mapPasswd(passwd, 1000, 10226, 10226)
        assertEquals("tiny", user.name)
        assertEquals("/home/tiny", user.home)
        assertEquals(
            "root:x:0:0:root:/root:/bin/bash\ntiny:x:10226:10226:,,,:/home/tiny:/bin/bash\n",
            mapped
        )

        val group = "root:x:0:\ninet:x:3003:\ntiny:x:1000:\n"
        assertEquals(
            "root:x:0:\ninet:x:3003:tiny\ntiny:x:10226:\naid_everybody:x:9997:tiny\n",
            ProotCommandTranslator.mapGroup(group, 1000, "tiny", 10226, listOf(3003, 9997, 10226))
        )
    }

    @Test
    fun addsAUserWhenTheGuestIsRoot() {
        val (mapped, user) = ProotCommandTranslator.mapPasswd("root:x:0:0:root:/root:/bin/bash\n", 0, 10226, 10226)
        assertEquals("tc4", user.name)
        assertEquals("root:x:0:0:root:/root:/bin/bash\ntc4:x:10226:10226:Tiny Container:/root:/bin/sh\n", mapped)
    }

    @Test
    fun quotesForShell() {
        assertEquals("'it'\\''s'", ProotCommandTranslator.shellQuote("it's"))
    }

    @Test
    fun dropsProotOnlyEnvironmentForChroot() {
        val plan = ProotCommandTranslator.translate(template, vars)
        val (command, removed) = ProotCommandTranslator.withoutEnv(plan.guestCommand, setOf("MOZ_FAKE_NO_SANDBOX"))
        assertEquals(listOf("MOZ_FAKE_NO_SANDBOX=1"), removed)
        assertEquals(plan.guestCommand - "MOZ_FAKE_NO_SANDBOX=1", command)
        assertTrue("QTWEBENGINE_DISABLE_SANDBOX=1" in command)
        assertEquals(listOf("/bin/bash", "-l"), command.takeLast(2))
    }

    @Test
    fun leavesTheProgramArgumentsAlone() {
        val names = setOf("A")
        // 程式本身的參數長得像 名稱=值 也不動
        assertEquals(
            listOf("env", "-u", "A", "B=2", "prog", "A=1") to listOf("A=1"),
            ProotCommandTranslator.withoutEnv(listOf("env", "-u", "A", "A=1", "B=2", "prog", "A=1"), names)
        )
        assertEquals(
            listOf("/usr/bin/env", "-i", "--", "A=1") to emptyList<String>(),
            ProotCommandTranslator.withoutEnv(listOf("/usr/bin/env", "-i", "--", "A=1"), names)
        )
        // 開頭不是 env 時原樣傳回
        val bash = listOf("/bin/bash", "A=1")
        assertEquals(bash to emptyList<String>(), ProotCommandTranslator.withoutEnv(bash, names))
    }

    @Test
    fun addsToAnEnvPathVariable() {
        fun add(vararg command: String) = ProotCommandTranslator.withEnvPath(
            command.toList(), "XDG_DATA_DIRS", "/usr/local/share:/usr/share", "/run/tc4/share"
        )
        // 沒有設定時用預設值，放在程式前面
        assertEquals(
            listOf("env", "-i", "A=1", "XDG_DATA_DIRS=/usr/local/share:/usr/share:/run/tc4/share", "/bin/bash", "-l"),
            add("env", "-i", "A=1", "/bin/bash", "-l")
        )
        // 已經有設定時接在後面；空值當作沒有設定
        assertEquals(
            listOf("/usr/bin/env", "XDG_DATA_DIRS=/opt/share:/run/tc4/share", "prog"),
            add("/usr/bin/env", "XDG_DATA_DIRS=/opt/share", "prog")
        )
        assertEquals(
            listOf("env", "XDG_DATA_DIRS=/usr/local/share:/usr/share:/run/tc4/share", "prog"),
            add("env", "XDG_DATA_DIRS=", "prog")
        )
        // -u 的參數和程式本身的參數不算
        assertEquals(
            listOf("env", "-u", "XDG_DATA_DIRS=x", "XDG_DATA_DIRS=/usr/local/share:/usr/share:/run/tc4/share", "prog", "XDG_DATA_DIRS=y"),
            add("env", "-u", "XDG_DATA_DIRS=x", "prog", "XDG_DATA_DIRS=y")
        )
        // 有 -- 時放在它後面；沒有程式時放在最後
        assertEquals(
            listOf("env", "-i", "--", "XDG_DATA_DIRS=/usr/local/share:/usr/share:/run/tc4/share", "prog"),
            add("env", "-i", "--", "prog")
        )
        assertEquals(listOf("env", "XDG_DATA_DIRS=/usr/local/share:/usr/share:/run/tc4/share"), add("env"))
        // 開頭不是 env 時不動
        assertEquals(listOf("/bin/bash", "-l"), add("/bin/bash", "-l"))
    }

    @Test
    fun addsTheMenuDirectoryToTheTemplate() {
        val plan = ProotCommandTranslator.translate(template, vars)
        val command = ProotCommandTranslator.withEnvPath(
            plan.guestCommand, "XDG_DATA_DIRS", "/usr/local/share:/usr/share", "/run/tc4/share"
        )
        assertEquals(plan.guestCommand.size + 1, command.size)
        assertTrue("XDG_DATA_DIRS=/usr/local/share:/usr/share:/run/tc4/share" in command)
        assertEquals(listOf("/bin/bash", "-l"), command.takeLast(2))
    }
}
