# AVNC 掃描碼評估報告

評估 AVNC 改用 QEMU Extended Key Event（在 keysym 之外附上 XT 掃描碼，由 Linux 端的 fcitx5 組字）的可行性。只評估，沒有實作。

## 結論

**這個擴充現在就在運作，AVNC 和 libvncclient 都不用改。** 掃描碼已經一路送到 TigerVNC，只是 TigerVNC 預設不採用，改用 keysym 反查鍵碼。要讓它採用，在容器的 Xtigervnc 指令加一個參數就好：

```
-RawKeyboard=1
```

建議先維持現狀。用美式配置時，開不開的結果相同，中文組字也不靠這個參數。遇到鍵位對不上時再開。

## 各環節現況

| 環節 | 支援 | 依據 |
|---|---|---|
| AVNC | 已送出掃描碼 | `KeyHandler.kt:206` 把 Android 掃描碼轉成 XT 碼；`native-vnc.cpp:451` 優先呼叫 `SendExtendedKeyEvent`，伺服器不支援才退回 `SendKeyEvent` |
| libvncclient | 已支援 | `rfbclient.c:1455` 宣告 `rfbEncodingQemuExtendedKeyEvent`，`rfbclient.c:1776` 送出訊息 |
| TigerVNC | 已支援，但預設不採用 | `RawKeyboard` 預設關閉 |

容器範例（`tiny-computer/images`）用的是 Debian trixie 的 `Xtigervnc`。我用 trixie 的 TigerVNC 1.15.0 套件測試，沒有解開實際發布的容器映像檔來核對版本。

## 測試結果

模擬器裡的 AVNC 連到 Xtigervnc 1.15.0，看伺服器的記錄：

| 按鍵來源 | `RawKeyboard` 關閉（預設） | `RawKeyboard=1` |
|---|---|---|
| 實體鍵盤按空白鍵 | 收到 `0x0039 / XK_space`，用 keysym 反查鍵碼 | 收到 `0x0039 / XK_space`，直接用掃描碼（`raw keycode 65`） |
| 沒有掃描碼的輸入（模擬螢幕鍵盤輸入 h） | 用 keysym | 收到 `0x0000 / XK_h`，自動退回 keysym，輸入正常 |

`RawKeyboard=1` 時，a、Shift+a、Shift+2、PrtSc、Alt+Shift+Tab、Ctrl+Space 在 X 端的結果都正確。

## 和 fcitx5 的關係

fcitx5 處理的是 X 的按鍵事件，兩種模式都會產生，所以打注音、切換輸入法不需要 `RawKeyboard`。真正影響組字的是按鍵有沒有先被 Android 輸入法吃掉，這次的快捷鍵攔截已經處理。

沒有實際安裝 fcitx5 測試組字，這一項在實機測試清單裡。

## 開啟 `RawKeyboard` 的取捨

- **好處**：鍵位完全由 Linux 的鍵盤配置決定，不受 Android 的配置影響。適合非美式鍵盤，或 Linux 端要用 Dvorak 等配置的人。
- **代價**：Linux 的鍵盤配置必須和實體鍵盤相符，否則符號會錯位。原本由 keysym 自動修正的情況，會變成使用者要自己設定。

## 要開啟的話

| 做法 | 改動 | 影響範圍 |
|---|---|---|
| 使用者自己改 `/.tiny.yaml` | Xtigervnc 指令加 `-RawKeyboard=1` | 只有自己的容器 |
| 改容器範例 | `tiny-computer/images` 的兩份 `*.tiny.yaml` 各加一個參數 | 之後新做的容器 |
| 改 AVNC 或 libvncclient | 不需要 | 無 |
