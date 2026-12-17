小小容器的 Debian 13 XFCE **繁體中文版**，由 [`image/`](https://github.com/ItzMrShrimp/tiny_container/tree/debian-image/image) 的腳本從 [tiny-computer/images](https://github.com/tiny-computer/images) 的 xfce-zh（`260808`）自動改成。

**和 xfce-zh 不同的地方**
- 語言 zh_TW.UTF-8、時區 Asia/Taipei、Firefox 繁中語言包、Noto CJK 字型（台灣字形）；快捷指令的名稱和說明轉成繁體
- Adwaita 暗色（GTK 3、GTK 4、視窗框、圖示），桌布換成夜晚版
- 應用程式選單按鈕顯示 Debian 標誌（原本是缺圖示）
- 開「高解析度支援」時，游標和新酷音的選字視窗也會一起放大
- 修好「圖形加速」的「Turnip + Zink 加速」在 AVNC 下 OpenGL 程式全部打不開的問題（加上 `LIBGL_KOPPER_DRI2=1`）
- 同一個選項和「啟用 DRI3 的 Turnip + Zink 加速」（給 Termux:X11 用）都加上 `MOZ_WEBRENDER=1`，Firefox 改用 GPU 合成畫面，看影片不再大量掉幀
- 修好在桌面開 Claude Desktop 等程式時，整個桌面停住、只剩滑鼠能動的問題（桌面改用 `setsid` 啟動，脫離 App 的終端機）
- 輸入法：新酷音取代 rime（拼音），字庫補上 ㄇㄛ˙（麼）等 5 個讀音
- 預裝 openssh-server（chroot 後端開「桌面 root 權限」後 sudo 就能用），主機金鑰在你的手機上第一次用到時才產生
- 在檔案管理員雙擊 `.deb` 會開終端機用 `sudo apt install` 安裝
- APT 來源改成 deb.debian.org；修掉 `_apt` 沙箱警告和 mandb 的權限錯誤
- 家目錄的下載、文件、音樂、圖片、影片資料夾用繁體名稱（Android 的對應資料夾也綁定到這些名稱）

**安裝**：下載 `.tar.zst`，在小小容器選擇它匯入。容器代號是 `xfcetw`，不會蓋掉原本的 `xfce` 容器；已經匯入過 `xfcetw` 的話，匯入時會先刪掉它，記得先備份。預設帳號 tiny、密碼 tiny（root 也是 tiny）。
