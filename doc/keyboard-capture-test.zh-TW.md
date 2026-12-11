# 攔截系統快捷鍵：實機測試清單

適用：One UI 8.5 三星平板 + 實體鍵盤。AVNC 和 Termux:X11 都要測。

## 準備

1. **先備份容器資料。** 自己編譯的 debug 版和正式版簽章不同，不能直接覆蓋安裝；移除正式版會連同容器一起刪掉。有第二台裝置的話，用那台測最安全。
2. 安裝 `app/build/outputs/apk/debug/app-debug.apk`，裝好容器並進入桌面。
3. 設定頁確認「攔截系統快捷鍵」是開啟的。
4. 在 Linux 終端機執行 `xev -event keyboard`，可以直接看到收到哪些按鍵。會被桌面環境攔走的組合（例如 Alt+Tab），看桌面的反應即可。

要看用的是哪一種攔截方式，接電腦執行 `adb logcat -s KeyboardCapture`：

- `Native keyboard capture: true`：Android 原生 API
- `Samsung meta key capture: true`：三星介面

## 1. 快捷鍵

每一項都應該由 Linux 反應，Android 不應該有動作。

| 按鍵 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| Alt+Tab | Linux 切換視窗 | ☐ | ☐ |
| 按住 Alt 連按 Tab | 選取框逐一移動，放開 Alt 才切換 | ☐ | ☐ |
| Alt+Shift+Tab | 反方向切換 | ☐ | ☐ |
| Super | 開啟 Linux 的選單（依桌面設定） | ☐ | ☐ |
| Super+D | 顯示 Linux 桌面（依桌面設定） | ☐ | ☐ |
| Alt+F4 | 關閉 Linux 視窗，App 不會關閉 | ☐ | ☐ |
| Esc | Linux 收到 Esc，不會退出前端 | ☐ | ☐ |
| Ctrl+Space | fcitx5 切換輸入法 | ☐ | ☐ |
| Shift+Space | Linux 收到，三星鍵盤不切換語言 | ☐ | ☐ |
| PrtSc | Linux 截圖，Android 不截圖 | ☐ | ☐ |

## 2. 不會卡鍵

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 切到別的 App 再切回來，打幾個字 | 正常輸入，不會變成 Alt 組合鍵 | ☐ | ☐ |
| 按住 Alt，用觸控切到別的 App，放開 Alt，再切回來打字 | 同上 | ☐ | ☐ |
| 按住 Alt，拉下通知欄，放開 Alt，收起通知欄再打字 | 同上 | ☐ | ☐ |

## 3. 臨時切換

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 按 Ctrl+Alt+Shift+Z | 出現 Toast，表示已停用 | ☐ | ☐ |
| 再按 Alt+Tab | 由 Android 切換 App | ☐ | ☐ |
| 切回來，再按一次 Ctrl+Alt+Shift+Z | 出現 Toast，Alt+Tab 又回到 Linux | ☐ | ☐ |

## 4. 關掉設定

在設定頁關閉後，重新進入圖形介面。

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| Alt+Tab | 和原版相同，由 Android 處理 | ☐ | ☐ |
| Ctrl+Alt+Shift+Z | 沒有 Toast，按鍵照常送進 Linux | ☐ | ☐ |

三星裝置上，原版 AVNC 連線後本來就會攔截 Super 鍵，所以關掉設定後 Super 仍可能進入 Linux，這是原版行為。

## 5. 其他輸入與畫面

| 步驟 | 預期結果 | AVNC | X11 |
|---|---|---|---|
| 用螢幕鍵盤打英文和中文 | 和原版相同 | ☐ | ☐ |
| 用前端工具列的 Esc、Tab、Ctrl 等按鍵 | 和原版相同 | ☐ | ☐ |
| 在 AVNC 工具列的文字框用實體鍵盤打字 | 字出現在文字框，可用 Android 輸入法 | ☐ | 不適用 |
| 全螢幕、旋轉、DeX 視窗縮放 | 畫面位置和大小和原版相同 | ☐ | ☐ |
| 用 fcitx5 打注音 | 正常組字和選字 | ☐ | ☐ |

## 模擬器已經測過的部分

環境是 Android 16 QPR2（API 36.1）模擬器，用核心層注入鍵盤事件。

| 項目 | AVNC | X11 |
|---|---|---|
| 第 1 節的全部按鍵 | 通過，連到真的 TigerVNC，看 X 端收到的事件 | 通過，但只確認前端送出的按鍵正確 |
| 按住 Alt 時切到別的 App | 通過 | 通過 |
| 第 3 節 | 通過 | 切換通過，沒有確認 Toast |
| 關掉設定後和原版比對 | 一致 | 一致，只有重複送出的放開事件數量偶爾不同 |

X11 沒有接上真的 X server，因為 App 內建的 X server 在 x86_64 模擬器上無法啟動，測試時用假的接收端代替。

只有實機能確認的：三星介面的備援、DeX、畫面版面、fcitx5 組字、通知欄。
