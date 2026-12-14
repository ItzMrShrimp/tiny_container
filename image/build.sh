#!/bin/bash
#
# build.sh -- This file is part of tiny_container.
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
# 以 root 在 arm64 的 Linux（GitHub Actions 的 ubuntu-24.04-arm）上執行：
# 下載 tiny-computer/images 的 xfce-zh 映像檔，解開後 chroot 進去執行 customize.sh，
# 改好 /.tiny.yaml，再照原本的格式（.tiny.yaml 在最前面、只有原本有的頂層項目）打包成 .tar.zst。
#
#   sudo env PYTHON=/path/to/python bash image/build.sh 工作目錄
#
# PYTHON 要裝好 pyyaml 和 opencc-python-reimplemented（給 tiny_yaml.py 用）。
# 可以用環境變數覆寫：SRC_URL（來源映像檔）、OUT_NAME（輸出檔名，不含 .tar.zst）、ZSTD_LEVEL。

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
WORK=${1:?usage: build.sh WORKDIR}
SRC_URL=${SRC_URL:-https://github.com/tiny-computer/images/releases/download/260808/xfce-zh-20260808-160507.tar.zst}
OUT_NAME=${OUT_NAME:-xfce-tw-$(date -u +%Y%m%d)}
ZSTD_LEVEL=${ZSTD_LEVEL:-19}
PYTHON=${PYTHON:-python3}

[ "$(id -u)" = 0 ] || {
    echo "build.sh: run as root" >&2
    exit 1
}
[ "$(uname -m)" = aarch64 ] || {
    echo "build.sh: needs an arm64 machine (the image is arm64)" >&2
    exit 1
}

R=$WORK/rootfs
OUT=$WORK/out
mkdir -p "$WORK" "$OUT"
[ ! -e "$R" ] || {
    echo "build.sh: $R already exists" >&2
    exit 1
}

MOUNTED=()
cleanup() {
    local i
    for ((i = ${#MOUNTED[@]} - 1; i >= 0; i--)); do
        umount -l "${MOUNTED[i]}" 2>/dev/null || true
    done
    MOUNTED=()
}
trap cleanup EXIT
mnt() {
    mount "$@"
    MOUNTED+=("${*: -1}")
}

echo "=== 下載 $SRC_URL"
df -h "$WORK"
curl -fL --retry 3 --no-progress-meter -o "$WORK/src.tar.zst" "$SRC_URL"
ls -l "$WORK/src.tar.zst"
sha256sum "$WORK/src.tar.zst"

echo "=== 解開"
zstd -dc "$WORK/src.tar.zst" | tar -t >"$WORK/src.list"
head -n 1 "$WORK/src.list" | grep -qx '.tiny.yaml' || {
    echo "build.sh: .tiny.yaml is not the first entry" >&2
    exit 1
}
mkdir "$R"
zstd -dc "$WORK/src.tar.zst" | tar -x -p --numeric-owner -C "$R"
rm -f "$WORK/src.tar.zst"
du -sh "$R"

# 打包清單：原本的頂層項目（.tiny.yaml 在最前面），proc、sys 只放原本那幾個假檔案
{
    awk -F/ '$1 != "proc" && $1 != "sys" && !seen[$1]++ {print $1}' "$WORK/src.list"
    grep -E '^(proc|sys)/.' "$WORK/src.list" | sed 's|/$||' || true
} >"$WORK/pack.list"
cat "$WORK/pack.list"

echo "=== chroot 進去修改"
cp -r "$HERE/files/." "$R/"
mkdir -p "$R/tmp/tc4-build" "$R/dev" "$R/run"
chmod 1777 "$R/tmp"
cp "$HERE/customize.sh" "$HERE/check_chewing.py" "$HERE/chewing-extra.src" "$R/tmp/tc4-build/"
# resolv.conf 先換成建置機器的，結束後放回原本的
if [ -e "$R/etc/resolv.conf" ] || [ -L "$R/etc/resolv.conf" ]; then
    mv "$R/etc/resolv.conf" "$WORK/resolv.conf.orig"
fi
if [ -s /run/systemd/resolve/resolv.conf ]; then
    cat /run/systemd/resolve/resolv.conf >"$R/etc/resolv.conf"
else
    cat /etc/resolv.conf >"$R/etc/resolv.conf"
fi
mnt -t proc proc "$R/proc"
mnt -t sysfs sysfs "$R/sys"
mnt --bind /dev "$R/dev"
mnt --bind /dev/pts "$R/dev/pts"
mnt -t tmpfs tmpfs "$R/run"
chroot "$R" /usr/bin/env -i \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    HOME=/root LANG=C.UTF-8 TERM=dumb \
    /bin/bash /tmp/tc4-build/customize.sh
cleanup
rm -rf "$R/tmp/tc4-build" "$R/etc/resolv.conf"
if [ -e "$WORK/resolv.conf.orig" ] || [ -L "$WORK/resolv.conf.orig" ]; then
    mv "$WORK/resolv.conf.orig" "$R/etc/resolv.conf"
fi
if grep -qF " $R" /proc/self/mounts; then
    echo "build.sh: something is still mounted inside $R" >&2
    exit 1
fi

echo "=== 修改 /.tiny.yaml"
"$PYTHON" "$HERE/tiny_yaml.py" "$R/.tiny.yaml" "$WORK/tiny.yaml"
cat "$WORK/tiny.yaml" >"$R/.tiny.yaml"

echo "=== 打包"
du -sh "$R"
tar -C "$R" --numeric-owner -c -f - --verbatim-files-from -T "$WORK/pack.list" |
    zstd -T0 "-$ZSTD_LEVEL" -q -o "$OUT/$OUT_NAME.tar.zst"
zstd -dc "$OUT/$OUT_NAME.tar.zst" | tar -t >"$WORK/out.list"
head -n 1 "$WORK/out.list" | grep -qx '.tiny.yaml' || {
    echo "build.sh: .tiny.yaml is not the first entry of the output" >&2
    exit 1
}
echo "entries: $(wc -l <"$WORK/src.list") -> $(wc -l <"$WORK/out.list")"
# 頂層項目要和原本一樣（不能多出 dev、run、tmp）
diff <(awk -F/ '!seen[$1]++ {print $1}' "$WORK/src.list") <(awk -F/ '!seen[$1]++ {print $1}' "$WORK/out.list")
(cd "$OUT" && sha256sum "$OUT_NAME.tar.zst" >"$OUT_NAME.tar.zst.sha256")
ls -l "$OUT"
cat "$OUT/$OUT_NAME.tar.zst.sha256"
