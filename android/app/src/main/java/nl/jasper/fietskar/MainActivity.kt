package nl.jasper.fietskar

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var logView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    private val perms = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun btn(label: String, onClick: () -> Unit) =
            root.addView(Button(this).apply { text = label; setOnClickListener { onClick() } })

        btn("Start") { startWithPermissions() }
        btn("Stop") { service(FietskarService.ACTION_STOP) }
        btn("Kinderknop aan/uit") {
            if (FietskarService.running) service(FietskarService.ACTION_KID)
            else Toast.makeText(this, "Eerst starten", Toast.LENGTH_SHORT).show()
        }
        btn("Kopieer log") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("fietskar log", Bus.text()))
            Toast.makeText(this, "Log gekopieerd", Toast.LENGTH_SHORT).show()
        }

        status = TextView(this).apply { textSize = 15f; setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(status)
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f }
        root.addView(
            ScrollView(this).apply { addView(logView) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        Bus.listener = { refresh() }
        handler.post(tick)
    }

    override fun onPause() {
        Bus.listener = null
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun refresh() {
        val s = FietskarService
        val ago = if (s.lastHbTime > 0) "${(System.currentTimeMillis() - s.lastHbTime) / 1000} s geleden" else "-"
        status.text = buildString {
            appendLine("Service: ${if (s.running) "actief" else "uit"}   BLE: ${s.bleState}")
            appendLine("Mic kar: ${FietskarService.modeName()}   Kinderknop: ${if (s.kidEnabled) "aan" else "uit"}")
            appendLine("Laatste hartslag: $ago")
            appendLine("Grootste gat: ${"%.1f".format(s.maxGap / 1000.0)} s   Gemist: ${s.missed}   Reconnects: ${s.reconnects}")
            appendLine("Audio: ${s.audioPackets} pakketten, ${s.audioLost} verloren   MTU: ${s.mtu}")
            append("Niveau: ${s.audioPeak * 100 / 32767}%  " + "#".repeat((s.audioPeak * 30 / 32767).coerceIn(0, 30)))
        }
        logView.text = Bus.text()
    }

    private fun service(action: String) {
        startService(Intent(this, FietskarService::class.java).setAction(action))
    }

    private fun startWithPermissions() {
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startFg() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) startFg()
        else Toast.makeText(this, "Bluetooth- en meldingsrechten zijn nodig", Toast.LENGTH_LONG).show()
    }

    private fun startFg() {
        if (FietskarService.running) return
        startForegroundService(
            Intent(this, FietskarService::class.java).setAction(FietskarService.ACTION_START)
        )
    }
}
