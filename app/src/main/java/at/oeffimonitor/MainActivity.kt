package at.oeffimonitor

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : Activity() {

    companion object {
        private const val UPDATE_INTERVAL_MS = 60 * 60_000L
        private const val UPDATE_FIRST_DELAY_MS = 2 * 60_000L
        /** Ab diesem Alter gelten die Daten als veraltet und werden nicht mehr als Abfahrten gezeigt. */
        private const val STALE_MS = 3 * 60_000L
        /** Unabhängig von onResume, damit Pausen den Update-Takt nicht zurücksetzen. */
        private var nextUpdateCheck = android.os.SystemClock.elapsedRealtime() + UPDATE_FIRST_DELAY_MS
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var updating = false
    private lateinit var settings: Settings

    private lateinit var clockView: TextView
    private lateinit var dateView: TextView
    private lateinit var grid: LinearLayout
    private lateinit var infoView: TextView
    private lateinit var footerView: TextView

    @Volatile private var result: MonitorResult? = null
    @Volatile private var lastError: String? = null
    @Volatile private var loading = false
    /** Wird bei jeder Änderung der Haltestellen erhöht; ältere Antworten werden verworfen. */
    @Volatile private var configGeneration = 0
    private var lastSignature = ""
    private var tick = 0

    // Fest auf Wien: nach einem Zurücksetzen steht die Tablet-Zeitzone oft auf UTC.
    // de-AT liefert österreichische Monatsnamen ("Jänner").
    private val vienna: TimeZone = TimeZone.getTimeZone("Europe/Vienna")
    private val localeAt = Locale("de", "AT")
    private val timeFmt = SimpleDateFormat("HH:mm", localeAt).apply { timeZone = vienna }
    private val timeSecFmt = SimpleDateFormat("HH:mm:ss", localeAt).apply { timeZone = vienna }
    private val dateFmt = SimpleDateFormat("EEEE, d. MMMM", localeAt).apply { timeZone = vienna }

    // Farben
    private val wlRed = Color.parseColor("#E2001A")
    private val panelBg = Color.parseColor("#161616")
    private val textMain = Color.WHITE
    private val textDim = Color.parseColor("#9A9A9A")
    private val amber = Color.parseColor("#FFB300")
    private val green = Color.parseColor("#7CDB6B")

    private val ticker = object : Runnable {
        override fun run() {
            onTick()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        setContentView(buildLayout())
        // Nur beim echten Start: Baut Android die Activity neu auf (z. B. Schriftgröße/Sprache
        // geändert), käme sonst das ursprüngliche Start-Intent von install.bat erneut und würde
        // die inzwischen am Tablet geänderten Haltestellen überschreiben.
        if (savedInstanceState == null) applyIntentConfig(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentConfig(intent)
    }

    /**
     * Einrichtung per ADB, damit man am Tablet nichts tippen muss:
     * adb shell am start -n at.oeffimonitor/.MainActivity --es rbls "1234,5678" --es lines "13A"
     */
    private fun applyIntentConfig(intent: Intent?) {
        val rbls = intent?.getStringExtra("rbls") ?: return
        val parsed = settings.parseInts(rbls)
        if (parsed.isEmpty()) return
        settings.rbls = parsed
        intent.getStringExtra("lines")?.let { settings.lines = settings.parseLines(it) }
        configGeneration++
        result = null
        lastError = null
        lastSignature = ""
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        applyKiosk()
        lastSignature = ""
        handler.removeCallbacks(ticker)
        tick = 0
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        // Ausstehende Posts (z. B. refresh() nach einer laufenden Abfrage) verwerfen,
        // sonst landen sie bei bereits gestoppten Executors.
        handler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        updateExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    @Deprecated("Kiosk: Zurück-Taste ignorieren")
    override fun onBackPressed() {
        // Im Kiosk-Betrieb nichts tun.
    }

    // ---------------------------------------------------------------- Ablauf

    private fun onTick() {
        val now = System.currentTimeMillis() + (result?.clockOffset ?: 0L)
        clockView.text = timeFmt.format(Date(now))
        dateView.text = dateFmt.format(Date(now))

        if (tick % Settings.REFRESH_SECONDS == 0) refresh()
        // Selbst-Update: 2 Minuten nach dem Start, danach stündlich
        if (android.os.SystemClock.elapsedRealtime() >= nextUpdateCheck) {
            nextUpdateCheck = android.os.SystemClock.elapsedRealtime() + UPDATE_INTERVAL_MS
            checkForUpdate(interactive = false)
        }
        if (tick % 5 == 0) {
            render()
            applyNightDim()
        }
        tick++
    }

    private fun refresh() {
        if (loading || settings.rbls.isEmpty() || executor.isShutdown) return
        loading = true
        val rbls = settings.rbls
        val lines = settings.lines
        val generation = configGeneration
        try {
            executor.execute { fetchInBackground(rbls, lines, generation) }
        } catch (_: RejectedExecutionException) {
            loading = false
        }
    }

    /** Läuft im Hintergrund-Thread. */
    private fun fetchInBackground(rbls: List<Int>, lines: Set<String>, generation: Int) {
        var outdated = false
        try {
            val r = WlApi.fetch(rbls, lines)
            outdated = generation != configGeneration
            if (!outdated) {
                result = r
                lastError = null
            }
        } catch (e: Exception) {
            outdated = generation != configGeneration
            if (!outdated) lastError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(140)
        } finally {
            loading = false
            handler.post {
                lastSignature = ""
                render()
                // Einstellungen wurden während der Abfrage geändert: gleich neu laden
                if (outdated) refresh()
            }
        }
    }

    private fun checkForUpdate(interactive: Boolean) {
        if (updating || updateExecutor.isShutdown) return
        // Ohne Device Owner braucht das Update eine Bestätigung am Tablet. Ist der Bildschirm
        // angeheftet, kann Android den Dialog nicht zeigen: bei manueller Suche Anheften lösen.
        if (interactive && !isDeviceOwner && inLockTask()) try { stopLockTask() } catch (_: Exception) {}
        val allowPrompt = isDeviceOwner || !inLockTask()
        updating = true
        try {
            updateExecutor.execute {
                try { Updater.checkAndInstall(this, interactive, allowPrompt) } finally { updating = false }
            }
        } catch (_: RejectedExecutionException) {
            updating = false
        }
    }

    // ---------------------------------------------------------------- Layout

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun text(size: Float, color: Int = textMain, bold: Boolean = false): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        typeface = if (bold) Typeface.create("sans-serif-condensed", Typeface.BOLD) else Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        includeFontPadding = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun rounded(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(14f), dp(10f), dp(14f), dp(6f))
        }

        // Kopfzeile: Uhr links, Datum rechts. Langes Drücken öffnet die Einstellungen.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isLongClickable = true
            setOnLongClickListener { showSettings(); true }
        }
        clockView = text(44f, textMain, true)
        dateView = text(20f, textDim).apply { gravity = Gravity.END }
        header.addView(clockView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        header.addView(dateView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8f) })

        infoView = text(17f, Color.BLACK).apply {
            maxLines = 3
            background = rounded(amber, 8f)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            visibility = View.GONE
        }
        root.addView(infoView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        footerView = text(12f, textDim).apply { maxLines = 1 }
        root.addView(footerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
        return root
    }

    /** Minuten bis zur Abfahrt. Bis eine Minute nach der Abfahrtszeit gilt der Bus als „jetzt“ da. */
    private fun minutesUntil(dep: Departure, now: Long): Int {
        val diff = dep.time - now
        return if (diff > -60_000L && diff < 60_000L) 0 else diff.floorDiv(60_000L).toInt()
    }

    private fun render() {
        val fresh = result
        val now = System.currentTimeMillis() + (fresh?.clockOffset ?: 0L)
        // Zu alte Daten nicht mehr als Abfahrten zeigen (sonst stünde bei Netzausfall „keine Abfahrten“)
        val stale = fresh != null && System.currentTimeMillis() - fresh.fetchedAt > STALE_MS
        val r = if (stale) null else fresh

        // Footer: Quelle (CC BY verlangt Namensnennung) + Stand / Fehler
        val stand = fresh?.let { "Stand " + timeSecFmt.format(Date(it.fetchedAt + it.clockOffset)) } ?: "lade …"
        val err = lastError?.let { "  ·  Verbindung gestört: $it" } ?: ""
        footerView.text = "Datenquelle: Wiener Linien (CC BY 4.0)  ·  $stand$err"
        footerView.setTextColor(if (lastError != null) amber else textDim)

        // Störungsmeldungen
        val infos = r?.trafficInfos.orEmpty()
        if (infos.isEmpty()) {
            infoView.visibility = View.GONE
        } else {
            infoView.visibility = View.VISIBLE
            infoView.text = infos.joinToString("   ·   ") { ti ->
                val lines = if (ti.lines.isNotEmpty()) ti.lines.joinToString(", ") + ": " else ""
                "⚠ $lines${ti.title}" + if (ti.description.isNotEmpty()) " – ${ti.description}" else ""
            }
        }

        // Tafeln nur neu aufbauen, wenn sich etwas geändert hat
        val boards = r?.boards.orEmpty()
        val sig = boards.joinToString("|") { b ->
            b.rbl.toString() + b.line + b.towards + b.trafficJam + b.departures.filter { minutesUntil(it, now) >= 0 }
                .take(3).joinToString(",") { "${minutesUntil(it, now)}${it.realtime}${it.towards}" }
        } + (r == null) + stale + (lastError != null)
        if (sig == lastSignature) return
        lastSignature = sig

        grid.removeAllViews()
        if (boards.isEmpty()) {
            val msg = when {
                settings.rbls.isEmpty() -> "Noch keine Haltestellen eingestellt.\nLange auf die Uhrzeit drücken und RBL-Nummern eintragen."
                stale -> "Keine aktuellen Daten seit " + timeFmt.format(Date(fresh!!.fetchedAt + fresh.clockOffset)) +
                    ".\nNeuer Versuch läuft automatisch."
                r == null && lastError != null -> "Keine Verbindung zu den Wiener Linien.\nNeuer Versuch läuft automatisch."
                r == null -> "Lade Abfahrten …"
                else -> "Derzeit keine Abfahrten."
            }
            grid.addView(text(30f, textDim).apply { this.text = msg; maxLines = 3; gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return
        }

        // Viele Tafeln (jede Linie/Richtung je Haltepunkt ist eine eigene) passen sonst nicht auf
        // ein kleines Tablet: ab 5 Tafeln drei Spalten, ab der dritten Zeile kleinere Schrift.
        val cols = when {
            boards.size == 1 -> 1
            boards.size <= 4 -> 2
            else -> 3
        }
        val rows = (boards.size + cols - 1) / cols
        val scale = (if (rows <= 2) 1f else 2f / rows).coerceAtLeast(0.45f) * (if (cols == 3) 0.85f else 1f)
        val maxDeps = if (rows >= 3) 2 else 3
        val gap = dp(10f * scale)
        boards.chunked(cols).forEach { rowBoards ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowBoards.forEachIndexed { i, b ->
                row.addView(panel(b, now, scale, maxDeps), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i > 0) leftMargin = gap
                })
            }
            // leere Zellen auffüllen, damit Spalten gleich breit bleiben
            repeat(cols - rowBoards.size) {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = gap })
            }
            grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                if (grid.childCount > 0) topMargin = gap
            })
        }
    }

    /**
     * @param scale Faktor für Schriftgrößen und Abstände (1 = volle Größe)
     * @param maxDeps wie viele Abfahrten je Tafel gezeigt werden
     */
    private fun panel(b: LineBoard, now: Long, scale: Float, maxDeps: Int): View {
        fun sz(v: Float) = v * scale
        val p = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panelBg, sz(14f))
            setPadding(dp(sz(14f)), dp(sz(10f)), dp(sz(14f)), dp(sz(10f)))
        }

        // Kopf: Linien-Badge + Haltestelle + Richtung
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(sz(26f), Color.WHITE, true).apply {
            text = b.line
            background = rounded(wlRed, sz(6f))
            setPadding(dp(sz(10f)), dp(sz(4f)), dp(sz(10f)), dp(sz(4f)))
        })
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(sz(12f)), 0, 0, 0) }
        names.addView(text(sz(24f), textMain, true).apply { text = "→ ${b.towards}" })
        names.addView(text(sz(15f), textDim).apply {
            text = "ab ${b.stopTitle}" + if (b.trafficJam) "   ·   Stau gemeldet" else ""
            if (b.trafficJam) setTextColor(amber)
        })
        head.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        p.addView(head)

        val upcoming = b.departures.filter { minutesUntil(it, now) >= 0 }.take(maxDeps)
        if (upcoming.isEmpty()) {
            p.addView(text(sz(22f), textDim).apply { text = "Keine Abfahrten angekündigt" },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(sz(10f)) })
            return p
        }

        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

        // Nächste Abfahrt groß
        val first = upcoming[0]
        val big = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val m0 = minutesUntil(first, now)
        big.addView(text(sz(if (m0 == 0) 46f else 66f), if (first.realtime) green else textMain, true).apply {
            text = if (m0 == 0) "jetzt" else "$m0"
            gravity = Gravity.CENTER
        })
        big.addView(text(sz(16f), textDim).apply {
            text = (if (m0 == 0) "" else "min · ") + timeFmt.format(Date(first.time)) + if (!first.realtime) " (Plan)" else ""
            gravity = Gravity.CENTER
        })
        body.addView(big, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Danach kleiner
        val rest = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        upcoming.drop(1).forEach { d ->
            val m = minutesUntil(d, now)
            rest.addView(text(sz(28f), if (d.realtime) textMain else textDim, true).apply {
                text = "$m min"
            })
            rest.addView(text(sz(14f), textDim).apply {
                text = timeFmt.format(Date(d.time)) + (if (d.towards != b.towards) "  → ${d.towards}" else "") +
                    if (!d.realtime) " (Plan)" else ""
                setPadding(0, 0, 0, dp(sz(6f)))
            })
        }
        body.addView(rest, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        p.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(sz(6f)) })

        if (first.towards != b.towards) {
            // Nicht "Bus": gilt genauso für Straßenbahn und U-Bahn
            p.addView(text(sz(14f), amber).apply { text = "Nächste Fahrt nur bis ${first.towards}" })
        }
        return p
    }

    // ---------------------------------------------------------------- Bildschirm

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }

    private fun applyNightDim() {
        // Korrigierte Uhrzeit (Serverzeit) in Wiener Zeit, nicht die evtl. falsch gehende Tablet-Uhr
        val now = System.currentTimeMillis() + (result?.clockOffset ?: 0L)
        val hour = Calendar.getInstance(vienna).apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)
        val night = settings.nightDim && (hour >= 23 || hour < 6)
        val lp = window.attributes
        val target = if (night) 0.03f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            window.attributes = lp
        }
    }

    // ---------------------------------------------------------------- Kiosk

    private val dpm get() = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val isDeviceOwner get() = dpm.isDeviceOwnerApp(packageName)

    private fun inLockTask(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    private fun applyKiosk() {
        if (isDeviceOwner) {
            val admin = AdminReceiver.component(this)
            try {
                dpm.setGlobalSetting(admin, android.provider.Settings.Global.STAY_ON_WHILE_PLUGGED_IN, "7")
            } catch (_: Exception) {}
            if (settings.kioskPaused) {
                // Pausiert: nicht auf der Lock-Task-Liste, sonst startet Android die App nach
                // Neustart/Update wegen lockTaskMode="if_whitelisted" wieder gesperrt.
                try { if (inLockTask()) stopLockTask() } catch (_: Exception) {}
                try { dpm.setLockTaskPackages(admin, arrayOf()) } catch (_: Exception) {}
                try { dpm.clearPackagePersistentPreferredActivities(admin, packageName) } catch (_: Exception) {}
                return
            }
            try { dpm.setLockTaskPackages(admin, arrayOf(packageName)) } catch (_: Exception) {}
            try {
                val home = IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                }
                dpm.addPersistentPreferredActivity(admin, home, ComponentName(this, MainActivity::class.java))
            } catch (_: Exception) {}
            try { dpm.setKeyguardDisabled(admin, true) } catch (_: Exception) {}
            if (!inLockTask()) try { startLockTask() } catch (_: Exception) {}
        } else if (settings.pinScreen && !inLockTask()) {
            try { startLockTask() } catch (_: Exception) {}
        }
    }

    private fun showSettings() {
        val pad = dp(18f)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        fun label(s: String) = TextView(this).apply { text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setPadding(0, dp(12f), 0, dp(4f)) }

        box.addView(label("Haltestellen"))
        val rblEdit = EditText(this).apply {
            setText(settings.rbls.joinToString(", "))
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        box.addView(label("RBL-Nummern der Haltepunkte, kommagetrennt (eine Nummer je Richtung)"))
        box.addView(rblEdit)

        box.addView(label("Nur diese Linien zeigen (leer = alle)"))
        val linesEdit = EditText(this).apply {
            setText(settings.lines.joinToString(", "))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine()
        }
        box.addView(linesEdit)

        val dim = CheckBox(this).apply { text = "Nachts dimmen (23 bis 6 Uhr)"; isChecked = settings.nightDim }
        box.addView(dim)

        val owner = isDeviceOwner
        val pin = CheckBox(this).apply {
            text = "Bildschirm anheften (Kiosk ohne Device Owner)"
            isChecked = settings.pinScreen
            visibility = if (owner) View.GONE else View.VISIBLE
        }
        box.addView(pin)

        box.addView(label(
            if (owner) "Kiosk-Modus: eingerichtet (Device Owner)" + if (settings.kioskPaused) ", pausiert" else ", aktiv"
            else "Kiosk-Modus: kein Device Owner eingerichtet (siehe Anleitung im Repo)"
        ))
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        box.addView(TextView(this).apply { text = "Version $version  ·  Android ${Build.VERSION.RELEASE}"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) })

        box.addView(TextView(this).apply {
            text = "Update: ${Updater.status(this@MainActivity)}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        box.addView(Button(this).apply {
            text = "Jetzt nach Update suchen"
            setOnClickListener {
                checkForUpdate(interactive = true)
                text = "Suche läuft … (Status beim nächsten Öffnen)"
                isEnabled = false
            }
        })

        var dialog: AlertDialog? = null
        if (owner) {
            box.addView(Button(this).apply {
                text = "Device Owner aufheben (Kiosk komplett entfernen)"
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage("Kiosk-Modus wirklich komplett entfernen? Zum Wiedereinrichten ist ADB nötig.")
                        .setPositiveButton("Entfernen") { _, _ ->
                            removeDeviceOwner()
                            dialog?.dismiss()
                        }
                        .setNegativeButton("Abbrechen", null)
                        .show()
                }
            })
        }

        val scroll = ScrollView(this).apply { addView(box) }
        val builder = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Öffi Monitor – Einstellungen")
            .setView(scroll)
            .setPositiveButton("Speichern") { _, _ ->
                settings.rbls = settings.parseInts(rblEdit.text.toString())
                settings.lines = settings.parseLines(linesEdit.text.toString())
                settings.nightDim = dim.isChecked
                val pinChanged = settings.pinScreen != pin.isChecked
                settings.pinScreen = pin.isChecked
                if (pinChanged && !pin.isChecked && inLockTask()) try { stopLockTask() } catch (_: Exception) {}
                configGeneration++
                result = null
                lastError = null
                lastSignature = ""
                refresh()
                applyKiosk()
            }
            .setNegativeButton("Abbrechen", null)
        if (owner) {
            builder.setNeutralButton(if (settings.kioskPaused) "Kiosk fortsetzen" else "Kiosk pausieren") { _, _ ->
                settings.kioskPaused = !settings.kioskPaused
                if (settings.kioskPaused && inLockTask()) try { stopLockTask() } catch (_: Exception) {}
                applyKiosk()
            }
        }
        dialog = builder.create()
        dialog.setOnDismissListener { hideSystemUi() }
        dialog.show()
    }

    private fun removeDeviceOwner() {
        val admin = AdminReceiver.component(this)
        try { if (inLockTask()) stopLockTask() } catch (_: Exception) {}
        try { dpm.clearPackagePersistentPreferredActivities(admin, packageName) } catch (_: Exception) {}
        try { dpm.setKeyguardDisabled(admin, false) } catch (_: Exception) {}
        try { dpm.setLockTaskPackages(admin, arrayOf()) } catch (_: Exception) {}
        @Suppress("DEPRECATION")
        try { dpm.clearDeviceOwnerApp(packageName) } catch (_: Exception) {}
    }
}
