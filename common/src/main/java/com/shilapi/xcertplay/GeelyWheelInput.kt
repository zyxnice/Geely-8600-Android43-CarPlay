package com.shilapi.xcertplay

import android.content.Context
import android.database.ContentObserver
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import com.shilapi.xcertplay.media.GeelyAudioCapabilities
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "DiPlay-Wheel"
private const val WORK_MODE = "WORK_MODE"
private const val LISTENER = "android.view.IHardkeyListener"

/** H53 的单向 onKeyStatusChange(KeyEvent)。标准 SDK 不含该接口。 */
internal class GeelyWheelCallback(@Volatile private var receive: ((KeyEvent) -> Unit)?) : Binder() {
    init { attachInterface(null, LISTENER) }

    fun detach() {
        receive = null
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(LISTENER)
            return true
        }
        if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(LISTENER)
        if (data.readInt() != 0) {
            val event = KeyEvent.CREATOR.createFromParcel(data)
            if (event.keyCode == GeelyWheelPress.OK || event.keyCode == GeelyWheelPress.MODE_SWITCH) {
                receive?.invoke(event)
            }
        }
        return true
    }
}

/** 仅在宿主前台旁听原厂硬键。注册失败时保留原厂行为，不启用第二条广播触发路径。 */
internal class GeelyWheelInput<T : Any>(
    private val current: () -> T?,
    private val mode: () -> Int,
    private val toggle: (T, Long, () -> Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val press = GeelyWheelPress<T>()
    private val callback = GeelyWheelCallback { event -> main.post { handle(event) } }
    private var unregister: (() -> Unit)? = null
    private var stopObserving: (() -> Unit)? = null
    private var closed = false
    private val generation = AtomicInteger()

    fun invalidate() {
        generation.incrementAndGet()
        press.invalidate(SystemClock.uptimeMillis())
    }

    internal fun handle(event: KeyEvent) {
        if (closed) return
        if (event.keyCode == GeelyWheelPress.MODE_SWITCH) {
            invalidate()
            return
        }
        val workMode = mode()
        val owner = if (workMode == 0) current() else null
        val accepted = press.accept(event, SystemClock.uptimeMillis(), owner)
        Log.i(TAG, "267 action=${event.action} repeat=${event.repeatCount} duration=${event.eventTime - event.downTime} " +
            "mode=$workMode eligible=${owner != null} short=$accepted")
        if (!accepted || owner == null) return

        // 原厂模式通知可能晚于松开事件，尤其是按 OK 退出 HUD 的场景。
        // 输入队列可能被上一次触控写入阻塞。工作线程只读计数器和原始截止时间，不访问 Activity。
        val counter = generation
        val ticket = counter.get()
        val deadline = event.eventTime + GeelyWheelPress.MAX_DELAY_MS
        val valid = { ticket == counter.get() && SystemClock.uptimeMillis() <= deadline }
        main.postDelayed({
            if (valid() && mode() == 0 && current() === owner) {
                toggle(owner, event.downTime, valid)
            } else {
                Log.i(TAG, "short press discarded before dispatch")
            }
        }, 120L)
    }

    private fun register(context: Context) {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) = invalidate()
        }
        resolver.registerContentObserver(Settings.System.getUriFor(WORK_MODE), false, observer)
        stopObserving = { resolver.unregisterContentObserver(observer) }

        val manager = checkNotNull(context.getSystemService("hardkey"))
        val type = Class.forName(LISTENER)
        val listener = Class.forName("$LISTENER\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, callback)
        val remove = manager.javaClass.getMethod("unregisterHardkey", type)
        val add = manager.javaClass.getMethod("registerHardkey", type)
        unregister = { remove.invoke(manager, listener) }
        invalidate()
        add.invoke(manager, listener)
        Log.i(TAG, "hardkey registration requested")
    }

    fun close() {
        closed = true
        invalidate()
        callback.detach()
        main.removeCallbacksAndMessages(null)
        runCatching { unregister?.invoke() }.onFailure { Log.w(TAG, "hardkey unregister failed", it) }
        runCatching { stopObserving?.invoke() }.onFailure { Log.w(TAG, "mode observer removal failed", it) }
        unregister = null
        stopObserving = null
    }

    companion object {
        fun <T : Any> open(
            context: Context,
            current: () -> T?,
            toggle: (T, Long, () -> Boolean) -> Unit,
        ): GeelyWheelInput<T>? {
            if (!GeelyAudioCapabilities.defaultsToOemRouting(
                    context.packageName, Build.VERSION.SDK_INT, Build.BOARD, Build.DISPLAY,
                )) return null
            val resolver = context.contentResolver
            val input = GeelyWheelInput(current, {
                runCatching { Settings.System.getInt(resolver, WORK_MODE, -1) }.getOrDefault(-1)
            }, toggle)
            return runCatching {
                input.register(context)
                input
            }.getOrElse {
                input.close()
                Log.w(TAG, "hardkey unavailable", it)
                null
            }
        }
    }
}
