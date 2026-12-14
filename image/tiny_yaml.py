#!/usr/bin/env python3
# tiny_yaml.py -- This file is part of tiny_container (GPL-3.0-or-later).
#
# 把 xfce-zh 映像檔的 /.tiny.yaml 改成繁體中文版：
#   - code 換成 xfcetw（App 匯入同一個 code 時會先刪掉舊容器，換掉才能和原本的容器並存；
#     App 的代號只收英文字母和數字，有連字號的話匯入時會被要求改名）
#   - 啟動、匯出指令和選項裡的 LANG=zh_CN.UTF-8 改成 zh_TW.UTF-8
#   - 綁定到家目錄的 Android 資料夾（/home/tiny/图片 等）改成繁體名稱，和 customize.sh 一樣
#   - AVNC 的螢幕縮放比改成 1x（原生解析度；字和介面由 customize.sh 的 DPI 192 等設定放大）
#   - 沒有 DRI3 的「Turnip + Zink 加速」選項加上 LIBGL_KOPPER_DRI2=1（見 ZINK_SW_ENV）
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
    avnc = 0
    for feature in data.get("feature") or []:
        if isinstance(feature, dict) and feature.get("type") == "avnc":
            # 倍率是 4 的 scale_ratio 次方，0 就是 1x
            feature["scale_ratio"] = 0.0
            avnc += 1
    if avnc == 0:
        sys.exit("no avnc feature in %s" % src)
    zink = 0
    for option in options(data):
        env = option.get("env")
        if isinstance(env, list) and all(e in env for e in ZINK_SW_ENV):
            if KOPPER_DRI2 not in env:
                env.append(KOPPER_DRI2)
            zink += 1
    if zink == 0:
        sys.exit("no Turnip + Zink option without DRI3 in %s" % src)
    preview = data.get("preview")
    if isinstance(preview, str):
        data["preview"] = preview.replace("Fluent-building-day.png", "Fluent-building-night.png")
    if LANG_TO not in data["boot_command"]:
        sys.exit("boot_command has no %s" % LANG_FROM)
    with open(dst, "w", encoding="utf-8") as f:
        yaml.safe_dump(data, f, allow_unicode=True, sort_keys=False, width=1 << 20)
    print("code: %s, name: %s, LANG replaced: %d, home folders renamed: %d, zink options: %d, text converted: %s" % (
        CODE, NAME, old.count(LANG_FROM), sum(old.count("/home/tiny/" + k) for k in HOME_DIRS), zink,
        "yes" if old != yaml.safe_dump(data, allow_unicode=True) else "no"))


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: tiny_yaml.py INPUT OUTPUT")
    main(sys.argv[1], sys.argv[2])
