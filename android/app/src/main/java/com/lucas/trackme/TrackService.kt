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
    private var lastUploadAt = 0L  // 0 = nothing sent yet, so the very first fix is uploaded at once
    private var lastGpsAt = 0L
    private var gpsGapMs = 15000L
    private val cfg by lazy { getSharedPreferences("cfg", 0) }

    /** Battery profiles: GPS interval (ms), minimum movement (m), fixes to collect before uploading. */
    private class Mode(val ms: Long, val m: Float, val batch: Int, val label: String)
    private val modes = mapOf(
        "rt" to Mode(3000, 0f, 1, "tempo real"),
        "std" to Mode(10000, 10f, 1, "padrão"),
        "eco" to Mode(60000, 50f, 3, "economia"))

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val now = System.currentTimeMillis()
            if (l.provider == LocationManager.GPS_PROVIDER) lastGpsAt = now
            else if (now - lastGpsAt < gpsGapMs) return  // a recent GPS fix beats a coarse network one
            cfg.edit().putLong("st_fix", now).apply()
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
        cfg.edit().remove("st_fix").remove("st_up").remove("st_err").putInt("st_q", 0).apply()
        lastUploadAt = 0L; gpsGapMs = mode.ms * 2 + 5000
        // GPS for accuracy, network as a fallback so it still works indoors / before the first satellite lock
        val on = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { lm.isProviderEnabled(it) }
        on.forEach { lm.requestLocationUpdates(it, mode.ms, mode.m, listener) }
        if (on.isEmpty()) cfg.edit().putString("st_err", "localização desligada no celular").apply()
        return START_STICKY
    }

    private fun flush(force: Boolean = false) {
        val c = cfg
        while (true) {
            val lines = if (queue.exists()) queue.readLines().filter { it.isNotBlank() } else return
            c.edit().putInt("st_q", lines.size).apply()
            // send when the batch is full, on the first fix, or at least every 2 min so a still phone is not silent
            val due = force || lastUploadAt == 0L || lines.size >= batchMin || System.currentTimeMillis() - lastUploadAt >= 120_000
            if (lines.isEmpty() || !due) return
            val batch = lines.take(200)
            try {
                val u = URL("${c.getString("url", "")}/api/trips/${c.getString("slug", "")}/points")
                val h = u.openConnection() as HttpURLConnection
                h.requestMethod = "POST"; h.doOutput = true; h.connectTimeout = 8000; h.readTimeout = 8000
                h.setRequestProperty("Content-Type", "application/json")
                h.setRequestProperty("X-Token", c.getString("token", ""))
                h.outputStream.use { it.write("""{"icon":"${c.getString("icon", "car")}","points":[${batch.joinToString(",")}]}""".toByteArray()) }
                val code = h.responseCode
                h.disconnect()
                if (code !in 200..299) { c.edit().putString("st_err", "servidor respondeu $code").apply(); return }
                lastUploadAt = System.currentTimeMillis()
                c.edit().putLong("st_up", lastUploadAt).remove("st_err").putInt("st_q", lines.size - batch.size).apply()
                queue.writeText(lines.drop(batch.size).joinToString("") { "$it\n" })
            } catch (e: Exception) { // offline: keep the queue, retry on next fix
                c.edit().putString("st_err", "sem conexão (${e.javaClass.simpleName})").apply(); return
            }
        }
    }

    override fun onDestroy() { lm.removeUpdates(listener); io.execute { flush(true) }; io.shutdown() }
    override fun onBind(i: Intent?) = null
}
