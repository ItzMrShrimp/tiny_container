// ChrootState.kt -- This file is part of tiny_container.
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

/**
 * supervisor.sh 寫的 state 檔，一行：
 *
 * ```
 * starting <pid> <啟動時間>
 * mounting <pid> <啟動時間> <namespace>
 * ready    <pid> <啟動時間> <namespace> <guest pid> <guest 啟動時間>
 * stopped  <pid> <啟動時間>
 * ```
 *
 * 啟動時間是 /proc/<pid>/stat 的第 22 欄（開機後的 clock tick）。pid 和 namespace 的 inode
 * 都會被重複使用，加上啟動時間才能確定是同一個程序。
 *
 * state 檔在 App 的目錄裡，guest 也寫得到，所以每個欄位都要檢查格式，不符合的當作 null；
 * 只有檢查過的數字才會被放進 root 執行的指令。
 */
data class ChrootState(
    val word: String,
    val pid: Int? = null,
    val start: Long? = null,
    val ns: String? = null,
    val guest: Int? = null,
    val guestStart: Long? = null
) {
    /** supervisor 還在啟動或執行中 */
    val isRunning get() = word in RUNNING

    override fun toString() = listOfNotNull(word, pid, start, ns, guest, guestStart).joinToString(" ")

    companion object {
        private val RUNNING = setOf("starting", "mounting", "ready")
        private val WORDS = RUNNING + "stopped"
        private val NUMBER = Regex("\\d{1,18}")
        private val NAMESPACE = Regex("mnt:\\[\\d{1,18}]")

        /** 解析 state 檔的內容；空的或不認得的狀態傳回 null */
        fun parse(text: String?): ChrootState? {
            val fields = text?.trim()?.split(Regex("\\s+"))?.takeIf { it.first().isNotEmpty() } ?: return null
            val word = fields[0].takeIf { it in WORDS } ?: return null
            fun number(index: Int) = fields.getOrNull(index)?.takeIf { NUMBER.matches(it) }
            return ChrootState(
                word = word,
                pid = number(1)?.toIntOrNull(),
                start = number(2)?.toLongOrNull(),
                ns = fields.getOrNull(3)?.takeIf { NAMESPACE.matches(it) },
                guest = number(4)?.toIntOrNull(),
                guestStart = number(5)?.toLongOrNull()
            )
        }

        /**
         * /proc/<pid>/stat 的第 22 欄（啟動時間）。第 2 欄的程式名稱可能含空白和括號，
         * 所以從最後一個 `)` 之後開始算，第 3 欄是那之後的第 1 個欄位。
         */
        fun startTime(stat: String): Long? =
            stat.substringAfterLast(')', "").trim().split(' ').getOrNull(19)?.toLongOrNull()
    }
}
