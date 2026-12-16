package com.mkey.carkey

import android.content.Context

class Prefs(ctx: Context) {
    val ctx: Context = ctx.applicationContext
    private val sp = ctx.getSharedPreferences("mkey", Context.MODE_PRIVATE)

    var pkeEnabled: Boolean
        get() = sp.getBoolean("pke", false)
        set(v) = sp.edit().putBoolean("pke", v).apply()

    var unlockMeters: Float
        get() = sp.getFloat("unlockM", 5f)
        set(v) = sp.edit().putFloat("unlockM", v).apply()

    var lockMeters: Float
        get() = sp.getFloat("lockM", 12f)
        set(v) = sp.edit().putFloat("lockM", v).apply()

    var lastDeviceName: String
        get() = sp.getString("dev", "") ?: ""
        set(v) = sp.edit().putString("dev", v).apply()

    var lastDeviceAddr: String
        get() = sp.getString("addr", "") ?: ""
        set(v) = sp.edit().putString("addr", v).apply()
}