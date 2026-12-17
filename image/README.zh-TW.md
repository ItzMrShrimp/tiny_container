# Debian 13 XFCE 繁體中文映像檔

這個資料夾的腳本把 [tiny-computer/images](https://github.com/tiny-computer/images) 的 xfce-zh 映像檔改成繁體中文版，給小小容器匯入。App 本身的程式碼不受影響。

## 怎麼建置

推送到 `debian-image` 分支（改到 `image/` 或 workflow 時）會自動執行 `.github/workflows/build-image.yml`：

1. 在 GitHub 的 arm64 機器（`ubuntu-24.04-arm`）下載 xfce-zh（`build.sh` 的 `SRC_URL`）。
2. 解開後 chroot 進去，以 root 執行 `customize.sh`。
3. 用 `tiny_yaml.py` 改 `/.tiny.yaml`。
4. 照原本的格式打包（`.tiny.yaml` 在最前面；頂層只有原本有的項目，`proc`、`sys` 只放 proot 用的假檔案），壓成 `.tar.zst`。
5. 放到這個 repo 的 Releases，標成預先發行版，附 sha256。

建置大約要 30～60 分鐘。也可以在 Actions 頁面手動執行（只有 workflow 在預設分支上時才看得到按鈕）。fork 第一次用 Actions 時，GitHub 可能要你先在 Actions 頁面按一次啟用。

## 改了什麼

| 項目 | 做法 | 檔案 |
|---|---|---|
| 語言、時區 | 產生 zh_TW.UTF-8，`/etc/default/locale`；Asia/Taipei；`user-dirs.locale` 寫 zh_TW，登入時不會問要不要改資料夾名稱 | `customize.sh` |
| 啟動語言 | `/.tiny.yaml` 啟動和匯出指令的 `LANG=zh_CN.UTF-8` 改成 `zh_TW.UTF-8` | `tiny_yaml.py` |
| 容器代號 | `xfce` 改成 `xfcetw`，名稱「Debian 13 XFCE 繁體中文」。App 匯入同一個代號時會先刪掉舊容器，換掉才能並存；代號只能用英文字母和數字 | `tiny_yaml.py` |
| 快捷指令 | 名稱和說明用 OpenCC（s2twp）轉成繁體，指令本身不動 | `tiny_yaml.py` |
| 家目錄資料夾 | 下载、文档、音乐、图片、视频改成 xdg-user-dirs 的 zh_TW 名稱：下載、文件、音樂、圖片、影片（`user-dirs.dirs`，以及 `/.tiny.yaml`「常用資料夾掛載」綁定 Android 資料夾的目的地）。已經匯入的容器不受影響 | `customize.sh`、`tiny_yaml.py` |
| 字型 | 加裝 fonts-noto-cjk；繁體中文優先用 Noto CJK TC | `files/etc/fonts/conf.d/43-tc4-noto-tc.conf` |
| Firefox | zh-CN 語言包換成 zh-TW | `customize.sh` |
| 主題 | tiny 的 xsettings 改成 Adwaita-dark、Adwaita 圖示，xfwm4 改成 Default（跟著 GTK 顏色）；GTK 4／libadwaita 用 gsettings 的 `color-scheme=prefer-dark`（系統預設值和 tiny 自己的 dconf 都寫）；桌布換成夜晚版；應用程式選單按鈕原本的 `distributor-logo-debian` 只有 Fluent 圖示主題有，改成直接指定 desktop-base 的 Debian 標誌 | `customize.sh`、`files/usr/share/glib-2.0/schemas/90_tc4-tw.gschema.override` |
| 高解析度 | 「高解析度支援」選項原本只放大 GTK 和 Qt（`GDK_SCALE=2`、`QT_FONT_DPI=192`），另外加上 `XCURSOR_SIZE=48`（游標）和 `FCITX_CONFIG_DIRS`：fcitx5 多讀一份字型兩倍大的 `classicui.conf`，選字視窗和切換輸入法的提示跟著放大。沒有改 `Xft.dpi`，因為 xsettings 沒設 DPI 時 GTK 也會讀它，會放大成四倍。已經匯入的容器要自己在選項的環境變數加上這兩行，並放一份同樣的 `classicui.conf` | `tiny_yaml.py`、`files/usr/share/tc4/hidpi/fcitx5/conf/classicui.conf` |
| 圖形加速 | 「Turnip + Zink 加速」（沒有 DRI3，給 AVNC 用）加上 `LIBGL_KOPPER_DRI2=1`。映像檔的 Mesa 指定 zink 時要求 X server 的 DRI3 和 Present 都是 1.2 以上，Xtigervnc 不符合，原本開了這個選項 OpenGL 程式會全部打不開。加了以後 EGL 會把自己回報成軟體裝置，Firefox 因此改用 CPU 合成畫面、影片大量掉幀，所以再加上 `MOZ_WEBRENDER=1` 強制硬體 WebRender。「啟用 DRI3 的 Turnip + Zink 加速」（給 Termux:X11 用）也加上 `MOZ_WEBRENDER=1`：Termux:X11 的 DRI3 給不出裝置，Firefox 一樣判定沒有 GPU。已經匯入的容器要自己在選項的環境變數加上這幾行 | `tiny_yaml.py` |
| 桌面啟動 | AVNC、Termux:X11 的指令把 `startxfce4 > /dev/null 2>&1 &` 改成 `setsid startxfce4 < /dev/null > /dev/null 2>&1 &`。上游把桌面放在 App 終端機的背景，桌面裡有程式跑互動式 bash 時（例如 Claude Desktop 啟動時讀環境變數），bash 會對整個桌面送 SIGTTIN，桌面全部停住、只剩滑鼠能動。stdin 改成 `/dev/null` 是因為脫離終端機以後讀它不會再被停住，會搶走 App 終端機的輸入。這個 fork 的 App（`chroot-backend`）會在容器啟動時自動替已經匯入的容器換掉這一行 | `tiny_yaml.py` |
| 輸入法 | 移除 fcitx5-rime 和 rime、libime 的資料，裝 fcitx5-chewing，tiny 的 fcitx5 預設新酷音 | `customize.sh` |
| ㄇㄛ˙ | Debian trixie 的 libchewing 0.9.1 字庫沒有「麼 ㄇㄛ˙」，打 ㄇㄛ 再按 ˙ 注音會整個消失。用 `chewing-cli` 匯出字庫，補上新版 libchewing-data 多出的 5 個讀音（`chewing-extra.src`）後重建；用 `dpkg-divert` 保護，之後更新套件不會被蓋掉 | `customize.sh`、`chewing-extra.src`、`check_chewing.py` |
| sudo | 預裝 openssh-server，chroot 後端開「桌面 root 權限」後 sudo 就能用（proot 本來就能免密碼 sudo）。刪掉建置時產生的主機金鑰，每台手機各自產生；Debian 自己的 sshd 只聽本機、不收密碼 | `customize.sh`、`files/etc/ssh/sshd_config.d/tc4.conf` |
| 安裝 .deb | 雙擊 `.deb` 開終端機執行 `sudo apt install`（預設程式，gdebi 留在「開啟方式」裡） | `files/usr/local/bin/tc4-install-deb`、`files/usr/share/applications/tc4-install-deb.desktop`、`files/etc/xdg/mimeapps.list` |
| APT | 來源改成 deb.debian.org；`APT::Sandbox::User "root"`（chroot 下 `_apt` 寫不進下載目錄）；關掉 man-db 自動更新（chroot 下出錯，手機上也很慢） | `customize.sh`、`files/etc/apt/apt.conf.d/99tc4-sandbox` |

`customize.sh` 最後會檢查語言、套件、字庫，並用 libchewing 實際打 ㄇㄛ˙，任何一項不對就讓建置失敗。

## 沒有改的

- 「桌面」「模板」「公共」「照片」：簡繁相同，名稱不變。
- 快捷指令的內容（例如安裝軟體用的中國鏡像）。
- 帳號和密碼：tiny／tiny，root 也是 tiny（和原本的映像檔一樣）。

## 實機測試清單

| 步驟 | 預期結果 | proot | chroot |
|---|---|---|---|
| 匯入 `.tar.zst` | 出現「Debian 13 XFCE 繁體中文」，原本的 xfce 容器還在 | ☐ | ☐ |
| 進入桌面 | 選單、Thunar 是繁體中文；視窗、面板是暗色；`locale` 是 zh_TW.UTF-8；`date` 是台灣時間 | ☐ | ☐ |
| Firefox | 介面是繁體中文；中文網頁的字形是台灣標準（例如「骨」） | ☐ | ☐ |
| 輸入法：Ctrl+空白切到新酷音，打 ㄇㄛ˙ | 出現「麼」，注音不會消失；打 ㄕㄣˊ ㄇㄜ˙ 出現「什麼」 | ☐ | ☐ |
| 輸入法選單 | 只有鍵盤和新酷音，沒有 rime 或拼音 | ☐ | ☐ |
| 終端機 `sudo apt update` | proot：直接執行。chroot：沒開「桌面 root 權限」時顯示提示；開了以後直接執行，沒有 `_apt` 警告和 mandb 錯誤 | ☐ | ☐ |
| 下載一個 `.deb`，在 Thunar 雙擊 | 開出終端機執行 `sudo apt install`，結束後按 Enter 關閉；裝好的程式能開 | ☐ | ☐ |
| `ls /etc/ssh/ssh_host_*` | 第一次 sudo（chroot）之前沒有；之後有，而且和別台手機不同 | ☐ | ☐ |
| 快捷指令 | 名稱和說明是繁體；「檢查軟體包更新並升級」能執行 | ☐ | ☐ |
| 開 Claude Desktop（或其他會跑 `bash -i` 的程式），再在終端機執行 `ps -eo pid,tty,stat,args \| grep -E 'xfce4-session\|xfwm4'` | 桌面不會停住；TTY 是 `?`，STAT 不是 T 開頭 | ☐ | ☐ |
