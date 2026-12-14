#!/bin/bash
#
# customize.sh -- This file is part of tiny_container.
#
# Copyright (C) 2026 Tiny Container contributors
#
# Tiny Container is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published
# by the Free Software Foundation, either version 3 of the License,
# or any later version.
#
# Tiny Container is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty
# of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
# See the GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program.  If not, see http://www.gnu.org/licenses/.
#
# 在 xfce-zh 映像檔的 chroot 裡以 root 執行（由 build.sh 呼叫），改成繁體中文版：
# 語言和時區、Adwaita 暗色、新酷音（補上 ㄇㄛ˙ 等讀音）、openssh-server、雙擊 .deb 以 sudo 安裝。
# build.sh 已經把 image/files 複製進 rootfs，這裡需要的其他檔案放在 /tmp/tc4-build。

set -euo pipefail

B=/tmp/tc4-build
TINY_HOME=/home/tiny
OWNER=$(stat -c %u:%g "$TINY_HOME")
XFCONF=$TINY_HOME/.config/xfce4/xfconf/xfce-perchannel-xml
export DEBIAN_FRONTEND=noninteractive

step() { printf '\n=== %s\n' "$*"; }
warn() { printf 'warning: %s\n' "$*" >&2; }

# 只在不會連帶移除其他套件時才移除（避免拖走映像檔原本的軟體）
purge_only() {
    local sim extra
    sim=$(apt-get -s purge "$@" | awk '/^Purg /{print $2}' | sort -u)
    extra=$(comm -23 <(printf '%s\n' "$sim") <(printf '%s\n' "$@" | sort -u) | grep . || true)
    if [ -n "$extra" ]; then
        warn "removing $* would also remove: $extra; skipped"
        return 0
    fi
    apt-get purge -y "$@"
}

installed() {
    dpkg-query -W -f='${Package} ${db:Status-Status}\n' 2>/dev/null | awk -v re="$1" '$2 == "installed" && $1 ~ re {print $1}'
}

# 以 tiny 家目錄的擁有者執行（App 匯入時檔案都會變成 App 的 uid，這裡只是讓檔案擁有者一致）
as_home_owner() {
    setpriv --reuid="${OWNER%:*}" --regid="${OWNER#*:}" --clear-groups \
        env -i PATH=/usr/local/bin:/usr/bin:/bin HOME="$TINY_HOME" USER=tiny LANG=C.UTF-8 \
        XDG_RUNTIME_DIR="$RUNTIME_DIR" "$@"
}

step "APT：來源改成 deb.debian.org，關掉 man-db 自動更新"
sed -i 's|http://ftp.cn.debian.org/debian/|http://deb.debian.org/debian/|' /etc/apt/sources.list.d/debian.sources
grep '^URIs' /etc/apt/sources.list.d/debian.sources
# mandb 在 chroot 後端會因為擁有者不同而出錯，而且在手機上很慢
echo 'man-db man-db/auto-update boolean false' | debconf-set-selections
rm -f /var/lib/man-db/auto-update
apt-get update

step "語言 zh_TW.UTF-8、時區 Asia/Taipei"
sed -i 's/^# *zh_TW.UTF-8 UTF-8/zh_TW.UTF-8 UTF-8/' /etc/locale.gen
grep -q '^zh_TW.UTF-8 UTF-8' /etc/locale.gen || echo 'zh_TW.UTF-8 UTF-8' >>/etc/locale.gen
locale-gen
printf 'LANG=zh_TW.UTF-8\nLANGUAGE=zh_TW:zh\n' >/etc/default/locale
ln -sf /usr/share/zoneinfo/Asia/Taipei /etc/localtime
echo Asia/Taipei >/etc/timezone
printf 'tzdata tzdata/Areas select Asia\ntzdata tzdata/Zones/Asia select Taipei\n' | debconf-set-selections
# 不要在登入時問要不要把「桌面」「模板」等資料夾改成新語言的名稱（下一步自己改）
echo zh_TW >"$TINY_HOME/.config/user-dirs.locale"
chown "$OWNER" "$TINY_HOME/.config/user-dirs.locale"

step "家目錄的資料夾改成繁體名稱"
# 名稱照 xdg-user-dirs 的 zh_TW 翻譯（桌面、模板、公共簡繁相同）。/.tiny.yaml 把 Android 的資料夾
# 綁定到這些名稱，tiny_yaml.py 也改成一樣的；映像檔裡大多不存在，啟動時才建立
dirs=$TINY_HOME/.config/user-dirs.dirs
for pair in 下载:下載 文档:文件 音乐:音樂 图片:圖片 视频:影片; do
    from=${pair%%:*}
    to=${pair#*:}
    if [ -d "$TINY_HOME/$from" ] && [ ! -e "$TINY_HOME/$to" ]; then
        mv "$TINY_HOME/$from" "$TINY_HOME/$to"
    fi
    if [ -f "$dirs" ]; then
        sed -i "s|^\(XDG_[A-Z]*_DIR=\"\\\$HOME/\)$from\"|\1$to\"|" "$dirs"
    fi
done
if [ -f "$dirs" ]; then
    grep '^XDG_' "$dirs"
fi

step "安裝新酷音、openssh-server、Firefox 繁中語言包、Noto CJK 字型"
apt-get install -y --no-install-recommends \
    fcitx5-chewing chewing-tools openssh-server firefox-esr-l10n-zh-tw fonts-noto-cjk

step "移除 rime（拼音）和 Firefox 簡中語言包"
mapfile -t old < <(installed '^(fcitx5-rime|librime|rime-|firefox-esr-l10n-zh-cn$)')
[ "${#old[@]}" -eq 0 ] || purge_only "${old[@]}"
# fcitx5 拼音用的 libime（沒有 fcitx5-chinese-addons 時用不到）
mapfile -t old < <(installed '^libime')
[ "${#old[@]}" -eq 0 ] || purge_only "${old[@]}"
apt-get autoremove --purge -y
rm -rf "$TINY_HOME/.local/share/fcitx5/rime"

step "新酷音字庫：補上新版 libchewing-data 多出的讀音（麼 ㄇㄛ˙ 等）"
dict=/usr/share/libchewing/word.dat
# 用 dpkg-divert 把 Debian 的版本移開，之後更新 libchewing3-data 也不會蓋掉補過的字庫。
# 移到別的目錄而且檔名維持 .dat：chewing-cli info 只認 .dat 結尾，libchewing 也不會載入到它
orig=/usr/share/tc4/libchewing/word.dat
if [ ! -e "$orig" ]; then
    mkdir -p "${orig%/*}"
    dpkg-divert --local --divert "$orig" --rename "$dict"
fi
chewing-cli dump "$orig" "$B/word.src"
cat "$B/chewing-extra.src" >>"$B/word.src"
mapfile -t meta < <(chewing-cli info -j -p "$orig" | python3 -c '
import json, sys
d = json.load(sys.stdin)[0]
for k in ("name", "copyright", "license", "version"):
    print(d.get(k) or "Unknown")
')
rm -f "$dict"
chewing-cli init-database -k -n "${meta[0]}" -c "${meta[1]}" -l "${meta[2]}" -r "${meta[3]}" "$B/word.src" "$dict"
chmod 644 "$dict"
chewing-cli info -j -p "$dict"

step "fcitx5：預設新酷音"
mkdir -p "$TINY_HOME/.config/fcitx5"
cat >"$TINY_HOME/.config/fcitx5/profile" <<'EOF'
[Groups/0]
# Group Name
Name=預設
# Layout
Default Layout=us
# Default Input Method
DefaultIM=chewing

[Groups/0/Items/0]
# Name
Name=keyboard-us
# Layout
Layout=

[Groups/0/Items/1]
# Name
Name=chewing
# Layout
Layout=

[GroupOrder]
0=預設
EOF
chown -R "$OWNER" "$TINY_HOME/.config/fcitx5"

step "主題：Adwaita 暗色"
sed -i -e 's/\(name="ThemeName" type="string" value="\)[^"]*"/\1Adwaita-dark"/' \
    -e 's/\(name="IconThemeName" type="string" value="\)[^"]*"/\1Adwaita"/' "$XFCONF/xsettings.xml"
# xfwm4 的 Default 主題跟著 GTK 主題的顏色
sed -i 's/\(name="theme" type="string" value="\)[^"]*"/\1Default"/' "$XFCONF/xfwm4.xml"
grep -E 'name="(ThemeName|IconThemeName)"' "$XFCONF/xsettings.xml"
grep -E 'name="theme"' "$XFCONF/xfwm4.xml"
# 選單按鈕的 distributor-logo-debian 只有 Fluent 圖示主題有，Adwaita 沒有，會顯示成缺圖示；
# 改成直接指定 desktop-base 的 Debian 標誌
DEBIAN_LOGO=/usr/share/icons/desktop-base/scalable/emblems/emblem-debian.svg
sed -i "s|\(name=\"button-icon\" type=\"string\" value=\"\)distributor-logo-debian\"|\1$DEBIAN_LOGO\"|" "$XFCONF/xfce4-panel.xml"
grep -E 'name="button-icon"' "$XFCONF/xfce4-panel.xml"
# 桌布換成夜晚的版本
if [ -f "$XFCONF/xfce4-desktop.xml" ] && [ -f "$TINY_HOME/.local/share/backgrounds/Fluent-building-night.png" ]; then
    sed -i 's/Fluent-building-day\.png/Fluent-building-night.png/g' "$XFCONF/xfce4-desktop.xml"
fi
glib-compile-schemas /usr/share/glib-2.0/schemas
# tiny 自己的 dconf 設定會蓋過上面的預設值，所以也寫一份進去
RUNTIME_DIR=$(mktemp -d /tmp/tc4-runtime.XXXXXX)
chown "$OWNER" "$RUNTIME_DIR"
chmod 700 "$RUNTIME_DIR"
# shellcheck disable=SC2016
as_home_owner dbus-run-session -- sh -c '
    gsettings set org.gnome.desktop.interface color-scheme prefer-dark &&
    gsettings set org.gnome.desktop.interface gtk-theme Adwaita-dark &&
    gsettings set org.gnome.desktop.interface icon-theme Adwaita &&
    gsettings get org.gnome.desktop.interface color-scheme' ||
    warn "cannot write the dconf settings of tiny"
rm -rf "$RUNTIME_DIR"
fc-cache -f >/dev/null

step "顯示：給原生解析度用的 DPI 192、游標 48、兩倍大的標題列和面板"
# tiny_yaml.py 把 AVNC 改成 1x（平板的原生解析度）。原本是 0.5x 再放大兩倍，這裡把字、游標、
# 標題列、面板各自放大兩倍，看起來和原本差不多大，但比較清楚
sed -i -e 's|<property name="DPI" type="[^"]*"\( value="[^"]*"\)\?/>|<property name="DPI" type="int" value="192"/>|' \
    -e 's|<property name="CursorThemeSize" type="[^"]*"\( value="[^"]*"\)\?/>|<property name="CursorThemeSize" type="int" value="48"/>|' \
    "$XFCONF/xsettings.xml"
# xfwm4 內建的兩倍大版本，一樣跟著 GTK 顏色
sed -i 's/\(name="theme" type="string" value="\)Default"/\1Default-xhdpi"/' "$XFCONF/xfwm4.xml"
sed -i 's/\(<property name="size" type="uint" value="\)32"/\164"/' "$XFCONF/xfce4-panel.xml"
grep -E 'name="(DPI|CursorThemeSize)"' "$XFCONF/xsettings.xml"
grep -E 'name="theme"' "$XFCONF/xfwm4.xml"
grep -E 'name="size"' "$XFCONF/xfce4-panel.xml"
# 視窗按鈕用「面板高度 ÷ max-button-size（GTK 樣式屬性，預設 32）」決定排幾排，64 會疊成兩排。
# XfceTasklist 沒有自己的 CSS 名稱，選擇器要用 widget（寫型別名稱選不到）
GTK_CSS=$TINY_HOME/.config/gtk-3.0/gtk.css
mkdir -p "${GTK_CSS%/*}"
grep -qs 'XfceTasklist-max-button-size' "$GTK_CSS" || cat >> "$GTK_CSS" <<'EOF'
/* tc4：面板高度 64 時，視窗按鈕維持一排 */
widget { -XfceTasklist-max-button-size: 64; }
EOF
chown "$OWNER" "${GTK_CSS%/*}" "$GTK_CSS"
cat "$GTK_CSS"

step "openssh-server：不要把建置時產生的主機金鑰帶進映像檔"
# 每台手機第一次用到時（chroot 的 root sshd 或 Debian 自己的 sshd）各自產生
rm -f /etc/ssh/ssh_host_*
update-desktop-database -q /usr/share/applications 2>/dev/null || true

step "清理"
apt-get clean
rm -rf /var/lib/apt/lists/* /var/cache/apt/*.bin /root/.cache /root/.bash_history
find /var/log -type f -delete

step "檢查"
fail=0
check() {
    if "$@"; then
        echo "ok: $*"
    else
        echo "FAILED: $*"
        fail=1
    fi
}
check sh -c 'locale -a | grep -qix "zh_TW.utf8"'
check sh -c 'dpkg -s fcitx5-chewing openssh-server fonts-noto-cjk firefox-esr-l10n-zh-tw >/dev/null'
check sh -c '! dpkg -s fcitx5-rime >/dev/null 2>&1'
check sh -c 'chewing-cli dump /usr/share/libchewing/word.dat - | grep -qx "麼 0 ㄇㄛ˙"'
check python3 "$B/check_chewing.py"
check grep -q '^DefaultIM=chewing' "$TINY_HOME/.config/fcitx5/profile"
check sh -c '! ls /etc/ssh/ssh_host_* >/dev/null 2>&1'
check test -x /usr/local/bin/tc4-install-deb
check sh -c '! grep -E "下载|文档|音乐|图片|视频" "$1"' sh "$TINY_HOME/.config/user-dirs.dirs"
check grep -q '<property name="DPI" type="int" value="192"/>' "$XFCONF/xsettings.xml"
check grep -q '<property name="CursorThemeSize" type="int" value="48"/>' "$XFCONF/xsettings.xml"
check grep -q 'name="theme" type="string" value="Default-xhdpi"' "$XFCONF/xfwm4.xml"
check test -f /usr/share/themes/Default-xhdpi/xfwm4/themerc
check grep -q '<property name="size" type="uint" value="64"/>' "$XFCONF/xfce4-panel.xml"
check grep -q 'widget { -XfceTasklist-max-button-size: 64; }' "$GTK_CSS"
check test -f "$DEBIAN_LOGO"
check grep -q "name=\"button-icon\" type=\"string\" value=\"$DEBIAN_LOGO\"" "$XFCONF/xfce4-panel.xml"
echo "fc-match zh-tw: $(LANG=zh_TW.UTF-8 fc-match 'sans-serif:lang=zh-tw')"
echo "fc-match en:    $(LANG=zh_TW.UTF-8 fc-match 'sans-serif:lang=en')"
[ "$fail" = 0 ]
