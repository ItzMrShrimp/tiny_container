package com.fct.tc4

import com.fct.tc4.ui.misc.ChrootState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootStateTest {

    @Test
    fun parsesEveryState() {
        assertEquals(ChrootState("starting", 21219, 123456), ChrootState.parse("starting 21219 123456\n"))
        assertEquals(
            ChrootState("mounting", 21219, 123456, "mnt:[4026535263]"),
            ChrootState.parse("mounting 21219 123456 mnt:[4026535263]")
        )
        assertEquals(
            ChrootState("ready", 23498, 123456, "mnt:[4026535263]", 24287, 123470),
            ChrootState.parse("ready 23498 123456 mnt:[4026535263] 24287 123470\n")
        )
        assertEquals(ChrootState("stopped", 23498, 123456), ChrootState.parse("stopped 23498 123456"))
    }

    @Test
    fun knowsWhichStatesAreRunning() {
        assertTrue(ChrootState.parse("starting 1 2")!!.isRunning)
        assertTrue(ChrootState.parse("mounting 1 2 mnt:[3]")!!.isRunning)
        assertTrue(ChrootState.parse("ready 1 2 mnt:[3] 4 5")!!.isRunning)
        assertFalse(ChrootState.parse("stopped 1 2")!!.isRunning)
    }

    @Test
    fun emptyOrUnknownStatesAreNull() {
        assertNull(ChrootState.parse(null))
        assertNull(ChrootState.parse(""))
        assertNull(ChrootState.parse("  \n"))
        assertNull(ChrootState.parse("running 1 2"))
    }

    /** 舊版的 stopped 沒有 pid；舊版的 ready 少了啟動時間，不能拿來停止程序 */
    @Test
    fun olderFormatsHaveNoStartTime() {
        assertEquals(ChrootState("stopped"), ChrootState.parse("stopped"))
        val old = ChrootState.parse("ready 23498 mnt:[4026535263] 24287")!!
        assertEquals(23498, old.pid)
        assertNull(old.start)
        assertNull(old.ns)
    }

    /** state 檔 guest 也寫得到，不合格式的欄位不能進到 root 執行的指令 */
    @Test
    fun rejectsMalformedFields() {
        val state = ChrootState.parse("ready 1;reboot \$(id) mnt:[1];x 4a 99999999999999999999")!!
        assertEquals("ready", state.word)
        assertNull(state.pid)
        assertNull(state.start)
        assertNull(state.ns)
        assertNull(state.guest)
        assertNull(state.guestStart)
        assertNull(ChrootState.parse("ready -1 2")!!.pid)
    }

    @Test
    fun readsTheStartTimeFromProcStat() {
        val fields = (3..52).joinToString(" ") { if (it == 22) "987654" else it.toString() }
        assertEquals(987654L, ChrootState.startTime("24287 (bash) $fields"))
        // 程式名稱可能含空白和右括號
        assertEquals(987654L, ChrootState.startTime("24287 (a b) c) $fields"))
        assertNull(ChrootState.startTime("24287 (bash) S 1 2"))
        assertNull(ChrootState.startTime(""))
    }
}
