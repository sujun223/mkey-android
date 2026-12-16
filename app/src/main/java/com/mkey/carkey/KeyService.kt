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
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var pke: PkeEngine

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
            .setContentText(if (status.value.ready) "已连接 ${status.value.name}" else "正在寻找车辆…")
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
        if (addr.isNotEmpty()) {
            try {
                val dev = a.getRemoteDevice(addr)
                connect(dev)
                return
            } catch (e: Exception) {
                log("记住的设备打不开，改为扫描")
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
        scanner.startScan(null, settings, scanCb)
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
                log("扫到 ${name}，连接")
                stopScan()
                connect(result.device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("扫描失败 $errorCode")
        }
    }

    private fun connect(device: BluetoothDevice) {
        val nm = try { device.name } catch (e: SecurityException) { device.address }
        log("连接 $nm")
        status.value = status.value.copy(name = nm ?: device.address)
        gatt = try {
            device.connectGatt(this, true, gattCb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            log("连接异常：${e.message}")
            null
        }
    }

    private val gattCb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("已连接，读服务")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("断开：$status")
                onLost()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val s = g.getService(SVC)
            if (s == null) {
                log("没找到钥匙服务，模块可能被别的 App 占着")
                return
            }
            writeChar = s.getCharacteristic(WRITE)
            notifyChar = s.getCharacteristic(NOTIFY)
            if (writeChar == null) {
                log("没找到可写特征值")
                return
            }
            notifyChar?.let { c ->
                g.setCharacteristicNotification(c, true)
                c.getDescriptor(CCCD)?.let { d ->
                    d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(d)
                }
            }
            KeyService.status.value = KeyService.status.value.copy(connected = true)
            pke.linkReset()
            handshake()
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
            write(Kd.resetFrame(Kd.passwordFor(status.value.name)))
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

    private fun handshake() {
        val pwd = Kd.passwordFor(status.value.name)
        log("握手（密码 $pwd）")
        write(Kd.resetFrame(pwd))
    }

    private fun handle(data: ByteArray?) {
        if (data == null) return
        val hexIn = Kd.bytesToHex(data)
        // 非 0x55 开头的多半是模块对 OEPKE/PKESET 这类 ASCII 指令的回话，单独记一行
        if (data.isNotEmpty() && data[0] != 0x55.toByte()) {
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
        }
        pushModulePKE()
    }

    private fun pushModulePKE() {
        if (!prefs.pkeEnabled) return
        val u = PkeEngine.rssiForMeters(prefs.unlockMeters.toDouble())
        val l = PkeEngine.rssiForMeters(prefs.lockMeters.toDouble())
        log("PKE 开，阈值 $u/$l")
        write("OEPKE,1#\r\n".toByteArray())
        handler.postDelayed({ write("PKESET,1,$u,$l\r\n".toByteArray()) }, 200)
    }

    fun sendCommand(sub: String) {
        if (!status.value.ready) {
            pendingCmd = sub
            log("还没就绪，${Sub.title(sub)} 排队等握手")
            ensureConnected()
            return
        }
        if (System.currentTimeMillis() - randkeyAt > 1_200) {
            pendingCmd = sub
            log("随机码过期，重新握手")
            handshake()
            return
        }
        fire(sub)
    }

    private fun fire(sub: String) {
        val frame = Kd.commandFrame(randkey, sub)
        log("下发 ${Sub.title(sub)} → ${Kd.bytesToHex(frame)}")
        write(frame)
    }

    private fun write(bytes: ByteArray) {
        val g = gatt ?: return
        val c = writeChar ?: return
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.value = bytes
        g.writeCharacteristic(c)
        lastWriteAt = System.currentTimeMillis()
    }

    // ---------- 生命周期 ----------

    private fun onLost() {
        handler.removeCallbacks(rssiLoop)
        try {
            gatt?.close()
        } catch (e: Exception) {
            // ignore
        }
        gatt = null
        writeChar = null
        notifyChar = null
        rx.setLength(0)
        randkey = ""
        pendingCmd = null
        status.value = status.value.copy(connected = false, ready = false)
        pke.linkReset()
        handler.postDelayed({ ensureConnected() }, 2_000)
    }

    private fun cleanup() {
        handler.removeCallbacksAndMessages(null)
        stopScan()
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
        status.value = old.copy(logs = (listOf("$ts  $s") + old.logs).take(120))
    }
}