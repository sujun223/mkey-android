package com.mkey.carkey

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class AppStatus(
    val connected: Boolean = false,
    val ready: Boolean = false,
    val name: String = "",
    val rssi: Int = -99,
    val meters: Double = 0.0,
    val pkeText: String = "待机",
    val logs: List<String> = emptyList()
)

class KeyService : Service() {

    companion object {
        const val CH = "mkey"
        const val ACTION_START = "com.mkey.carkey.START"
        const val ACTION_STOP = "com.mkey.carkey.STOP"
        const val ACTION_CMD = "com.mkey.carkey.CMD"
        const val EXTRA_SUB = "sub"
        const val NOTIF_ID = 4211

        val SVC: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val WRITE: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val NOTIFY: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        val status = mutableStateOf(AppStatus())

        fun start(ctx: Context) {
            val i = Intent(ctx, KeyService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun command(ctx: Context, sub: String) {
            val i = Intent(ctx, KeyService::class.java).setAction(ACTION_CMD).putExtra(EXTRA_SUB, sub)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, KeyService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var prefs: Prefs
    private var adapter: BluetoothAdapter? = null
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private val rx = StringBuilder()
    private var randkey = ""
    private var randkeyAt = 0L
    private var pendingCmd: String? = null
    private var readCount = 0
    private var lastWriteAt = 0L
    private var scanning = false
    private var directFails = 0
    private var dropCount = 0
    private var lastDropAt = 0L
    private var reconnectDelay = 1500L
    private var handshakeTry = 0
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var pke: PkeEngine

    // 写入串行化：安卓的 GATT 一次只允许一个操作在飞，并发写会直接失败
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writing = false
    private var descPending = false

    private val handshakeWatch = object : Runnable {
        override fun run() {
            if (randkey.isNotEmpty()) return
            if (handshakeTry < 4) {
                sendHandshake()
            } else {
                log("模块一直没回随机码，重连一次")
                forceReconnect()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = bm.adapter
        pke = PkeEngine(prefs, { m, t ->
            status.value = status.value.copy(meters = m, pkeText = t)
        }, { sub ->
            log("判定 ${Sub.title(sub)}：${String.format(Locale.US, "%.1f", pke.meters)} m / ${status.value.rssi} dBm")
            sendCommand(sub)
        })
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        when (intent?.action) {
            ACTION_STOP -> {
                cleanup()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CMD -> {
                intent.getStringExtra(EXTRA_SUB)?.let { sendCommand(it) }
                ensureConnected()
                return START_STICKY
            }
            else -> ensureConnected()
        }
        return START_STICKY
    }

    // ---------- 前台通知 ----------

    private fun ensureForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(NotificationChannel(CH, "钥匙连接", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(this, CH)
            .setContentTitle("M KEY")
            .setContentText(if (status.value.ready) "已连接 ${status.value.name}" else "正在连接车辆…")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    // ---------- 连接 ----------

    private fun ensureConnected() {
        if (gatt != null) return
        val a = adapter
        if (a == null || !a.isEnabled) {
            log("蓝牙未开启")
            return
        }
        val addr = prefs.lastDeviceAddr
        if (addr.isNotEmpty() && directFails < 2) {
            try {
                val dev = a.getRemoteDevice(addr)
                connect(dev, true)
                return
            } catch (e: Exception) {
                log("上次的设备地址打不开，改扫描")
            }
        }
        startScan()
    }

    private fun startScan() {
        val a = adapter ?: return
        if (scanning) return
        val scanner = a.bluetoothLeScanner
        if (scanner == null) {
            log("这台机器不支持 BLE 扫描")
            return
        }
        scanning = true
        log("开始扫描模块")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, settings, scanCb)
        } catch (e: Exception) {
            scanning = false
            log("扫描起不来：${e.message}")
            return
        }
        handler.postDelayed({ stopScan() }, 12_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCb)
        } catch (e: Exception) {
            // ignore
        }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = try { result.device.name } catch (e: SecurityException) { null }
            if (Kd.isKeyModule(name) && result.rssi > -95) {
                log("扫到 ${name ?: "模块"}，连接")
                stopScan()
                connect(result.device, false)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("扫描失败 $errorCode")
        }
    }

    private fun connect(device: BluetoothDevice, direct: Boolean) {
        val nm = try { device.name } catch (e: SecurityException) { device.address }
        log("连接 ${nm ?: device.address}" + if (direct) "（上次的设备）" else "")
        prefs.lastDeviceAddr = device.address
        status.value = status.value.copy(name = nm ?: device.address, connected = false, ready = false)
        gatt = try {
            // autoConnect=false：主动连接更快，模块也不会在等待期被系统挂起
            device.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            log("连接异常：${e.message}")
            null
        }
        handler.postDelayed({
            if (gatt != null && !status.value.connected) {
                log("连接超时，重来")
                forceReconnect()
            }
        }, 8_000)
    }

    private val gattCb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                directFails = 0
                log("已连接，读服务")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("断开：$status" + if (status == 19) "（模块主动断开）" else "")
                onLost(status)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val s = g.getService(SVC)
            if (s == null) {
                log("没找到钥匙服务，可能被别的设备占着")
                forceReconnect()
                return
            }
            writeChar = s.getCharacteristic(WRITE)
            notifyChar = s.getCharacteristic(NOTIFY)
            if (writeChar == null) {
                log("没找到可写特征值")
                forceReconnect()
                return
            }
            KeyService.status.value = KeyService.status.value.copy(connected = true)
            pke.linkReset()
            randkey = ""
            handshakeTry = 0
            // 先开通知（等回调），再握手：两件事不能同时抢 GATT 通道
            val c = notifyChar
            if (c == null) {
                sendHandshake()
            } else {
                g.setCharacteristicNotification(c, true)
                val d = c.getDescriptor(CCCD)
                if (d == null) {
                    log("没有通知开关，直接握手")
                    sendHandshake()
                } else {
                    descPending = true
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        g.writeDescriptor(d)
                    }
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            descPending = false
            log("通知已开（$status）")
            sendHandshake()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writing = false
            if (status != 0) log("写入返回 $status，继续发下一帧")
            pumpWrite()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            handle(c.value)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            tickRssi(rssi)
        }
    }

    private fun tickRssi(rssi: Int) {
        readCount++
        status.value = status.value.copy(rssi = rssi)
        pke.update(rssi)
        if (readCount % 6 == 0 && status.value.ready && System.currentTimeMillis() - lastWriteAt > 5_000) {
            enqueueWrite(Kd.resetFrame(Kd.passwordFor(status.value.name)))
        }
    }

    private val rssiLoop = object : Runnable {
        override fun run() {
            val g = gatt
            if (g != null && status.value.ready) {
                try {
                    g.readRemoteRssi()
                } catch (e: Exception) {
                    // ignore
                }
            }
            handler.postDelayed(this, 1_000)
        }
    }

    // ---------- 协议 ----------

    private fun sendHandshake() {
        if (gatt == null) return
        handshakeTry++
        val pwd = Kd.passwordFor(status.value.name)
        log("握手（密码 $pwd）第 $handshakeTry 次")
        enqueueWrite(Kd.resetFrame(pwd))
        handler.removeCallbacks(handshakeWatch)
        if (randkey.isEmpty() && handshakeTry < 5) handler.postDelayed(handshakeWatch, 1_800)
    }

    private fun handle(data: ByteArray?) {
        if (data == null || data.isEmpty()) return
        val hexIn = Kd.bytesToHex(data)
        if (data[0] != 0x55.toByte()) {
            val txt = String(data, Charsets.UTF_8).trim()
            if (txt.isNotEmpty() && txt.all { it.code in 32..126 }) log("模块原文：$txt") else log("模块回包(非文本) $hexIn")
        }
        rx.append(hexIn)
        var guard = 0
        while (guard++ < 40) {
            val idx = rx.indexOf("55AA")
            if (idx < 0) {
                if (rx.length > 2) rx.delete(0, rx.length - 2)
                break
            }
            if (idx > 0) rx.delete(0, idx)
            val total = Kd.frameLength(rx.toString()) * 2
            if (total <= 0) {
                rx.delete(0, 2)
                continue
            }
            if (rx.length < total) break
            val frame = rx.substring(0, total)
            rx.delete(0, total)
            val cmd = frame.substring(6, 8)
            val trcd = frame.substring(12, 14)
            val mode = frame.substring(14, 16)
            val msg = if (frame.length > 16) frame.substring(16, frame.length - 2) else ""
            if (cmd == "10" && trcd == "04" && mode == "00" && msg.length >= 6) {
                randkey = msg
                randkeyAt = System.currentTimeMillis()
                handler.removeCallbacks(handshakeWatch)
                log("拿到随机码 $randkey")
                markReady()
                pendingCmd?.let { c ->
                    pendingCmd = null
                    fire(c)
                }
            } else {
                log("回包 $cmd/$trcd/$mode $msg")
            }
        }
    }

    private fun markReady() {
        if (!status.value.ready) {
            status.value = status.value.copy(ready = true, connected = true)
            handler.removeCallbacks(rssiLoop)
            handler.post(rssiLoop)
            log("握手完成，链路可用")
        }
        pushModulePKE()
    }

    private fun pushModulePKE() {
        if (!prefs.pkeEnabled) return
        val u = PkeEngine.rssiForMeters(prefs.unlockMeters.toDouble())
        val l = PkeEngine.rssiForMeters(prefs.lockMeters.toDouble())
        log("PKE 开，阈值 $u/$l")
        enqueueWrite("OEPKE,1#\r\n".toByteArray())
        handler.postDelayed({ enqueueWrite("PKESET,1,$u,$l\r\n".toByteArray()) }, 300)
    }

    fun sendCommand(sub: String) {
        if (!status.value.ready) {
            pendingCmd = sub
            log("还没就绪，${Sub.title(sub)} 排队，连上立刻发")
            ensureConnected()
            if (randkey.isEmpty() && gatt != null && !descPending) sendHandshake()
            return
        }
        if (System.currentTimeMillis() - randkeyAt > 1_200) {
            pendingCmd = sub
            log("随机码过期，重新握手再发")
            sendHandshake()
            return
        }
        fire(sub)
    }

    private fun fire(sub: String) {
        val frame = Kd.commandFrame(randkey, sub)
        log("下发 ${Sub.title(sub)} → ${Kd.bytesToHex(frame)}")
        enqueueWrite(frame)
    }

    private fun enqueueWrite(bytes: ByteArray) {
        if (writeQueue.size > 12) writeQueue.removeFirst()
        writeQueue.addLast(bytes)
        pumpWrite()
    }

    private fun pumpWrite() {
        if (writing || descPending) return
        val g = gatt ?: return
        val c = writeChar ?: return
        val data = writeQueue.removeFirstOrNull() ?: return
        writing = true
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = data
                g.writeCharacteristic(c)
            }
        } catch (e: Exception) {
            log("写入异常：${e.message}")
            false
        }
        lastWriteAt = System.currentTimeMillis()
        if (!ok) {
            writing = false
            writeQueue.addFirst(data)
            handler.postDelayed({ pumpWrite() }, 200)
        }
    }

    // ---------- 生命周期 ----------

    private fun forceReconnect() {
        val g = gatt
        gatt = null
        writeChar = null
        notifyChar = null
        writing = false
        descPending = false
        writeQueue.clear()
        rx.setLength(0)
        randkey = ""
        status.value = status.value.copy(connected = false, ready = false)
        pke.linkReset()
        try {
            g?.disconnect()
            g?.close()
        } catch (e: Exception) {
            // ignore
        }
        handler.removeCallbacks(rssiLoop)
        handler.removeCallbacks(handshakeWatch)
        handler.postDelayed({ ensureConnected() }, 800)
    }

    private fun onLost(gattStatus: Int) {
        handler.removeCallbacks(rssiLoop)
        handler.removeCallbacks(handshakeWatch)
        try {
            gatt?.close()
        } catch (e: Exception) {
            // ignore
        }
        gatt = null
        writeChar = null
        notifyChar = null
        writing = false
        descPending = false
        writeQueue.clear()
        rx.setLength(0)
        randkey = ""
        status.value = status.value.copy(connected = false, ready = false)
        pke.linkReset()

        val now = System.currentTimeMillis()
        if (now - lastDropAt > 30_000) dropCount = 0
        dropCount++
        lastDropAt = now
        if (gattStatus == 19) directFails++
        if (dropCount == 4) log("连着掉线：确认 iPhone 上的 M KEY 已退出，模块只允许一条连接")
        if (dropCount >= 6) {
            directFails = 2
            log("多次掉线，改为重新扫描")
        }

        val delay = reconnectDelay
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(8_000)
        handler.postDelayed({
            if (gatt == null) ensureConnected()
        }, delay)
    }

    private fun cleanup() {
        handler.removeCallbacksAndMessages(null)
        stopScan()
        writing = false
        descPending = false
        writeQueue.clear()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            // ignore
        }
        gatt = null
        status.value = AppStatus()
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun log(s: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val old = status.value
        status.value = old.copy(logs = (listOf("$ts  $s") + old.logs).take(160))
    }
}