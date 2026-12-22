package com.lucas.trackme

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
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
    private var retryAt = 0L
    private var retryMs = 0L
    private lateinit var mode: Mode
    private lateinit var filter: Filter
    private var resting = false  // GPS slowed down because the phone stands still
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val motion by lazy { sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }
    private val onMotion = object : TriggerEventListener() {
        override fun onTrigger(e: TriggerEvent?) { filter.wake(); pace() }  // fires once; pace() re-arms it next time
    }
    private val wake by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "trackme:upload")
    }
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
            val gps = l.provider == LocationManager.GPS_PROVIDER
            if (gps) lastGpsAt = now
            else if (now - lastGpsAt < gpsGapMs) return  // a recent GPS fix beats a coarse network one
            cfg.edit().putLong("st_fix", now).apply()
            val keep = filter.keep(Filter.Fix(l.time, l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else 0f, gps))
            pace()
            if (!keep) return
            val p = JSONObject().put("t", l.time / 1000.0).put("lat", l.latitude).put("lon", l.longitude)
            if (l.hasSpeed()) p.put("speed", l.speed.toDouble())
            io.execute { queue.appendText("$p\n"); flush() }
        }
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        mode = modes[cfg.getString("mode", "std")] ?: modes.getValue("std")
        filter = Filter(mode.m)
        batchMin = mode.batch
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("track", "Tracking", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "track").setContentTitle("track-me").setContentText("Compartilhando localização · ${mode.label}")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation).build()
        lm = getSystemService(LocationManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(1, n)
        } catch (e: RuntimeException) {  // restarted by Android in the background, where location is not allowed
            stopSelf(); return START_NOT_STICKY  // MainActivity resumes it when the app is opened
        }
        val slug = cfg.getString("slug", "")
        if (cfg.getString("qslug", null) != slug) {  // unsent points of another session must not land in this one
            queue.delete(); cfg.edit().putString("qslug", slug).apply()
        }
        cfg.edit().remove("st_fix").remove("st_up").remove("st_err").putInt("st_q", 0).apply()
        lastUploadAt = 0L; retryAt = 0L; retryMs = 0L
        listen(false)
        alive = true
        return START_STICKY
    }

    /** Follow the filter: slow GPS while the phone stands still, normal pace otherwise. */
    private fun pace() { if (filter.still != resting) listen(filter.still) }

    private fun listen(rest: Boolean) {
        resting = rest
        cfg.edit().putBoolean("st_rest", rest).apply()
        motion?.let { sensors.cancelTriggerSensor(onMotion, it) }
        val armed = rest && motion?.let { sensors.requestTriggerSensor(onMotion, it) } == true
        val ms = if (!rest) mode.ms else maxOf(mode.ms, if (armed) 300_000L else 60_000L)  // no sensor: look every minute
        gpsGapMs = if (rest) ms / 2 else ms * 2 + 5000  // at rest indoors GPS often drops: let the network heartbeat through
        lm.removeUpdates(listener)
        // GPS for accuracy, network as a fallback so it still works indoors / before the first satellite lock.
        // No minimum distance here: Android would then stay silent while the phone is still. Filter does that part.
        val on = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { lm.isProviderEnabled(it) }
        on.forEach { lm.requestLocationUpdates(it, ms, 0f, listener) }
        if (on.isEmpty()) cfg.edit().putString("st_err", "localização desligada no celular").apply()
    }

    private fun failed(msg: String) {
        retryMs = (retryMs * 2).coerceIn(15_000, 120_000)
        retryAt = System.currentTimeMillis() + retryMs
        cfg.edit().putString("st_err", msg).apply()
    }

    /** The trip was ended, expired or deleted on the server: nothing more to send, ever. */
    private fun over() {
        queue.delete()
        cfg.edit().putBoolean("running", false).remove("slug")
            .putString("st_over", "Sessão encerrada: o tempo acabou, ou ela foi encerrada ou excluída no servidor.").apply()
        stopSelf()
    }

    private fun flush(force: Boolean = false) {
        val c = cfg
        var retried = false
        while (true) {
            val lines = if (queue.exists()) queue.readLines().filter { it.isNotBlank() } else return
            c.edit().putInt("st_q", lines.size).apply()
            // send when the batch is full, on the first fix, or at least every 2 min so a still phone is not silent
            val due = force || lastUploadAt == 0L || lines.size >= batchMin || System.currentTimeMillis() - lastUploadAt >= 120_000
            if (lines.isEmpty() || !due || (!force && System.currentTimeMillis() < retryAt)) return
            val batch = lines.take(200)
            wake.acquire(40_000)  // keeps the CPU up while sending with the screen off
            try {
                val u = URL("${c.getString("url", "")}/api/trips/${c.getString("slug", "")}/points")
                val h = u.openConnection() as HttpURLConnection
                h.requestMethod = "POST"; h.doOutput = true; h.connectTimeout = 8000; h.readTimeout = 8000
                h.setRequestProperty("Content-Type", "application/json")
                h.setRequestProperty("X-Token", c.getString("token", ""))
                h.outputStream.use { it.write("""{"icon":"${c.getString("icon", "car")}",${battery()}"points":[${batch.joinToString(",")}]}""".toByteArray()) }
                val code = h.responseCode
                // read to the end and don't disconnect(): the next upload reuses the connection, saving a TLS handshake
                (if (code < 400) h.inputStream else h.errorStream)?.use { it.readBytes() }
                if (code == 404 || code == 410) { over(); return }
                if (code !in 200..299) { failed("servidor respondeu $code"); return }
                retryAt = 0L; retryMs = 0L
                lastUploadAt = System.currentTimeMillis()
                c.edit().putLong("st_up", lastUploadAt).remove("st_err").putInt("st_q", lines.size - batch.size).apply()
                queue.writeText(lines.drop(batch.size).joinToString("") { "$it\n" })
            } catch (e: Exception) { // the kept connection may have died while idle: one fresh try. Then offline: keep the queue, retry on next fix
                if (!retried) { retried = true; continue }
                failed("sem conexão (${e.javaClass.simpleName})"); return
            } finally { if (wake.isHeld) wake.release() }
        }
    }

    private fun battery(): String {
        val b = getSystemService(BatteryManager::class.java)
        val pct = b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)  // out of range when unsupported
        return if (pct in 0..100) "\"bat\":$pct,\"chg\":${b.isCharging}," else ""
    }

    override fun onDestroy() { alive = false; lm.removeUpdates(listener); motion?.let { sensors.cancelTriggerSensor(onMotion, it) }; io.execute { flush(true) }; io.shutdown() }
    override fun onBind(i: Intent?) = null

    companion object { @Volatile var alive = false }  // false again if Android killed the process
}
