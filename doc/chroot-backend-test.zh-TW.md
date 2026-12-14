# chroot 後端：實機測試清單

適用：已 root 的 arm64 裝置（Magisk 或 KernelSU）。AVNC 和 Termux:X11 都要測。

## 準備

1. **先備份容器資料。** 自己編譯的 debug 版和正式版簽章不同，不能直接覆蓋安裝；移除正式版會連同容器一起刪掉。有第二台裝置的話，用那台測最安全。
2. 安裝 `app/build/outputs/apk/debug/app-debug.apk`，裝好容器並確認用 proot 可以正常進入桌面。
3. 設定頁在進入容器後的「設定」分頁。「容器後端」預設是 proot，測試時改成「chroot（需要 root）」。
   - Magisk：第一次執行 su 時會跳出授權視窗。
   - KernelSU：不會跳出視窗，要先在 KernelSU 管理器的「超級使用者」裡開啟小小容器。KernelSU 的 su 是核心攔截 execve，磁碟上沒有 su 檔案，這是正常的。
4. 接電腦看記錄：

```bash
adb logcat -s ChrootBackend
```

App 端和 root 端的 supervisor 都用這個 tag。supervisor 另外把詳細記錄寫在 `/data/data/com.fct.tc4/files/chroot/<容器代號>/log`，前三次的記錄是 `log.1`～`log.3`（`log.1` 是上一次）。被取代的舊 supervisor 結束時也會寫進目前的 `log`，每行的 `[數字]` 是寫入的 supervisor 的 pid。

`state` 檔的格式是 `狀態 pid 啟動時間 …`，例如 `ready 23498 1611568 mnt:[4026535263] 24287 1611586`：依序是 supervisor 的 pid、它的啟動時間、namespace、guest 的 pid、guest 的啟動時間。namespace 的 inode 和 pid 都會被重複使用，所以多記啟動時間。

要確認有沒有留下掛載，可以數所有程序看到的、在 App 資料夾底下的掛載點。容器執行中應該大於 0，停止後應該是 0：

```bash
adb shell su -c "cat /proc/[0-9]*/mounts 2>/dev/null | grep -cE ' /data/(data|user/[0-9]+)/com\.fct\.tc4/'"
```

要看用的是哪一種 SELinux 層級和身分，在容器的終端機執行 `id` 和 `cat /proc/self/attr/current`。chroot 下的 domain 是 root 工具的（KernelSU 是 `ksu`，Magisk 應該是 `magisk`，還沒確認），只換成 App 的類別，例如 `u:r:ksu:s0:c1,c257,c512,c768`；不能換成 `untrusted_app`，它不能執行 App 資料夾裡的程式，整個 rootfs 都會跑不起來。

## 1. 選擇後端

先用設定頁的「檢查 root（su）」單獨確認 su，不必啟動容器。它會直接執行 `su -c id`，顯示結束碼、stdout、stderr、錯誤訊息和耗時，同樣的內容也會寫進 logcat。

| 步驟 | 預期結果 | 結果 |
|---|---|---|
| 已授權時點「檢查 root（su）」 | 「可以使用 root」，stdout 有 `uid=0` | ☐ |
| 未授權（或在管理器關掉）時點「檢查 root（su）」 | 「無法使用 root」，並顯示結束碼或錯誤訊息，不會卡住超過約 5 秒 | ☐ |
| 設定是 proot，啟動容器 | 不會跳出 su 授權，行為和原版相同 | ☐ |
| 改成 chroot，啟動容器並授權 | logcat 有 `Root available: true`、`chroot started`；`state` 檔是 `ready …` | ☐ |
| 改成「自動」，啟動容器 | 有 root 時用 chroot，和上一項相同 | ☐ |
| 在 root 管理工具拒絕授權，再用 chroot 啟動 | 出現「chroot 需要 root…改用 proot」，容器用 proot 正常啟動 | ☐ |
| 同上，但設定是「自動」 | 不提示，直接用 proot | ☐ |
| Magisk 的授權視窗出現後不理它 | 約 5 秒後改用 proot，不會卡住；之後再授權，下次啟動就會用 chroot | ☐ |

## 2. 容器裡的環境（chroot）

在終端機或桌面的終端機裡執行。

| 步驟 | 預期結果 | 結果 |
|---|---|---|
| `id` | uid 是 App 的 uid，名稱顯示為 tiny；群組含 `aid_inet`（3003） | ☐ |
| `pwd`、`echo $HOME $PATH $LANG` | 和 proot 下相同（由 `/.tiny.yaml` 的 `env -i` 決定） | ☐ |
| `ls -l /dev/null /dev/fd /dev/stdin /dev/shm` | 都存在；`/dev/shm` 可以寫入；log 沒有 `skip /dev/shm` 或 `missing in the private /dev` | ☐ |
| `python3 -c 'import multiprocessing as m; m.Lock(); print("ok")'` | 印出 `ok`（要用 `/dev/shm`；之前 chroot 下是 `FileNotFoundError`） | ☐ |
| `getent hosts deb.debian.org`、`curl -I https://deb.debian.org` | 可以解析和連線 | ☐ |
| `sudo ls`（沒有開「桌面 root 權限」時） | 顯示「chroot 後端不能使用 sudo」的提示，不會卡住 | ☐ |
| `echo x >> /etc/passwd` | 失敗（唯讀），rootfs 的 `/etc/passwd` 沒有被改 | ☐ |
| 在 `~/公共` 和 `/mnt/sdcard` 建立、刪除檔案 | 成功，Android 的檔案管理員看得到 | ☐ |
| `ps aux` | 只看得到 App uid 的程序，和 proot 下類似 | ☐ |
| 用 `time` 比較 proot 和 chroot 跑同一件事（例如 `apt-cache search a > /dev/null`） | chroot 明顯比較快 | ☐ |

## 3. 圖形、音訊與其他功能

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 自動啟動圖形介面 | 桌面正常顯示 | ☐ | ☐ |
| 關掉「自動啟動圖形介面」，容器開好後按選單的「進入圖形介面」 | 終端機出現圖形介面的啟動指令，幾秒後打開前端並顯示桌面；AVNC 不會出現 `No address associated with hostname` | ☐ | ☐ |
| 同上，啟動中連按兩次「進入圖形介面」 | 指令只送一次：桌面好了之後 `pgrep -c xfce4-session` 是 1（AVNC 另外看 `pgrep -c Xtigervnc` 也是 1） | ☐ | ☐ |
| 同上，桌面開好後回到 App 再按「進入圖形介面」 | 直接回到同一個桌面，終端機沒有再送指令 | ☐ | ☐ |
| 同上，容器還在啟動時就按（chroot 等 su 的時候比較容易按到） | 跟以前一樣只打開前端、不送指令；容器開好後再按一次會啟動桌面 | ☐ | ☐ |
| 同上，在「功能」頁把 AVNC 的指令暫時改成 `true`（按「儲存並退出」，不要送出），再按「進入圖形介面」 | 大約 15 秒後提示「圖形介面沒有在 15 秒內啟動…」，不打開前端；測完改回原本的指令 | ☐ | — |
| 開發人員選項打開「顯示更新頻率」，設定頁「桌面使用最高更新率」關著時顯示桌面，拖動視窗後停著不動 | 記下 Hz，和以前一樣由系統決定 | ☐ | ☐ |
| 打開「桌面使用最高更新率」，回到桌面做同樣的事 | 停著不動時也維持螢幕的最高更新率（Tab S9+ 是 120 Hz）；logcat 的 `DisplayRefresh` 有 `asking for … at 120.0 Hz`。三星「動態流暢度」是「標準」時沒有作用，這是正常的 | ☐ | ☐ |
| 開著設定時切回 App 主畫面、或切到別的 App | 那些畫面的更新率不受影響（只有前端的視窗會要求） | ☐ | ☐ |
| 再關掉設定，回到桌面 | logcat 有 `leaving the refresh rate to the system`，更新率回到系統決定 | ☐ | ☐ |
| 開啟瀏覽器、檔案管理員、終端機 | 正常開啟，沒有黑畫面或閃退 | ☐ | ☐ |
| 播放聲音 | 有聲音（`.tiny.audio`） | ☐ | ☐ |
| 麥克風（有啟用時） | 可以錄音（`.tiny.mic`） | ☐ | ☐ |
| 列印（有啟用時） | 可以送到 Android 列印 | ☐ | ☐ |
| GPU 加速（有啟用時） | 和 proot 下相同 | ☐ | ☐ |
| Firefox 開 `about:support`，看「沙箱」一段 | chroot：Seccomp-BPF 打勾，內容程序的沙箱等級大於 0；proot：和原本一樣（沒有沙箱） | ☐ | ☐ |
| Firefox 開著時在終端機執行 `tr '\0' '\n' < /proc/$(pgrep -o firefox)/environ \| grep MOZ_FAKE` | chroot 下沒有輸出（logcat 有 `Not passing to the chroot guest: MOZ_FAKE_NO_SANDBOX=1`）。有輸出的話，是映像檔在別處也設了它，請記下來 | ☐ | ☐ |

關掉自動啟動和最高更新率的這幾項改的是兩個後端共用的程式，proot 下也各測一次。

Android 核心通常沒有 SysV 共享記憶體，proot 的 `--sysvipc` 原本會模擬它。chroot 下沒有這個模擬，用 MIT-SHM 的程式可能出錯。遇到黑畫面或閃退時記下是哪個程式，並看 `adb logcat | grep avc` 有沒有 SELinux 拒絕的記錄（特別是 `untrusted_app` 連到 `magisk` 或 `su` 的 `connectto`）。

儲存感知功能（`--tiny-storage`）在 chroot 下不會運作：外接儲存只會掛載啟動時已經插著的裝置，熱插拔留到下一步。

## 4. 停止與清理

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 容器頁按退出 | 回到容器清單；`state` 檔變成 `stopped`；掛載數是 0 | ☐ | ☐ |
| 在容器的終端機輸入 `exit` | 終端機結束；`state` 是 `stopped`；掛載數是 0 | ☐ | ☐ |
| 在桌面開著程式時退出 | 程式都被結束（`su -c ps -A` 看不到容器裡的程序），掛載數是 0 | ☐ | ☐ |
| 退出後馬上重新啟動 | 正常啟動，沒有「已經掛載」之類的錯誤 | ☐ | ☐ |
| 執行中從最近使用的 App 滑掉或強制停止 App | 再次啟動正常；log 有 `found another supervisor`、`stopping the previous supervisor`，或 `sending SIGTERM to leftover processes`；之後只剩一組 guest | ☐ | ☐ |

### 重新啟動：不能留下上一次的容器

退出容器時 App 會等 supervisor 和舊的終端機都結束，才清掉 `tmp` 並重建環境；這段期間重新進入容器，會看到「正在等上一次的 chroot 容器停止」，等它做完才開始。supervisor 啟動時也會自己找出這個容器留下的其他 supervisor 和 chroot 裡的程序並結束它們。

每個情境做完、桌面出現之後，檢查下面四項。前三項在容器的終端機執行：

```bash
# 1. 只剩一組 guest：會看到 App 自己的 namespace 和容器的 namespace，容器的那一行只能有一個
readlink /proc/*/ns/mnt 2>/dev/null | sort | uniq -c
# 2. X server 只有一個在 LISTEN（00010000 是 listening socket 的旗標），應該是 1
grep '@/tmp/.X11-unix/X6' /proc/net/unix | grep -c ' 00010000 '
# 3. state 記錄的就是正在跑的這一組：guest 的 PPid 是 state 的第 2 欄，namespace 是第 4 欄
S=/data/data/com.fct.tc4/files/chroot/<容器代號>; cat $S/state
set -- $(cat $S/state); grep PPid /proc/$5/status; readlink /proc/$5/ns/mnt
# 4. log 有停止上一次的記錄
grep -E 'stop: |another supervisor|previous supervisor|leftover|state belongs' $S/log $S/log.1
```

| 情境 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 一般模式 → 設定開啟 root 維護模式 → 退出、重新進入（維護模式）→ 在 root 終端機輸入 `exit` → 退出 → 重新進入（一般模式） | 桌面正常；四項檢查都通過；`log.1` 或 `log` 有上一次的 `stop: done` | ☐ | ☐ |
| 同上，但在維護模式的 root 終端機還開著時就按退出 | 同上；擁有者修復照常完成（`owner-fix` 檔最後會消失） | ☐ | ☐ |
| 退出後立刻進入，桌面出現後立刻退出、再進入（連續兩次） | 可能出現「正在等上一次的 chroot 容器停止」；不會改用 proot；四項檢查都通過 | ☐ | ☐ |
| 執行中強制停止 App，再進入 | 新的 supervisor 清掉舊的（log 有 `found another supervisor` 或 `leftover`）；四項檢查都通過 | ☐ | ☐ |
| 從舊版 APK 更新上來時還有舊版的 supervisor 在跑 | 第一次啟動可能多等最多約 20 秒（log 有 `did not stop in 20 seconds, killing it`），之後正常 | ☐ | ☐ |

## 5. root 失效與重開機

| 步驟 | 預期結果 | 結果 |
|---|---|---|
| chroot 執行中，在 root 管理工具撤銷 App 的授權，再按退出 | 仍然會停止；logcat 有 `signalling the guest instead`；掛載數是 0。如果出現 `leaving it alone`，表示 App 讀不到 guest 的程序資訊，請記下 `adb logcat \| grep avc` 的內容 | ☐ |
| 撤銷授權後再啟動容器 | 出現「chroot 需要 root…改用 proot」，用 proot 正常啟動 | ☐ |
| 重開機（root 仍在）後啟動容器 | 正常用 chroot 啟動；前一次的 `state` 不影響這次 | ☐ |
| 重開機後 root 消失（例如臨時 root），再啟動容器 | 改用 proot，不會卡住 | ☐ |
| root 消失期間用 proot 進入桌面、建立檔案，之後 root 回來再用 chroot | 兩邊建立的檔案都能互相讀寫 | ☐ |

## 6. root 維護模式

| 步驟 | 預期結果 | 結果 |
|---|---|---|
| 設定頁點「root 維護模式」並確認 | 說明變成「下次啟動容器時會開啟 root 終端機」 | ☐ |
| 再點一次 | 取消預約，說明恢復 | ☐ |
| 預約後退出並重新啟動容器 | 只開終端機，提示 root 維護模式；`id` 是 uid 0；不啟動桌面 | ☐ |
| 維護模式中按選單的「進入圖形介面」（自動啟動圖形介面關著） | 不會把桌面的指令送進 root 終端機 | ☐ |
| 執行 `apt update && apt install -y sl`，再 `exit` | 顯示「正在把檔案擁有者改回 App」，終端機結束 | ☐ |
| 用 chroot 正常啟動，執行 `/usr/games/sl` | 可以執行；`find / -xdev \( -path /proc -o -path /sys -o -path /dev -o -path /data -o -path /mnt \) -prune -o -user 0 -print 2>/dev/null \| head` 只有 `/usr/share/fonts/androidm`（Android 字型的唯讀綁定）；開了桌面 root 權限時另外有 `/run/sshd`、`/run/tc4/sshd.pid` | ☐ |
| 改用 proot 啟動，執行同一個程式並寫入 `~` | 正常 | ☐ |
| 維護模式中強制停止 App，再用有 root 的狀態啟動 | logcat 有 `Giving … back to the app`，之後正常啟動 | ☐ |
| 沒有 root 時預約維護模式並啟動 | 提示「root 維護模式需要 root…改為正常啟動」，用原本的後端啟動 | ☐ |

## 7. 桌面 root 權限

設定頁的「桌面 root 權限（chroot）」預設關閉，開啟後下次啟動容器生效（只在 chroot 的一般模式）。supervisor 另外在私有的 namespace 裡跑一個 root 代理，桌面透過 `/run/tc4/request`（只有 App 的 uid 寫得進去）請它做事：開 root 終端機視窗，或確認只聽 `127.0.0.1:2222`、只收金鑰的 root sshd 在跑（`sudo` 和 `/run/tc4/root-shell` 經由它執行）。容器裡有 openssh-server 時，代理一啟動就開 sshd，沒有 `~/.ssh/id_ed25519` 時替桌面產生一把，並把主機金鑰寫進 `/etc/ssh/ssh_known_hosts2`。記錄在狀態目錄的 `log`（`agent:` 開頭）、`agent.log`（root 終端機的輸出）和 `sshd.log`。

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 開啟設定後重新啟動容器 | logcat 有 `with desktop root access`；log 有 `agent: ready`；`ls -l /run/tc4` 有 `request`（p 開頭）、`tc4-root`、`root-terminal`、`root-shell`；`echo $XDG_DATA_DIRS` 含 `/run/tc4/share`（`startxfce4` 會在最後再補一個 `/usr/share`） | ☐ | ☐ |
| 桌面的 `id` | 和沒開時一樣：App 的 uid、名稱是 tiny、群組含 `aid_inet` | ☐ | ☐ |
| 選單的「系統」裡有「Root 終端機」，點它（或執行 `/run/tc4/root-terminal`） | 開出一個終端機視窗；`id` 是 `uid=0(root)`；`echo $HOME` 是 `/root`。失敗時會顯示原因（例如容器裡沒有終端機程式） | ☐ | ☐ |
| 在 root 終端機輸入中文 | 記下能不能用輸入法（走 XIM）；不行的話貼上可以用 | ☐ | ☐ |
| 在 root 終端機 `apt update && apt install -y sl` | 成功；`getent passwd tiny` 顯示 rootfs 原本的 uid（1000），這是正常的 | ☐ | ☐ |
| 還沒裝 openssh-server 時，在桌面的終端機執行 `sudo ls` | 提示容器裡沒有 openssh-server，要到 root 終端機執行 `apt install openssh-server` | ☐ | ☐ |
| 在 root 終端機 `apt install -y openssh-server` | 成功。Debian 可能順便在 22 port 啟動它自己的 sshd：用 `ss -ltnp` 檢查（容器裡沒有 `ss` 時：`grep -i ':0016 ' /proc/net/tcp` 有 `0A` 狀態的行），有 `0.0.0.0:22` 的話執行 `/etc/init.d/ssh stop`（它會對外開放、可以用密碼登入） | ☐ | ☐ |
| 重新啟動容器，還沒用 sudo 前：`ss -ltn`（沒有 `ss` 時用 `grep -i ':08AE ' /proc/net/tcp`，2222 是十六進位 08AE）、`ls -l ~/.ssh`、`cat /etc/ssh/ssh_known_hosts2` | 2222 已經在聽（log 有 `agent: sshd … listening on 127.0.0.1:2222`）；`~/.ssh` 有 `id_ed25519`、`id_ed25519.pub`，擁有者是 tiny；`ssh_known_hosts2` 有 `[localhost]:2222,…` 開頭的幾行 | ☐ | ☐ |
| 桌面的終端機執行 `sudo id` | 馬上印出 `uid=0(root)`，不用等 sshd 啟動 | ☐ | ☐ |
| `ssh -p 2222 root@localhost` | 不會問要不要信任主機、不用密碼，直接進到 root 的 shell；`exit` 回來 | ☐ | ☐ |
| `ssh-keygen -t ecdsa -f ~/.ssh/id_ecdsa -N ''`，接著 `ssh -i ~/.ssh/id_ecdsa -p 2222 root@localhost id` | 不用重新啟動容器就能登入 | ☐ | ☐ |
| 再重新啟動一次 | `~/.ssh/id_ed25519` 沒有被換掉（`ssh-keygen -lf ~/.ssh/id_ed25519.pub` 一樣）；`ssh_known_hosts2` 沒有重複的行 | ☐ | ☐ |
| 進入後完全沒用 root（沒開 root 終端機、沒 sudo、沒 ssh root）就退出 | 不會出現「正在把以 root 建立的檔案改回 App」 | ☐ | ☐ |
| `cd /tmp && sudo pwd`、`sudo sh -c 'exit 3'; echo $?` | 印出 `/tmp`；結束碼是 3 | ☐ | ☐ |
| `sudo apt install -y cowsay`，中途按 Ctrl+C | 進度條正常顯示；Ctrl+C 能中斷 | ☐ | ☐ |
| `echo hi \| sudo tee /root/hi`、`sudo cat /root/hi > /tmp/out && od -c /tmp/out` | 寫入成功；`/tmp/out` 沒有 `\r` | ☐ | ☐ |
| `sudo -i`、`/run/tc4/root-shell` | 開出 root 的 shell，`exit` 回到 tiny | ☐ | ☐ |
| `sudo mkdir /opt/t && sudo cp /etc/hostname /opt/t/f`，接著不用 sudo：`echo x >> /opt/t/f && ls -ln /opt/t` | 每次 sudo 結束時終端機短暫顯示「正在把檔案擁有者改回 App」；不用 sudo 的寫入成功，`/opt/t` 和 `f` 的擁有者是 App 的 uid；log 有 `give-back: N file(s) given back to the app` | ☐ | ☐ |
| `time sudo true` | 記下秒數（大部分花在掃 rootfs 改回擁有者；第一次還要啟動 sshd） | ☐ | ☐ |
| 快捷指令的 OnlyOffice 或 WPS 安裝 | 成功，不會在 `patchelf`、`cp` 那一步出現 Permission denied | ☐ | ☐ |
| 開 root 終端機 `touch /opt/rt`，關掉視窗後在桌面 `ls -ln /opt/rt` | 幾秒內擁有者變成 App 的 uid | ☐ | ☐ |
| `ls -ldn /run/sshd /sdcard` | `/run/sshd` 仍然屬於 0（sshd 需要）；儲存空間沒有被改 | ☐ | ☐ |
| `sudo -u nobody id` | 提示只支援 root | ☐ | ☐ |
| `ss -ltn`（或 `grep -i ':08AE ' /proc/net/tcp`） | 2222 只聽 `127.0.0.1`（`/proc/net/tcp` 裡是 `0100007F:08AE`） | ☐ | ☐ |
| `sudo` 說 root 帳號被鎖住 | 在 root 終端機執行 `usermod -p '*' root` 後重試（只解除鎖定，不設密碼） | ☐ | ☐ |
| root 終端機和 `sudo` 用過之後退出容器 | 出現「正在把以 root 建立的檔案改回 App」（sudo 結束時大多已經改過，這裡是補漏）；logcat 有 `Owners after stopping: given back`；`owner-fix` 檔消失；`adb shell su -c "find /data/data/com.fct.tc4/<容器代號> -xdev ! -user <App 的 uid> \| head"` 沒有結果 | ☐ | ☐ |
| 接著馬上重新進入 | 可能出現「正在等上一次的 chroot 容器停止」，之後正常啟動 | ☐ | ☐ |
| 改用 proot 啟動，執行 `/usr/games/sl`，寫入 `~` | 正常 | ☐ | ☐ |
| root 終端機開著時直接退出，或強制停止 App 再進入 | root 終端機和 sshd 都被結束；第 4 節的四項檢查都通過；強制停止的情況下次啟動前會補做擁有者修復 | ☐ | ☐ |
| 關閉設定後重新啟動 | 選單沒有「Root 終端機」；沒有 `/run/tc4`；`sudo ls` 回到提示（提示裡多了「桌面 root 權限」） | ☐ | ☐ |
| 2222 被別的程式佔用時執行 `sudo id` | 顯示 `sshd exited: … Address already in use` 之類的原因，不會卡住 | ☐ | ☐ |

注意：開啟後，桌面上任何以 tiny 執行的程式（包含瀏覽器開的網頁所能利用的漏洞）都能經由 `/run/tc4` 取得整台裝置的 root。

## 8. 快捷鍵迴歸測試

chroot 沒有改到快捷鍵的程式碼，在 chroot 下快速確認 `doc/keyboard-capture-test.zh-TW.md` 的重點即可。

| 按鍵 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| Alt+Tab | Linux 切換視窗 | ☐ | ☐ |
| Super | 開啟 Linux 的選單 | ☐ | ☐ |
| Alt+F4 | 關閉 Linux 視窗，App 不會關閉 | ☐ | ☐ |
| Esc | Linux 收到 Esc，不會退出前端 | ☐ | ☐ |
| Ctrl+Alt+Shift+Z | 出現 Toast，暫停和恢復都正常 | ☐ | ☐ |
| 按住 Alt 切到別的 App 再切回來打字 | 不會卡鍵 | ☐ | ☐ |

## 開發機已經模擬過的部分

環境是 Debian 13 x86_64，以 root 在獨立的 mount namespace 裡執行，rootfs 用唯讀綁定的 `/usr` 組成。

| 項目 | 結果 |
|---|---|
| 轉換規則（JVM 單元測試 19 項，包含 tiny-computer/images 的模板、拿掉 `MOZ_FAKE_NO_SANDBOX`、加上 `XDG_DATA_DIRS`） | 通過 |
| supervisor：進入 namespace、掛載 `/proc` `/sys` `/dev`（overlay）`/dev/pts` 和各個綁定 | 通過 |
| 用 setpriv 以 uid 10226 和 3003、9997 群組執行；清掉 `LD_LIBRARY_PATH`；工作目錄 | 通過 |
| rootfs 沒有 setpriv 時改用 `chroot --userspec` | 通過 |
| 掛載點路徑含空白和中文；新建的目錄擁有者是 App 的 uid | 通過 |
| guest 讀得到終端機的 stdin | 通過 |
| guest 自己結束、或從外面送 SIGTERM：背景程序被結束，掛載全部卸載，`state` 是 `stopped` | 通過 |
| 維護模式以 root 執行；fix-owner 在 rootfs 底下還有掛載時拒絕，在 namespace 外把擁有者改回 | 通過 |
| 開機腳本（dash 和 busybox sh）：chroot 啟動、supervisor 失敗、沒有 su 三種情況 | 通過 |
| state 的解析和 `/proc/<pid>/stat` 啟動時間（JVM 單元測試 6 項，包含舊格式和被竄改的欄位） | 通過 |
| A 還在跑時直接啟動 B：B 找到 A 的 supervisor 並停掉；A 清理完時沒有蓋掉 B 的 state（log 有 `state belongs to`） | 通過 |
| B 的 supervisor 被 SIGKILL、guest 留著時啟動 C：C 清掉 root 目錄是 rootfs 的殘留程序 | 通過 |
| `stop <pid> <啟動時間>`：停掉 supervisor 和 guest，state 是 `stopped <pid> <啟動時間>`；啟動時間不符時不會針對那個 pid，舊格式的 state 標成 `stopped` | 通過 |
| 維護模式和 fix-owner（改版後重測） | 通過 |
| 桌面 root 權限：root 代理在自己的 namespace 卸掉對應過的 passwd、group，桌面仍看到對應過的版本 | 通過 |
| `sudo`（以 uid 10226 執行）：root 帳號鎖住時提示；`id` 是 root；保留工作目錄、`DISPLAY`、引號、結束碼；`-i`、`-s`、`-u root`、`-u nobody`、從 stdin 讀；`root-shell` 有 pty；sshd 只啟動一次 | 通過 |
| root 終端機：容器裡沒有終端機程式時回報原因 | 通過 |
| 停止時結束 root 代理和 sshd；supervisor 被 SIGKILL 後，下一次啟動清掉舊的代理和 sshd | 通過 |
| fix-owner 改回 rootfs、`/tmp`、`/run` 裡 root 建立的檔案（含 sshd 主機金鑰），App 資料目錄以外的目錄不碰 | 通過 |
| 代理一啟動就開 sshd：桌面金鑰以 App 的身分寫進 `~/.ssh`、主機清單寫進 `ssh_known_hosts2`、主機金鑰改回 App；sshd 拿不到代理的 FIFO；桌面直接 `ssh root@localhost`、`ssh root@127.0.0.1` 不問信任；新加的 ecdsa 金鑰不重新啟動就能用；重新啟動不換金鑰、主機清單不重複；用過 root 才標記擁有者修復，沒用過或關掉設定後不標記 | 通過 |
| sudo、`root-shell` 結束後馬上改回擁有者：rootfs、`/tmp`、`/run` 裡 root 建立的檔案和被 chown 成 root 的檔案都改回，之後不經 sudo 改得動；`/run/sshd` 留給 root；綁定進容器的儲存空間和 `/data` 不碰；結束碼照樣傳回；沒有留下掛載 | 通過 |
| 用實機的條件（PATH 是 rootfs 裡不存在的目錄，像 Android 的 `/system/bin`）啟動：`ssh_known_hosts2` 寫得出來、主機金鑰改回 App、桌面直接 `ssh root@localhost` 可以登入（修正前重現出實機的 `cannot write /etc/ssh/ssh_known_hosts2`） | 通過 |
| `/dev` 像 Android 一樣沒有 `shm`、`fd`、`stdin` 時：這些先放進 overlay 的上層再掛載；`/dev/shm` 綁到 tmp；`multiprocessing.Lock` 可以用 | 通過 |

只有實機能確認的：Android 的 mksh、Magisk 和 KernelSU 的 su（mount namespace 模式、終端機）、`runcon` 切換 SELinux 層級、Android `/dev` 的 overlay（在掛好的 overlay 裡建目錄為什麼會失敗，原因還沒確認）、`/proc` 的 hidepid、FUSE 儲存空間、兩個前端的 socket 連線、App 的介面和提示；桌面 root 權限的 FIFO（App 建立的 SELinux 標籤）、root 終端機連到 X 和輸入法、關掉 root 終端機後改回擁有者、Android 上改回擁有者要花多久、Android 上的 sshd（Debian 的 openssh-server、`/proc/net/tcp` 讀不讀得到）。
