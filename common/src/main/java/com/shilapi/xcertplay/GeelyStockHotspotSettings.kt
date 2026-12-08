package com.shilapi.xcertplay

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.compat.GeelyStockHotspotBridge
import com.shilapi.xcertplay.compat.GeelyStockHotspotPolicy.Action
import com.shilapi.xcertplay.compat.GeelyStockHotspotPolicy.Snapshot
import com.shilapi.xcertplay.compat.GeelyStockHotspotPolicy.State
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One inset group in the approved settings UI. Entry/refresh only read actual state.
 * Confirmed operations use the application context; Activity teardown cannot strand a half-write.
 */
internal class GeelyStockHotspotSettings(activity: Activity) {
    private val owner = WeakReference(activity)
    private val consent = GeelyStockHotspotConsent()
    private var attached = false
    private var resumed = false
    private var dialog: AlertDialog? = null
    private var stateRow: DiPlayRow? = null
    private var notice: TextView? = null
    private var refresh: DiPlayNavRow? = null
    private var enable: DiPlayNavRow? = null
    private var restore: DiPlayNavRow? = null
    private var reboot: DiPlayNavRow? = null

    fun resume() {
        resumed = true
        consent.resume()
        if (observers.none { it.get() === this }) observers.add(WeakReference(this))
        update()
        refreshOnEntry()
    }

    fun pause() {
        resumed = false
        consent.pause()
        dialog?.dismiss()
        dialog = null
    }

    fun detach() {
        attached = false
        consent.detach()
        dialog?.dismiss()
        dialog = null
        stateRow = null
        notice = null
        refresh = null
        enable = null
        restore = null
        reboot = null
    }

    fun dispose() {
        pause()
        detach()
        observers.removeAll { it.get() == null || it.get() === this }
        owner.clear()
    }

    fun attach(parent: LinearLayout) {
        val activity = owner.get() ?: return
        attached = true
        consent.attach()
        parent.addView(activity.diPlayGroupCaption("原厂热点"), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = activity.dpB(26)
        })
        val group = DiPlayGroup(activity)
        stateRow = DiPlayRow(activity).also {
            group.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
        fun action(title: String, kind: Action): DiPlayNavRow =
            DiPlayNavRow(activity, kind != Action.STATUS).apply {
                text = title
                setOnClickListener {
                    if (kind == Action.STATUS) {
                        if (resumed && attached) submit(activity.applicationContext, kind)
                    } else confirm(kind)
                }
                group.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
        refresh = action("刷新状态", Action.STATUS)
        enable = action("永久启用 5GHz（重启生效）", Action.ENABLE)
        reboot = action("立即重启以生效", Action.REBOOT)
        restore = action("恢复原厂 2.4GHz", Action.RESTORE)
        parent.addView(group, LinearLayout.LayoutParams(-1, -2))
        notice = activity.diPlayNote(NOTE, DiPlayB.Label2).also {
            parent.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
        update()
        refreshOnEntry()
    }

    private fun refreshOnEntry() {
        val activity = owner.get() ?: return
        if (attached && resumed && !busy.get()) submit(activity.applicationContext, Action.STATUS)
    }

    private fun confirm(action: Action) {
        val activity = owner.get() ?: return
        if (busy.get() || GeelyStockHotspotBridge.busy()) return
        val current = snapshot ?: return
        val allowed = when (action) {
            Action.ENABLE -> current.canEnable
            Action.RESTORE -> current.canRestore
            Action.REBOOT -> current.canReboot
            Action.STATUS -> false
        }
        if (!allowed) return
        val ticket = consent.offer(action) ?: return
        val title = when (action) {
            Action.ENABLE -> "永久启用 5GHz？"
            Action.RESTORE -> "恢复原厂 2.4GHz？"
            else -> if (current.fiveGhzWritten) "重启车机使 5GHz 生效？" else "重启车机使原厂 2.4GHz 生效？"
        }
        val positive = when (action) {
            Action.ENABLE -> "已停车，启用并重启"
            Action.RESTORE -> "已停车，恢复并重启"
            else -> "已停车，立即重启"
        }
        val description = when (action) {
            Action.ENABLE -> "原厂热点将改为开机使用 5GHz。系统升级或刷机可能覆盖此修改。"
            Action.RESTORE -> "将恢复原厂 2.4GHz 热点配置。"
            else -> "让已写入的热点配置在本次完整启动后生效。"
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage("$description\n\n将重启车机并断开当前 CarPlay，请确认车辆已停稳且不影响使用。\n\n只调整 Wi-Fi 热点频段，不改变 4G SIM 上网。")
            .setNegativeButton("取消") { _, _ -> consent.cancel(ticket) }
            .setPositiveButton(positive) { _, _ ->
                val accepted = consent.confirm(ticket)
                if (accepted != null) submit(activity.applicationContext, accepted)
            }
            .create()
            .also { confirmation ->
                confirmation.setOnCancelListener { consent.cancel(ticket) }
                confirmation.setOnDismissListener {
                    consent.cancel(ticket)
                    if (dialog === confirmation) dialog = null
                }
                confirmation.show()
                for (which in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)) {
                    confirmation.getButton(which)?.apply {
                        minHeight = activity.dpB(64)
                        minimumHeight = activity.dpB(64)
                    }
                }
            }
    }

    private fun update() {
        if (!attached || !resumed) return
        val current = snapshot
        val processing = busy.get()
        val pendingWriter = GeelyStockHotspotBridge.busy() && !processing
        val title: String
        val detail: String
        var color = DiPlayB.Label
        if (processing) {
            title = if (lastAction == Action.STATUS) "正在读取热点状态…" else "正在处理热点设置…"
            detail = if (lastAction == Action.STATUS) "读取系统配置与实际运行频段。" else "正在写入与校验，请勿断电；确认后的事务会在本机完成或安全回退。"
        } else if (pendingWriter) {
            title = "操作结果尚未确认"
            detail = "暂不重复修改。可稍后刷新，或在停车后通过原车入口重启并再次核对。"
            color = DiPlayB.OrangeText
        } else if (current == null) {
            title = "尚未读取热点状态"
            detail = "刷新后查看系统配置和实际运行频段。"
        } else {
            when (current.state) {
                State.ACTIVE -> {
                    title = "5GHz 已生效"
                    detail = "主信道 " + current.actualPrimary + " · " + current.widthMhz + "MHz"
                    color = DiPlayB.GreenText
                }
                State.STOCK -> {
                    title = "原厂 2.4GHz"
                    detail = "当前热点信道 " + current.actualPrimary + "。"
                }
                State.PENDING_REBOOT -> {
                    title = if (current.fiveGhzWritten) "5GHz 已写入，待重启" else "原厂 2.4GHz 已恢复，待重启"
                    detail = if (current.canReboot) "完整重启后生效；当前运行可能仍为之前的配置。"
                        else "当前运行与磁盘配置不同，请停车后从原车入口完整重启，再刷新核对。"
                    color = DiPlayB.OrangeText
                }
                State.RF_UNKNOWN -> {
                    title = if (current.fiveGhzWritten) "系统配置 5GHz，运行状态未确认" else "系统配置原厂 2.4GHz，运行状态未确认"
                    detail = "热点可能未开启，或暂时无法读取实际频段；这不代表写入失败。"
                }
                State.BUSY -> {
                    title = "本地事务处理中"
                    detail = "请勿重复操作或断电。若长时间未结束，请停车后从原车入口重启，再刷新核对。"
                    color = DiPlayB.OrangeText
                }
                State.ROLLED_BACK -> {
                    title = "上次操作未完成，配置已还原"
                    detail = "原厂 2.4GHz 文件已恢复；实际运行频段请再次刷新核对。"
                    color = DiPlayB.OrangeText
                }
                State.RECOVERY_REQUIRED -> {
                    title = "需要本地恢复"
                    detail = if (current.canRestore) "已核验本机恢复数据，可恢复原厂 2.4GHz。" else "当前恢复条件未满足，请保留现场信息并联系维护人员。"
                    color = DiPlayB.OrangeText
                }
                else -> {
                    title = if (current.reason == "unsupported_firmware") "此车机版本不支持该功能" else "暂时无法确认系统状态"
                    detail = "未能核验系统版本或本地维护能力，暂不提供写入。可刷新重试。"
                    color = DiPlayB.OrangeText
                }
            }
        }
        stateRow?.bind(title, detail)
        stateRow?.label?.setTextColor(color)
        stateRow?.contentDescription = title + "。" + detail
        refresh?.isEnabled = !processing
        val permitted = !processing && !pendingWriter
        enable?.apply {
            visibility = if (current?.canEnable == true) View.VISIBLE else View.GONE
            isEnabled = permitted
        }
        restore?.apply {
            visibility = if (current?.canRestore == true) View.VISIBLE else View.GONE
            isEnabled = permitted
        }
        reboot?.apply {
            visibility = if (current?.canReboot == true) View.VISIBLE else View.GONE
            isEnabled = permitted
        }
        notice?.text = if (message.isNullOrEmpty()) NOTE else NOTE + "\n" + message.orEmpty()
    }

    companion object {
        private const val NOTE = "只调整 Wi-Fi 热点频段，不改变 4G SIM 上网。修改需停车并重启。"
        private val busy = AtomicBoolean(false)
        private val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "diplay-stock-hotspot-settings").apply { isDaemon = true }
        }
        private val main = Handler(Looper.getMainLooper())
        private val observers = ArrayList<WeakReference<GeelyStockHotspotSettings>>()
        private var snapshot: Snapshot? = null
        private var lastAction = Action.STATUS
        private var message: String? = null

        private fun notifyRows() {
            val iterator = observers.iterator()
            while (iterator.hasNext()) {
                val observer = iterator.next().get()
                if (observer == null) iterator.remove() else observer.update()
            }
        }

        private fun submit(context: Context, action: Action) {
            if (!busy.compareAndSet(false, true)) return
            lastAction = action
            message = null
            notifyRows()
            executor.execute {
                val outcome = GeelyStockHotspotBridge.perform(context.applicationContext, action)
                val readBack = if (action != Action.STATUS && !outcome.rebootRequested && !GeelyStockHotspotBridge.busy()) {
                    GeelyStockHotspotBridge.perform(context.applicationContext, Action.STATUS)
                } else null
                main.post {
                    snapshot = if (action == Action.STATUS) outcome.snapshot else readBack?.snapshot
                    message = when {
                        outcome.rebootRequested -> "已发送完整重启请求；启动后请再次核对实际频段。"
                        outcome.message == "already_configured" -> "目标配置已满足，未重复写入或重启。"
                        outcome.message.isNotEmpty() -> {
                            Log.w("GeelyStockHotspot", "Maintenance result: " + outcome.message)
                            "本次操作未确认完成，请以刷新后的实际状态为准。"
                        }
                        else -> null
                    }
                    busy.set(false)
                    notifyRows()
                }
            }
        }
    }
}
