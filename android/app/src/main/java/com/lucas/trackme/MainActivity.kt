package com.lucas.trackme

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout

class MainActivity : Activity() {
    private val keys = listOf("url" to "Server URL (https://...)", "slug" to "Trip slug", "token" to "Token")
    private val fields = mutableMapOf<String, EditText>()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val prefs = getSharedPreferences("cfg", 0)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 64, 32, 32) }
        keys.forEach { (k, hint) ->
            fields[k] = EditText(this).apply { this.hint = hint; setText(prefs.getString(k, "")); setSingleLine() }
            root.addView(fields[k])
        }
        root.addView(Button(this).apply { text = "Start"; setOnClickListener { start() } })
        root.addView(Button(this).apply { text = "Stop"; setOnClickListener { stopService(Intent(this@MainActivity, TrackService::class.java)) } })
        setContentView(root)
    }

    private fun start() {
        val e = getSharedPreferences("cfg", 0).edit()
        fields.forEach { (k, v) -> e.putString(k, v.text.toString().trim().trimEnd('/')) }
        e.apply()
        val need = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startForegroundService(Intent(this, TrackService::class.java))
        else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        // Location is required; notifications may be denied (service still runs).
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            startForegroundService(Intent(this, TrackService::class.java))
    }
}
