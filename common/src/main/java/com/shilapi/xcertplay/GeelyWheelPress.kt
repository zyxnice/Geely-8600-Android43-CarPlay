package com.shilapi.xcertplay

import android.view.KeyEvent

/** 仅处理 H53 原厂 OK。267 是滚轮内按，24/25 仍由原厂调音量。主线程调用。 */
internal class GeelyWheelPress<T : Any> {
    private var owner: T? = null
    private var started = -1L
    private var blockedUntil = -1L

    /** 模式切换与硬键由不同队列送达。丢弃切换前已经产生、却尚未派发的事件。 */
    fun invalidate(now: Long) {
        owner = null
        blockedUntil = now + MODE_SETTLE_MS
    }

    /** session 为空表示不在可操作的投屏场景。只有完整短按的松开事件返回 true。 */
    fun accept(event: KeyEvent, now: Long, session: T?): Boolean {
        if (event.keyCode != OK) return false
        val previous = owner
        owner = null
        if (session == null || event.isCanceled || event.isLongPress || event.repeatCount != 0 ||
            event.downTime <= blockedUntil || now - event.eventTime !in 0L..MAX_DELAY_MS) return false

        if (event.action == KeyEvent.ACTION_DOWN) {
            // 不允许第二次 DOWN 将长按重新计时，也不重放同一对事件。
            if (event.downTime > started && event.eventTime == event.downTime) {
                owner = session
                started = event.downTime
            }
            return false
        }
        return event.action == KeyEvent.ACTION_UP && previous === session &&
            event.downTime == started && event.eventTime - started in 1L..SHORT_PRESS_MS
    }

    companion object {
        const val OK = 267
        const val MODE_SWITCH = 268
        // 实车三次短按 142–162 ms，留出余量并低于原厂 800 ms 长按计时。
        private const val SHORT_PRESS_MS = 450L
        const val MAX_DELAY_MS = 500L
        private const val MODE_SETTLE_MS = 350L
    }
}
