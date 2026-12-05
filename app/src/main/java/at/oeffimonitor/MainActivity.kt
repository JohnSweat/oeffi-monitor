package at.oeffimonitor

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.Dialog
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
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.NumberPicker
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
    private val planExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var planLoading = false
    private var nextPlanAt = 0L
    @Volatile private var updating = false
    private lateinit var settings: Settings

    private lateinit var clockView: TextView
    private lateinit var dateView: TextView
    private lateinit var grid: LinearLayout
    private lateinit var infoView: TextView
    private lateinit var footerView: TextView
    private lateinit var weatherTemp: TextView
    private lateinit var weatherOutlook: TextView
    private lateinit var nightOverlay: View
    private lateinit var batteryView: TextView

    @Volatile private var weather: WeatherNow? = null
    @Volatile private var weatherLoading = false
    private var nextWeatherAt = 0L
    /** Nach Antippen im Nachtmodus bis zu diesem Zeitpunkt (elapsedRealtime) hell. */
    private var wakeUntil = 0L
    private var isDark = false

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

    /** Nach wiederholten Abstürzen: nur Fehlermeldung zeigen und nach einem reparierten Update suchen. */
    private var safeMode = false

    private fun installCrashRecorder() {
        val prefs = getSharedPreferences("crash", Context.MODE_PRIVATE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val now = System.currentTimeMillis()
                val recent = now - prefs.getLong("at", 0L) < 5 * 60_000L
                prefs.edit()
                    .putLong("at", now)
                    .putInt("count", if (recent) prefs.getInt("count", 0) + 1 else 1)
                    .putString("msg", (e.javaClass.simpleName + ": " + (e.message ?: "")).take(200))
                    .commit()
            } catch (_: Throwable) {}
            previous?.uncaughtException(thread, e)
        }
        // Mehrfach kurz hintereinander abgestürzt: Absicherung, damit ein fehlerhaftes Update
        // das Tablet nicht dauerhaft lahmlegt. Das Selbst-Update läuft dann sofort und alle 5 Minuten.
        safeMode = prefs.getInt("count", 0) >= 2 &&
            System.currentTimeMillis() - prefs.getLong("at", 0L) < 30 * 60_000L
    }

    private fun startSafeMode() {
        val msg = getSharedPreferences("crash", Context.MODE_PRIVATE).getString("msg", "") ?: ""
        val view = TextView(this).apply {
            setBackgroundColor(Color.BLACK)
            setTextColor(amber)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            setPadding(dp(24f), dp(24f), dp(24f), dp(24f))
        }
        setContentView(view)
        val loop = object : Runnable {
            override fun run() {
                view.text = "Die Anzeige ist mehrfach abgestürzt.\nEs wird nach einer reparierten Version gesucht …\n\n" +
                    "Fehler: $msg\n\nUpdate: ${Updater.status(this@MainActivity)}"
                checkForUpdate(interactive = false)
                handler.postDelayed(this, 5 * 60_000L)
            }
        }
        handler.post(loop)
        // Nach 30 Minuten wieder normal versuchen
        handler.postDelayed({ getSharedPreferences("crash", Context.MODE_PRIVATE).edit().putInt("count", 0).apply(); recreate() }, 30 * 60_000L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashRecorder()
        settings = Settings(this)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        if (safeMode) {
            startSafeMode()
            return
        }
        setContentView(buildLayout())
        // Nur beim echten Start: Baut Android die Activity neu auf (z. B. Schriftgröße/Sprache
        // geändert), käme sonst das ursprüngliche Start-Intent von install.bat erneut und würde
        // die inzwischen am Tablet geänderten Haltestellen überschreiben.
        if (savedInstanceState == null) applyIntentConfig(intent)
        // Haltestellenliste vorab laden, damit die Suche später sofort reagiert
        Thread { try { StopIndex.load(applicationContext) } catch (_: Exception) {} }.start()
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
        val lines = settings.parseLines(intent.getStringExtra("lines"))
        settings.selection = LinkedHashMap(parsed.associateWith { lines })
        configGeneration++
        result = null
        lastError = null
        lastSignature = ""
        nextPlanAt = 0L
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        applyKiosk()
        if (safeMode) return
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
        planExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    /** Im Nachtmodus weckt jede Berührung die Anzeige (auch im nur gedimmten Modus). */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (isDark && ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            wakeUp()
            return true
        }
        return super.dispatchTouchEvent(ev)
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

        // Im Nachtmodus (Zeitfenster) keine Abfragen: spart Daten und schont die API
        if (tick % Settings.REFRESH_SECONDS == 0 && !(isDark && nightWindowNow())) refresh()
        if (android.os.SystemClock.elapsedRealtime() >= nextWeatherAt) refreshWeather()
        if (android.os.SystemClock.elapsedRealtime() >= nextPlanAt) refreshPlan()
        // Selbst-Update: 2 Minuten nach dem Start, danach stündlich
        if (android.os.SystemClock.elapsedRealtime() >= nextUpdateCheck) {
            nextUpdateCheck = android.os.SystemClock.elapsedRealtime() + UPDATE_INTERVAL_MS
            checkForUpdate(interactive = false)
        }
        // Eine Minute stabil gelaufen: Absturz-Zähler zurücksetzen
        if (tick == 60) getSharedPreferences("crash", Context.MODE_PRIVATE).edit().putInt("count", 0).apply()
        if (tick % 5 == 0) {
            render()
            applyNightMode()
            renderBattery()
        }
        tick++
    }

    private fun refresh() {
        if (loading || settings.rbls.isEmpty() || executor.isShutdown) return
        loading = true
        val selection = settings.selection
        val generation = configGeneration
        try {
            executor.execute { fetchInBackground(selection, generation) }
        } catch (_: RejectedExecutionException) {
            loading = false
        }
    }

    /**
     * Wetter alle 15 Minuten. Standort = Mittelpunkt der gewählten Haltestellen (aus der
     * Haltestellenliste), gerundet auf etwa 1 km. Kein Standort, kein Wetter.
     */
    private fun refreshWeather() {
        nextWeatherAt = android.os.SystemClock.elapsedRealtime() + 15 * 60_000L
        if (!settings.weatherEnabled) { weather = null; renderWeather(); return }
        if (weatherLoading || executor.isShutdown) return
        val rbls = settings.rbls
        weatherLoading = true
        try {
            executor.execute {
                try {
                    val coords = rbls.mapNotNull { StopIndex.lookup(applicationContext, it)?.first }
                        .mapNotNull { st -> if (st.lat != null && st.lon != null) st.lat to st.lon else null }
                    if (coords.isNotEmpty()) {
                        weather = WeatherApi.fetch(coords.map { it.first }.average(), coords.map { it.second }.average())
                    }
                } catch (_: Exception) {
                    // Wetter ist Beiwerk: bei Fehlern in 5 Minuten erneut, ältere Daten bleiben bis 2 h stehen
                    nextWeatherAt = android.os.SystemClock.elapsedRealtime() + 5 * 60_000L
                } finally {
                    weatherLoading = false
                    handler.post { renderWeather() }
                }
            }
        } catch (_: RejectedExecutionException) {
            weatherLoading = false
        }
    }

    /** Fahrplan alle 10 Minuten prüfen (lädt höchstens täglich neu) und bei geänderter Auswahl neu lesen. */
    private fun refreshPlan() {
        nextPlanAt = android.os.SystemClock.elapsedRealtime() + 10 * 60_000L
        if (planLoading || planExecutor.isShutdown) return
        val rbls = settings.rbls.toSet()
        if (rbls.isEmpty()) return
        val now = System.currentTimeMillis() + (result?.clockOffset ?: 0L)
        planLoading = true
        try {
            planExecutor.execute {
                try { Timetable.refresh(applicationContext, rbls, now) } catch (_: Exception) {
                } finally {
                    planLoading = false
                    handler.post { lastSignature = ""; render() }
                }
            }
        } catch (_: RejectedExecutionException) {
            planLoading = false
        }
    }

    private fun renderWeather() {
        val w = weather?.takeIf { settings.weatherEnabled && System.currentTimeMillis() - it.fetchedAt < 2 * 60 * 60_000L }
        if (w == null) {
            weatherTemp.text = ""
            weatherOutlook.text = ""
            return
        }
        weatherTemp.text = String.format(Locale.GERMAN, "%.0f°", w.temperature) + if (w.description.isNotEmpty()) " " + w.description else ""
        weatherOutlook.text = w.outlook
        weatherOutlook.setTextColor(if (w.wetSoon) amber else textDim)
    }

    /** Läuft im Hintergrund-Thread. */
    private fun fetchInBackground(selection: Map<Int, Set<String>>, generation: Int) {
        var outdated = false
        try {
            val r = WlApi.fetch(selection.keys.toList()) { rbl, line -> settings.shows(selection, rbl, line) }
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
        // Ohne Device Owner nur nachfragen, wenn jemand davorsteht (manuell) oder die App kaputt ist
        val allowPrompt = isDeviceOwner || ((interactive || safeMode) && !inLockTask())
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

        // Kopfzeile: Uhr links, Wochentag und Datum groß in der Mitte.
        // Langes Drücken irgendwo auf die Kopfzeile öffnet die Einstellungen.
        val header = FrameLayout(this).apply {
            isLongClickable = true
            setOnLongClickListener { showSettings(); true }
        }
        clockView = text(44f, textMain, true)
        dateView = text(30f, textMain, true).apply { gravity = Gravity.CENTER }
        header.addView(clockView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
        header.addView(dateView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        // Wetter rechts
        val weatherBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        weatherTemp = text(24f, textMain, true).apply { gravity = Gravity.END }
        weatherOutlook = text(15f, textDim).apply { gravity = Gravity.END }
        weatherBox.addView(weatherTemp)
        weatherBox.addView(weatherOutlook)
        header.addView(weatherBox, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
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

        // Fußzeile: Quelle/Stand links, Akku rechts
        val footer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        footerView = text(12f, textDim).apply { maxLines = 1 }
        batteryView = text(13f, textDim).apply { gravity = Gravity.END }
        footer.addView(footerView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        footer.addView(batteryView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12f) })
        root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })

        // Nachtmodus: schwarze Fläche über allem. Antippen zeigt die Anzeige für 2 Minuten.
        val container = FrameLayout(this)
        container.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        nightOverlay = TextView(this).apply {
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.parseColor("#262626"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            text = "Nachtmodus · antippen zum Anzeigen"
            visibility = View.GONE
            isClickable = true
            setOnClickListener { wakeUp() }
        }
        container.addView(nightOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return container
    }

    /** „45 min“, ab einer Stunde „2 h 12 min“ bzw. „1 h“. */
    private fun duration(minutes: Int): String {
        if (minutes < 60) return "$minutes min"
        val h = minutes / 60
        val m = minutes % 60
        return if (m == 0) "$h h" else "$h h $m min"
    }

    /** Minuten bis zur Abfahrt. Bis eine Minute nach der Abfahrtszeit gilt der Bus als „jetzt“ da. */
    private fun minutesUntil(dep: Departure, now: Long): Int {
        val diff = dep.time - now
        return if (diff > -60_000L && diff < 60_000L) 0 else diff.floorDiv(60_000L).toInt()
    }

    /** Verspätung in ganzen Minuten (Echtzeit gegenüber Fahrplan), 0 wenn pünktlich oder ohne Echtzeit. */
    private fun delayMinutes(d: Departure): Int {
        if (!d.realtime) return 0
        // Aus den angezeigten Uhrzeiten (auf volle Minuten abgeschnitten) rechnen, damit
        // „15:35 +1 15:36“ stimmt und nicht aus Sekunden gerundet „+2“ daneben steht.
        return (d.time.floorDiv(60_000L) - d.planned.floorDiv(60_000L)).toInt()
    }

    /** " +3" in Orange für Verspätungen ab 2 Minuten, " −2" für verfrühte Abfahrten. */
    /**
     * Abfahrtszeit. Pünktlich: „15:35“. Verspätet: Plan, Verspätung, neue Zeit, z. B. „15:35 +3 15:38“.
     */
    private fun timeText(d: Departure): CharSequence {
        val delay = delayText(d)
        if (delay.isEmpty()) return timeFmt.format(Date(d.time))
        val newTime = " " + timeFmt.format(Date(d.time))
        return SpannableStringBuilder(timeFmt.format(Date(d.planned)))
            .append(delay)
            .append(SpannableString(newTime).apply {
                setSpan(ForegroundColorSpan(textMain), 0, newTime.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), 0, newTime.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            })
    }

    private fun delayText(d: Departure): CharSequence {
        val m = delayMinutes(d)
        if (m in -1..1) return ""
        val txt = if (m > 0) " +$m" else " −${-m}"
        return SpannableString(txt).apply {
            setSpan(ForegroundColorSpan(if (m > 0) amber else green), 0, txt.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.BOLD), 0, txt.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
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
        val weatherCredit = if (settings.weatherEnabled && weather != null) ", Wetter: Open-Meteo.com" else ""
        val pending = Updater.pendingTag(this)?.let { "  ·  Update $it bereit (Einstellungen)" } ?: ""
        footerView.text = "Daten: Wiener Linien$weatherCredit (CC BY 4.0)  ·  $stand$err$pending"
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
        val walk = settings.walkMinutes
        val sig = walk.toString() + Timetable.version() + Timetable.minuteOfDay(now) + boards.joinToString("|") { b ->
            b.rbl.toString() + b.line + b.towards + b.trafficJam + b.departures.filter { minutesUntil(it, now) >= 0 }
                .take(3).joinToString(",") { "${minutesUntil(it, now)}${it.realtime}${it.towards}${delayMinutes(it)}" }
        } + (r == null) + stale + (lastError != null)
        if (sig == lastSignature) return
        lastSignature = sig

        grid.removeAllViews()
        if (boards.isEmpty()) {
            val msg = when {
                settings.rbls.isEmpty() -> "Noch keine Haltestellen ausgewählt.\nLange auf die Kopfzeile drücken und Haltestellen suchen."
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
                row.addView(panel(b, now, scale, maxDeps, walk[b.rbl] ?: 0), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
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
    private fun panel(b: LineBoard, now: Long, scale: Float, maxDeps: Int, walk: Int): View {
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

        // Mit Gehzeit: nur Abfahrten, die man zu Fuß noch erreicht
        val upcoming = b.departures.filter { minutesUntil(it, now) >= maxOf(0, walk) }.take(maxDeps)
        if (walk > 0 && upcoming.isNotEmpty()) {
            val leave = minutesUntil(upcoming[0], now) - walk
            val leaveAt = timeFmt.format(Date(now + leave * 60_000L))
            p.addView(text(sz(20f), if (leave <= 1) green else if (leave <= 5) amber else textDim, true).apply {
                text = if (leave <= 1) "Jetzt losgehen!" else "In ${duration(leave)} losgehen ($leaveAt)"
                setPadding(0, dp(sz(6f)), 0, 0)
            })
        }
        // Busplan aus dem Fahrplan; ohne Fahrplandaten die bisherige Anzeige
        val plan = Timetable.minutesAround(b.rbl, b.line, now)
        if (plan != null && plan.isNotEmpty()) {
            addPlan(p, b, plan, upcoming.firstOrNull(), now, scale, walk)
            return p
        }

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
        // Unter einer Stunde große Minutenzahl, ab einer Stunde „2 h 12 min“ (etwas kleiner, passt so in die Tafel)
        big.addView(text(sz(if (m0 == 0) 46f else if (m0 < 60) 66f else 40f), if (first.realtime) green else textMain, true).apply {
            text = when {
                m0 == 0 -> "jetzt"
                m0 < 60 -> "$m0"
                else -> duration(m0)
            }
            gravity = Gravity.CENTER
        })
        big.addView(text(sz(16f), textDim).apply {
            text = SpannableStringBuilder(if (m0 == 0 || m0 >= 60) "" else "min · ")
                .append(timeText(first))
                .append(if (!first.realtime) " (Plan)" else "")
            gravity = Gravity.CENTER
        })
        body.addView(big, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Danach kleiner
        val rest = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        upcoming.drop(1).forEach { d ->
            val m = minutesUntil(d, now)
            rest.addView(text(sz(28f), if (d.realtime) textMain else textDim, true).apply {
                text = duration(m)
            })
            rest.addView(text(sz(14f), textDim).apply {
                text = SpannableStringBuilder(timeText(d))
                    .append(if (d.towards != b.towards) "  → ${d.towards}" else "")
                    .append(if (!d.realtime) " (Plan)" else "")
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

    /** Mitternacht (Wien) des Tages von [now]. */
    private fun midnight(now: Long): Long = Calendar.getInstance(vienna).apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /**
     * Busplan wie am Haltestellenaushang: je Zeile eine Stunde mit ihren Minuten, ab der
     * aktuellen Stunde. Die nächste erreichbare Fahrt ist grün hinterlegt; Vergangenes ist grau.
     * Darüber die nächste Fahrt mit Echtzeit (Verspätung) bzw. wann man losgehen muss.
     */
    private fun addPlan(p: LinearLayout, b: LineBoard, plan: IntArray, next: Departure?, now: Long, scale: Float, walk: Int) {
        fun sz(v: Float) = v * scale
        val base = midnight(now)
        val nowMin = Math.floorDiv(now - base, 60_000L).toInt()

        // Nächste Fahrt: aus Echtzeit, sonst erste erreichbare Planzeit
        val highlight: Int? = if (next != null) {
            val planned = Math.floorDiv(next.planned - base, 60_000L).toInt()
            // die Planzeit im Fahrplan suchen (±2 min Toleranz für Rundung)
            plan.minByOrNull { kotlin.math.abs(it - planned) }?.takeIf { kotlin.math.abs(it - planned) <= 2 } ?: planned
        } else plan.firstOrNull { it >= nowMin + walk }

        // Zeile über dem Plan: nächste Fahrt mit Echtzeit
        if (next != null) {
            val m = minutesUntil(next, now)
            p.addView(text(sz(19f), textMain, true).apply {
                text = SpannableStringBuilder("Nächste: ").append(timeText(next))
                    .append(if (m == 0) " · jetzt" else " · in " + duration(m))
                    .append(if (!next.realtime) " (Plan)" else "")
                setPadding(0, dp(sz(4f)), 0, 0)
            })
        } else if (highlight != null && walk == 0) {
            p.addView(text(sz(19f), textMain, true).apply {
                text = "Nächste laut Fahrplan: %02d:%02d".format((highlight / 60) % 24, highlight % 60)
                setPadding(0, dp(sz(4f)), 0, 0)
            })
        }

        // Stundenzeilen ab der aktuellen Stunde (bzw. der Stunde der markierten Fahrt)
        val startHour = minOf(nowMin, highlight ?: nowMin) / 60
        val byHour = plan.filter { it / 60 >= startHour }.groupBy { it / 60 }.toSortedMap()
        val maxRows = when {
            scale >= 0.95f -> 4
            scale >= 0.7f -> 3
            else -> 2
        }
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(sz(6f)), 0, 0) }
        if (byHour.isEmpty()) {
            grid.addView(text(sz(18f), textDim).apply { text = "Heute keine Fahrten mehr laut Fahrplan" })
        }
        val hlBg = green
        for ((hour, mins) in byHour.entries.take(maxRows)) {
            val sb = SpannableStringBuilder()
            val h = "%02d".format(hour % 24)
            sb.append(h)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, h.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(textMain), 0, h.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  │ ")
            for (m in mins) {
                val t = "%02d".format(m % 60)
                val start = sb.length
                sb.append(t)
                val end = sb.length
                when {
                    m == highlight -> {
                        sb.setSpan(android.text.style.BackgroundColorSpan(hlBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(ForegroundColorSpan(Color.BLACK), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    m < nowMin -> sb.setSpan(ForegroundColorSpan(Color.parseColor("#555555")), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    else -> sb.setSpan(ForegroundColorSpan(textMain), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                sb.append("  ")
            }
            grid.addView(text(sz(if (mins.size > 8) 18f else 22f), textDim).apply {
                text = sb
                maxLines = 2
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(sz(2f)), 0, dp(sz(2f)))
            })
        }
        p.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (next != null && next.towards != b.towards) {
            p.addView(text(sz(14f), amber).apply { text = "Nächste Fahrt nur bis ${next.towards}" })
        }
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

    private fun nightWindowNow(): Boolean {
        // Korrigierte Uhrzeit (Serverzeit) in Wiener Zeit, nicht die evtl. falsch gehende Tablet-Uhr
        val now = System.currentTimeMillis() + (result?.clockOffset ?: 0L)
        val hour = Calendar.getInstance(vienna).apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)
        return settings.nightDim && settings.isNightHour(hour)
    }

    /** Keine Abfahrt in der nächsten Stunde an allen gewählten Haltestellen (nur mit aktuellen Daten). */
    private fun nothingWithinHour(): Boolean {
        val r = result ?: return false
        if (System.currentTimeMillis() - r.fetchedAt > STALE_MS) return false
        val now = System.currentTimeMillis() + r.clockOffset
        return r.boards.none { b -> b.departures.any { minutesUntil(it, now) in 0..60 } }
    }

    private fun applyNightMode() {
        val awake = android.os.SystemClock.elapsedRealtime() < wakeUntil
        val night = nightWindowNow() || (settings.nightDim && settings.darkWhenNoDepartures && nothingWithinHour())
        val dark = night && !awake
        val wasDark = isDark
        isDark = dark
        nightOverlay.visibility = if (dark && settings.nightBlack) View.VISIBLE else View.GONE
        val lp = window.attributes
        val target = if (dark) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            window.attributes = lp
        }
        // Aus dem Nachtmodus zurück: sofort frische Daten
        if (wasDark && !dark) { lastSignature = ""; refresh() }
    }

    /**
     * Akkustand rechts unten: Prozent, ob Strom anliegt und seit wann (hilft beim Einstellen
     * einer Zeitschaltuhr), Warnung bei niedrigem Stand oder hoher Akkutemperatur.
     */
    private fun renderBattery() {
        val b = try {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) { null } ?: return
        val level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100).takeIf { it > 0 } ?: 100
        if (level < 0) return
        val pct = level * 100 / scale
        val plugged = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
        val full = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) == android.os.BatteryManager.BATTERY_STATUS_FULL
        val tempC = b.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            .takeIf { it != Int.MIN_VALUE }?.let { it / 10.0 }

        // Zeitpunkt des letzten Wechsels Strom an/aus merken (übersteht App-Neustarts)
        val prefs = getSharedPreferences("battery", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!prefs.contains("plugged") || prefs.getBoolean("plugged", false) != plugged) {
            prefs.edit().putBoolean("plugged", plugged).putLong("since", now).apply()
        }
        val since = prefs.getLong("since", now)
        val sinceText = if (now - since > 60_000L) " seit " + timeFmt.format(Date(since)) else ""

        val state = when {
            plugged && full -> "voll, Strom$sinceText"
            plugged -> "lädt$sinceText"
            else -> "ohne Strom$sinceText"
        }
        val hot = tempC != null && tempC >= 40.0
        val warn = when {
            hot -> String.format(Locale.GERMAN, "  ·  Akku heiß: %.0f °C", tempC)
            else -> ""
        }
        batteryView.text = (if (plugged) "⚡ " else "") + "Akku $pct % ($state)$warn"
        batteryView.setTextColor(if (hot || (!plugged && pct <= 20)) amber else textDim)
    }

    /** Antippen im Nachtmodus: 2 Minuten normal anzeigen. */
    private fun wakeUp() {
        wakeUntil = android.os.SystemClock.elapsedRealtime() + 2 * 60_000L
        applyNightMode()
        render()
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

        // Arbeitskopie der Auswahl; gespeichert wird erst mit „Speichern“
        val work = LinkedHashMap<Int, Set<String>>(settings.selection)
        box.addView(label("Haltestellen (Reihenfolge = Reihenfolge der Tafeln)"))
        val selBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(selBox)
        lateinit var renderSel: () -> Unit
        val walkWork = HashMap(settings.walkMinutes)
        renderSel = {
            selBox.removeAllViews()
            if (work.isEmpty()) {
                selBox.addView(TextView(this).apply { text = "Noch keine Haltestelle ausgewählt."; setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f) })
            }
            val keys = work.keys.toList()
            keys.forEachIndexed { index, rbl ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row.addView(TextView(this).apply {
                    text = selectionLabel(rbl, work[rbl].orEmpty())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setPadding(0, dp(4f), dp(8f), dp(4f))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                // Gehzeit zur Haltestelle für „Jetzt losgehen“
                row.addView(Button(this).apply {
                    val w = walkWork[rbl] ?: 0
                    text = if (w > 0) "Weg $w min" else "Weg –"
                    setOnClickListener {
                        val picker = NumberPicker(this@MainActivity).apply {
                            minValue = 0; maxValue = 30; value = walkWork[rbl] ?: 0
                            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
                        }
                        AlertDialog.Builder(this@MainActivity, android.R.style.Theme_Material_Dialog_Alert)
                            .setTitle("Gehzeit zur Haltestelle (Minuten)")
                            .setMessage("0 = aus. Mit Gehzeit zeigt die Tafel, wann du losgehen musst, und blendet Abfahrten aus, die du nicht mehr erreichst.")
                            .setView(picker)
                            .setPositiveButton("OK") { _, _ -> walkWork[rbl] = picker.value; renderSel() }
                            .setNegativeButton("Abbrechen", null)
                            .show()
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                if (index > 0) row.addView(Button(this).apply {
                    text = "↑"
                    setOnClickListener {
                        val order = work.keys.toMutableList()
                        order.removeAt(index); order.add(index - 1, rbl)
                        val copy = LinkedHashMap(work); work.clear(); order.forEach { work[it] = copy[it].orEmpty() }
                        renderSel()
                    }
                }, LinearLayout.LayoutParams(dp(52f), ViewGroup.LayoutParams.WRAP_CONTENT))
                row.addView(Button(this).apply {
                    text = "×"
                    setOnClickListener { work.remove(rbl); renderSel() }
                }, LinearLayout.LayoutParams(dp(52f), ViewGroup.LayoutParams.WRAP_CONTENT))
                selBox.addView(row)
            }
        }
        renderSel()
        box.addView(Button(this).apply {
            text = "Haltestelle suchen und hinzufügen …"
            setOnClickListener { showStopSearch(work) { renderSel() } }
        })

        box.addView(label("Nachtmodus"))
        val dim = CheckBox(this).apply { text = "Nachtmodus an"; isChecked = settings.nightDim }
        box.addView(dim)
        val hours = (0..23).map { "%02d Uhr".format(it) }.toTypedArray()
        fun hourPicker(value: Int) = NumberPicker(this).apply {
            minValue = 0; maxValue = 23; displayedValues = hours; this.value = value
            wrapSelectorWheel = true
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
        }
        val fromPicker = hourPicker(settings.nightFrom)
        val toPicker = hourPicker(settings.nightTo)
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply { text = "von  "; setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) })
            addView(fromPicker)
            addView(TextView(this@MainActivity).apply { text = "   bis  "; setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) })
            addView(toPicker)
        })
        val black = CheckBox(this).apply { text = "Bildschirm schwarz (sonst nur stark gedimmt)"; isChecked = settings.nightBlack }
        box.addView(black)
        val noDeps = CheckBox(this).apply {
            text = "Auch dunkel, wenn in der nächsten Stunde nichts fährt"
            isChecked = settings.darkWhenNoDepartures
        }
        box.addView(noDeps)
        box.addView(TextView(this).apply {
            text = "Antippen zeigt die Anzeige im Nachtmodus für 2 Minuten."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })

        box.addView(label("Wetter"))
        val weatherBox = CheckBox(this).apply {
            text = "Wetter anzeigen (Open-Meteo, Standort ≈ gewählte Haltestellen)"
            isChecked = settings.weatherEnabled
        }
        box.addView(weatherBox)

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
        val signed = when (Updater.isReleaseSigned(this)) {
            true -> "Release-Signatur ✓"
            false -> "NICHT Release-signiert, keine Updates möglich"
            null -> "Signatur unbekannt"
        }
        box.addView(TextView(this).apply {
            text = "Version $version  ·  Android ${Build.VERSION.RELEASE}  ·  $signed  ·  " +
                (if (isDeviceOwner) "Device Owner (Updates ohne Rückfrage)" else "kein Device Owner (Updates mit Rückfrage)")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })

        box.addView(TextView(this).apply {
            text = "Update: ${Updater.status(this@MainActivity)}\nFahrplan: ${Timetable.status}"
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
                settings.selection = work
                settings.nightDim = dim.isChecked
                settings.nightFrom = fromPicker.value
                settings.nightTo = toPicker.value
                settings.nightBlack = black.isChecked
                settings.darkWhenNoDepartures = noDeps.isChecked
                settings.weatherEnabled = weatherBox.isChecked
                settings.walkMinutes = walkWork.filterKeys { it in work.keys }
                wakeUntil = 0L
                nextWeatherAt = 0L
                nextPlanAt = 0L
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

    /** „Karlsplatz U: U1 → Oberlaa (RBL 4120)“ für die Auswahlliste. */
    private fun selectionLabel(rbl: Int, lines: Set<String>): String {
        val info = try { StopIndex.lookup(this, rbl) } catch (_: Exception) { null }
        if (info == null) {
            return "RBL $rbl" + if (lines.isEmpty()) " (alle Linien)" else ": " + lines.joinToString(", ")
        }
        val (station, platforms) = info
        val shown = platforms.filter { lines.isEmpty() || it.line.uppercase() in lines }
        val desc = if (shown.isEmpty()) lines.joinToString(", ") else shown.joinToString(", ") { "${it.line} → ${it.towards}" }
        return "${station.label}: $desc  (RBL $rbl)"
    }

    /**
     * Suchfeld für Haltestellen: fehlertolerant nach Name oder nach RBL-Nummer.
     * Ein Tipp auf einen Treffer zeigt dessen Linien und Richtungen zum Ankreuzen.
     */
    private fun showStopSearch(work: LinkedHashMap<Int, Set<String>>, onChange: () -> Unit) {
        // Eigenes Vollbild-Fenster statt kleinem Dialog: Suchfeld oben, Treffer direkt darunter.
        // Das Fenster schrumpft, wenn die Tastatur aufgeht (adjustResize), damit die Treffer
        // sichtbar bleiben. Im Querformat würde die Tastatur sonst ihren Vollbild-Eingabemodus
        // öffnen und alles verdecken (daher NO_EXTRACT_UI / NO_FULLSCREEN).
        val pad = dp(16f)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#202020"))
            setPadding(pad, dp(8f), pad, 0)
        }
        var dialog: Dialog? = null
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this).apply {
            text = "Haltestelle suchen"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(textMain)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Button(this).apply { text = "Schließen"; setOnClickListener { dialog?.dismiss() } })
        box.addView(top)
        val input = EditText(this).apply {
            hint = "Name oder RBL-Nummer, z. B. Karlsplatz"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_SEARCH
            setSingleLine()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(textMain)
            setHintTextColor(textDim)
        }
        box.addView(input)
        box.addView(TextView(this).apply {
            text = "Tippe auf eine Station, um Linien und Richtungen auszuwählen."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textDim)
        })
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(results) }
        box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun row(title: String, subtitle: String, onClick: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(7f), 0, dp(7f))
            isClickable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            addView(TextView(this@MainActivity).apply {
                text = title; setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); setTextColor(textMain)
            })
            if (subtitle.isNotEmpty()) addView(TextView(this@MainActivity).apply {
                text = subtitle; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setTextColor(textDim)
                maxLines = 1
            })
            setOnClickListener { onClick() }
        }
        val search = Runnable {
            val q = input.text.toString()
            results.removeAllViews()
            val found = try { StopIndex.search(this, q) } catch (e: Exception) { emptyList() }
            for (st in found) {
                val lines = st.platforms.map { it.line }.distinct().joinToString(", ")
                results.addView(row(st.label, lines) { showPlatformPicker(st, work) { onChange(); dialog?.dismiss() } })
            }
            // RBL-Nummer, die nicht in der Liste steht (z. B. neuer Haltepunkt): direkt übernehmen
            val num = q.trim().toIntOrNull()
            if (num != null && num > 0 && found.none { s -> s.platforms.any { it.rbl == num } }) {
                results.addView(row("RBL $num direkt hinzufügen", "alle Linien an diesem Haltepunkt") {
                    work[num] = emptySet(); onChange(); dialog?.dismiss()
                })
            }
            if (q.isNotBlank() && results.childCount == 0) {
                results.addView(TextView(this).apply { text = "Nichts gefunden."; setPadding(0, dp(8f), 0, 0) })
            }
            scroll.scrollTo(0, 0)
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                handler.removeCallbacks(search)
                handler.postDelayed(search, 200)
            }
        })

        // „Suchen“ auf der Tastatur: Tastatur schließen, damit die ganze Trefferliste sichtbar ist
        input.setOnEditorActionListener { v, _, _ ->
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
            true
        }

        // Kein Vollbild-Theme: bei Vollbild-Fenstern ignoriert Android adjustResize.
        dialog = Dialog(this, android.R.style.Theme_Material_NoActionBar)
        dialog.setContentView(box)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        )
        dialog.setOnDismissListener { handler.removeCallbacks(search); hideSystemUi() }
        dialog.show()
        input.requestFocus()
    }

    /** Linien und Richtungen einer Station zum Ankreuzen. */
    private fun showPlatformPicker(st: Station, work: LinkedHashMap<Int, Set<String>>, onDone: () -> Unit) {
        val plats = st.platforms
        val items = plats.map { "${it.line} → ${it.towards}   (RBL ${it.rbl})" }.toTypedArray()
        val checked = BooleanArray(plats.size) { i ->
            val lines = work[plats[i].rbl]
            lines != null && (lines.isEmpty() || plats[i].line.uppercase() in lines)
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(st.label)
            .setMultiChoiceItems(items, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Übernehmen") { _, _ ->
                for ((rbl, group) in plats.indices.groupBy { plats[it].rbl }) {
                    val chosen = group.filter { checked[it] }.map { plats[it].line.uppercase() }.toSet()
                    val before = work[rbl]
                    // Linien dieses Haltepunkts, die nicht zu dieser Station gehören, bleiben erhalten
                    val others = before.orEmpty() - group.map { plats[it].line.uppercase() }.toSet()
                    when {
                        chosen.isEmpty() && others.isEmpty() -> work.remove(rbl)
                        else -> work[rbl] = chosen + others
                    }
                }
                onDone()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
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
