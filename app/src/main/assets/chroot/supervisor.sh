# shellcheck shell=sh
# shellcheck disable=SC3043  # local：Android 的 mksh、dash、busybox ash 都支援
# shellcheck disable=SC2153  # APP_UID 等變數來自 config.sh
#
# supervisor.sh -- This file is part of tiny_container.
#
# Copyright (C) 2026 Tiny Container contributors
#
# Tiny Container is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published
# by the Free Software Foundation, either version 3 of the License,
# or any later version.
#
# Tiny Container is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty
# of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
# See the GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program.  If not, see http://www.gnu.org/licenses/.
#
# chroot 後端在 root 端執行的腳本。ChrootBackend 每次啟動前把它複製到狀態目錄
# （filesDir/chroot/<容器代號>/），再由開機腳本用 su 執行：
#
#   sh supervisor.sh <狀態目錄> start <終端機 shell 的 pid>
#   sh supervisor.sh <狀態目錄> fix-owner
#   sh supervisor.sh <狀態目錄> stop [<supervisor pid> <啟動時間>]
#
# 開啟「桌面 root 權限」時，inner 階段另外啟動 root 代理（agent 階段），處理桌面送來的要求：
#   agent/request    FIFO，只有 App 的 uid 寫得進去；容器裡是 /run/tc4/request
#                    一行一個要求：「terminal <編號> DISPLAY=… LANG=… XMODIFIERS=…」、「sshd <編號>」
#                    或「giveback <編號>」（sudo 結束後把 root 建立的檔案改回 App）
#   agent/reply.<編號>  回覆：ok 或 error: …
#   agent/tc4-root   容器裡的 sudo、/run/tc4/root-terminal、/run/tc4/root-shell（App 放的）
#   agent/tc4_root   root sshd 的用戶端金鑰（只給桌面的 sudo、root-shell 用）
# 容器裡有 openssh-server 時，代理一啟動就在 127.0.0.1 開 root 的 sshd，沒有 ~/.ssh/id_ed25519 時替桌面產生一把，
# 並把主機金鑰寫進 /etc/ssh/ssh_known_hosts2，桌面可以直接 ssh -p <port> root@localhost
#
# 狀態目錄裡由 App 準備的檔案：
#   config.sh  ROOT、MODE、APP_UID 等設定
#   mounts     每行「種類<TAB>來源<TAB>guest 路徑」，依序掛載
#   guest.sh   用 set -- 設定要在 chroot 裡執行的指令
# 這個腳本寫出的檔案：
#   state      App 讀它判斷進度，一行：
#                starting <pid> <啟動時間>
#                mounting <pid> <啟動時間> <namespace>
#                ready    <pid> <啟動時間> <namespace> <guest pid> <guest 啟動時間>
#                stopped  <pid> <啟動時間>
#              啟動時間是 /proc/<pid>/stat 的第 22 欄。pid 和 namespace 的 inode 都會被重複使用，
#              所以一律用「pid + 啟動時間」認程序。每個 supervisor 只改自己的 state（見 set_state）。
#   reason     失敗原因代號（root、namespace、mount、identity、cancelled）
#   started    chroot 已經開始執行，開機腳本看不到它就改用 proot
#   owner-fix  維護模式開始或 root 代理以 root 執行東西時建立，fix-owner 完成後刪除
#   log        詳細記錄，另外也寫進 logcat（tag ChrootBackend）；App 每次啟動前輪替成 log.1～log.3
#
# 掛載只做在私有的 mount namespace 裡，所有程序結束後核心會自動收掉；
# 停止時仍然會先結束 namespace 裡的程序，再由內往外卸載。
#
# 這個腳本只靠 /proc 找程序，不依賴 state：start 和 stop 都會清掉這個狀態目錄留下的
# 其他 supervisor，以及 root 目錄是這個 rootfs 的所有程序（見 stop_leftovers）。

DIR=$1
STAGE=$2

if [ -z "$DIR" ] || [ ! -f "$DIR/config.sh" ]; then
    echo "supervisor: missing $DIR/config.sh" >&2
    exit 2
fi
# shellcheck source=/dev/null
. "$DIR/config.sh"

# 桌面 root 權限（agent 階段）、root sshd 的 port、fix-owner 另外要改回 App 的目錄
: "${DESKTOP_ROOT:=0}"
: "${ROOT_SSH_PORT:=2222}"
: "${FIX_EXTRA=}"

# 以下可以在 config.sh 覆寫，方便在一般 Linux 上測試
: "${SYS_SH:=/system/bin/sh}"
: "${RUNCON=/system/bin/runcon}"
: "${CHCON=/system/bin/chcon}"
: "${LOGCMD=/system/bin/log}"

export PATH="/system/bin:/system/xbin:$PATH"
export LD_LIBRARY_PATH="$LIB"
umask 022

TAB=$(printf '\t')
PRIVATE=0
MY_NS=
AGENT_NS=
# 比對其他 supervisor 的命令列時用實際路徑（/data/user/0 其實是 /data/data 的連結）
REAL_DIR=$(readlink -f "$DIR")

# ---------- 共用 ----------

log() {
    printf '%s [%s] %s\n' "$(date '+%H:%M:%S' 2>/dev/null)" "$$" "$*" >>"$DIR/log" 2>/dev/null
    if [ -n "$LOGCMD" ] && [ -x "$LOGCMD" ]; then
        "$LOGCMD" -p i -t ChrootBackend "supervisor: $*" 2>/dev/null
    fi
}

warn() {
    printf '%s [%s] warning: %s\n' "$(date '+%H:%M:%S' 2>/dev/null)" "$$" "$*" >>"$DIR/log" 2>/dev/null
    if [ -n "$LOGCMD" ] && [ -x "$LOGCMD" ]; then
        "$LOGCMD" -p w -t ChrootBackend "supervisor: $*" 2>/dev/null
    fi
}

# 改回 App 的擁有者和 SELinux 標籤，讓 App 讀寫得到
own() {
    chown -h "$APP_UID:$APP_GID" "$@" 2>/dev/null
    if [ -n "$FILE_CTX" ] && [ -n "$CHCON" ] && [ -x "$CHCON" ]; then
        "$CHCON" -h "$FILE_CTX" "$@" 2>/dev/null
    fi
    return 0
}

# 程序的啟動時間（/proc/<pid>/stat 第 22 欄）。第 2 欄的程式名稱可能含空白和括號，所以從最後一個「) 」之後算
start_time() {
    local stat
    stat=$(cat "/proc/$1/stat" 2>/dev/null) || return 1
    stat=${stat##*) }
    # shellcheck disable=SC2086  # 刻意依空白切開
    set -- $stat
    [ "$#" -ge 20 ] || return 1
    printf '%s\n' "${20}"
}

# pid 是否還是同一個程序（啟動時間相同）；pid 不是數字時當作不在
is_alive() {
    case "$1" in
    '' | *[!0-9]*) return 1 ;;
    esac
    [ -n "$2" ] && [ "$(start_time "$1")" = "$2" ]
}

MY_START=$(start_time "$$")

write_state() {
    printf '%s\n' "$*" >"$DIR/state.tmp.$$" && own "$DIR/state.tmp.$$" && mv -f "$DIR/state.tmp.$$" "$DIR/state"
}

# 只改自己的 state：state 不存在、記錄的是自己，或記錄的程序已經不在了才寫入。
# 被取代的舊 supervisor 清理完時不能把新的 state 蓋成 stopped，否則 App 會以為容器已經停了。
set_state() {
    local pid start
    if [ -f "$DIR/state" ] && read -r _ pid start _ <"$DIR/state"; then
        if { [ "$pid" != "$$" ] || [ "$start" != "$MY_START" ]; } && is_alive "$pid" "$start"; then
            log "state belongs to $pid, not writing: $*"
            return 0
        fi
    fi
    write_state "$@"
}

# fail <原因代號> <說明>
fail() {
    local code="$1"
    shift
    echo "[chroot] $*" >&2
    warn "failed ($code): $*"
    printf '%s\n' "$code" >"$DIR/reason" && own "$DIR/reason"
    exit 1
}

# 讀出 /proc/self/mounts 的掛載點（解開 \040 這類跳脫字元），每行一個
mount_points() {
    local mp rest
    while read -r _ mp rest; do
        printf '%b\n' "$mp"
    done </proc/self/mounts
}

# 判斷路徑是否在 rootfs 裡（含 rootfs 本身）
inside_root() {
    case "$1/" in
    "$ROOT"/*) return 0 ;;
    esac
    return 1
}

# rootfs 底下是否還有任何掛載
mounted_inside_root() {
    local mp
    while IFS= read -r mp; do
        inside_root "$mp" && return 0
    done <<EOF
$(mount_points)
EOF
    return 1
}

check_root_dir() {
    [ -n "$ROOT" ] && [ "$ROOT" != / ] && [ -d "$ROOT" ] && [ -d "$ROOT/etc" ]
}

# ---------- 找程序 ----------
# Android 上一次有上千個程序，每個程序各跑一次 readlink 或 cat 要好幾秒，
# 所以一次用 ls -l 或 stat 讀完所有程序，再在 shell 裡過濾。

# 列出 mount namespace 是 $1 的程序（自己除外），每行一個 pid。
# 結果可能含有已經結束的暫時程序（例如 ls 自己），使用前要再確認。
pids_in_ns() {
    local line pid
    # shellcheck disable=SC2012  # 只解析 /proc 底下固定格式的名稱
    ls -l /proc/[0-9]*/ns/mnt 2>/dev/null | while IFS= read -r line; do
        case "$line" in
        *" -> $1") ;;
        *) continue ;;
        esac
        pid=${line%/ns/mnt -> *}
        pid=${pid##*/proc/}
        [ "$pid" = "$$" ] || printf '%s\n' "$pid"
    done
}

# 列出 root 目錄是這個 rootfs 的程序（也就是 chroot 裡的程序），每行一個 pid。
# 用 stat -L 比對 device 和 inode，不比對路徑字串。
pids_in_root() {
    local want name dev ino
    want=$(stat -L -c '%d %i' "$ROOT" 2>/dev/null) || return 0
    [ -n "$want" ] || return 0
    stat -L -c '%n %d %i' /proc/[0-9]*/root 2>/dev/null | while read -r name dev ino; do
        [ "$dev $ino" = "$want" ] || continue
        name=${name%/root}
        printf '%s\n' "${name#/proc/}"
    done
}

# pid 是這個狀態目錄的 supervisor 時，印出它的階段（start、level、inner 或 agent）
supervisor_stage() {
    local a1 a2 a3 a4
    {
        IFS= read -r a1
        IFS= read -r a2
        IFS= read -r a3
        IFS= read -r a4
    } <<EOF
$(tr '\0' '\n' <"/proc/$1/cmdline" 2>/dev/null)
EOF
    [ -n "$a1" ] || return 1
    case "$a2" in
    */supervisor.sh) ;;
    *) return 1 ;;
    esac
    [ "$(readlink -f "$a3" 2>/dev/null)" = "$REAL_DIR" ] || return 1
    case "$a4" in
    start | level | inner | agent | give-back) printf '%s\n' "$a4" ;;
    *) return 1 ;;
    esac
}

# 列出這個狀態目錄的其他 supervisor（含 root 代理），每行「pid 階段」。
# 先挑出執行 $SYS_SH 的程序（通常只有幾個），再逐一核對命令列。
other_supervisors() {
    local sh line pid stage
    sh=$(readlink -f "$SYS_SH")
    # shellcheck disable=SC2012  # 只解析 /proc 底下固定格式的名稱
    ls -l /proc/[0-9]*/exe 2>/dev/null | while IFS= read -r line; do
        case "$line" in
        *" -> $sh") ;;
        *) continue ;;
        esac
        pid=${line%/exe -> *}
        pid=${pid##*/proc/}
        [ "$pid" = "$$" ] && continue
        stage=$(supervisor_stage "$pid") && printf '%s %s\n' "$pid" "$stage"
    done
}

# ---------- 停止其他 supervisor 和殘留的程序 ----------

# stop_supervisor <pid> <啟動時間> <最多等幾個 0.1 秒>
# 送 TERM，它的 cleanup 會結束自己 namespace 裡的程序並卸載；等太久就 KILL，
# 它的掛載在私有 namespace 裡，namespace 裡的程序都結束後核心會收掉。
stop_supervisor() {
    local pid="$1" start="$2" limit="$3" i=0
    log "stopping the previous supervisor $pid"
    kill -TERM "$pid" 2>/dev/null
    while [ "$i" -lt "$limit" ] && is_alive "$pid" "$start"; do
        sleep 0.1
        i=$((i + 1))
    done
    if is_alive "$pid" "$start"; then
        warn "supervisor $pid did not stop in $((limit / 10)) seconds, killing it"
        kill -KILL "$pid" 2>/dev/null
    else
        log "supervisor $pid stopped"
    fi
}

# 清掉這個狀態目錄留下的其他 supervisor，以及 root 目錄是這個 rootfs 的所有程序。
# 呼叫時新的 guest 還沒啟動（start）或已經不要了（stop），所以找到的都是殘留。
# 維護模式的 guest 是 root，所以不限定 uid。
stop_leftovers() {
    local limit="$1" pid stage start pids sig i
    while read -r pid stage; do
        [ -n "$pid" ] || continue
        start=$(start_time "$pid") || continue
        log "found another supervisor $pid ($stage)"
        stop_supervisor "$pid" "$start" "$limit"
    done <<EOF
$(other_supervisors)
EOF
    for sig in TERM KILL; do
        # 每一輪重新找，不對可能已經被重複使用的 pid 送訊號
        pids=$(pids_in_root)
        [ -n "$pids" ] || return 0
        # shellcheck disable=SC2086  # 刻意依空白切開
        log "sending SIG$sig to leftover processes in the rootfs:" $pids
        for pid in $pids; do
            kill "-$sig" "$pid" 2>/dev/null
        done
        [ "$sig" = KILL ] && return 0
        i=0
        while [ "$i" -lt 30 ] && [ -n "$(pids_in_root)" ]; do
            sleep 0.1
            i=$((i + 1))
        done
    done
}

# state 記錄的 supervisor 已經不在時標成 stopped（保留原本的 pid 和啟動時間）
mark_stopped() {
    local word pid start
    [ -f "$DIR/state" ] || return 0
    read -r word pid start _ <"$DIR/state" || return 0
    case "$word" in
    starting | mounting | ready) ;;
    *) return 0 ;;
    esac
    is_alive "$pid" "$start" && return 0
    case "$pid$start" in
    *[!0-9]*) write_state stopped ;;
    *) write_state "stopped $pid $start" ;;
    esac
}

# ---------- 掛載 ----------

# 在 rootfs 裡逐層建立目錄，新建的每一層都改回 App 的擁有者
make_dirs() {
    local path="$1" part current oldifs
    inside_root "$path" || return 1
    current=$ROOT
    oldifs=$IFS
    IFS=/
    set -f
    for part in ${path#"$ROOT"}; do
        [ -n "$part" ] || continue
        current="$current/$part"
        if [ ! -e "$current" ] && [ ! -L "$current" ]; then
            mkdir "$current" || {
                IFS=$oldifs
                set +f
                return 1
            }
            own "$current"
        fi
    done
    IFS=$oldifs
    set +f
    [ -d "$current" ]
}

# 確保掛載點存在：來源是目錄就建目錄，否則建空檔案
# /proc、/sys 底下不建；/dev 底下只有私有的 overlay /dev 才建，避免寫進 Android 真正的 /dev
ensure_target() {
    local host="$1" src="$2" dst="$3"
    if [ -L "$host" ] && [ ! -e "$host" ]; then
        warn "$dst is a dangling symbolic link"
        return 1
    fi
    [ -e "$host" ] && return 0
    case "$dst" in
    /proc | /proc/* | /sys | /sys/*) return 1 ;;
    /dev/*) [ "$DEV_MODE" = overlay ] || return 1 ;;
    esac
    if [ -d "$src" ]; then
        make_dirs "$host"
    else
        make_dirs "${host%/*}" && : >"$host" && own "$host"
    fi
}

# 掛載點解析後必須還在 rootfs 裡，不能跟著符號連結跑到外面
check_inside() {
    local real
    real=$(readlink -f "$1" 2>/dev/null) || return 1
    inside_root "$real"
}

# Android 的 /dev 沒有、容器需要的東西，在掛上 overlay 之前先放進上層（tmpfs）。
# 不能等掛好才從 overlay 建：Android 上在掛好的 overlay 裡建目錄會失敗
# （2026-12-14 實機：skip /dev/shm: cannot create the mount point）
dev_upper() {
    local upper="$1" name to
    for name in fd:/proc/self/fd stdin:/proc/self/fd/0 stdout:/proc/self/fd/1 stderr:/proc/self/fd/2; do
        to=${name#*:}
        name=${name%%:*}
        [ -e "/dev/$name" ] || [ -L "/dev/$name" ] || ln -s "$to" "$upper/$name"
    done
    [ -e /dev/shm ] || mkdir -m 1777 "$upper/shm"
    return 0
}

mount_dev() {
    local host="$1" up="$DIR/devfs" name
    [ -d "$host" ] || make_dirs "$host" || fail mount "cannot create /dev"
    mkdir -p "$up"
    if "$BB" mount -t tmpfs -o mode=755 tc4dev "$up" 2>/dev/null &&
        mkdir -p "$up/upper" "$up/work" && dev_upper "$up/upper" &&
        "$BB" mount -t overlay tc4dev -o "lowerdir=/dev,upperdir=$up/upper,workdir=$up/work" "$host" 2>/dev/null; then
        DEV_MODE=overlay
        # 寫入只會進到 tmpfs 的上層，不會動到 Android 的 /dev
        for name in shm fd stdin stdout stderr; do
            [ -e "$host/$name" ] || [ -L "$host/$name" ] || warn "/dev/$name is missing in the private /dev"
        done
        log "/dev: overlay"
    else
        warn "overlay /dev failed, binding /dev directly"
        if mount_points | grep -qxF "$up"; then
            "$BB" umount "$up"
        fi
        "$BB" mount --bind /dev "$host" || fail mount "cannot mount /dev"
        DEV_MODE=bind
        log "/dev: bind"
    fi
}

mount_bind() {
    local kind="$1" src="$2" dst="$3" host real opt
    host=$ROOT$dst
    if [ ! -e "$src" ]; then
        log "skip $dst: $src does not exist"
        return 0
    fi
    if ! ensure_target "$host" "$src" "$dst"; then
        log "skip $dst: cannot create the mount point"
        return 0
    fi
    check_inside "$host" || fail mount "$dst leaves the rootfs"
    # 來源包含 rootfs（例如 /data）時不能遞迴，否則會把 rootfs 自己的掛載複製一份進去
    real=$(readlink -f "$src")
    opt=--rbind
    if [ "$real" = / ] || inside_root_of "$real"; then
        opt=--bind
    fi
    "$BB" mount "$opt" "$src" "$host" || fail mount "cannot bind $src to $dst"
    if [ "$kind" = bind_ro ]; then
        "$BB" mount -o remount,bind,ro "$host" || warn "cannot make $dst read-only"
        opt="$opt, read-only"
    fi
    log "bind $src -> $dst ($opt)"
}

# rootfs 是否在這個目錄底下
inside_root_of() {
    case "$ROOT/" in
    "$1"/*) return 0 ;;
    esac
    return 1
}

do_mounts() {
    local kind src dst host
    DEV_MODE=
    while IFS=$TAB read -r kind src dst <&4; do
        [ -n "$kind" ] || continue
        host=$ROOT$dst
        case "$kind" in
        proc)
            [ -d "$host" ] || make_dirs "$host" || fail mount "cannot create /proc"
            "$BB" mount --bind /proc "$host" || fail mount "cannot mount /proc"
            log "/proc: bind"
            ;;
        sys)
            [ -d "$host" ] || make_dirs "$host" || fail mount "cannot create /sys"
            "$BB" mount --bind /sys "$host" || fail mount "cannot mount /sys"
            "$BB" mount -o remount,bind,ro "$host" || warn "cannot make /sys read-only"
            log "/sys: read-only bind"
            ;;
        dev)
            mount_dev "$host"
            ;;
        devpts)
            if [ -d /dev/pts ] && [ -d "$host" ]; then
                "$BB" mount --bind /dev/pts "$host" || fail mount "cannot mount /dev/pts"
                log "/dev/pts: bind"
            fi
            ;;
        bind | bind_ro)
            mount_bind "$kind" "$src" "$dst"
            ;;
        *)
            warn "unknown mount kind $kind"
            ;;
        esac
    done 4<"$DIR/mounts"
}

# ---------- 停止 ----------

# 自己和 root 代理的私有 namespace 裡的程序
ns_pids() {
    pids_in_ns "$MY_NS"
    [ -z "$AGENT_NS" ] || pids_in_ns "$AGENT_NS"
}

# 結束和自己在同一個私有 namespace 裡的所有程序（包含 root 代理和它開的程序）
kill_namespace() {
    local sig pid found i
    [ "$PRIVATE" = 1 ] && [ -n "$MY_NS" ] || return 0
    for sig in TERM KILL; do
        found=
        for pid in $(ns_pids); do
            kill "-$sig" "$pid" 2>/dev/null && found=1
        done
        [ -n "$found" ] || return 0
        log "sent SIG$sig to the remaining processes"
        [ "$sig" = KILL ] && return 0
        i=0
        while [ "$i" -lt 30 ] && others_alive; do
            sleep 0.1
            i=$((i + 1))
        done
    done
}

others_alive() {
    local pid
    for pid in $(ns_pids); do
        [ -d "/proc/$pid" ] && return 0
    done
    return 1
}

# 由內往外卸載 rootfs 和狀態目錄裡的掛載
unmount_all() {
    local pass mp list
    [ "$PRIVATE" = 1 ] || return 0
    for pass in 1 2 3; do
        list=
        while IFS= read -r mp; do
            if inside_root "$mp" || [ "$mp" = "$DIR/devfs" ]; then
                list="$mp
$list"
            fi
        done <<EOF
$(mount_points)
EOF
        [ -n "$list" ] || return 0
        while IFS= read -r mp; do
            [ -n "$mp" ] || continue
            "$BB" umount "$mp" 2>/dev/null || [ "$pass" -lt 3 ] || "$BB" umount -l "$mp" 2>/dev/null || warn "cannot unmount $mp"
        done <<EOF
$list
EOF
    done
}

cleanup() {
    trap '' HUP INT TERM QUIT
    trap - EXIT
    kill_namespace
    consume_logins
    unmount_all
    set_state "stopped $$ $MY_START"
    log "stopped"
}

# ---------- 在 chroot 裡執行 ----------

launch_guest() {
    local groups home user
    if [ "$MODE" = maintenance ]; then
        home=/root
        user=root
        # 先留下記號：維護模式中途被打斷時，App 下次啟動會補做 fix-owner
        : >"$DIR/owner-fix" && own "$DIR/owner-fix"
        echo "[chroot] root maintenance mode. Files will be given back to the app when you exit." >&2
        echo "[chroot] root 維護模式，輸入 exit 結束後會把檔案擁有者改回 App。" >&2
        # shellcheck disable=SC2016
        set -- /bin/sh -c 'cd /root 2>/dev/null || cd /; if [ -x /bin/bash ]; then exec /bin/bash -l; fi; exec /bin/sh -l'
    else
        home=$GUEST_HOME
        user=$GUEST_USER
        # shellcheck source=/dev/null
        . "$DIR/guest.sh"
        # shellcheck disable=SC2016
        set -- /bin/sh -c 'cd "$1" 2>/dev/null || cd /; shift; exec "$@"' tc4 "${GUEST_CWD:-/}" "$@"
        # 以 App 的 uid、gid 和群組執行；沒有 setpriv 時改用 coreutils 的 chroot --userspec
        if [ -x "$ROOT/usr/bin/setpriv" ]; then
            if [ -n "$APP_GROUPS" ]; then groups="--groups=$APP_GROUPS"; else groups=--clear-groups; fi
            set -- /usr/bin/setpriv "--reuid=$APP_UID" "--regid=$APP_GID" "$groups" \
                --inh-caps=-all --bounding-set=-all "$@"
            log "identity: setpriv $APP_UID:$APP_GID"
        elif [ -x "$ROOT/usr/sbin/chroot" ]; then
            if [ -n "$APP_GROUPS" ]; then
                set -- /usr/sbin/chroot "--userspec=$APP_UID:$APP_GID" "--groups=$APP_GROUPS" / "$@"
            else
                set -- /usr/sbin/chroot "--userspec=$APP_UID:$APP_GID" / "$@"
            fi
            log "identity: chroot --userspec $APP_UID:$APP_GID"
        else
            fail identity "neither /usr/bin/setpriv nor /usr/sbin/chroot exists in the rootfs"
        fi
    fi
    # 先用 rootfs 裡的 env -i 清掉 Android 的環境變數（包含給 busybox 用的 LD_LIBRARY_PATH）
    set -- /usr/bin/env -i \
        PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        "HOME=$home" "USER=$user" "LOGNAME=$user" SHELL=/bin/sh \
        TERM=xterm-256color LANG=C.UTF-8 TMPDIR=/tmp "$@"

    [ -e "$DIR/cancel" ] && fail cancelled "start was cancelled"
    # 背景程序的 stdin 預設是 /dev/null，所以先把終端機留在 fd 3
    "$BB" chroot "$ROOT" "$@" 0<&3 3<&- &
    GUEST_PID=$!
    exec 3<&-
    set_state "ready $$ $MY_START $MY_NS $GUEST_PID $(start_time "$GUEST_PID")"
    : >"$DIR/started" && own "$DIR/started"
    log "started $GUEST_PID in $MY_NS ($MODE)"
}

# ---------- 桌面 root 權限 ----------

# 桌面 root 權限：另外開一個 root 代理（agent 階段），記下它的 namespace，停止時一起結束
start_agent() {
    local i=0
    [ "$MODE" = normal ] && [ "$DESKTOP_ROOT" = 1 ] || return 0
    if [ ! -p "$DIR/agent/request" ]; then
        warn "agent: $DIR/agent/request is missing"
        return 0
    fi
    "$BB" unshare -m -- "$SYS_SH" "$DIR/supervisor.sh" "$DIR" agent "$$" </dev/null >/dev/null 2>&1 &
    AGENT_PID=$!
    while [ "$i" -lt 50 ]; do
        AGENT_NS=$(readlink "/proc/$AGENT_PID/ns/mnt" 2>/dev/null)
        [ -n "$AGENT_NS" ] && [ "$AGENT_NS" != "$MY_NS" ] && break
        AGENT_NS=
        sleep 0.1
        i=$((i + 1))
    done
    if [ -n "$AGENT_NS" ]; then
        log "agent $AGENT_PID in $AGENT_NS"
    else
        warn "agent: cannot find the namespace of $AGENT_PID"
    fi
}

# 卸掉 App 產生的 passwd、group（只在 root 代理的 namespace 裡），root 看到 rootfs 原本的帳號。
# sudo 的替身留著：root 執行它時直接執行指令
unbind_mapped() {
    local kind src dst real
    while IFS=$TAB read -r kind src dst <&4; do
        [ "$kind" = bind_ro ] || continue
        real=$(readlink -f "$src" 2>/dev/null)
        case "$real" in
        "$REAL_DIR/passwd" | "$REAL_DIR/group") ;;
        *) continue ;;
        esac
        if "$BB" umount "$ROOT$dst" 2>/dev/null; then
            log "agent: unmounted $dst"
        else
            warn "agent: cannot unmount $dst"
        fi
    done 4<"$DIR/mounts"
}

# 把 root 建立的檔案改回 App（give-back 階段，在新的私有 namespace 裡執行）
give_back() {
    if "$BB" unshare -m -- "$SYS_SH" "$DIR/supervisor.sh" "$DIR" give-back </dev/null >/dev/null 2>&1; then
        MSG=ok
    else
        MSG="error: cannot give files back to the app, see $DIR/log"
    fi
}

# give-back 階段用：把 $1 不遞迴地綁定到 $view（看不到底下的其他掛載），改回不屬於 App 的檔案。
# $2 是要留給 root 的相對路徑（sshd 的 privsep 目錄必須屬於 root）
give_back_tree() {
    local src="$1" keep="$2" n
    if ! "$BB" mount --bind "$src" "$view" 2>/dev/null; then
        warn "give-back: cannot bind $src"
        return 1
    fi
    n=$(find "$view" -xdev -path "$view/$keep" -prune -o \
        \( ! -user "$APP_UID" -o ! -group "$APP_GID" \) -print -exec chown -h "$APP_UID:$APP_GID" {} + 2>/dev/null | wc -l)
    count=$((count + n))
    "$BB" umount "$view" 2>/dev/null || "$BB" umount -l "$view" 2>/dev/null || warn "give-back: cannot unmount $view"
}

mark_owner_fix() {
    [ -e "$DIR/owner-fix" ] && return 0
    : >"$DIR/owner-fix" && own "$DIR/owner-fix"
    log "agent: root is in use, file owners will be given back to the app when the container stops"
}

reply() {
    printf '%s\n' "$2" >"$AGENT/reply.$1.tmp" && own "$AGENT/reply.$1.tmp" &&
        mv -f "$AGENT/reply.$1.tmp" "$AGENT/reply.$1"
}

# 在 chroot 裡以 root 執行的終端機：xfce4-terminal、x-terminal-emulator 或 xterm，
# 有 dbus-run-session 時給它一條自己的 session bus（root 連不上 tiny 的）
# shellcheck disable=SC2016
ROOT_TERMINAL='cd /root 2>/dev/null || cd /
for t in xfce4-terminal x-terminal-emulator xterm; do
    command -v "$t" >/dev/null 2>&1 && break
    t=
done
if [ -z "$t" ]; then
    echo "no terminal emulator (xfce4-terminal, x-terminal-emulator or xterm) in the container" >&2
    exit 127
fi
if command -v dbus-run-session >/dev/null 2>&1; then
    exec dbus-run-session -- "$t"
fi
if [ "$t" = xfce4-terminal ]; then
    exec "$t" --disable-server
fi
exec "$t"'

# 以 root 在 chroot 裡開一個終端機視窗，顯示在桌面上。DISPLAY、LANG、XMODIFIERS 由桌面帶過來，檢查格式才用
open_terminal() {
    local kv value display='' lang=C.UTF-8 xmod='' t found='' start
    for kv; do
        value=${kv#*=}
        case "$kv" in
        DISPLAY=*)
            case "$value" in
            :[0-9]*) case "$value" in *[!0-9:.]*) ;; *) display=$value ;; esac ;;
            esac
            ;;
        LANG=*)
            case "$value" in '' | *[!A-Za-z0-9_.@-]*) ;; *) lang=$value ;; esac
            ;;
        XMODIFIERS=*)
            case "${value#@im=}" in '' | *[!A-Za-z0-9_-]*) ;; *) [ "${value%%=*}" = @im ] && xmod=$value ;; esac
            ;;
        esac
    done
    if [ -z "$display" ]; then
        MSG="error: DISPLAY is not set"
        return 0
    fi
    for t in xfce4-terminal x-terminal-emulator xterm; do
        if [ -e "$ROOT/usr/bin/$t" ] || [ -L "$ROOT/usr/bin/$t" ]; then
            found=1
        fi
    done
    if [ -z "$found" ]; then
        MSG="error: no terminal emulator (xfce4-terminal, x-terminal-emulator or xterm) in the container"
        return 0
    fi
    mark_owner_fix
    set -- "DISPLAY=$display" "LANG=$lang"
    # 中文輸入法經由 XIM 連到 tiny 的 fcitx5（D-Bus 是 tiny 的，root 連不上）
    [ -z "$xmod" ] || set -- "$@" "XMODIFIERS=$xmod" GTK_IM_MODULE=xim QT_IM_MODULE=xim
    [ ! -f "$ROOT$GUEST_HOME/.Xauthority" ] || set -- "$@" "XAUTHORITY=$GUEST_HOME/.Xauthority"
    "$BB" chroot "$ROOT" /usr/bin/env -i \
        PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        HOME=/root USER=root LOGNAME=root SHELL=/bin/bash TERM=xterm-256color NO_AT_BRIDGE=1 "$@" \
        /bin/sh -c "$ROOT_TERMINAL" </dev/null >>"$DIR/agent.log" 2>&1 &
    t=$!
    own "$DIR/agent.log"
    log "agent: root terminal $t on $display"
    # 連不上 X 之類的錯誤通常一秒內就結束，這時回報 log 的最後一行
    sleep 1
    if [ -d "/proc/$t" ]; then
        MSG=ok
        # 關掉 root 終端機後，把它建立的檔案改回 App
        start=$(start_time "$t")
        (
            while is_alive "$t" "$start"; do
                sleep 2
            done
            give_back
        ) </dev/null >/dev/null 2>&1 &
    else
        MSG="error: the terminal exited: $(tail -n 1 "$DIR/agent.log" 2>/dev/null)"
        warn "agent: root terminal $t exited"
    fi
}

write_sshd_config() {
    local keys=/run/tc4/authorized_keys name
    # 桌面自己的公鑰每次連線都直接讀，新增金鑰不用重新啟動容器（StrictModes no，屬於 App 的 uid 也可以）。
    # sshd 的設定以空白分隔、% 會被展開，家目錄含這些字元時就不加
    case "$GUEST_HOME" in
    /*[!A-Za-z0-9._/-]* | '' | [!/]*) ;;
    *)
        for name in id_ed25519 id_ecdsa id_rsa id_ed25519_sk id_ecdsa_sk; do
            keys="$keys $GUEST_HOME/.ssh/$name.pub"
        done
        ;;
    esac
    cat >"$AGENT/sshd_config" <<EOF
# 小小容器 chroot 後端的 root sshd，由 supervisor.sh 產生，每次啟動都會覆寫
Port $ROOT_SSH_PORT
ListenAddress 127.0.0.1
PermitRootLogin prohibit-password
AllowUsers root
PubkeyAuthentication yes
AuthorizedKeysFile $keys
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
StrictModes no
PrintMotd no
PrintLastLog no
X11Forwarding no
AcceptEnv LANG LC_*
PidFile /run/tc4/sshd.pid
Subsystem sftp internal-sftp
EOF
    own "$AGENT/sshd_config"
}

ssh_listening() {
    grep -qF " 0100007F:$(printf '%04X' "$ROOT_SSH_PORT") 00000000:0000 0A " /proc/net/tcp 2>/dev/null
}

sshd_alive() {
    local pid start
    [ -f "$DIR/sshd.pid" ] && read -r pid start <"$DIR/sshd.pid" && is_alive "$pid" "$start"
}

# 以 App 的身分在 chroot 裡執行（root 代理的 namespace 看不到對應過的 passwd，所以不能用需要帳號名稱的程式）
as_app() {
    if [ -x "$ROOT/usr/bin/setpriv" ]; then
        set -- /usr/bin/setpriv "--reuid=$APP_UID" "--regid=$APP_GID" --clear-groups "$@"
    elif [ -x "$ROOT/usr/sbin/chroot" ]; then
        set -- /usr/sbin/chroot "--userspec=$APP_UID:$APP_GID" / "$@"
    else
        return 1
    fi
    "$BB" chroot "$ROOT" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin \
        "HOME=$GUEST_HOME" "USER=$GUEST_USER" "LOGNAME=$GUEST_USER" "$@"
}

# 桌面的 ~/.ssh/id_ed25519：沒有才產生。ssh-keygen 要查得到自己的帳號，所以由 root 產生在 /run/tc4，
# 再以 App 的身分複製過去（不會跟著桌面放的符號連結以 root 寫到別處）
ensure_user_key() {
    [ -n "$GUEST_HOME" ] || return 0
    # shellcheck disable=SC2016
    as_app /bin/sh -c '[ ! -e "$HOME/.ssh/id_ed25519" ] && [ ! -L "$HOME/.ssh/id_ed25519" ]' || return 0
    rm -f "$AGENT/user_key" "$AGENT/user_key.pub"
    if ! "$BB" chroot "$ROOT" /usr/bin/ssh-keygen -q -t ed25519 -N '' -C "$GUEST_USER@tiny-container" \
        -f /run/tc4/user_key </dev/null >>"$DIR/sshd.log" 2>&1; then
        warn "agent: cannot create a key for $GUEST_HOME/.ssh"
        return 0
    fi
    own "$AGENT/user_key" "$AGENT/user_key.pub"
    # shellcheck disable=SC2016
    if as_app /bin/sh -c 'set -e
        umask 077
        mkdir -p "$HOME/.ssh"
        cp /run/tc4/user_key "$HOME/.ssh/.id_ed25519.tc4"
        cp /run/tc4/user_key.pub "$HOME/.ssh/.id_ed25519.pub.tc4"
        chmod 644 "$HOME/.ssh/.id_ed25519.pub.tc4"
        mv -f "$HOME/.ssh/.id_ed25519.pub.tc4" "$HOME/.ssh/id_ed25519.pub"
        mv -f "$HOME/.ssh/.id_ed25519.tc4" "$HOME/.ssh/id_ed25519"'; then
        log "agent: created $GUEST_HOME/.ssh/id_ed25519"
    else
        warn "agent: cannot write $GUEST_HOME/.ssh/id_ed25519"
    fi
    rm -f "$AGENT/user_key" "$AGENT/user_key.pub"
}

# 以 root 在 chroot 裡跑一段 sh（參數同 sh -c）。supervisor 的 PATH 是 Android 的 /system/bin，
# chroot 裡沒有，不換掉的話 cat、grep、chown 都找不到（2026-12-14 實機：ssh_known_hosts2 沒寫出來）
root_sh() {
    "$BB" chroot "$ROOT" /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin /bin/sh -c "$@"
}

# 桌面的 ssh 認得這個 sshd：/etc/ssh/ssh_known_hosts2（全系統的清單，不動使用者自己的 known_hosts）
# 裡 [localhost]:port 這幾行換成目前的主機金鑰，其他行留著
write_known_hosts() {
    local hosts="[localhost]:$ROOT_SSH_PORT,[127.0.0.1]:$ROOT_SSH_PORT,[::1]:$ROOT_SSH_PORT"
    while read -r _ type data; do
        printf '%s %s %s\n' "$hosts" "$type" "$data"
    done <"$AGENT/known_hosts" >"$AGENT/known_hosts.desktop"
    own "$AGENT/known_hosts.desktop"
    # shellcheck disable=SC2016
    root_sh 'f=/etc/ssh/ssh_known_hosts2
        { grep -v -e "^\[localhost\]:$1[ ,]" "$f" 2>/dev/null; cat /run/tc4/known_hosts.desktop; } >"$f.tc4" &&
            chown -h "$2" "$f.tc4" && chmod 644 "$f.tc4" && mv -f "$f.tc4" "$f"' tc4 "$ROOT_SSH_PORT" "$APP_UID:$APP_GID" ||
        warn "agent: cannot write /etc/ssh/ssh_known_hosts2"
    rm -f "$AGENT/known_hosts.desktop"
}

# 有人以 root 登入過 sshd（sudo、root-shell 或桌面自己 ssh 進來）時，停止後要把擁有者改回 App。
# 看過的記錄換成 sshd.log.1，下次停止（或關掉桌面 root 權限之後）不會再算一次
consume_logins() {
    [ -f "$DIR/sshd.log" ] || return 0
    if grep -q 'Accepted [a-z-]* for root ' "$DIR/sshd.log" 2>/dev/null; then
        mark_owner_fix
    fi
    mv -f "$DIR/sshd.log" "$DIR/sshd.log.1"
    return 0
}

# 啟動 root 的 sshd（只聽 127.0.0.1、只收金鑰），桌面的 sudo 和 root-shell 經由它以 root 執行。
# 容器啟動時（root 代理一開始）就啟動；金鑰放在 agent/，主機金鑰寫進 agent/known_hosts 讓用戶端核對
ensure_sshd() {
    local pid i key type data root_pw
    case "$ROOT_SSH_PORT" in
    '' | *[!0-9]*)
        MSG="error: bad ROOT_SSH_PORT"
        return 0
        ;;
    esac
    if [ ! -x "$ROOT/usr/sbin/sshd" ] || [ ! -x "$ROOT/usr/bin/ssh-keygen" ]; then
        MSG="error: openssh-server is not installed"
        return 0
    fi
    if sshd_alive && [ -s "$AGENT/known_hosts" ]; then
        MSG=ok
        return 0
    fi
    # UsePAM no 時 sshd 不讓鎖住的帳號（密碼欄以 ! 開頭）登入
    root_pw=$(sed -n 's/^root:\([^:]*\):.*/\1/p' "$ROOT/etc/shadow" 2>/dev/null)
    case "$root_pw" in
    '!'*)
        MSG="error: the root account is locked; run usermod -p '*' root in a root terminal"
        return 0
        ;;
    esac
    rm -f "$AGENT/known_hosts" "$AGENT/ssh-port"
    "$BB" chroot "$ROOT" /usr/bin/ssh-keygen -A </dev/null >>"$DIR/sshd.log" 2>&1
    # 新產生的主機金鑰馬上改回 App（sshd 以 root 讀得到），停止時才不用為了它們做擁有者修復
    # shellcheck disable=SC2016
    root_sh 'chown -h "$1" /etc/ssh/ssh_host_*' tc4 "$APP_UID:$APP_GID" 2>/dev/null
    if [ ! -s "$AGENT/tc4_root" ] || [ ! -s "$AGENT/tc4_root.pub" ]; then
        rm -f "$AGENT/tc4_root" "$AGENT/tc4_root.pub"
        "$BB" chroot "$ROOT" /usr/bin/ssh-keygen -q -t ed25519 -N '' -C tc4-root -f /run/tc4/tc4_root \
            </dev/null >>"$DIR/sshd.log" 2>&1
        own "$AGENT/tc4_root" "$AGENT/tc4_root.pub"
    fi
    cat "$AGENT/tc4_root.pub" >"$AGENT/authorized_keys"
    own "$AGENT/authorized_keys"
    write_sshd_config
    mkdir -p "$ROOT/run/sshd" && chown 0:0 "$ROOT/run/sshd" && chmod 755 "$ROOT/run/sshd"
    "$BB" chroot "$ROOT" /usr/sbin/sshd -D -e -f /run/tc4/sshd_config </dev/null >>"$DIR/sshd.log" 2>&1 &
    pid=$!
    printf '%s %s\n' "$pid" "$(start_time "$pid")" >"$DIR/sshd.pid"
    own "$DIR/sshd.log" "$DIR/sshd.pid"
    # 綁不到 port 之類的錯誤 sshd 會馬上結束；/proc/net/tcp 讀不到時，活著就當作成功
    i=0
    while [ "$i" -lt 30 ] && ! ssh_listening && [ -d "/proc/$pid" ]; do
        sleep 0.1
        i=$((i + 1))
    done
    if ! sshd_alive; then
        MSG="error: sshd exited: $(tail -n 1 "$DIR/sshd.log" 2>/dev/null)"
        warn "agent: sshd exited"
        return 0
    fi
    for key in "$ROOT"/etc/ssh/ssh_host_*_key.pub; do
        [ -f "$key" ] && read -r type data _ <"$key" && printf 'tc4-root %s %s\n' "$type" "$data"
    done >"$AGENT/known_hosts.tmp"
    own "$AGENT/known_hosts.tmp" && mv -f "$AGENT/known_hosts.tmp" "$AGENT/known_hosts"
    printf '%s\n' "$ROOT_SSH_PORT" >"$AGENT/ssh-port" && own "$AGENT/ssh-port"
    write_known_hosts
    log "agent: sshd $pid listening on 127.0.0.1:$ROOT_SSH_PORT"
    MSG=ok
}

# 一行要求：「<種類> <編號> [參數…]」
handle_request() {
    local word nonce
    set -f
    # shellcheck disable=SC2086  # 刻意依空白切開
    set -- $1
    set +f
    word=$1
    nonce=$2
    case "$nonce" in
    '' | *[!0-9]*)
        warn "agent: ignoring a malformed request"
        return 0
        ;;
    esac
    shift 2
    MSG=
    case "$word" in
    terminal) open_terminal "$@" ;;
    sshd) ensure_sshd ;;
    giveback) give_back ;;
    *) MSG="error: unknown request $word" ;;
    esac
    reply "$nonce" "$MSG"
}

# ---------- 各階段 ----------

case "$STAGE" in
start)
    # 第一階段：檢查 root，結束前一次留下的程序，切換到 App 的 SELinux 層級
    APP_PID=$3
    [ "$(id -u)" = 0 ] || fail root "not running as root"
    if [ -z "$APP_PID" ] || [ ! -d "/proc/$APP_PID" ]; then
        fail namespace "the terminal process $APP_PID is gone"
    fi
    # App 已經清掉 state（改名成 state.old），新的 instance 直接接手
    write_state "starting $$ $MY_START"
    log "start: mode=$MODE root=$ROOT"
    stop_leftovers 200
    if [ -n "$APP_LEVEL" ] && [ -n "$RUNCON" ] && [ -x "$RUNCON" ]; then
        current=$(tr -d '\0' </proc/self/attr/current 2>/dev/null)
        target="$(printf '%s' "$current" | cut -d: -f1-3):$APP_LEVEL"
        if [ "$current" != "$target" ] && "$RUNCON" "$target" "$SYS_SH" -c : 2>/dev/null; then
            log "selinux: $current -> $target"
            exec "$RUNCON" "$target" "$SYS_SH" "$DIR/supervisor.sh" "$DIR" level "$APP_PID"
        fi
        warn "selinux: cannot switch from $current to $target"
        [ "$MODE" = maintenance ] && : >"$DIR/label-fix" && own "$DIR/label-fix"
    fi
    exec "$SYS_SH" "$DIR/supervisor.sh" "$DIR" level "$APP_PID"
    ;;

level)
    # 第二階段：進入 App 的 mount namespace（看得到 App 的 /data 和儲存空間），再建立私有的 namespace
    APP_PID=$3
    if "$BB" nsenter "--mount=/proc/$APP_PID/ns/mnt" -- "$SYS_SH" -c : 2>/dev/null; then
        exec "$BB" nsenter "--mount=/proc/$APP_PID/ns/mnt" -- \
            "$BB" unshare -m -- "$SYS_SH" "$DIR/supervisor.sh" "$DIR" inner "$APP_PID"
    fi
    warn "cannot enter the mount namespace of $APP_PID, using the current one"
    exec "$BB" unshare -m -- "$SYS_SH" "$DIR/supervisor.sh" "$DIR" inner "$APP_PID"
    ;;

inner)
    # 第三階段：在私有的 namespace 裡掛載並執行
    APP_PID=$3
    MY_NS=$(readlink "/proc/$$/ns/mnt")
    if [ -z "$MY_NS" ] || [ "$MY_NS" = "$(readlink "/proc/$APP_PID/ns/mnt" 2>/dev/null)" ] ||
        [ "$MY_NS" = "$(readlink /proc/1/ns/mnt 2>/dev/null)" ]; then
        fail namespace "not in a private mount namespace"
    fi
    "$BB" mount --make-rprivate / || fail namespace "cannot make mounts private"
    PRIVATE=1
    trap cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
    trap 'exit 131' QUIT

    # /proc/self/mounts 裡是實際路徑（例如 /data/data 而不是 /data/user/0），比對前先轉換
    ROOT=$(readlink -f "$ROOT")
    DIR=$(readlink -f "$DIR")
    check_root_dir || fail mount "the rootfs is missing: $ROOT"
    set_state "mounting $$ $MY_START $MY_NS"
    do_mounts

    exec 3<&0
    launch_guest
    start_agent
    wait "$GUEST_PID"
    rc=$?
    log "guest exited with $rc"
    exit "$rc"
    ;;

fix-owner)
    # root 維護模式結束後，在私有 namespace 外把 rootfs 的擁有者改回 App
    [ "$(id -u)" = 0 ] || fail root "not running as root"
    ROOT=$(readlink -f "$ROOT")
    check_root_dir || fail mount "the rootfs is missing: $ROOT"
    # 這個 namespace 裡 rootfs 底下不能有任何掛載，避免改到 bind 進來的 /data 或儲存空間
    if mounted_inside_root; then
        fail mount "something is still mounted inside $ROOT, not changing owners"
    fi
    echo "[chroot] Giving files back to the app..." >&2
    echo "[chroot] 正在把檔案擁有者改回 App……" >&2
    log "fix-owner: $ROOT -> $APP_UID:$APP_GID"
    find "$ROOT" -xdev \( ! -user "$APP_UID" -o ! -group "$APP_GID" \) \
        -exec chown -h "$APP_UID:$APP_GID" {} + || fail mount "cannot change owners"
    if [ -e "$DIR/label-fix" ] && [ -n "$FILE_CTX" ] && [ -n "$CHCON" ] && [ -x "$CHCON" ]; then
        log "fix-owner: relabel $ROOT as $FILE_CTX"
        "$CHCON" -hR "$FILE_CTX" "$ROOT" || fail mount "cannot change SELinux labels"
        rm -f "$DIR/label-fix"
    fi
    # 容器裡的 /tmp、/run 和公共資料夾來自 App 的資料目錄（FIX_EXTRA，以 : 分隔），root 在裡面建立的檔案也改回 App
    data_dir=$(readlink -f "$DIR/../../..")
    old_ifs=$IFS
    IFS=:
    set -f
    for extra in $FIX_EXTRA; do
        IFS=$old_ifs
        real=$(readlink -f "$extra" 2>/dev/null) || continue
        case "$real/" in
        "$data_dir"/?*) ;;
        *)
            warn "fix-owner: $extra is outside $data_dir, skipped"
            continue
            ;;
        esac
        log "fix-owner: $real -> $APP_UID:$APP_GID"
        find "$real" -xdev \( ! -user "$APP_UID" -o ! -group "$APP_GID" \) \
            -exec chown -h "$APP_UID:$APP_GID" {} + 2>/dev/null
    done
    IFS=$old_ifs
    set +f
    rm -f "$DIR/owner-fix"
    log "fix-owner: done"
    exit 0
    ;;

give-back)
    # 桌面 root 權限：sudo 結束或 root 終端機關掉後，由 root 代理在新的私有 namespace 裡執行，
    # 把 root 建立的檔案馬上改回 App。之後不經 sudo 的步驟（例如修改剛裝好的檔案）才改得動，和 proot 一樣。
    # rootfs 和 FIX_EXTRA 各自不遞迴地綁定到 view，只看得到它們自己的檔案，碰不到掛進容器的 /data、儲存空間。
    [ "$(id -u)" = 0 ] || exit 1
    ROOT=$(readlink -f "$ROOT")
    check_root_dir || exit 1
    "$BB" mount --make-rprivate / || exit 1
    data_dir=$(readlink -f "$DIR/../../..")
    view=$DIR/give-back.$$
    mkdir -p "$view" || exit 1
    count=0
    give_back_tree "$ROOT" run/sshd || exit 1
    old_ifs=$IFS
    IFS=:
    set -f
    for extra in $FIX_EXTRA; do
        IFS=$old_ifs
        real=$(readlink -f "$extra" 2>/dev/null) || continue
        case "$real/" in
        "$data_dir"/?*) give_back_tree "$real" sshd ;;
        *) warn "give-back: $extra is outside $data_dir, skipped" ;;
        esac
    done
    IFS=$old_ifs
    set +f
    rmdir "$view" 2>/dev/null
    log "give-back: $count file(s) given back to the app"
    exit 0
    ;;

agent)
    # 第四階段（桌面 root 權限）：在 instance 的 namespace 底下再開一個私有的，卸掉 passwd、group、sudo 的替身，
    # 讓 root 看到 rootfs 原本的帳號（apt 新增系統使用者時要改得到 /etc/passwd）；桌面看到的仍是對應過的檔案。
    # 接著處理桌面送來的要求，直到 supervisor 結束。
    PARENT=$3
    ROOT=$(readlink -f "$ROOT")
    AGENT=$DIR/agent
    # 不設 trap：停止時的 SIGTERM 要能直接結束卡在打開 FIFO 的 shell
    unbind_mapped
    rm -f "$AGENT/known_hosts" "$AGENT/ssh-port" "$AGENT"/reply.*
    # 以讀寫打開 FIFO：桌面送要求時不會因為代理還在啟動 sshd 而卡住，也不會讀到 EOF
    exec 5<>"$AGENT/request" || exit 1
    # 上一次沒有正常停止時，從它的記錄補上擁有者修復的標記
    consume_logins
    log "agent: ready"
    # 代理開的程式（sshd、root 終端機）不要拿到 FIFO（5<&-）
    if [ -x "$ROOT/usr/sbin/sshd" ]; then
        MSG=
        ensure_sshd 5<&-
        [ "$MSG" = ok ] || warn "agent: cannot start sshd: ${MSG#error: }"
        ensure_user_key 5<&-
    fi
    while kill -0 "$PARENT" 2>/dev/null && IFS= read -r line <&5; do
        handle_request "$line" 5<&-
    done
    log "agent: exiting"
    exit 0
    ;;

stop)
    # App 結束容器時以 root 執行：先停 state 記錄的 supervisor（核對啟動時間和命令列），
    # 再清掉其他 supervisor 和 chroot 裡殘留的程序。等它們都結束才回傳，App 才會重建環境。
    if [ "$(id -u)" != 0 ]; then
        warn "stop: not running as root"
        exit 1
    fi
    ROOT=$(readlink -f "$ROOT")
    if ! check_root_dir; then
        warn "stop: the rootfs is missing: $ROOT"
        exit 1
    fi
    log "stop: requested${3:+ for supervisor $3}"
    if [ -n "$3" ]; then
        if is_alive "$3" "$4" && supervisor_stage "$3" >/dev/null; then
            stop_supervisor "$3" "$4" 300
        else
            log "stop: supervisor $3 is not running"
        fi
    fi
    stop_leftovers 300
    consume_logins
    mark_stopped
    log "stop: done"
    exit 0
    ;;

*)
    echo "usage: sh supervisor.sh DIR start PID | fix-owner | stop [PID START] | agent PID | give-back" >&2
    exit 2
    ;;
esac
