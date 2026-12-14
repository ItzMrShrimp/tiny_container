# 給容器裡 Claude Code 的提示詞：自我檢測和機器環境說明

使用方式：在容器的桌面開終端機，執行 `cd ~ && claude`，然後二選一：

- 把下面分隔線以下的全文貼給它；或
- 把這個檔案下載到手機，跟它說：「讀 `/mnt/sdcard/Download/container-self-test-prompt.zh-TW.md`，照裡面做」（檔名以實際下載的為準）。

跑完後，把 `/mnt/sdcard/Download/` 裡的 `tc4-test-report-*.md` 和 `tc4-CLAUDE.md` 傳回來。用另一個後端（proot / chroot）再跑一次時，同一份提示詞可以直接再用。

---

你在 Android 平板上的一個 Debian 容器裡執行。請完成兩件事，用繁體中文回報和寫文件：

1. 跑一輪在容器裡就能做的檢測，寫成報告。
2. 寫一份 `~/.claude/CLAUDE.md`，描述這台機器的環境，給之後在這裡開的每個 Claude Code 對話看。

## 背景

以下是設計上應該成立的事，你要自己驗證，不要直接抄進文件。

- 容器由 Android App「小小容器」（套件名 `com.fct.tc4`，使用者自己的 fork）管理，rootfs 是 Debian 13 trixie arm64。
  - 容器設定在 `/.tiny.yaml`。`code:` 是匯入時取的代號（只能用英文字母和數字，例如 `xfcetw`）；`name:` 是「Debian 13 XFCE 繁體中文」時是繁體中文改版，不是的話是原版。
- 容器有兩種後端：
  - **proot**：用 ptrace 攔截系統呼叫。`/proc/self/status` 的 `TracerPid` 不是 0，`id -u` 是 1000。
  - **chroot**：需要 root，跑在真正的 chroot 和私有的 mount namespace 裡。
    - `TracerPid` 是 0，以 App 的 uid（10xxx）執行。
    - `/etc/passwd`、`/etc/group` 是唯讀綁定的副本，把 tiny 對應到這個 uid，並加入 Android 的網路群組 `aid_inet`（3003）等。
- chroot 下的 sudo：
  - **沒開「桌面 root 權限」**：`sudo` 是一個提示腳本，說明 chroot 不能用 sudo。
  - **有開**：
    - `/run/tc4` 裡有 `request`（FIFO）、`tc4-root`、`root-terminal`、`root-shell`。
    - `sudo` 會改由 `tc4-root` 處理，經由只聽 `127.0.0.1:2222`、只接受金鑰的 root sshd 執行。
    - 每次 sudo 結束後，root 建立的檔案會改回 App 的擁有者，`/run/sshd` 除外。
    - 容器啟動時就開好 sshd：沒有 `~/.ssh/id_ed25519` 就產生一把，並把主機金鑰寫進 `/etc/ssh/ssh_known_hosts2`。
- 已知或可能的限制：
  - chroot 下沒有 SysV IPC 模擬（proot 有）。
  - Android 的 `/proc` 有 hidepid，看不到別的 uid 的程序，包括 root 的 sshd。
  - SELinux：proot 下是 `untrusted_app`；chroot 下是 root 工具的 domain（KernelSU 是 `ksu`），只換成 App 的類別。
  - 容器裡可能沒有 `ss`，改看 `/proc/net/tcp`。

## 規則

1. **只做下面列出的事。**
   - 不要 `apt install`、`apt remove`、`apt upgrade`。
   - 不要改 `/.tiny.yaml`、`/etc`、`/run/tc4` 裡的任何東西。
   - 不要動 `~/.ssh` 裡原本就有的檔案。
   - 不要結束不是你啟動的程序：sshd、dbus、pipewire、Xtigervnc、xfce、fcitx5 都不能動。
2. **寫入只限這三個地方**：`~/tc4-test/`、`/tmp/tc4-test/`，以及 sudo 測試用的 `/opt/tc4-test/`。
   - 最後的報告和 CLAUDE.md 副本另外複製到 `/mnt/sdcard/Download/`。
   - 做完要刪掉 `/tmp/tc4-test` 和 `/opt/tc4-test`。刪除時寫完整的絕對路徑，不要用萬用字元或變數組路徑。
3. **`sudo` 只用在 D 節列出的指令**，而且只有 `/run/tc4/tc4-root` 存在時才做。
   - 不要開互動式的 root shell：`sudo -i`、不帶指令的 `ssh`、`root-terminal`、`root-shell` 都不要。
4. **防止卡住**：可能卡住的指令前面加 `timeout`。`ssh` 一律加 `-o BatchMode=yes`。
5. **失敗就記下、繼續**：某項失敗時記下完整輸出，接著做下一項。不要去修它，不要改設定，也不要裝套件。
6. **不能在容器裡做的項目**：需要 App 介面、adb、重新啟動容器、實體鍵盤，或要看畫面、聽聲音的項目，都不要做，列進報告的「需要人工」。

## 一、檢測

先建立 `~/tc4-test/`。每一項的指令和完整輸出加上時間，附加到 `~/tc4-test/raw.log`。

### A. 基本資訊、判斷後端

```
cat /etc/debian_version; uname -a; grep -E '^(code|name):' /.tiny.yaml
grep -E 'TracerPid|Seccomp|NoNewPrivs|CapEff|CapBnd' /proc/self/status
id; cat /proc/self/attr/current
ls -ld /run/tc4 /run/tc4/tc4-root 2>&1
```

- 判斷後端是 proot 還是 chroot，以及桌面 root 權限有沒有開。
- 報告存成 `~/tc4-test/report-<後端>.md`。如果已經有另一個後端的報告，不要覆蓋它。

### B. 環境（兩種後端都做）

- **B1** `pwd; echo "$HOME / $PATH / $LANG / $DISPLAY"`
  - 預期：`HOME=/home/tiny`、`DISPLAY=:6`，`LANG` 和 `/.tiny.yaml` 的 boot_command 一樣
- **B2** `env | grep -E '^(MOZ_FAKE_NO_SANDBOX|QTWEBENGINE_DISABLE_SANDBOX|ELECTRON_DISABLE_SANDBOX|XDG_DATA_DIRS)='`
  - 預期：chroot：沒有 `MOZ_FAKE_NO_SANDBOX`，另外兩個有；開了桌面 root 權限時，`XDG_DATA_DIRS` 含 `/run/tc4/share`（`startxfce4` 會在最後再補 `/usr/share`）。proot：三個都有
- **B3** `ls -ld /dev/null /dev/fd /dev/stdin /dev/shm`，在 `/dev/shm` 寫入、讀回再刪掉 `tc4-test`；`python3 -c 'import multiprocessing as m; m.Lock(); print("mp-lock ok")'`
  - 預期：都存在；`/dev/shm` 可以寫入；印出 `mp-lock ok`
- **B4** `findmnt -n /etc/passwd; findmnt -n /etc/group; test -w /etc/passwd && echo writable || echo not-writable`
  - 預期：chroot：兩個都是唯讀的綁定。**不要真的寫進去**：proot 下它是可寫的，寫了會改壞 rootfs
- **B5** `getent passwd tiny; getent group aid_inet; id -Gn`
  - 預期：chroot：tiny 的 uid 是 App 的 uid，群組含 `aid_inet`
- **B6** `timeout 20 getent hosts deb.debian.org; timeout 30 curl -sSI https://deb.debian.org | head -1`
  - 預期：解析得到，回應 200
- **B7** `python3 -m http.server 18765 --bind 127.0.0.1` 放到背景，記下 pid；`curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18765/`；之後用那個 pid 結束它
  - 預期：200
- **B8** `python3 -c "import socket; s=socket.socket(); s.bind(('127.0.0.1', 80)); print('ok')"`
  - 預期：記下結果（低 port 能不能用）
- **B9** 在 `~/公共` 和 `/mnt/sdcard/Download` 各建立再刪除 `tc4-test.txt`。在 `/mnt/sdcard/Download/tc4-test-dir/` 試 `ln -s`、`chmod +x` 一個小腳本並執行它，做完刪掉整個 `/mnt/sdcard/Download/tc4-test-dir`
  - 預期：記下哪些可以、哪些不行
- **B10** `df -h / /tmp "$HOME/公共" /mnt/sdcard`；`findmnt -n -o TARGET,SOURCE,FSTYPE,OPTIONS`（完整的存進 raw.log，報告只摘要重點）
  - 預期：記下每個重要掛載點的來源、檔案系統、是否唯讀
- **B11** `ps -eo pid,user,comm | head -40; ps -e | wc -l; ps -o pid,comm -p 1`
  - 預期：只看得到 App uid 的程序；記下 PID 1 看不看得到
- **B12** `head -2 /proc/stat; cat /proc/loadavg /proc/uptime /proc/version; nproc; free -h; cat /proc/sys/fs/inotify/max_user_watches; findmnt -n /proc/stat`
  - 預期：chroot 下 `/proc` 底下沒有綁定，全部是真的；proot 下有 App 放的假檔。記下實際情況
- **B13** `ipcmk -M 4096`（成功就用輸出的 id 執行 `ipcrm -m <id>`）
  - 預期：chroot 預期失敗；記下錯誤訊息
- **B14** `unshare -Ur true; echo $?`；`cat /proc/sys/kernel/yama/ptrace_scope 2>&1`；有 strace 時 `timeout 10 strace -o /dev/null true; echo $?`
  - 預期：記下 user namespace、ptrace 能不能用
- **B15** `time apt-cache search a > /dev/null`；`time ls -R /usr > /dev/null`
  - 預期：記下秒數，之後拿來比較 proot 和 chroot
- **B16** `ls -l /tmp/.tiny.vnc /tmp/.tiny.audio /tmp/.X11-unix/ 2>&1`；有 xdpyinfo 時 `xdpyinfo | grep -E 'dimensions|MIT-SHM'`；`timeout 10 pactl info | head -6`；`pgrep -a 'Xtigervnc|xfce4-session|pipewire|fcitx5|dbus-daemon'`
  - 預期：只看，不啟動也不結束任何東西
- **B17** `for c in git python3 node npm gcc g++ make cmake curl wget rsync jq vim nano; do printf '%s: ' $c; command -v $c >/dev/null && ($c --version 2>&1 | head -1) || echo 沒有; done`；`ssh -V`
  - 預期：給 CLAUDE.md 用

### C. 映像檔（只在 `/.tiny.yaml` 的 `name:` 是「Debian 13 XFCE 繁體中文」時做）

- **C1** `locale; locale -a | grep -i zh_tw; cat /etc/timezone; date`
  - 預期：`zh_TW.UTF-8`、`Asia/Taipei`、時間是 CST
- **C2** `dpkg -l fcitx5-chewing chewing-tools openssh-server fonts-noto-cjk firefox-esr-l10n-zh-tw | tail -5`；`dpkg -l | grep -Ei 'rime|libime'`
  - 預期：前面五個都是 `ii`；沒有 rime 和 libime
- **C3** `chewing-cli dump /usr/share/libchewing/word.dat - | grep -x '麼 0 ㄇㄛ˙'`；`grep DefaultIM ~/.config/fcitx5/profile`
  - 預期：有這一行；`DefaultIM=chewing`
- **C4** `xfconf-query -c xsettings -p /Net/ThemeName; gsettings get org.gnome.desktop.interface color-scheme`
  - 預期：`Adwaita-dark`、`'prefer-dark'`
- **C5** `fc-match 'sans-serif:lang=zh-tw'; fc-match 'sans-serif:lang=en'`
  - 預期：兩個都是 Noto Sans CJK TC
- **C6** `xdg-mime query default application/vnd.debian.binary-package; ls -l /usr/local/bin/tc4-install-deb`
  - 預期：`tc4-install-deb.desktop`；可以執行
- **C7** `grep -E '^(URIs|Suites)' /etc/apt/sources.list.d/debian.sources; cat /etc/apt/apt.conf.d/99tc4-sandbox`
  - 預期：`deb.debian.org`；`APT::Sandbox::User "root";`
- **C8** `ls -ln /etc/ssh/ssh_host_* 2>&1`
  - 預期：chroot 且開了桌面 root 權限：存在，擁有者是 App 的 uid。其他情況：不存在是正常的

### D. sudo 和桌面 root 權限

**proot 下**：只做 `timeout 10 sudo -n true; echo $?`，記下結果，D 節其他項目跳過。

**chroot 但沒有 `/run/tc4/tc4-root`**：只做 `timeout 10 sudo ls; echo $?`。預期出現「不能使用 sudo」的提示，不會卡住。D 節其他項目跳過。

**chroot 而且 `/run/tc4/tc4-root` 存在**：做下面全部。

- **D1** `ls -l /run/tc4/`
  - 預期：有 `request`（`p` 開頭）、`tc4-root`、`root-terminal`、`root-shell`
- **D2** `ss -ltn 2>&1 | grep -E ':2222|:22 '`；沒有 `ss` 時看 `grep -iE ':(08AE|0016) ' /proc/net/tcp`（2222、22 的十六進位）；兩個都不能用時改用 `timeout 3 bash -c '</dev/tcp/127.0.0.1/2222' && echo 2222-open` 和 `timeout 3 bash -c '</dev/tcp/127.0.0.1/22' && echo 22-open`
  - 預期：2222 只聽 `127.0.0.1`（`/proc/net/tcp` 裡是 `0100007F:08AE`）。如果看到 `0.0.0.0:22` 或 22 port 是開的，報告裡標 ⚠️：那是 Debian 自己的 sshd，對外開放
- **D3** `ls -ln ~/.ssh/; ssh-keygen -lf ~/.ssh/id_ed25519.pub; grep -c '^\[localhost\]:2222' /etc/ssh/ssh_known_hosts2; sort /etc/ssh/ssh_known_hosts2 | uniq -d | wc -l`
  - 預期：金鑰存在，擁有者是 App 的 uid；至少 1 行；重複的行是 0
- **D4** `time timeout 60 sudo id`
  - 預期：馬上印出 `uid=0(root)`；記下秒數
- **D5** `timeout 30 ssh -o BatchMode=yes -p 2222 root@localhost id`；`root@127.0.0.1` 也試一次
  - 預期：兩個都直接印出 `uid=0(root)`，沒有詢問
- **D6** `cd /tmp && timeout 30 sudo pwd`；`timeout 30 sudo sh -c 'exit 3'; echo $?`
  - 預期：`/tmp`；`3`
- **D7** `mkdir -p /tmp/tc4-test && timeout 30 sudo cat /etc/hostname > /tmp/tc4-test/out && od -c /tmp/tc4-test/out | head -3`
  - 預期：沒有 `\r`
- **D8** `echo hi | timeout 30 sudo tee /tmp/tc4-test/hi > /dev/null; ls -ln /tmp/tc4-test/hi; cat /tmp/tc4-test/hi`
  - 預期：內容是 `hi`；擁有者是 App 的 uid（已經改回）
- **D9** `timeout 60 sudo mkdir /opt/tc4-test && timeout 60 sudo cp /etc/hostname /opt/tc4-test/f`，接著**不用 sudo**：`echo x >> /opt/tc4-test/f && ls -lnd /opt/tc4-test /opt/tc4-test/f`，最後不用 sudo 執行 `rm -r /opt/tc4-test`
  - 預期：不用 sudo 的寫入和刪除都成功，擁有者是 App 的 uid
- **D10** `time timeout 120 sudo true`
  - 預期：記下秒數，大部分時間花在把檔案改回 App
- **D11** `ls -ldn /run/sshd`
  - 預期：擁有者是 0（sshd 需要）
- **D12** `timeout 30 sudo -u nobody id`
  - 預期：提示只支援 root
- **D13** 只在 `~/.ssh/id_ecdsa` 不存在時做：`ssh-keygen -q -t ecdsa -f ~/.ssh/id_ecdsa -N ''`；`timeout 30 ssh -o BatchMode=yes -i ~/.ssh/id_ecdsa -p 2222 root@localhost id`；接著刪除 `~/.ssh/id_ecdsa` 和 `~/.ssh/id_ecdsa.pub`
  - 預期：不用重新啟動容器就能登入
- **D14** `find / -xdev \( -path /proc -o -path /sys -o -path /dev -o -path /data -o -path /mnt -o -path /storage -o -path /sdcard -o -path "$HOME/公共" \) -prune -o -user 0 -print 2>/dev/null | head -20`
  - 預期：只有 `/run/sshd`、`/run/tc4/sshd.pid`（sshd 需要）和 `/usr/share/fonts/androidm`（Android 字型的唯讀綁定）

### 報告

把報告寫成 `~/tc4-test/report-<後端>.md`，內容依序是：

1. **開頭**：日期時間、映像檔代號、後端、桌面 root 權限開或關、App 的 uid、Claude Code 的版本。
2. **結果表**：欄位是「編號、項目、預期、實際、結果」。
   - 「實際」只放一兩行重點輸出。
   - 「結果」用 ✅、❌、⚠️ 或「略過」，略過要寫原因。
3. **異常**：每個 ❌ 和 ⚠️ 附完整輸出，加上你的判斷。只判斷，不要修。
4. **需要人工**：照抄下面這份清單。
   - 「檢查 root（su）」、後端切換、拒絕授權時改用 proot 的提示
   - 停止容器後有沒有留下掛載、重新進入、強制停止、重開機、root 失效
   - root 維護模式
   - 兩個前端的畫面（AVNC、Termux:X11）、聲音、麥克風、列印
   - 關掉「自動啟動圖形介面」時按「進入圖形介面」
   - Firefox `about:support` 的沙箱
   - Root 終端機視窗和它的輸入法
   - 快捷指令安裝 OnlyOffice、WPS
   - 退出時的「正在把以 root 建立的檔案改回 App」提示
   - 快捷鍵攔截
   - 新酷音實際打字
   - 雙擊 `.deb` 安裝

做完後：

- 把報告複製一份到 `/mnt/sdcard/Download/tc4-test-report-<後端>.md`。寫不進去就在對話裡說。
- 在對話裡用幾行總結：幾項通過、哪些失敗或有 ⚠️。

## 二、`~/.claude/CLAUDE.md`

目的：之後在這台機器上開的每個 Claude Code 對話，一開始就知道這是什麼樣的環境。

### 寫法

- 只介紹環境：這台機器是什麼、有什麼、怎麼運作、有哪些限制。不要寫工作規則、建議或待辦事項，也不要寫這次檢測的過程和結果。
- 已經有這個檔案時，保留原本的內容，把環境介紹寫成一個獨立段落。已經有這個段落就更新它。
- 只寫這次實際驗證過的事。沒驗證到的寫「未確認」，不要猜。
- 寫上檢查日期，以及當時用的後端。另一個後端還沒測過時，就註明。
- 精簡、條列為主，整段大約 100 行以內。

### 涵蓋

1. **這是什麼**：Android 上「小小容器」管理的 Debian 容器。寫上映像檔代號、Debian 版本、arm64、核心版本、CPU 核心數、記憶體、磁碟剩餘空間。
2. **後端**：
   - 目前用哪一個。
   - 執行時怎麼判斷：`TracerPid`、`id -u`、`/run/tc4`。
   - 兩種後端的差別。使用者會切換後端，所以要寫判斷方法，不能只寫結論。
3. **身分和 root**：
   - tiny 的 uid 和群組。
   - 各種情況下 `sudo` 是什麼、怎麼運作；sudo 之後擁有者會被改回。
   - 取得 root 的方式：App 的「桌面 root 權限」和「root 維護模式」。
4. **檔案系統**：
   - `/tmp`、`/run`、`/dev/shm`、`~/公共`、`/mnt/sdcard`、`/data` 各是什麼、哪些唯讀。
   - `/mnt/sdcard` 的限制：符號連結、chmod、執行權限，依 B9 的結果寫。
5. **程序和服務**：
   - 有沒有 systemd，PID 1 看不看得到。
   - 服務用 `service` 管理。
   - 桌面、dbus、pipewire、輸入法是誰啟動的（看 `/.tiny.yaml` 的 feature 指令）。
   - 看不到 Android 和 root 的程序。
6. **網路**：能不能連外網、localhost 能不能 listen、能不能用低 port；root sshd 在 `127.0.0.1:2222`（如果有）。
7. **圖形和音訊**：`DISPLAY`、VNC 和 X11 的 socket、pipewire、輸入法。
8. **核心限制**：SysV IPC、user namespace、seccomp、ptrace、`/proc` 裡哪些是 App 放的假檔、`ss` 和 `/proc/net` 能不能用。
9. **工具**：已安裝的開發工具和版本，用 B17 的結果。

寫完後，把這個檔案複製一份到 `/mnt/sdcard/Download/tc4-CLAUDE.md`。
