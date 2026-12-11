// KeyboardCapture.kt -- This file is part of tiny_container.
//
// Copyright (C) 2026 Tiny Container contributors
//
// Tiny Container is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published
// by the Free Software Foundation, either version 3 of the License,
// or any later version.
//
// Tiny Container is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty
// of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
// See the GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see http://www.gnu.org/licenses/.

package com.fct.tc4.ui.misc

import android.app.Activity
import android.content.ComponentName
import android.util.Log
import android.view.WindowManager
import java.lang.reflect.Method

/**
 * 讓視窗在系統處理快捷鍵（Alt+Tab、Super 等）之前先拿到按鍵。
 *
 * 優先用 Android 16 QPR2（API 36.1）的 setKeyboardCaptureEnabled，需要 CAPTURE_KEYBOARD 權限；
 * 沒有這個方法時退回三星的 SemWindowManager。兩者都沒有就只記 log。
 * 做法參考 Moonlight Android v12.2 的 Game.setMetaKeyCaptureState()。
 */
object KeyboardCapture {
    private const val TAG = "KeyboardCapture"

    private val nativeMethod: Method? by lazy {
        runCatching {
            WindowManager.LayoutParams::class.java
                .getMethod("setKeyboardCaptureEnabled", Boolean::class.javaPrimitiveType)
        }.onFailure { Log.i(TAG, "Native keyboard capture is not available") }.getOrNull()
    }

    fun setEnabled(activity: Activity, enabled: Boolean) {
        val nativeApplied = setNativeCapture(activity, enabled)

        // 原生 API 可用時，開啟不需要三星介面。關閉時兩者都關，
        // 因為 AVNC 連線後會自己打開三星的攔截，不關掉就無法真正停用。
        if (!enabled || !nativeApplied) setSamsungCapture(activity, enabled)
    }

    private fun setNativeCapture(activity: Activity, enabled: Boolean): Boolean {
        val method = nativeMethod ?: return false
        return runCatching {
            val window = activity.window
            val params = window.attributes
            method.invoke(params, enabled)
            window.attributes = params
            Log.d(TAG, "Native keyboard capture: $enabled")
        }.onFailure { Log.w(TAG, "Native keyboard capture failed", it) }.isSuccess
    }

    fun setSamsungCapture(activity: Activity, enabled: Boolean) {
        runCatching {
            val managerClass = Class.forName("com.samsung.android.view.SemWindowManager")
            val manager = managerClass.getMethod("getInstance").invoke(null)
            managerClass.getDeclaredMethod(
                "requestMetaKeyEvent",
                ComponentName::class.java,
                Boolean::class.javaPrimitiveType
            ).invoke(manager, activity.componentName, enabled)
            Log.d(TAG, "Samsung meta key capture: $enabled")
        }.onFailure { Log.d(TAG, "Samsung meta key capture is not available: $it") }
    }
}
