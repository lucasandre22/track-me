package com.lucas.trackme

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Foreground service: queues every GPS fix on disk and uploads in batches; offline fixes wait for signal. */
class TrackService : Service() {
    private val io = Executors.newSingleThreadExecutor()
    private val queue by lazy { File(filesDir, "queue.jsonl") }
    private lateinit var lm: LocationManager
    private var batchMin = 1

    /** Battery profiles: GPS interval (ms), minimum movement (m), fixes to collect before uploading. */
    private class Mode(val ms: Long, val m: Float, val batch: Int, val label: String)
    private val modes = mapOf(
        "rt" to Mode(3000, 0f, 1, "tempo real"),
        "std" to Mode(10000, 10f, 1, "padrão"),
        "eco" to Mode(60000, 50f, 3, "economia"))

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val p = JSONObject().put("t", l.time / 1000.0).put("lat", l.latitude).put("lon", l.longitude)
            if (l.hasSpeed()) p.put("speed", l.speed.toDouble())
            io.execute { queue.appendText("$p\n"); flush() }
        }
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val mode = modes[getSharedPreferences("cfg", 0).getString("mode", "std")] ?: modes.getValue("std")
        batchMin = mode.batch
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("track", "Tracking", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "track").setContentTitle("track-me").setContentText("Compartilhando localização · ${mode.label}")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(1, n)
        lm = getSystemService(LocationManager::class.java)
        lm.removeUpdates(listener)
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, mode.ms, mode.m, listener)
        return START_STICKY
    }

    private fun flush(force: Boolean = false) {
        val c = getSharedPreferences("cfg", 0)
        while (true) {
            val lines = if (queue.exists()) queue.readLines().filter { it.isNotBlank() } else return
            if (lines.isEmpty() || (lines.size < batchMin && !force)) return
            val batch = lines.take(200)
            try {
                val u = URL("${c.getString("url", "")}/api/trips/${c.getString("slug", "")}/points")
                val h = u.openConnection() as HttpURLConnection
                h.requestMethod = "POST"; h.doOutput = true; h.connectTimeout = 8000; h.readTimeout = 8000
                h.setRequestProperty("Content-Type", "application/json")
                h.setRequestProperty("X-Token", c.getString("token", ""))
                h.outputStream.use { it.write("""{"icon":"${c.getString("icon", "car")}","points":[${batch.joinToString(",")}]}""".toByteArray()) }
                val ok = h.responseCode in 200..299
                h.disconnect()
                if (!ok) return
                queue.writeText(lines.drop(batch.size).joinToString("") { "$it\n" })
            } catch (e: IOException) { return } // offline: keep the queue, retry on next fix
        }
    }

    override fun onDestroy() { lm.removeUpdates(listener); io.execute { flush(true) }; io.shutdown() }
    override fun onBind(i: Intent?) = null
}
