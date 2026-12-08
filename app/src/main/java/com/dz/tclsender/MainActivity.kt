package com.dz.tclsender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder


class MainActivity : AppCompatActivity() {

    private lateinit var etIp: EditText
    private lateinit var tvStatus: TextView
    private lateinit var projectionManager: MediaProjectionManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etIp = findViewById(R.id.etIp)
        tvStatus = findViewById(R.id.tvStatus)
        val btnStart = findViewById<Button>(R.id.btnStart)
        val btnStop = findViewById<Button>(R.id.btnStop)

        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val gatewayIp = detectHotspotGatewayIp()
        if (gatewayIp.isNotEmpty()) {
            etIp.setText(gatewayIp)
        }

        // وضع التركيز مباشرة على زر بدء البث وإبراز الزر المختار بالريموت
        btnStart.setOnFocusChangeListener { _, hasFocus ->
            btnStart.alpha = if (hasFocus) 1.0f else 0.65f
            btnStart.scaleX = if (hasFocus) 1.08f else 1.0f
            btnStart.scaleY = if (hasFocus) 1.08f else 1.0f
        }
        btnStop.setOnFocusChangeListener { _, hasFocus ->
            btnStop.alpha = if (hasFocus) 1.0f else 0.65f
            btnStop.scaleX = if (hasFocus) 1.08f else 1.0f
            btnStop.scaleY = if (hasFocus) 1.08f else 1.0f
        }
        btnStart.post { btnStart.requestFocus() }

        requestPermissionsIfNeeded()

        btnStart.setOnClickListener {
            @Suppress("DEPRECATION")
            startActivityForResult(projectionManager.createScreenCaptureIntent(), 100)
        }

        btnStop.setOnClickListener {
            val stopIntent = Intent(this, ScreenCastService::class.java).apply {
                action = "STOP"
            }
            startService(stopIntent)
            tvStatus.text = "تم إيقاف البث واستعادة صوت التلفاز"
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == Activity.RESULT_OK && data != null) {
            val targetIp = etIp.text.toString().trim()
            if (targetIp.isEmpty()) {
                Toast.makeText(this, "أدخل IP الهاتف أولاً", Toast.LENGTH_SHORT).show()
                return
            }
            val serviceIntent = Intent(this, ScreenCastService::class.java).apply {
                action = "START"
                putExtra("resultCode", resultCode)
                putExtra("data", data)
                putExtra("targetIp", targetIp)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            tvStatus.text = "جاري البث إلى $targetIp (تم كتم التلفاز)"
        }
    }

    private fun detectHotspotGatewayIp(): String {
        return try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val gateway = wifi.dhcpInfo.gateway
            if (gateway == 0) return ""
            val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(gateway).array()
            InetAddress.getByAddress(bytes).hostAddress ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    private fun requestPermissionsIfNeeded() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 200)
        }
    }
}
