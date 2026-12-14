package com.smartgauge.link

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Foreground service: phone GPS -> BLE -> gauge, keeps running while Google Maps is on screen.
 * Also forwards turn instructions (MapsNotificationListener -> sendInstr).
 */
@SuppressLint("MissingPermission")
class GaugeService : Service() {
    companion object {
        val SVC: UUID = UUID.fromString("7a1c0001-5b8e-4f6a-9a53-3c6f2b1d0e01")
        val RXC: UUID = UUID.fromString("7a1c0002-5b8e-4f6a-9a53-3c6f2b1d0e01")
        @Volatile var instance: GaugeService? = null
        private const val CH = "gauge"
    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    @Volatile private var connected = false
    private var stopped = false
    private val q = ArrayDeque<ByteArray>()
    private var busy = false
    private var busySince = 0L
    private var inflightEnd = false
    @Volatile private var frameBusy = false
    private var frameStart = 0L
    @Volatile private var mtuNow = 23
    private var lastLoc: Location? = null
    private var lastBearing = 0f
    private var lastInstrPkt: ByteArray? = null
    private lateinit var lm: LocationManager

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "SmartGauge Link", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH)
            .setContentTitle("SmartGauge Link")
            .setContentText("กำลังส่ง GPS ไปยังเกจ")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(1, n)

        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locL, Looper.getMainLooper())
            Bus.gps = "รอสัญญาณ GPS..."
        } catch (e: Exception) { Bus.log("เปิด GPS ไม่ได้: ${e.message}"); Bus.gps = "ไม่มีสิทธิ์/GPS ปิด" }
        startScan()
        Bus.log("เริ่มบริการแล้ว")
    }

    override fun onDestroy() {
        stopped = true
        instance = null
        try { lm.removeUpdates(locL) } catch (_: Exception) {}
        stopScan()
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; rx = null; connected = false
        Bus.ble = "หยุดแล้ว"; Bus.gps = "-"
        Bus.log("หยุดบริการแล้ว")
        super.onDestroy()
    }

    // ---------------------------------------------------------------- GPS
    private val locL = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            lastLoc = l
            if (l.hasBearing() && l.hasSpeed() && l.speed > 1f) lastBearing = l.bearing
            val kmh = if (l.hasSpeed()) l.speed * 3.6f else null
            val hdg = if (l.hasBearing()) l.bearing else null
            val acc = if (l.hasAccuracy()) l.accuracy else null
            Bus.gps = "±${acc?.roundToInt() ?: "?"} ม.  ${kmh?.roundToInt() ?: "--"} km/h"
            enqueue(Protocol.pos(l.latitude, l.longitude, kmh, hdg, acc), true)
            Bus.poke()
        }
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) { Bus.gps = "GPS ปิดอยู่" ; Bus.poke() }
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    }

    // ---------------------------------------------------------------- BLE
    private var scanning = false
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            if (gatt != null) return
            stopScan()
            Bus.ble = "พบเกจ กำลังเชื่อมต่อ..."; Bus.poke()
            gatt = r.device.connectGatt(this@GaugeService, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }
        override fun onScanFailed(code: Int) {
            scanning = false
            Bus.log("สแกนล้มเหลว (code $code)")
            main.postDelayed({ startScan() }, 3000)
        }
    }

    private fun startScan() {
        if (stopped || scanning || gatt != null) return
        val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (ad == null || !ad.isEnabled) {
            Bus.ble = "Bluetooth ปิดอยู่"; Bus.poke()
            main.postDelayed({ startScan() }, 3000); return
        }
        try {
            val f = ScanFilter.Builder().setServiceUuid(ParcelUuid(SVC)).build()
            val s = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            ad.bluetoothLeScanner.startScan(listOf(f), s, scanCb)
            scanning = true
            Bus.ble = "กำลังค้นหาเกจ SmartGauge..."; Bus.poke()
        } catch (e: Exception) {
            Bus.log("สแกนไม่ได้: ${e.message}")
            main.postDelayed({ startScan() }, 3000)
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.bluetoothLeScanner.stopScan(scanCb)
        } catch (_: Exception) {}
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Bus.ble = "เชื่อมต่อแล้ว กำลังตั้งค่า..."; Bus.poke()
                if (!g.requestMtu(185)) g.discoverServices()   // 185: INSTR packet is up to 38 bytes
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false; rx = null; frameBusy = false
                synchronized(q) { q.clear(); busy = false }
                try { g.close() } catch (_: Exception) {}
                gatt = null
                Bus.ble = "หลุด - กำลังค้นหาใหม่..."; Bus.log("การเชื่อมต่อกับเกจหลุด (status $status)")
                if (!stopped) main.postDelayed({ startScan() }, 1500)
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            mtuNow = mtu
            Bus.log("MTU = $mtu")
            g.discoverServices()
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val c = g.getService(SVC)?.getCharacteristic(RXC)
            if (c == null) { Bus.log("ไม่พบ service ของเกจ"); g.disconnect(); return }
            rx = c; connected = true
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            Bus.ble = "เชื่อมต่อกับ SmartGauge แล้ว"; Bus.log("เชื่อมต่อกับเกจสำเร็จ")
            lastInstrPkt?.let { enqueue(it, false) }
            Bus.poke()
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (inflightEnd) frameBusy = false
            synchronized(q) { busy = false }
            pump()
        }
    }

    /** isPos = true: position packet goes to the front and replaces an older queued position. */
    private fun enqueue(b: ByteArray, isPos: Boolean) {
        if (!connected) return
        synchronized(q) {
            if (isPos) {
                val f = q.peekFirst()
                if (f != null && f.isNotEmpty() && f[0] == 1.toByte()) q.pollFirst()
                q.addFirst(b)
            } else q.add(b)
        }
        pump()
    }

    @Suppress("DEPRECATION")
    private fun pump() {
        val g = gatt ?: return
        val c = rx ?: return
        var b: ByteArray? = null
        synchronized(q) {
            if (busy && SystemClock.elapsedRealtime() - busySince > 1500) busy = false   // lost callback
            if (busy) return
            b = q.pollFirst()
            if (b != null) { busy = true; busySince = SystemClock.elapsedRealtime() }
        }
        val data = b ?: return
        inflightEnd = data[0] == 0x08.toByte()
        val wt = if (data[0] == 0x07.toByte()) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                 else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, wt) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = wt
            c.value = data
            g.writeCharacteristic(c)
        }
        if (!ok) synchronized(q) { busy = false }
    }

    // ---------------------------------------------------------------- screen mirror (ScreenService)
    fun canSendFrame(): Boolean {
        if (frameBusy && SystemClock.elapsedRealtime() - frameStart > 8000) frameBusy = false
        return connected && !frameBusy
    }

    fun sendFrame(jpg: ByteArray) {
        if (!canSendFrame()) return
        frameBusy = true
        frameStart = SystemClock.elapsedRealtime()
        enqueue(Protocol.imgStart(jpg.size), false)
        val cs = (mtuNow - 6).coerceIn(14, 170)
        var off = 0
        while (off < jpg.size) {
            val n = minOf(cs, jpg.size - off)
            enqueue(Protocol.imgChunk(off, jpg, off, n), false)
            off += n
        }
        enqueue(Protocol.imgEnd(), false)
    }

    // ---------------------------------------------------------------- called by MapsNotificationListener
    /**
     * The gauge computes the distance to the turn itself from a lat/lon point, but Google Maps only gives us
     * "200 m" as text. So we place a fixed point [distM] metres ahead of the car (along the current heading).
     * As the car drives, the gauge's own distance counts down correctly until the next notification update.
     */
    fun sendInstr(icon: Int, distM: Float, text: String) {
        val l = lastLoc ?: return
        val br = Math.toRadians(lastBearing.toDouble())
        val lat = l.latitude + distM * cos(br) / 111320.0
        val lon = l.longitude + distM * sin(br) / (111320.0 * cos(Math.toRadians(l.latitude)))
        val pkt = Protocol.instr(icon, lat, lon, text)
        lastInstrPkt = pkt
        enqueue(pkt, false)
    }

    fun sendClear() {
        lastInstrPkt = null
        enqueue(Protocol.clear(), false)
    }
}
