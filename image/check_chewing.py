#!/usr/bin/env python3
# check_chewing.py -- This file is part of tiny_container (GPL-3.0-or-later).
#
# 用系統的 libchewing 和字庫實際打字，確認 ㄇㄛ˙ 打得出「麼」（Debian trixie 原本的字庫會把注音丟掉）。
# 標準鍵盤：ㄇ=a、ㄛ=i、ㄜ=k、˙=7。

import ctypes
import ctypes.util
import sys
import tempfile

name = ctypes.util.find_library("chewing") or "libchewing.so.3"
lib = ctypes.CDLL(name)
lib.chewing_new2.restype = ctypes.c_void_p
lib.chewing_new2.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_void_p, ctypes.c_void_p]
lib.chewing_commit_String_static.restype = ctypes.c_char_p
lib.chewing_commit_String_static.argtypes = [ctypes.c_void_p]
for f in ("chewing_handle_Enter", "chewing_handle_Esc", "chewing_commit_Check", "chewing_delete"):
    getattr(lib, f).argtypes = [ctypes.c_void_p]
lib.chewing_handle_Default.argtypes = [ctypes.c_void_p, ctypes.c_int]

with tempfile.TemporaryDirectory() as user:
    ctx = lib.chewing_new2(None, (user + "/chewing.dat").encode(), None, None)
    if not ctx:
        sys.exit("cannot create a chewing context")
    ok = True
    for keys, want in (("ai7", "麼"), ("ak7", "麼")):
        for k in keys:
            lib.chewing_handle_Default(ctx, ord(k))
        lib.chewing_handle_Enter(ctx)
        got = lib.chewing_commit_String_static(ctx).decode() if lib.chewing_commit_Check(ctx) else ""
        lib.chewing_handle_Esc(ctx)
        print("%s -> %r (want %r)" % (keys, got, want))
        ok = ok and got == want
    lib.chewing_delete(ctx)
sys.exit(0 if ok else 1)
