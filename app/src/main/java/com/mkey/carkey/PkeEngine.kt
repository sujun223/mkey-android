package com.mkey.carkey

import kotlin.math.log10
import kotlin.math.pow

/**
 * 靠近解锁 / 远离上锁 判定，逻辑与 iOS build 6 对齐：
 * 1. 最近 5 拍 RSSI 取中位数算距离，单拍抖动不影响方向
 * 2. 死区只暂停计数，不清零
 * 3. 信号明显变弱（≤ -88 dBm 或单拍 ≤ -92）也算一拍远离，弱信号两拍即锁
 * 4. 解锁后 8 秒内不判上锁；刚连上 6 秒内不判上锁
 */
class PkeEngine(
    private val prefs: Prefs,
    private val onStatus: (Double, String) -> Unit,
    private val onCommand: (String) -> Unit
) {
    private val txPower = -59.0
    private val n = 2.2
    private val samples = ArrayDeque<Int>()
    private var hitCount = 0
    private var lastDir = 0
    private var unlocked = false
    private var unlockedAt = 0L
    private var lastNearAt = 0L
    private var lastLockAt = 0L
    private var linkStartAt = 0L

    var meters = 0.0
        private set
    var text = "待机"
        private set

    fun linkReset() {
        samples.clear()
        hitCount = 0
        lastDir = 0
        linkStartAt = System.currentTimeMillis()
    }

    fun reset() {
        linkReset()
        unlocked = false
        lastNearAt = 0L
        lastLockAt = 0L
        meters = 0.0
        text = "待机"
    }

    fun update(rssi: Int) {
        if (rssi >= 0) return
        samples.addLast(rssi)
        while (samples.size > 5) samples.removeFirst()

        if (!prefs.pkeEnabled) {
            text = "未开启"
            samples.clear()
            onStatus(meters, text)
            return
        }
        if (samples.size < 2) {
            text = "校准中"
            onStatus(meters, text)
            return
        }

        val sorted = samples.sorted()
        val smooth = sorted[sorted.size / 2]
        val d = 10.0.pow((txPower - smooth) / (10 * n))
        meters = Math.round(d * 10) / 10.0

        val weak = smooth <= -88 || rssi <= -92
        val near = meters <= prefs.unlockMeters && !weak
        val far = meters >= prefs.lockMeters || weak
        val now = System.currentTimeMillis()

        if (near) {
            lastNearAt = now
            if (lastDir != 1) { lastDir = 1; hitCount = 0 }
            hitCount++
            text = String.format("靠近中 %.1f m", meters)
            if (!unlocked && hitCount >= 2) {
                unlocked = true
                unlockedAt = now
                hitCount = 0
                text = "已靠近，解锁"
                onCommand(Sub.UNLOCK)
            }
            onStatus(meters, text)
            return
        }

        if (far) {
            val recentlyNear = now - lastNearAt < 900_000
            if (!unlocked && !recentlyNear) { text = String.format("距离 %.1f m", meters); onStatus(meters, text); return }
            if (now - unlockedAt < 8_000) { text = String.format("距离 %.1f m", meters); onStatus(meters, text); return }
            if (now - linkStartAt < 6_000) { text = "刚连上，等信号稳住"; onStatus(meters, text); return }
            if (now - lastLockAt < 300_000) { text = "已上锁"; onStatus(meters, text); return }

            if (lastDir != -1) { lastDir = -1; hitCount = 0 }
            hitCount++
            val need = if (weak) 2 else 3
            text = if (weak) "信号变弱，判定远离 $hitCount/$need" else String.format("远离中 %.1f m", meters)
            if (hitCount >= need) {
                unlocked = false
                hitCount = 0
                lastLockAt = now
                text = "已远离，上锁"
                onCommand(Sub.LOCK)
            }
            onStatus(meters, text)
            return
        }

        text = String.format("距离 %.1f m", meters)
        onStatus(meters, text)
    }

    companion object {
        /** 距离反解成模块 PKE 用的 RSSI 阈值 */
        fun rssiForMeters(m: Double): Int =
            Math.round(-59.0 - 22.0 * log10(if (m < 0.5) 0.5 else m)).toInt()
    }
}