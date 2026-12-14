// DisplayRefreshCallbacks.kt -- This file is part of tiny_container.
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
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import com.gaurav.avnc.ui.vnc.VncActivity

/**
 * 「前端使用最高更新率」（[Global.highRefreshRate]）。
 *
 * AVNC 和 Termux:X11 都沒有向 Android 指定更新率，更新率由系統決定
 * （例如三星的「動態流暢度」在畫面變化少時會降到 60 Hz 以下）。
 * 開啟時，前端的畫面每次回到前景，就把視窗的 preferredDisplayModeId 設成
 * 和目前解析度相同、更新率最高的模式；關閉時改回 0，讓系統自己決定。
 * 系統把更新率鎖在 60 Hz 時（例如三星的「標準」）蓋不過去。
 */
object DisplayRefreshCallbacks : Application.ActivityLifecycleCallbacks {
    private const val TAG = "DisplayRefresh"

    override fun onActivityResumed(activity: Activity) {
        if (activity !is VncActivity && activity !is com.termux.x11.MainActivity) return
        runCatching { apply(activity, Global.highRefreshRate) }
            .onFailure { Log.w(TAG, "Could not set the display mode", it) }
    }

    private fun apply(activity: Activity, enabled: Boolean) {
        val window = activity.window ?: return
        val display = displayOf(activity) ?: return
        val mode = if (enabled) highestRefreshMode(display) else null
        val modeId = mode?.modeId ?: 0
        val attrs = window.attributes
        if (attrs.preferredDisplayModeId == modeId) return
        attrs.preferredDisplayModeId = modeId
        window.attributes = attrs
        if (mode != null) {
            Log.i(TAG, "${activity.javaClass.simpleName}: asking for ${mode.physicalWidth}x${mode.physicalHeight} " +
                "at ${mode.refreshRate} Hz (mode ${mode.modeId}, now ${display.mode.refreshRate} Hz)")
        } else {
            Log.i(TAG, "${activity.javaClass.simpleName}: leaving the refresh rate to the system")
        }
    }

    @Suppress("DEPRECATION")
    private fun displayOf(activity: Activity): Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display
        else activity.windowManager.defaultDisplay

    /** 和目前模式同解析度、更新率最高的模式；不換解析度，避免畫面重新排版 */
    private fun highestRefreshMode(display: Display): Display.Mode? {
        val current = display.mode
        return display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
