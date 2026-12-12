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

要看用的是哪一種 SELinux 層級和身分，在容器的終端機執行 `id` 和 `cat /proc/self/attr/current`。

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
| `ls -l /dev/null /dev/fd /dev/shm` | 都存在；`/dev/shm` 可以寫入 | ☐ |
| `getent hosts deb.debian.org`、`curl -I https://deb.debian.org` | 可以解析和連線 | ☐ |
| `sudo ls` | 顯示「chroot 後端不能使用 sudo」的提示，不會卡住 | ☐ |
| `echo x >> /etc/passwd` | 失敗（唯讀），rootfs 的 `/etc/passwd` 沒有被改 | ☐ |
| 在 `~/公共` 和 `/mnt/sdcard` 建立、刪除檔案 | 成功，Android 的檔案管理員看得到 | ☐ |
| `ps aux` | 只看得到 App uid 的程序，和 proot 下類似 | ☐ |
| 用 `time` 比較 proot 和 chroot 跑同一件事（例如 `apt-cache search a > /dev/null`） | chroot 明顯比較快 | ☐ |

## 3. 圖形、音訊與其他功能

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 自動啟動圖形介面 | 桌面正常顯示 | ☐ | ☐ |
| 開啟瀏覽器、檔案管理員、終端機 | 正常開啟，沒有黑畫面或閃退 | ☐ | ☐ |
| 播放聲音 | 有聲音（`.tiny.audio`） | ☐ | ☐ |
| 麥克風（有啟用時） | 可以錄音（`.tiny.mic`） | ☐ | ☐ |
| 列印（有啟用時） | 可以送到 Android 列印 | ☐ | ☐ |
| GPU 加速（有啟用時） | 和 proot 下相同 | ☐ | ☐ |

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
| 執行 `apt update && apt install -y sl`，再 `exit` | 顯示「正在把檔案擁有者改回 App」，終端機結束 | ☐ |
| 用 chroot 正常啟動，執行 `/usr/games/sl` | 可以執行；`find / -xdev -user 0 2>/dev/null | head` 沒有結果 | ☐ |
| 改用 proot 啟動，執行同一個程式並寫入 `~` | 正常 | ☐ |
| 維護模式中強制停止 App，再用有 root 的狀態啟動 | logcat 有 `Giving … back to the app`，之後正常啟動 | ☐ |
| 沒有 root 時預約維護模式並啟動 | 提示「root 維護模式需要 root…改為正常啟動」，用原本的後端啟動 | ☐ |

## 7. 快捷鍵迴歸測試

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
| 轉換規則（JVM 單元測試 15 項，包含 tiny-computer/images 的模板） | 通過 |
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

只有實機能確認的：Android 的 mksh、Magisk 和 KernelSU 的 su（mount namespace 模式、終端機）、`runcon` 切換 SELinux 層級、Android `/dev` 的 overlay、`/proc` 的 hidepid、FUSE 儲存空間、兩個前端的 socket 連線、App 的介面和提示。
