// KeyboardCaptureLayout.kt -- This file is part of tiny_container.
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

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.Toast
import com.fct.tc4.R
import com.gaurav.avnc.ui.vnc.VncActivity
import com.gaurav.avnc.vnc.XKeySym
import com.gaurav.avnc.vnc.XTKeyCode

/**
 * 顯示前端（AVNC、Termux:X11）都是外部依賴，這裡描述怎麼從外面找到畫面、把按鍵交給它。
 */
abstract class CaptureFrontend {
    /** 顯示 Linux 桌面的 View */
    abstract val remoteView: View?

    /** 前端自己原本會不會打開三星的 Meta 鍵攔截，用來在設定關閉時還原。 */
    abstract val usesSamsungCapture: Boolean

    /** 走前端原有的按鍵處理，傳回是否已處理。 */
    abstract fun sendKey(event: KeyEvent): Boolean

    companion object {
        fun of(activity: Activity): CaptureFrontend? = when (activity) {
            is VncActivity -> Avnc(activity)
            is com.termux.x11.MainActivity -> TermuxX11(activity)
            else -> null
        }
    }

    private class Avnc(private val activity: VncActivity) : CaptureFrontend() {
        override val remoteView: View? get() = activity.findViewById(com.gaurav.avnc.R.id.frame_view)
        override val usesSamsungCapture get() = activity.viewModel.connected
        override fun sendKey(event: KeyEvent): Boolean {
            val isDown = event.action == KeyEvent.ACTION_DOWN
            // AVNC 把 PrtSc 對應到 Sys_Req，但 Linux 桌面的截圖快捷鍵認的是 Print
            if (event.keyCode == KeyEvent.KEYCODE_SYSRQ) return activity.viewModel.messenger
                ?.sendKey(XKeySym.XK_Print, XTKeyCode.fromAndroidScancode(event.scanCode), isDown) == true

            return if (isDown) activity.onKeyDown(event.keyCode, event)
            else activity.onKeyUp(event.keyCode, event)
        }
    }

    private class TermuxX11(private val activity: com.termux.x11.MainActivity) : CaptureFrontend() {
        override val remoteView: View? get() = activity.lorieView
        // MainActivity.prefs 的父類別不在編譯期的 classpath，所以直接讀它背後的 SharedPreferences
        override val usesSamsungCapture
            get() = activity.getSharedPreferences("${activity.packageName}_preferences", Context.MODE_PRIVATE)
                .getBoolean("dexMetaKeyCapture", false)
        override fun sendKey(event: KeyEvent) = activity.handleKey(event)
    }
}

/**
 * 包在前端畫面外層，在輸入法之前接手實體鍵盤的按鍵，並管理系統快捷鍵攔截的開關。
 *
 * 沒有在攔截時（設定關閉、臨時停用、沒有焦點），按鍵照前端原本的路徑走。
 */
@SuppressLint("ViewConstructor")
class KeyboardCaptureLayout(
    private val activity: Activity,
    private val frontend: CaptureFrontend
) : FrameLayout(activity), ViewTreeObserver.OnGlobalLayoutListener {

    private var resumed = false
    private var windowFocused = false
    private var settingEnabled = false

    /** 用 Ctrl+Alt+Shift+Z 臨時停用 */
    private var suspended = false
    private var capturing = false

    /** 停用攔截時連帶關掉了三星的攔截，設定關閉後要還原成前端原本的狀態 */
    private var samsungOverridden = false

    /** 由這裡送出 key-down、還沒放開的鍵，依按下的順序排列 */
    private val pressedKeys = LinkedHashMap<Int, KeyEvent>()

    /** 已經替使用者送出 key-up、或屬於切換快捷鍵的鍵，到實際放開為止都不再往下送 */
    private val ignoredKeys = HashSet<Int>()

    fun setResumed(value: Boolean) {
        resumed = value
        update()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        windowFocused = hasWindowFocus
        update()
    }

    private fun update() {
        settingEnabled = Global.captureSystemKeys
        if (!settingEnabled) suspended = false

        val shouldCapture = settingEnabled && !suspended && resumed && windowFocused
        if (shouldCapture != capturing) {
            if (!shouldCapture) releasePressedKeys()
            capturing = shouldCapture
            KeyboardCapture.setEnabled(activity, shouldCapture)
            if (!shouldCapture) samsungOverridden = true
        }
        if (!settingEnabled && samsungOverridden && windowFocused) {
            KeyboardCapture.setSamsungCapture(activity, frontend.usesSamsungCapture)
            samsungOverridden = false
        }
        focusRemoteViewIfNeeded()
    }

    // ---------- 按鍵 ----------

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean =
        handleKey(event) || super.dispatchKeyEventPreIme(event)

    private fun handleKey(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val isUp = event.action == KeyEvent.ACTION_UP
        val isFirstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0

        if (isFirstDown) ignoredKeys.remove(keyCode)
        if (keyCode in ignoredKeys) {
            if (isUp) ignoredKeys.remove(keyCode)
            return true
        }

        // 從這裡按下的鍵，後續的重複和放開也都要走這裡。
        // 視窗失焦時系統會送來標記為「已取消」的 key-up，Termux:X11 會忽略它而卡鍵，所以拿掉標記。
        if (keyCode in pressedKeys) {
            if (isUp) pressedKeys.remove(keyCode)
            frontend.sendKey(KeyEvent.changeFlags(event, event.flags and KeyEvent.FLAG_CANCELED.inv()))
            return true
        }

        if (!isFirstDown || !settingEnabled || !isFromPhysicalKeyboard(event) || !isRemoteViewActive()) return false

        if (isToggleShortcut(event)) {
            ignoredKeys.add(keyCode)
            toggleSuspended()
            return true
        }

        // 返回鍵照原本的路徑走，才能先收起螢幕鍵盤
        if (!capturing || keyCode == KeyEvent.KEYCODE_BACK) return false
        if (!frontend.sendKey(event)) return false
        pressedKeys[keyCode] = KeyEvent(event)
        return true
    }

    /** 螢幕鍵盤、滑鼠、音量鍵等都不算，維持原本的路徑 */
    private fun isFromPhysicalKeyboard(event: KeyEvent): Boolean {
        if (event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0) return false
        val device = event.device ?: return false
        return !device.isVirtual && device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }

    private fun isToggleShortcut(event: KeyEvent) =
        event.keyCode == KeyEvent.KEYCODE_Z &&
                event.isCtrlPressed && event.isAltPressed && event.isShiftPressed && !event.isMetaPressed

    private fun toggleSuspended() {
        suspended = !suspended
        update()
        val message = if (suspended) R.string.tc4_keyboard_capture_off else R.string.tc4_keyboard_capture_on
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    /** 替所有還按著的鍵送出 key-up，後按的先放 */
    private fun releasePressedKeys() {
        val downEvents = pressedKeys.values.reversed()
        pressedKeys.clear()
        for (down in downEvents) {
            ignoredKeys.add(down.keyCode)
            frontend.sendKey(
                KeyEvent(
                    down.downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, down.keyCode, 0,
                    down.metaState, down.deviceId, down.scanCode, down.flags, down.source
                )
            )
        }
    }

    // ---------- 焦點 ----------

    /**
     * 桌面畫面正在顯示，而且焦點在它或它的外層容器上（AVNC 的焦點常落在外層的 DrawerLayout）。
     * 焦點在工具列的輸入框時不成立，按鍵照常打進輸入框。
     */
    private fun isRemoteViewActive(): Boolean {
        val remoteView = frontend.remoteView?.takeIf { it.isShown } ?: return false
        return generateSequence(remoteView) { it.parent as? View }.any { it.isFocused }
    }

    // 沒有任何 View 取得焦點時，系統不會呼叫 dispatchKeyEventPreIme。
    // 觸控模式下視窗不會自動指定焦點，AVNC 的畫面又要等連線後才出現，所以在版面變動時補上。
    // 臨時停用時也要補，否則收不到用來恢復的 Ctrl+Alt+Shift+Z。
    private fun focusRemoteViewIfNeeded() {
        if (!settingEnabled || !windowFocused || findFocus() != null) return
        frontend.remoteView?.takeIf { it.isShown }?.requestFocus()
    }

    override fun onGlobalLayout() = focusRemoteViewIfNeeded()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnGlobalLayoutListener(this)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnGlobalLayoutListener(this)
        super.onDetachedFromWindow()
    }

    companion object {
        /** 把 activity 的畫面搬進 [KeyboardCaptureLayout]；不是顯示前端、或還沒有畫面時傳回 null */
        fun attachTo(activity: Activity): KeyboardCaptureLayout? {
            val frontend = CaptureFrontend.of(activity) ?: return null
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return null
            val root = content.getChildAt(0) ?: return null
            if (root is KeyboardCaptureLayout) return root

            val wrapper = KeyboardCaptureLayout(activity, frontend)
            // Termux:X11 會在 content 的第一個子 View 上設定 fitsSystemWindows，之後那會是這一層
            wrapper.fitsSystemWindows = root.fitsSystemWindows
            root.fitsSystemWindows = false
            content.removeView(root)
            wrapper.addView(root)
            content.addView(
                wrapper, 0,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            return wrapper
        }
    }
}

/** 把 [KeyboardCaptureLayout] 掛到顯示前端的 Activity，並轉達生命週期 */
object KeyboardCaptureCallbacks : Application.ActivityLifecycleCallbacks {
    override fun onActivityStarted(activity: Activity) {
        KeyboardCaptureLayout.attachTo(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        KeyboardCaptureLayout.attachTo(activity)?.setResumed(true)
    }

    override fun onActivityPaused(activity: Activity) {
        KeyboardCaptureLayout.attachTo(activity)?.setResumed(false)
    }

    override fun onActivityStopped(activity: Activity) {
        KeyboardCaptureLayout.attachTo(activity)?.setResumed(false)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
