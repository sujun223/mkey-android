package com.mkey.carkey

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * 桌面小组件：不解锁手机、不打开 App，点一下就发蓝牙指令
 */
class MKeyWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_CMD = "com.mkey.carkey.WIDGET_CMD"
        const val EXTRA_SUB = "sub"

        fun refresh(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(android.content.ComponentName(ctx, MKeyWidget::class.java))
            ids.forEach { bind(ctx, mgr, it) }
        }

        fun bind(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val v = RemoteViews(ctx.packageName, R.layout.widget)
            v.setTextViewText(R.id.widget_status, if (KeyService.status.value.ready) "已连接" else "M KEY")
            v.setOnClickPendingIntent(R.id.widget_unlock, pend(ctx, Sub.UNLOCK))
            v.setOnClickPendingIntent(R.id.widget_lock, pend(ctx, Sub.LOCK))
            v.setOnClickPendingIntent(R.id.widget_trunk, pend(ctx, Sub.TRUNK))
            v.setOnClickPendingIntent(R.id.widget_find, pend(ctx, Sub.FIND))
            mgr.updateAppWidget(id, v)
        }

        private fun pend(ctx: Context, sub: String): PendingIntent {
            val i = Intent(ctx, MKeyWidget::class.java).setAction(ACTION_CMD).putExtra(EXTRA_SUB, sub)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(ctx, sub.hashCode(), i, flags)
        }
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { bind(ctx, mgr, it) }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == ACTION_CMD) {
            val sub = intent.getStringExtra(EXTRA_SUB) ?: return
            KeyService.command(ctx, sub)
            refresh(ctx)
        }
    }
}