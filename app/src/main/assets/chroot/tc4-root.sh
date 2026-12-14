#!/bin/sh
# 小小容器 chroot 後端的「桌面 root 權限」。App 每次啟動容器時把它放到 /run/tc4（狀態目錄的 agent/），
# 也蓋在 /usr/bin/sudo 上；依執行時的名稱決定做什麼：
#   root-terminal          以 root 開一個終端機視窗（選單的「Root 終端機」）
#   root-shell [指令 …]    在目前的終端機裡以 root 執行指令；沒有指令時開 root 的 shell
#   sudo [選項] 指令 …     同 root-shell，只支援常用的選項
# root-terminal 由 App 的 root 代理直接開；root-shell 和 sudo 經由代理啟動的 root sshd
# （只聽 127.0.0.1、只收 /run/tc4 裡的金鑰），所以要先在 root 終端機裡裝 openssh-server。
# 已經是 root 時（例如在 root 終端機裡）直接執行指令。
# sudo、root-shell 結束後請 root 代理把 root 建立的檔案馬上改回 App，後面不經 sudo 的步驟才改得動（和 proot 一樣）。

AGENT=/run/tc4

say() {
    printf '%s\n' "$*" >&2
}

hint_install() {
    say "$1: openssh-server is not installed in the container."
    say "  Open a root terminal (\"Root Terminal\" in the menu, or $AGENT/root-terminal) and run: apt install openssh-server"
    say "$1：容器裡沒有 openssh-server。"
    say "  請開 root 終端機（選單的「Root 終端機」或 $AGENT/root-terminal）執行：apt install openssh-server"
}

# 送一個要求給 App 的 root 代理，最多等 $2 秒；回覆放在 $answer，成功（ok）時傳回 0
ask() {
    word=$1
    limit=$(($2 * 10))
    shift 2
    nonce=$$
    reply=$AGENT/reply.$nonce
    rm -f "$reply"
    if [ ! -p "$AGENT/request" ]; then
        answer="error: desktop root access is off (Tiny Container settings)"
        return 1
    fi
    # 代理沒有在讀的時候，打開 FIFO 會一直卡住，所以限時
    if command -v timeout >/dev/null 2>&1; then
        # shellcheck disable=SC2016  # $1、$2 是給內層 sh 的
        timeout 5 sh -c 'printf "%s\n" "$1" >"$2"' tc4 "$word $nonce $*" "$AGENT/request" 2>/dev/null
    else
        printf '%s\n' "$word $nonce $*" >"$AGENT/request"
    fi || {
        answer="error: the root agent does not respond; restart the container"
        return 1
    }
    i=0
    while [ ! -e "$reply" ]; do
        i=$((i + 1))
        if [ "$i" -gt "$limit" ]; then
            answer="error: no reply from the root agent"
            return 1
        fi
        sleep 0.1
    done
    IFS= read -r answer <"$reply"
    rm -f "$reply"
    [ "$answer" = ok ]
}

# root 建立的檔案改回 App；$1 是名稱（錯誤訊息用）
give_back() {
    [ ! -t 2 ] || printf '%s' "[$1] 正在把檔案擁有者改回 App (giving files back to the app)..." >&2
    ask giveback 600
    ok=$?
    [ ! -t 2 ] || printf '\r\033[K' >&2
    [ "$ok" = 0 ] || say "$1: ${answer#error: }"
}

# 給遠端 shell 用的單引號字串
quote() {
    printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

# 以 root 執行：$1 是名稱（錯誤訊息用），$2 是 cmd、login 或 shell，其餘是指令
as_root() {
    name=$1
    mode=$2
    shift 2
    if [ "$(id -u)" = 0 ]; then
        case "$mode" in
        login)
            cd /root 2>/dev/null || cd /
            [ "$#" -gt 0 ] || exec /bin/bash -l
            ;;
        shell) [ "$#" -gt 0 ] || exec /bin/bash ;;
        esac
        exec env "$@"
    fi
    if ! command -v ssh >/dev/null 2>&1; then
        hint_install "$name"
        exit 1
    fi
    if ! ask sshd 60; then
        case "$answer" in
        *"not installed"*) hint_install "$name" ;;
        *) say "$name: ${answer#error: }" ;;
        esac
        exit 1
    fi
    port=$(cat "$AGENT/ssh-port" 2>/dev/null)

    if [ "$mode" = login ]; then dir=/root; else dir=$PWD; fi
    remote="cd $(quote "$dir") 2>/dev/null || cd /;"
    if [ "$#" -eq 0 ]; then
        if [ "$mode" = shell ]; then
            remote="$remote exec /bin/bash"
        else
            remote="$remote exec /bin/bash -l"
        fi
    else
        # 跟 sudo 一樣帶著 DISPLAY 和 XAUTHORITY，root 開的視窗才顯示得出來
        remote="$remote exec env"
        [ -z "$DISPLAY" ] || remote="$remote $(quote "DISPLAY=$DISPLAY")"
        [ -z "$XAUTHORITY" ] || remote="$remote $(quote "XAUTHORITY=$XAUTHORITY")"
        for arg; do
            remote="$remote $(quote "$arg")"
        done
    fi
    # 輸出導到檔案或管線時不配 pty，否則換行會變成 \r\n
    tty=-T
    if [ -t 0 ] && [ -t 1 ]; then tty=-t; fi
    # Ctrl+C 只結束 root 那邊的指令，這裡還要把檔案改回 App
    trap ':' INT
    ssh -F /dev/null -q "$tty" -p "${port:-2222}" -i "$AGENT/tc4_root" \
        -o IdentitiesOnly=yes -o BatchMode=yes -o LogLevel=ERROR \
        -o UserKnownHostsFile="$AGENT/known_hosts" -o GlobalKnownHostsFile=/dev/null \
        -o HostKeyAlias=tc4-root -o StrictHostKeyChecking=yes -o CheckHostIP=no -o UpdateHostKeys=no \
        -o "SendEnv=LANG LC_*" \
        root@127.0.0.1 -- "$remote"
    status=$?
    give_back "$name"
    exit "$status"
}

sudo_usage() {
    say "usage: sudo [-i | -s] [-E] [-H] [-n] [-u root] command [args ...]"
    say "Tiny Container: sudo runs commands as root through the container's root agent."
    say "小小容器：sudo 經由容器的 root 代理以 root 執行指令。"
}

case "${0##*/}" in
root-terminal)
    if ask terminal 20 "DISPLAY=$DISPLAY" "LANG=$LANG" "XMODIFIERS=$XMODIFIERS"; then
        exit 0
    fi
    say "root-terminal: ${answer#error: }"
    exit 1
    ;;
root-shell)
    as_root root-shell shell "$@"
    ;;
esac

# sudo：只認常用的選項，其他的明確拒絕，不要默默做錯
mode=cmd
while [ "$#" -gt 0 ]; do
    case "$1" in
    --)
        shift
        break
        ;;
    -u | --user)
        case "$2" in
        root | 0 | '#0') ;;
        *)
            say "sudo: only root is supported (-u $2)"
            exit 1
            ;;
        esac
        shift 2
        continue
        ;;
    -u?*)
        case "${1#-u}" in
        root | 0 | '#0') ;;
        *)
            say "sudo: only root is supported ($1)"
            exit 1
            ;;
        esac
        ;;
    --user=*)
        case "${1#--user=}" in
        root | 0 | '#0') ;;
        *)
            say "sudo: only root is supported ($1)"
            exit 1
            ;;
        esac
        ;;
    -i | --login) mode=login ;;
    -s | --shell) mode=shell ;;
    -E | --preserve-env | --preserve-env=* | -H | --set-home | -n | --non-interactive | -S | --stdin) ;;
    -k | -K | --reset-timestamp | --remove-timestamp | -v | --validate)
        [ "$#" -gt 1 ] || exit 0
        ;;
    -h | --help)
        sudo_usage
        exit 0
        ;;
    -V | --version)
        echo "Tiny Container sudo (chroot desktop root access)"
        exit 0
        ;;
    -*)
        say "sudo: unsupported option $1"
        sudo_usage
        exit 1
        ;;
    *) break ;;
    esac
    shift
done
if [ "$#" -eq 0 ] && [ "$mode" = cmd ]; then
    sudo_usage
    exit 1
fi
as_root sudo "$mode" "$@"
