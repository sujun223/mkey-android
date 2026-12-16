package com.mkey.carkey

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机自启：只要 PKE 开着，就把钥匙服务拉起来 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            if (Prefs(ctx).pkeEnabled) KeyService.start(ctx)
        }
    }
}