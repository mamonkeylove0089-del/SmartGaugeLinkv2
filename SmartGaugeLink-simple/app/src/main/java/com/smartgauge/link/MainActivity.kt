package com.smartgauge.link

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.SeekBar
import android.widget.Toast
import android.media.projection.MediaProjectionManager

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logv: TextView
    private lateinit var btnRun: Button

    private fun perms(): Array<String> {
        val l = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) {
            l += Manifest.permission.BLUETOOTH_SCAN; l += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= 33) l += Manifest.permission.POST_NOTIFICATIONS
        return l.toTypedArray()
    }
    private fun hasCore() = perms().filter { it != Manifest.permission.POST_NOTIFICATIONS }
        .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    private fun listenerOn() =
        Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true

    private fun btn(t: String, f: () -> Unit) = Button(this).apply {
        text = t; setOnClickListener { f() }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(0xFF0B0F1A.toInt())
        }
        fun tv(size: Float) = TextView(this).apply { setTextColor(0xFFE8EEFC.toInt()); textSize = size }
        root.addView(tv(22f).apply { text = "SmartGauge Link" })
        status = tv(16f).apply { setPadding(0, pad, 0, pad) }
        root.addView(status)

        root.addView(btn("1. ให้สิทธิ์ (ตำแหน่ง / บลูทูธ / แจ้งเตือน)") { requestPermissions(perms(), 1) })
        root.addView(btn("2. เปิดสิทธิ์อ่านการแจ้งเตือน (สำหรับ Google Maps)") {
            Toast.makeText(this, "ถ้าเปิดไม่ได้: ดูวิธีปลดล็อก 'Restricted settings' ใน README", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        btnRun = btn("3. เริ่ม") {
            if (GaugeService.instance != null) {
                stopService(Intent(this, GaugeService::class.java))
            } else if (!hasCore()) {
                requestPermissions(perms(), 1)
            } else {
                startForegroundService(Intent(this, GaugeService::class.java))
            }
            Bus.poke()
        }
        root.addView(btnRun)
        root.addView(btn("4. เปิด Google Maps") {
            val i = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
            if (i != null) startActivity(i) else startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")))
        })
        root.addView(btn("5. ส่งภาพหน้าจอมือถือไปเกจ (เริ่ม/หยุด)") {
            if (ScreenService.instance != null) {
                stopService(Intent(this, ScreenService::class.java))
            } else if (GaugeService.instance == null) {
                Toast.makeText(this, "กดปุ่ม 3 เริ่ม ก่อน แล้วรอให้เกจเชื่อมต่อ", Toast.LENGTH_LONG).show()
            } else {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                startActivityForResult(mpm.createScreenCaptureIntent(), 2)
            }
        })
        root.addView(tv(13f).apply { text = "ตำแหน่งตัดภาพ (เลื่อนให้เห็นลูกศร/เส้นทางบนเกจ)"; setPadding(0, pad / 2, 0, 0) })
        root.addView(SeekBar(this).apply {
            max = 100
            progress = (ScreenService.cropPos * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { ScreenService.cropPos = p / 100f }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        root.addView(btn("ตั้งค่าแบตเตอรี่: ไม่จำกัด (กันระบบฆ่าแอป)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })

        root.addView(tv(13f).apply { text = "บันทึก"; setPadding(0, pad, 0, 4) })
        logv = tv(11f).apply { typeface = Typeface.MONOSPACE }
        root.addView(logv)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF0B0F1A.toInt())
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    private fun refresh() {
        status.text = "บลูทูธเกจ: ${Bus.ble}\nGPS: ${Bus.gps}\nGoogle Maps: ${Bus.nav}\n" +
            "สิทธิ์อ่านแจ้งเตือน: ${if (listenerOn()) "เปิดแล้ว" else "ยังไม่เปิด"}\n" +
            "ภาพหน้าจอ: ${if (ScreenService.instance != null) "กำลังส่ง" else "หยุด"}"
        btnRun.text = if (GaugeService.instance != null) "3. หยุด" else "3. เริ่ม"
        logv.text = Bus.text()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 2 && res == RESULT_OK && data != null) {
            startForegroundService(
                Intent(this, ScreenService::class.java)
                    .putExtra(ScreenService.EXTRA_CODE, res)
                    .putExtra(ScreenService.EXTRA_DATA, data)
            )
        }
    }

    override fun onResume() { super.onResume(); Bus.listener = { refresh() }; refresh() }
    override fun onPause() { Bus.listener = null; super.onPause() }
}
