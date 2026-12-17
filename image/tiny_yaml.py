#!/usr/bin/env python3
# tiny_yaml.py -- This file is part of tiny_container (GPL-3.0-or-later).
#
# 把 xfce-zh 映像檔的 /.tiny.yaml 改成繁體中文版：
#   - code 換成 xfcetw（App 匯入同一個 code 時會先刪掉舊容器，換掉才能和原本的容器並存；
#     App 的代號只收英文字母和數字，有連字號的話匯入時會被要求改名）
#   - 啟動、匯出指令和選項裡的 LANG=zh_CN.UTF-8 改成 zh_TW.UTF-8
#   - 綁定到家目錄的 Android 資料夾（/home/tiny/图片 等）改成繁體名稱，和 customize.sh 一樣
#   - 沒有 DRI3 的「Turnip + Zink 加速」選項加上 LIBGL_KOPPER_DRI2=1 和 MOZ_WEBRENDER=1（見 ZINK_SW_ENV）
#   - 「啟用 DRI3 的 Turnip + Zink 加速」選項加上 MOZ_WEBRENDER=1（見 FORCE_WEBRENDER）
#   - 「高解析度支援」選項連游標和 fcitx5 的選字視窗也放大（見 HIDPI_ENV）
#   - AVNC、Termux:X11 的桌面用 setsid 啟動，脫離 App 的終端機（見 DESKTOP_OLD）
#   - 所有 name、description 用 OpenCC（s2twp）轉成繁體；指令本身不動
#
# 用法：tiny_yaml.py 輸入 輸出

import sys

import opencc
import yaml

CODE = "xfcetw"
NAME = "Debian 13 XFCE 繁體中文"
NOTE = "繁體中文、Adwaita 暗色、新酷音輸入法。"
LANG_FROM = "LANG=zh_CN.UTF-8"
LANG_TO = "LANG=zh_TW.UTF-8"
TEXT_KEYS = ("name", "description")
# xdg-user-dirs 的 zh_TW 翻譯；桌面、模板、公共和 DCIM 用的照片簡繁相同
HOME_DIRS = {"下载": "下載", "文档": "文件", "音乐": "音樂", "图片": "圖片", "视频": "影片"}
# 沒有 DRI3 的 Turnip + Zink（給 AVNC 用）。映像檔的 Mesa 指定 zink 時要求 X server 的 DRI3 和 Present
# 都是 1.2 以上（src/glx/glxext.c），Xtigervnc 不符合，GLX 直接失敗（"DRI3 not available"），
# OpenGL 程式全部打不開；LIBGL_KOPPER_DRI2=1 跳過這個檢查（2026-12-14 實機驗證）
ZINK_SW_ENV = ("MESA_LOADER_DRIVER_OVERRIDE=zink", "MESA_VK_WSI_DEBUG=sw")
KOPPER_DRI2 = "LIBGL_KOPPER_DRI2=1"
# 加了 LIBGL_KOPPER_DRI2 以後，Mesa 的 EGL 把自己回報成軟體裝置（EGL_MESA_device_software），
# Firefox 啟動時的 glxtest 因此判定沒有 GPU，畫面改用 CPU 合成（WebRender (Software)），影片大量掉幀。
# MOZ_WEBRENDER=1 強制硬體 WebRender，效果和 about:config 的 gfx.webrender.all 一樣（2026-12-14 實機驗證）。
# 有 DRI3 的 Zink 選項（給 Termux:X11 用）也一樣：Termux:X11 的 DRI3 給不出裝置（Mesa 印出
# "DRI3 error: Could not get DRI3 device"），EGL 雖然還是在 Turnip 上算圖，glxtest 卻記成
# MESA_ACCELERATED FALSE，所以只加 MOZ_WEBRENDER=1，不加 LIBGL_KOPPER_DRI2（2026-12-17 實機驗證）
FORCE_WEBRENDER = "MOZ_WEBRENDER=1"
# 「高解析度支援」選項（env 有 GDK_SCALE=2）只放大 GTK 和 Qt。游標由 libXcursor 決定大小，
# XCURSOR_SIZE 比 X 資源優先；fcitx5 的選字視窗自己畫，字的大小只看 X 資源的 Xft.dpi。
# 不改 Xft.dpi 是因為 xsettings 沒設 DPI 時 GTK 也會讀它，GTK 會變成四倍大（本機 GTK 3.24 測過）；
# 改用 fcitx5 自己的 FCITX_CONFIG_DIRS 多讀一份字型兩倍大的 classicui.conf（files/usr/share/tc4/hidpi）
HIDPI_MARK = "GDK_SCALE=2"
HIDPI_ENV = ("XCURSOR_SIZE=48", "FCITX_CONFIG_DIRS=/usr/share/tc4/hidpi/fcitx5:/etc/xdg/fcitx5")
HIDPI_NOTE = "游標和輸入法的選字視窗也會一起放大。"
# 上游的 AVNC、Termux:X11 指令在 App 終端機的互動式 bash 裡把桌面放到背景，桌面的程式全在同一個
# 背景 process group，控制終端機是 App 的終端機。桌面裡有程式跑 bash -i 時（例如 Claude Desktop
# 啟動時用 bash -l -i -c 讀環境變數），互動式 bash 發現自己不在前景，就對整個 process group 送
# SIGTTIN，桌面全部停住，只剩滑鼠能動（2026-12-17 實機查到）。setsid 讓桌面在自己的 session 執行；
# 脫離以後讀終端機不會再被停住，所以 stdin 也改成 /dev/null，免得搶走 App 終端機的輸入。
# 停止容器不靠終端機：proot 的 SIGQUIT 會結束所有 tracee，chroot 的 supervisor 依 namespace 找程序。
# App 也會在容器啟動時把既有容器的這一行換掉（DesktopSessionMigration.kt）
DESKTOP_OLD = "startxfce4 > /dev/null 2>&1 &"
DESKTOP_NEW = "setsid startxfce4 < /dev/null > /dev/null 2>&1 &"
DESKTOP_FEATURES = ("avnc", "x11")

conv = opencc.OpenCC("s2twp")


def options(node):
    """所有 type: option 的項目，包括資料夾裡的"""
    if isinstance(node, dict):
        if node.get("type") == "option":
            yield node
        for v in node.values():
            yield from options(v)
    elif isinstance(node, list):
        for v in node:
            yield from options(v)


def fix(value, key=None):
    if isinstance(value, dict):
        return {k: fix(v, k) for k, v in value.items()}
    if isinstance(value, list):
        return [fix(v) for v in value]
    if isinstance(value, str):
        if key in TEXT_KEYS:
            return conv.convert(value)
        value = value.replace(LANG_FROM, LANG_TO)
        for old, new in HOME_DIRS.items():
            value = value.replace("/home/tiny/" + old, "/home/tiny/" + new)
        return value
    return value


def main(src, dst):
    with open(src, encoding="utf-8") as f:
        data = yaml.safe_load(f)
    if not isinstance(data, dict) or "boot_command" not in data:
        sys.exit("%s does not look like a .tiny.yaml" % src)
    old = yaml.safe_dump(data, allow_unicode=True)
    data = fix(data)
    data["code"] = CODE
    data["name"] = NAME
    data["description"] = "%s\n%s" % (data.get("description", "").rstrip(), NOTE)
    zink = zink_dri3 = 0
    for option in options(data):
        env = option.get("env")
        if not isinstance(env, list) or ZINK_SW_ENV[0] not in env:
            continue
        if ZINK_SW_ENV[1] in env:
            env.extend(e for e in (KOPPER_DRI2, FORCE_WEBRENDER) if e not in env)
            zink += 1
        else:
            if FORCE_WEBRENDER not in env:
                env.append(FORCE_WEBRENDER)
            zink_dri3 += 1
    if zink == 0:
        sys.exit("no Turnip + Zink option without DRI3 in %s" % src)
    if zink_dri3 == 0:
        sys.exit("no Turnip + Zink option with DRI3 in %s" % src)
    hidpi = 0
    for option in options(data):
        env = option.get("env")
        if isinstance(env, list) and HIDPI_MARK in env:
            env.extend(e for e in HIDPI_ENV if e not in env)
            note = option.get("description", "").rstrip()
            if HIDPI_NOTE not in note:
                option["description"] = "%s\n%s\n" % (note, HIDPI_NOTE)
            hidpi += 1
    if hidpi == 0:
        sys.exit("no high resolution option (%s) in %s" % (HIDPI_MARK, src))
    desktop = []
    for feature in data.get("feature") or []:
        if not isinstance(feature, dict) or feature.get("type") not in DESKTOP_FEATURES:
            continue
        command = feature.get("command")
        if not isinstance(command, str):
            continue
        command = command.replace(DESKTOP_OLD, DESKTOP_NEW)
        feature["command"] = command
        if DESKTOP_NEW in command:
            desktop.append(feature["type"])
    if sorted(desktop) != sorted(DESKTOP_FEATURES):
        sys.exit("expected '%s' in the %s features of %s, found it in: %s" % (
            DESKTOP_OLD, " and ".join(DESKTOP_FEATURES), src, " ".join(desktop) or "none"))
    preview = data.get("preview")
    if isinstance(preview, str):
        data["preview"] = preview.replace("Fluent-building-day.png", "Fluent-building-night.png")
    if LANG_TO not in data["boot_command"]:
        sys.exit("boot_command has no %s" % LANG_FROM)
    with open(dst, "w", encoding="utf-8") as f:
        yaml.safe_dump(data, f, allow_unicode=True, sort_keys=False, width=1 << 20)
    print("code: %s, name: %s, LANG replaced: %d, home folders renamed: %d, zink options: %d, zink DRI3 options: %d, high resolution options: %d, desktop setsid: %s, text converted: %s" % (
        CODE, NAME, old.count(LANG_FROM), sum(old.count("/home/tiny/" + k) for k in HOME_DIRS), zink, zink_dri3, hidpi,
        " ".join(desktop),
        "yes" if old != yaml.safe_dump(data, allow_unicode=True) else "no"))


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: tiny_yaml.py INPUT OUTPUT")
    main(sys.argv[1], sys.argv[2])
