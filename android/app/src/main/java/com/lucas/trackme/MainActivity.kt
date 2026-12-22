package com.lucas.trackme

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private val icons = listOf("car" to "🚗 Carro", "person" to "🚶 Pessoa", "bike" to "🚴 Bike", "pin" to "📍 Pino")
    private val modes = listOf("rt" to "Tempo real", "std" to "Padrão", "eco" to "Economia")
    private val spans = listOf("0" to "Até parar", "1" to "1 hora", "8" to "8 horas")
    private val modeInfo = mapOf(
        "rt" to "GPS a cada 3 s, envio imediato. Mais preciso, maior gasto de bateria.",
        "std" to "GPS a cada 10 s, envio a cada 10 m. Bom equilíbrio.",
        "eco" to "GPS a cada 60 s, envio agrupado (até 3 min). Menor gasto de bateria.")
    private lateinit var urlF: EditText
    private lateinit var tokenF: EditText
    private lateinit var nameF: EditText
    private lateinit var slugF: EditText
    private lateinit var linkCard: LinearLayout
    private lateinit var linkT: TextView
    private lateinit var modeT: TextView
    private lateinit var toggle: Button
    private lateinit var statusCard: LinearLayout
    private lateinit var statusT: TextView
    private lateinit var updateCard: LinearLayout
    private lateinit var updateT: TextView
    private var apkUrl = ""
    private var checkedAt = 0L
    private val tick = Handler(Looper.getMainLooper())
    private val poll = object : Runnable { override fun run() { showStatus(); tick.postDelayed(this, 2000) } }

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun running() = prefs.getBoolean("running", false)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = getSharedPreferences("cfg", 0)
        window.statusBarColor = Ui.PAPER
        if (Build.VERSION.SDK_INT >= 23) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(24), dp(18), dp(28)) }

        root.addView(text("track-me", 34f, true))
        root.addView(text("compartilhe sua localização ao vivo", 14f).apply { alpha = .65f; setPadding(0, 0, 0, dp(14)) })

        updateT = text("", 13f)
        val download = Button(this).apply {
            text = "baixar"; isAllCaps = false; textSize = 13f; background = null; setTextColor(Ui.ACCENT)
            setOnClickListener {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl))) }
                catch (e: ActivityNotFoundException) { Toast.makeText(context, "Nenhum navegador encontrado", Toast.LENGTH_LONG).show() }
            }
        }
        updateCard = card("Nova versão disponível", updateT, download).apply { visibility = View.GONE }
        root.addView(updateCard)

        urlF = field("https://seu-servidor", "url"); tokenF = field("token", "token", true)
        root.addView(card("Servidor", urlF, tokenF))

        nameF = field("ex.: Lucas", "name"); slugF = field("vazio = criar nova sessão", "slug")
        val fresh = Button(this).apply {
            text = "nova sessão"; isAllCaps = false; textSize = 12f; background = null; setTextColor(Ui.ACCENT)
            setOnClickListener { slugF.setText(""); refresh() }
        }
        root.addView(card("Sessão", nameF, slugF, fresh))

        root.addView(card("Duração do link", chips(spans.map { it.second }, spans.indexOfFirst { it.first == prefs.getString("hours", "0") }) {
            prefs.edit().putString("hours", spans[it].first).apply()
        }, text("Depois desse tempo o link deixa de mostrar a posição. Vale para novas sessões; \"até parar\" não tem limite no link.", 12f)
            .apply { alpha = .75f; setPadding(0, dp(8), 0, 0) }))

        root.addView(card("Ícone no mapa", chips(icons.map { it.second }, icons.indexOfFirst { it.first == prefs.getString("icon", "car") }) {
            prefs.edit().putString("icon", icons[it].first).apply(); restartIfRunning()
        }))

        modeT = text("", 12f).apply { alpha = .75f; setPadding(0, dp(8), 0, 0) }
        root.addView(card("Atualização", chips(modes.map { it.second }, modes.indexOfFirst { it.first == prefs.getString("mode", "std") }) {
            prefs.edit().putString("mode", modes[it].first).apply(); refresh(); restartIfRunning()
        }, modeT))

        linkT = text("", 13f, true)
        val share = Button(this).apply {
            text = "compartilhar link"; isAllCaps = false; textSize = 13f; background = null; setTextColor(Ui.ACCENT)
            setOnClickListener {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link()), null))
            }
        }
        linkCard = card("Link para acompanhar", linkT, share)
        root.addView(linkCard)

        statusT = text("", 13f)
        statusCard = card("Estado", statusT)
        root.addView(statusCard)

        toggle = Button(this).apply {
            isAllCaps = false; textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(16), dp(14), dp(16), dp(18))
            setOnClickListener { onToggle() }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        root.addView(toggle)
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.PAPER); addView(root) })
        refresh()
    }

    private fun text(t: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(Ui.INK); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun field(hint: String, key: String, pw: Boolean = false) = EditText(this).apply {
        this.hint = hint; setText(prefs.getString(key, "")); setSingleLine(); textSize = 15f; setTextColor(Ui.INK)
        background = Ui.rect(this@MainActivity, Color.WHITE, 8); setPadding(dp(12), dp(10), dp(12), dp(10))
        if (pw) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
    }

    private fun card(title: String, vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.shadowed(this@MainActivity, Ui.PAPER, 14, 5)
        setPadding(dp(14), dp(12), dp(19), dp(17))
        addView(text(title.uppercase(), 11f, true).apply { alpha = .6f; letterSpacing = .1f })
        views.forEach { addView(it) }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
    }

    private fun chips(labels: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        val items = labels.mapIndexed { i, l ->
            TextView(this).apply {
                text = l; textSize = 13f; gravity = Gravity.CENTER; setPadding(dp(4), dp(10), dp(4), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(6) }
            }
        }
        fun paint(sel: Int) = items.forEachIndexed { i, v ->
            v.background = Ui.rect(this, if (i == sel) Ui.ACCENT else Ui.PAPER, 8)
            v.setTextColor(if (i == sel) Color.WHITE else Ui.INK)
        }
        paint(selected.coerceAtLeast(0))
        items.forEachIndexed { i, v -> v.setOnClickListener { paint(i); onPick(i) }; row.addView(v) }
        return row
    }

    override fun onResume() {
        super.onResume()
        if (running() && !TrackService.alive) {  // Android killed it: resume now that the app is open
            if (located()) restartIfRunning() else { prefs.edit().putBoolean("running", false).apply(); refresh() }
        }
        poll.run()
        checkUpdate()
    }

    /** Offers the newest GitHub release if it is not the installed one. Any failure is silent: it tries again on the next open. */
    private fun checkUpdate() {
        val mine = packageManager.getPackageInfo(packageName, 0).versionName
        if (mine == "dev" || System.currentTimeMillis() - checkedAt < 3_600_000) return  // GitHub allows 60 checks/h per address
        thread {
            try {
                val h = URL("https://api.github.com/repos/lucasandre22/track-me/releases?per_page=1").openConnection() as HttpURLConnection
                h.connectTimeout = 8000; h.readTimeout = 8000
                h.setRequestProperty("User-Agent", "track-me")  // the default one names the phone model
                val r = JSONArray(h.inputStream.bufferedReader().use { it.readText() }).getJSONObject(0)
                val newest = r.getString("tag_name").removePrefix("v")
                val url = r.getJSONArray("assets").getJSONObject(0).getString("browser_download_url")
                runOnUiThread {
                    checkedAt = System.currentTimeMillis(); apkUrl = url
                    updateT.text = "Versão $newest (a sua é $mine). Baixe e abra o arquivo para instalar.\nSe estiver compartilhando, abra o app de novo depois para continuar."
                    updateCard.visibility = if (newest == mine) View.GONE else View.VISIBLE
                }
            } catch (e: Exception) { Log.w("trackme", "update check failed: $e") }
        }
    }

    override fun onPause() { super.onPause(); tick.removeCallbacks(poll) }

    private fun ago(ms: Long) = ((System.currentTimeMillis() - ms) / 1000).let { if (it < 90) "${it}s" else "${it / 60} min" }

    private fun showStatus() {
        prefs.getString("st_over", null)?.let {  // the service stopped itself
            prefs.edit().remove("st_over").apply(); slugF.setText(""); refresh()
            Toast.makeText(this, it, Toast.LENGTH_LONG).show()
        }
        statusCard.visibility = if (running()) View.VISIBLE else View.GONE
        if (!running()) return
        val fix = prefs.getLong("st_fix", 0); val up = prefs.getLong("st_up", 0)
        val err = prefs.getString("st_err", null); val q = prefs.getInt("st_q", 0)
        statusT.text = buildString {
            append(if (fix == 0L) "GPS: aguardando sinal… (vá a céu aberto)" else "GPS: último ponto há ${ago(fix)}")
            if (prefs.getBoolean("st_rest", false)) append(" · parado, economizando")
            append(if (up == 0L) "\nEnvio: nenhum ainda" else "\nEnvio: ok há ${ago(up)}")
            if (q > 0) append(" · $q na fila")
            if (err != null) append("\nErro: $err")
        }
    }

    private fun link() = "${prefs.getString("url", "")}/t/${prefs.getString("slug", "")}"

    /** "host" -> "https://host"; plain http:// is blocked by Android for apps, so say so instead of failing silently. */
    private fun cleanUrl(u: String) = u.trim().trimEnd('/').let { if (it.isEmpty() || it.contains("://")) it else "https://$it" }

    private fun save() = prefs.edit().putString("url", cleanUrl(urlF.text.toString()))
        .putString("token", tokenF.text.toString().trim()).putString("name", nameF.text.toString().trim())
        .putString("slug", slugF.text.toString().trim()).apply()

    private fun refresh() {
        modeT.text = modeInfo[prefs.getString("mode", "std")]
        val hasLink = !prefs.getString("slug", "").isNullOrEmpty() && !prefs.getString("url", "").isNullOrEmpty()
        linkCard.visibility = if (hasLink) View.VISIBLE else View.GONE
        linkT.text = if (hasLink) link() else ""
        toggle.text = if (running()) "Parar" else "Iniciar"
        toggle.setTextColor(if (running()) Ui.PAPER else Color.WHITE)
        toggle.background = Ui.shadowed(this, if (running()) Ui.INK else Ui.ACCENT, 12, 4)
    }

    private fun onToggle() {
        if (running()) {
            stopService(Intent(this, TrackService::class.java))
            prefs.edit().putBoolean("running", false).apply(); refresh(); return
        }
        save()
        if (prefs.getString("url", "").isNullOrEmpty() || prefs.getString("token", "").isNullOrEmpty()) {
            Toast.makeText(this, "Preencha servidor e token", Toast.LENGTH_SHORT).show(); return
        }
        if (prefs.getString("url", "")!!.startsWith("http://")) {
            Toast.makeText(this, "Use https:// (o Android bloqueia http)", Toast.LENGTH_LONG).show(); return
        }
        val need = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) begin() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        // Location is required; notifications may be denied (the service still runs).
        if (located()) begin()
    }

    private fun located() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** No slug yet -> ask the server for a new plain-tracking session first. */
    private fun begin() {
        if (!prefs.getString("slug", "").isNullOrEmpty()) { launch(); return }
        val url = prefs.getString("url", ""); val token = prefs.getString("token", "")
        val name = URLEncoder.encode(prefs.getString("name", "").orEmpty().ifBlank { "Rastreio" }, "UTF-8")
        val icon = prefs.getString("icon", "car")
        val hours = prefs.getString("hours", "0").let { if (it == "0") "" else "&hours=$it" }
        thread {
            try {
                val h = URL("$url/api/trips?name=$name&icon=$icon$hours").openConnection() as HttpURLConnection
                h.requestMethod = "POST"; h.doOutput = true; h.connectTimeout = 8000; h.readTimeout = 8000
                h.setRequestProperty("X-Token", token)
                h.outputStream.use { }  // empty body = plain live tracking, no route
                if (h.responseCode !in 200..299) throw Exception("servidor respondeu ${h.responseCode}")
                val slug = JSONObject(h.inputStream.bufferedReader().readText()).getString("slug")
                runOnUiThread { slugF.setText(slug); prefs.edit().putString("slug", slug).apply(); launch() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Falha ao criar sessão: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun launch() {
        startForegroundService(Intent(this, TrackService::class.java))
        prefs.edit().putBoolean("running", true).remove("st_over").apply(); refresh()
        if (prefs.getBoolean("bat_asked", false) || getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) return
        prefs.edit().putBoolean("bat_asked", true).apply()
        try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        catch (e: ActivityNotFoundException) { }  // some phones lack this screen; tracking works anyway
    }

    private fun restartIfRunning() { if (running()) startForegroundService(Intent(this, TrackService::class.java)) }
}
