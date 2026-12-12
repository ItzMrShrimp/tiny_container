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
#
# 狀態目錄裡由 App 準備的檔案：
#   config.sh  ROOT、MODE、APP_UID 等設定
#   mounts     每行「種類<TAB>來源<TAB>guest 路徑」，依序掛載
#   guest.sh   用 set -- 設定要在 chroot 裡執行的指令
# 這個腳本寫出的檔案：
#   state      starting / mounting / ready <pid> <namespace> <guest pid> / stopped，App 讀它判斷進度
#   reason     失敗原因代號（root、namespace、mount、identity、cancelled）
#   started    chroot 已經開始執行，開機腳本看不到它就改用 proot
#   owner-fix  維護模式開始後建立，fix-owner 完成後刪除
#   log        詳細記錄，另外也寫進 logcat（tag ChrootBackend）；App 每次啟動前輪替成 log.1～log.3
#
# 掛載只做在私有的 mount namespace 裡，所有程序結束後核心會自動收掉；
# 停止時仍然會先結束 namespace 裡的程序，再由內往外卸載。

DIR=$1
STAGE=$2

if [ -z "$DIR" ] || [ ! -f "$DIR/config.sh" ]; then
    echo "supervisor: missing $DIR/config.sh" >&2
    exit 2
fi
# shellcheck source=/dev/null
. "$DIR/config.sh"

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

set_state() {
    printf '%s\n' "$*" >"$DIR/state.tmp" && own "$DIR/state.tmp" && mv -f "$DIR/state.tmp" "$DIR/state"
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

# ---------- 停止前一次留下的 supervisor ----------

stop_previous() {
    local word pid ns i
    [ -f "$DIR/state.old" ] || return 0
    read -r word pid ns _ <"$DIR/state.old"
    case "$word" in
    mounting | ready) ;;
    *) return 0 ;;
    esac
    [ -n "$pid" ] && [ -n "$ns" ] || return 0
    [ "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" = "$ns" ] || return 0
    log "stopping the previous supervisor $pid"
    kill -TERM "$pid" 2>/dev/null
    i=0
    while [ -d "/proc/$pid" ] && [ "$i" -lt 100 ]; do
        sleep 0.1
        i=$((i + 1))
    done
    [ -d "/proc/$pid" ] && warn "previous supervisor $pid is still running"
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

mount_dev() {
    local host="$1" up="$DIR/devfs" name to
    [ -d "$host" ] || make_dirs "$host" || fail mount "cannot create /dev"
    mkdir -p "$up"
    if "$BB" mount -t tmpfs -o mode=755 tc4dev "$up" 2>/dev/null &&
        mkdir -p "$up/upper" "$up/work" &&
        "$BB" mount -t overlay tc4dev -o "lowerdir=/dev,upperdir=$up/upper,workdir=$up/work" "$host" 2>/dev/null; then
        DEV_MODE=overlay
        # 寫入只會進到 tmpfs 的上層，不會動到 Android 的 /dev
        for name in fd:/proc/self/fd stdin:/proc/self/fd/0 stdout:/proc/self/fd/1 stderr:/proc/self/fd/2; do
            to=${name#*:}
            name=${name%%:*}
            [ -e "$host/$name" ] || [ -L "$host/$name" ] || ln -s "$to" "$host/$name"
        done
        [ -e "$host/shm" ] || mkdir -m 1777 "$host/shm"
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

# 結束和自己在同一個私有 namespace 裡的所有程序
kill_namespace() {
    local sig p pid found i
    [ "$PRIVATE" = 1 ] && [ -n "$MY_NS" ] || return 0
    for sig in TERM KILL; do
        found=
        for p in /proc/[0-9]*; do
            pid=${p#/proc/}
            [ "$pid" = "$$" ] && continue
            [ "$(readlink "$p/ns/mnt" 2>/dev/null)" = "$MY_NS" ] || continue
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
    local p
    for p in /proc/[0-9]*; do
        [ "${p#/proc/}" = "$$" ] && continue
        [ "$(readlink "$p/ns/mnt" 2>/dev/null)" = "$MY_NS" ] && return 0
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
    unmount_all
    set_state stopped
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
    set_state "ready $$ $MY_NS $GUEST_PID"
    : >"$DIR/started" && own "$DIR/started"
    log "started $GUEST_PID in $MY_NS ($MODE)"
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
    stop_previous
    set_state "starting $$"
    log "start: mode=$MODE root=$ROOT"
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
    set_state "mounting $$ $MY_NS"
    do_mounts

    exec 3<&0
    launch_guest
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
    rm -f "$DIR/owner-fix"
    log "fix-owner: done"
    ;;

*)
    echo "usage: sh supervisor.sh DIR start PID | fix-owner" >&2
    exit 2
    ;;
esac
