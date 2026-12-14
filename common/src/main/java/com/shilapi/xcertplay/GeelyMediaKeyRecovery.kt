package com.shilapi.xcertplay

/**
 * 仅主线程调用。回到投屏和原厂归还媒体焦点的顺序不固定。
 * 语音占用时只保留当前会话的一次恢复请求，不反复向系统注册。
 */
internal class GeelyMediaKeyRecovery<T : Any>(
    private val current: () -> T?,
    private val focused: () -> Boolean,
    private val allowed: () -> Boolean,
    private val restore: (T) -> Unit,
) {
    private var owner: T? = null
    private var pending = false

    fun isBoundTo(session: T?): Boolean = session === owner

    fun onProjection(session: T?) {
        if (session === owner) return
        owner = session
        pending = session != null
        retryIfPending()
    }

    fun onFocusGained(session: T) {
        if (session !== owner) return
        pending = true
        retryIfPending()
    }

    /** 借用宿主已有的前台检查。仅在被语音或通话暂时拦住时才需复查。 */
    fun retryIfPending() {
        if (!pending) return
        val session = owner ?: return
        pending = false
        if (session !== current() || !focused()) return
        if (allowed()) restore(session) else pending = true
    }
}
