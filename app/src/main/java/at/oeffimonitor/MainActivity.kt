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
import android.content.SharedPreferences
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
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
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val TAG = "OeffiMonitor"
        private const val UPDATE_INTERVAL_MS = 60 * 60_000L
        private const val UPDATE_FIRST_DELAY_MS = 2 * 60_000L
        private const val WEATHER_INTERVAL_MS = 15 * 60_000L
        private const val WEATHER_RETRY_MS = 5 * 60_000L
        private const val WEATHER_MAX_AGE_MS = 2 * 60 * 60_000L
        private const val PLAN_INTERVAL_MS = 10 * 60_000L
        private const val SAFE_MODE_RETRY_MS = 4 * 60_000L
        private const val LEAVE_FRONT_DELAY_MS = 500L
        private const val MAX_INTENT_RBLS = 20
        private const val MAX_INTENT_LINES = 20
        private const val MAX_RBL = 999_999
        private val LINE_NAME = Regex("[A-Z0-9]{1,8}")
        private const val BATTERY_HOT_C = 40.0
        private const val BATTERY_LOW_PCT = 20
        /** Ab diesem Alter gelten die Daten als veraltet und werden nicht mehr als Abfahrten gezeigt. */
        private const val STALE_MS = 3 * 60_000L
        /**
         * Abstürze in diesem Abstand gelten als Serie. Länger als der Takt des Wächters, der die App bei
         * pausiertem Kiosk neu startet. Eine Minute stabiler Betrieb setzt den Zähler zurück.
         */
        private const val CRASH_WINDOW_MS = 30 * 60_000L
        private var crashRecorderInstalled = false
        /** Start ohne Zutun (Neustart, Update): Bildschirm bleibt dunkel. */
        const val EXTRA_STANDBY = "standby"
        /** So kurz nach dem Hochfahren gilt der Start als Startbildschirm nicht als Tastendruck. */
        private const val BOOT_MS = 3 * 60_000L
        /** Geht das Display so kurz nach dem Wecken wieder aus, nicht erneut dagegenhalten. */
        private const val REWAKE_GUARD_MS = 1_500L
        /** Unabhängig von onResume, damit Pausen den Update-Takt nicht zurücksetzen. */
        private var nextUpdateCheck = android.os.SystemClock.elapsedRealtime() + UPDATE_FIRST_DELAY_MS
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val weatherExecutor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val planExecutor = Executors.newSingleThreadExecutor()
    private val stopExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var planLoading = false
    @Volatile private var planPending = false
    private var nextPlanAt = 0L
    @Volatile private var updating = false
    private lateinit var settings: Settings

    private lateinit var ui: MonitorUi
    private val openDialogs = mutableListOf<Dialog>()
    private var updaterPrefsRef: SharedPreferences? = null
    private var updaterStatusListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    @Volatile private var weather: WeatherNow? = null
    @Volatile private var weatherLoading = false
    @Volatile private var nextWeatherAt = 0L
    /** Nach Antippen im Nachtmodus bis zu diesem Zeitpunkt (elapsedRealtime) hell. */
    private var wakeUntil = 0L
    private var isDark = false
    /** Letzte Berührung (elapsedRealtime); danach zählt die Zeit bis „Bildschirm aus“. */
    private var lastTouch = android.os.SystemClock.elapsedRealtime()
    /** Bildschirm wegen fehlender Berührung aus (schwarz, Beleuchtung auf Minimum). */
    private var screenOff = false
    /** Dunkel, bis jemand weckt (Sperrtaste, Neustart), unabhängig von der Zeit ohne Berührung. */
    private var forcedOff = false
    /** Steht die App vorne? Bleibt true, wenn sie nur pausiert, weil das Display ausging. */
    private var inFront = false
    private var isResumed = false
    private val markLeftFront = Runnable {
        if (!isResumed && powerManager.isInteractive) inFront = false
    }
    private var lastScreenOn = -REWAKE_GUARD_MS
    private var fingerDown = false
    /** Nach einem Weck-Touch im Dunkelmodus restliche Events bis UP/CANCEL verwerfen. */
    private var swallowUntilUp = false
    private var installCheckPending = false

    private var reminder: Reminder? = null
    /** Fällige Erinnerung, solange sie angezeigt wird. */
    private var alert: Reminder? = null
    private var alertStale = false
    private val tone = ReminderTone()

    @Volatile private var result: MonitorResult? = null
    /** Bleibt erhalten, wenn [result] bei Haltestellenwechsel kurz null ist. */
    private var lastClockOffset = 0L
    @Volatile private var lastError: String? = null
    private val loading = AtomicBoolean(false)
    /** Wird bei jeder Änderung der Haltestellen erhöht; ältere Antworten werden verworfen. */
    @Volatile private var configGeneration = 0
    private var lastSignature = ""
    private var tick = 0

    // Fest auf Wien: nach einem Zurücksetzen steht die Tablet-Zeitzone oft auf UTC.
    // de-AT liefert österreichische Monatsnamen ("Jänner").
    private val vienna: TimeZone = TimeZone.getTimeZone("Europe/Vienna")
    private val localeAt = Locale.forLanguageTag("de-AT")
    private val timeFmt = SimpleDateFormat("HH:mm", localeAt).apply { timeZone = vienna }
    private val timeSecFmt = SimpleDateFormat("HH:mm:ss", localeAt).apply { timeZone = vienna }

    private val ticker = object : Runnable {
        override fun run() {
            onTick()
            handler.postDelayed(this, 1000)
        }
    }

    /** Nach wiederholten Abstürzen: nur Fehlermeldung zeigen und nach einem reparierten Update suchen. */
    private var safeMode = false
    private var safeModeLoop: Runnable? = null
    private var safeModeRecreate: Runnable? = null

    private fun installCrashRecorder() {
        val prefs = getSharedPreferences("crash", Context.MODE_PRIVATE)
        // Mehrfach kurz hintereinander abgestürzt: Absicherung, damit ein fehlerhaftes Update
        // das Tablet nicht dauerhaft lahmlegt. Das Selbst-Update läuft dann sofort und alle 4 Minuten.
        safeMode = prefs.getInt("count", 0) >= 2 &&
            System.currentTimeMillis() - prefs.getLong("at", 0L) < CRASH_WINDOW_MS
        // Nur einmal je Prozess, sonst zählt ein Absturz nach einem Neuaufbau der Anzeige doppelt
        if (crashRecorderInstalled) return
        crashRecorderInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val now = System.currentTimeMillis()
                val recent = now - prefs.getLong("at", 0L) < CRASH_WINDOW_MS
                prefs.edit()
                    .putLong("at", now)
                    .putInt("count", if (recent) prefs.getInt("count", 0) + 1 else 1)
                    .putString("msg", (e.javaClass.simpleName + ": " + (e.message ?: "")).take(200))
                    .commit()
            } catch (_: Throwable) {}
            previous?.uncaughtException(thread, e)
        }
    }

    private fun <T : Dialog> trackDialog(dialog: T, onDismiss: (() -> Unit)? = null): T {
        openDialogs.add(dialog)
        dialog.setOnDismissListener {
            openDialogs.remove(dialog)
            onDismiss?.invoke()
        }
        return dialog
    }

    private fun showDialog(builder: AlertDialog.Builder, onDismiss: (() -> Unit)? = null): AlertDialog {
        val d = builder.create()
        trackDialog(d, onDismiss)
        d.show()
        return d
    }

    private fun unregisterUpdaterListener() {
        val listener = updaterStatusListener ?: return
        updaterPrefsRef?.unregisterOnSharedPreferenceChangeListener(listener)
        updaterStatusListener = null
        updaterPrefsRef = null
    }

    private fun applySafeModeBrightness() {
        val hour = Calendar.getInstance(vienna).apply { timeInMillis = System.currentTimeMillis() }.get(Calendar.HOUR_OF_DAY)
        val night = settings.nightDim && settings.isNightHour(hour)
        val lp = window.attributes
        val target = if (night) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            window.attributes = lp
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startSafeMode() {
        val msg = getSharedPreferences("crash", Context.MODE_PRIVATE).getString("msg", "") ?: ""
        val view = TextView(this).apply {
            setBackgroundColor(Palette.torf)
            setTextColor(Palette.ocker)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            setPadding(dp(24f), dp(24f), dp(24f), dp(24f))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Palette.torf)
            isFillViewport = true
            addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
        val loop = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                applySafeModeBrightness()
                view.text = "Die Anzeige ist mehrfach abgestürzt.\nEs wird nach einer reparierten Version gesucht …\n\n" +
                    "Fehler: $msg\n\nUpdate: ${Updater.status(this@MainActivity)}"
                checkForUpdate(interactive = false)
                // Hier läuft kein Sekundentakt: Lebenszeichen und Zustand trotzdem melden
                Watchdog.tick()
                DelayLog.uploadIfDue(this@MainActivity, System.currentTimeMillis())
                handler.postDelayed(this, SAFE_MODE_RETRY_MS)
            }
        }
        val recreate = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            getSharedPreferences("crash", Context.MODE_PRIVATE).edit().putInt("count", 0).apply()
            recreate()
        }
        safeModeLoop = loop
        safeModeRecreate = recreate
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashRecorder()
        Watchdog.schedule(this)
        settings = Settings(this)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        if (safeMode) {
            startSafeMode()
            return
        }
        ui = MonitorUi(this, Fonts.load(assets))
        setContentView(ui.build(
            onLongPressHeader = { showSettings() },
            onTripTap = { b, d -> toggleReminder(b, d) },
            onAlertTap = { dismissAlert() },
        ))
        // Lautstärketasten stellen die Lautstärke der Erinnerung
        volumeControlStream = android.media.AudioManager.STREAM_ALARM
        reminder = settings.reminder
        if (savedInstanceState == null && startsUnattended(intent)) forcedOff = true
        registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) })
        // Nur beim echten Start: Baut Android die Activity neu auf (z. B. Schriftgröße/Sprache
        // geändert), käme sonst das ursprüngliche Start-Intent von install.bat erneut und würde
        // die inzwischen am Tablet geänderten Haltestellen überschreiben.
        if (savedInstanceState == null) applyIntentConfig(intent)
        // Haltestellenliste vorab laden, damit die Suche später sofort reagiert
        val appCtx = applicationContext
        try {
            stopExecutor.execute {
                try {
                    StopIndex.load(appCtx)
                } catch (e: Exception) {
                    Log.w(TAG, "Haltestellenliste konnte nicht geladen werden: ${e.javaClass.simpleName}")
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "Vorladen der Haltestellenliste verworfen: ${e.javaClass.simpleName}")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (safeMode) return
        applyIntentConfig(intent)
        when {
            // Fällige Erinnerung: weckt über checkReminder() selbst
            intent.getBooleanExtra(ReminderAlarm.EXTRA, false) -> Unit
            // Nach dem Hochfahren startet Android die App zweimal (Startbildschirm, dann BootReceiver)
            intent.getBooleanExtra(EXTRA_STANDBY, false) -> Unit
            // Home-Taste oder App-Symbol
            else -> wakeUp()
        }
    }

    /** Hat Android die App von selbst gestartet? Dann bleibt der Bildschirm dunkel. */
    private fun startsUnattended(intent: Intent?): Boolean {
        if (settings.rbls.isEmpty() || settings.screenOffMinutes <= 0) return false
        if (intent?.getBooleanExtra(EXTRA_STANDBY, false) == true) return true
        return intent?.hasCategory(Intent.CATEGORY_HOME) == true &&
            android.os.SystemClock.elapsedRealtime() < BOOT_MS
    }

    /**
     * Einrichtung per ADB, damit man am Tablet nichts tippen muss:
     * adb shell am start -n at.oeffimonitor/.MainActivity --es rbls "1234,5678" --es lines "13A"
     */
    private fun applyIntentConfig(intent: Intent?) {
        val rbls = intent?.getStringExtra("rbls") ?: return
        val caller = callingPackage
        if (caller != null && caller != packageName) {
            Log.w(TAG, "Ignoriere Intent-Konfiguration von fremder App: $caller")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val launcher = launchedFromPackage
            if (launcher != null && launcher != packageName && launcher != "com.android.shell") {
                Log.w(TAG, "Ignoriere Intent-Konfiguration gestartet von fremder App: $launcher")
                return
            }
        } else if (caller != packageName && settings.rbls.isNotEmpty()) {
            Log.w(TAG, "Ignoriere Intent-Konfiguration auf API ${Build.VERSION.SDK_INT} bei bestehender Einrichtung")
            if (settings.parseInts(rbls) != settings.rbls) {
                toast("Haltestellen sind schon eingestellt. Zum Ändern lange auf die Uhr drücken.")
            }
            return
        }
        val parsed = settings.parseInts(rbls).filter { it in 1..MAX_RBL }.take(MAX_INTENT_RBLS)
        if (parsed.isEmpty()) return
        val rawLines = settings.parseLines(intent.getStringExtra("lines"))
        val lines = rawLines
            .filter { LINE_NAME.matches(it) }
            .take(MAX_INTENT_LINES)
            .toSet()
        if (rawLines.isNotEmpty() && lines.isEmpty()) {
            Log.w(TAG, "Ignoriere Intent-Konfiguration mit ungültigem Linienfilter")
            return
        }
        val newSelection = LinkedHashMap(parsed.associateWith { lines })
        settings.selection = newSelection
        Log.i(TAG, "Intent-Konfiguration übernommen: ${parsed.size} Haltestelle(n)")
        reminder?.takeIf { !isReminderValid(it, newSelection) }?.let { setReminder(null) }
        alert?.takeIf { !isReminderValid(it, newSelection) }?.let { dismissAlert() }
        configGeneration++
        result = null
        lastError = null
        lastSignature = ""
        nextPlanAt = 0L
    }

    /** Nach dem Android-Installationsdialog prüfen, ob die Installation still abgebrochen wurde. */
    private val installCheck = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        // Der Hinweis würde den dunklen Bildschirm einschalten: erst zeigen, wenn jemand weckt
        if (isDark) { installCheckPending = true; return@Runnable }
        val msg = Updater.checkInstallOutcome(this) ?: return@Runnable
        showDialog(
            AlertDialog.Builder(this, R.style.MonitorDialog)
                .setTitle("Update nicht installiert")
                .setMessage(msg)
                .setPositiveButton("OK", null)
        )
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        handler.removeCallbacks(markLeftFront)
        inFront = true
        hideSystemUi()
        applyKiosk()
        // Kurz warten: Android braucht nach „INSTALLIEREN“ ein paar Sekunden, bevor das Ergebnis feststeht
        handler.removeCallbacks(installCheck)
        handler.postDelayed(installCheck, 15_000L)
        handler.postDelayed(installCheck, 4 * 60_000L)
        if (safeMode) {
            applySafeModeBrightness()
            safeModeLoop?.let {
                handler.removeCallbacks(it)
                handler.post(it)
            }
            safeModeRecreate?.let {
                handler.removeCallbacks(it)
                handler.postDelayed(it, CRASH_WINDOW_MS)
            }
            return
        }
        lastSignature = ""
        lastTouch = android.os.SystemClock.elapsedRealtime()
        handler.removeCallbacks(ticker)
        tick = 0
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        isResumed = false
        fingerDown = false
        swallowUntilUp = false
        // Erst kurz warten: Beim Druck auf die Sperrtaste kommt ACTION_SCREEN_OFF oft erst nach
        // onPause(), solange isInteractive noch true ist. Beim echten Verlassen (Home) wird inFront
        // nach LEAVE_FRONT_DELAY_MS auf false gesetzt.
        handler.removeCallbacks(markLeftFront)
        if (powerManager.isInteractive) {
            handler.postDelayed(markLeftFront, LEAVE_FRONT_DELAY_MS)
        }
        tone.stop()
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(installCheck)
        if (safeMode) {
            safeModeLoop?.let { handler.removeCallbacks(it) }
            safeModeRecreate?.let { handler.removeCallbacks(it) }
        }
    }

    override fun onDestroy() {
        isResumed = false
        inFront = false
        // Ausstehende Posts (z. B. refresh() nach einer laufenden Abfrage) verwerfen,
        // sonst landen sie bei bereits gestoppten Executors.
        handler.removeCallbacksAndMessages(null)
        unregisterUpdaterListener()
        openDialogs.toList().forEach { try { if (it.isShowing) it.dismiss() } catch (_: Exception) {} }
        openDialogs.clear()
        tone.stop()
        try { unregisterReceiver(screenReceiver) } catch (_: IllegalArgumentException) {}
        executor.shutdownNow()
        weatherExecutor.shutdownNow()
        updateExecutor.shutdownNow()
        planExecutor.shutdownNow()
        stopExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUi()
        } else {
            fingerDown = false
            swallowUntilUp = false
        }
    }

    /**
     * Jede Berührung startet die Zeit bis „Bildschirm aus“ neu. Ist die Anzeige dunkel (Nachtmodus
     * oder Bildschirm aus), weckt die erste Berührung sie nur und löst sonst nichts aus.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        lastTouch = android.os.SystemClock.elapsedRealtime()
        val action = ev.actionMasked
        fingerDown = action != android.view.MotionEvent.ACTION_UP &&
            action != android.view.MotionEvent.ACTION_CANCEL
        tone.stop()
        if (swallowUntilUp) {
            if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                swallowUntilUp = false
            }
            return true
        }
        if (isDark && action == android.view.MotionEvent.ACTION_DOWN) {
            swallowUntilUp = true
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
        val now = correctedNow()
        Watchdog.tick()
        DelayLog.uploadIfDue(this, now)
        ui.showClock(now)

        checkReminder(now)

        // Auch nachts und bei dunklem Bildschirm abfragen: Das Verspätungsprotokoll soll keine
        // Lücken haben, und eine Erinnerung muss Verspätungen mitbekommen.
        if (tick % Settings.REFRESH_SECONDS == 0) refresh()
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
        } else if (screenOffDue() != screenOff) {
            // Bildschirm sekundengenau aus- bzw. einschalten, nicht erst beim nächsten 5-s-Takt
            applyNightMode()
        }
        tick++
    }

    private fun refresh() {
        if (settings.rbls.isEmpty() || executor.isShutdown) return
        if (!loading.compareAndSet(false, true)) return
        val selection = settings.selection
        val generation = configGeneration
        try {
            executor.execute { fetchInBackground(selection, generation) }
        } catch (e: RejectedExecutionException) {
            loading.set(false)
            Log.w(TAG, "Live-Abfrage verworfen: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Wetter alle 15 Minuten. Standort = Mittelpunkt der gewählten Haltestellen (aus der
     * Haltestellenliste), gerundet auf etwa 1 km. Kein Standort, kein Wetter.
     */
    private fun refreshWeather() {
        nextWeatherAt = android.os.SystemClock.elapsedRealtime() + WEATHER_INTERVAL_MS
        if (!settings.weatherEnabled) { weather = null; renderWeather(); return }
        if (weatherLoading || weatherExecutor.isShutdown) return
        val rbls = settings.rbls
        val appCtx = applicationContext
        weatherLoading = true
        try {
            weatherExecutor.execute {
                var failed = false
                try {
                    val coords = rbls.mapNotNull { StopIndex.lookup(appCtx, it)?.first }
                        .mapNotNull { st -> if (st.lat != null && st.lon != null) st.lat to st.lon else null }
                    if (coords.isEmpty()) return@execute
                    val avgLat = coords.map { it.first }.average()
                    val avgLon = coords.map { it.second }.average()
                    if (!avgLat.isFinite() || !avgLon.isFinite()) return@execute
                    weather = WeatherApi.fetch(avgLat, avgLon)
                } catch (e: Exception) {
                    failed = true
                    Log.w(TAG, "Wetterabfrage fehlgeschlagen: ${e.javaClass.simpleName}")
                } finally {
                    weatherLoading = false
                    // Wetter ist Beiwerk: bei Fehlern in 5 Minuten erneut, ältere Daten bleiben bis 2 h stehen
                    handler.post {
                        if (isFinishing || isDestroyed) return@post
                        if (failed) nextWeatherAt = android.os.SystemClock.elapsedRealtime() + WEATHER_RETRY_MS
                        renderWeather()
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            weatherLoading = false
            Log.w(TAG, "Wetterabfrage verworfen: ${e.javaClass.simpleName}")
        }
    }

    /** Fahrplan alle 10 Minuten prüfen (lädt höchstens täglich neu) und bei geänderter Auswahl neu lesen. */
    private fun refreshPlan() {
        if (planExecutor.isShutdown) return
        if (planLoading) {
            planPending = true
            return
        }
        nextPlanAt = android.os.SystemClock.elapsedRealtime() + PLAN_INTERVAL_MS
        val rbls = settings.rbls.toSet()
        if (rbls.isEmpty()) return
        val now = correctedNow()
        val appCtx = applicationContext
        planPending = false
        planLoading = true
        try {
            planExecutor.execute {
                try {
                    Timetable.refresh(appCtx, rbls, now)
                } catch (e: Exception) {
                    Log.w(TAG, "Fahrplanaktualisierung fehlgeschlagen: ${e.javaClass.simpleName}")
                } finally {
                    planLoading = false
                    handler.post {
                        if (isFinishing || isDestroyed) return@post
                        lastSignature = ""
                        render()
                        if (planPending) {
                            planPending = false
                            refreshPlan()
                        }
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            planLoading = false
            planPending = false
            Log.w(TAG, "Fahrplanaktualisierung verworfen: ${e.javaClass.simpleName}")
        }
    }

    private fun renderWeather() {
        val w = weather?.takeIf { settings.weatherEnabled && System.currentTimeMillis() - it.fetchedAt < WEATHER_MAX_AGE_MS }
        ui.showWeather(w)
    }

    /** Nur im Abfrage-Thread benutzt. Das Protokoll bekommt die ungefilterten Daten. */
    private val earlyDepartures = EarlyDepartures()
    private val frozenForecasts = FrozenForecasts()

    /** Störungsmeldungen mit Zeiten, nur im Abfrage-Thread benutzt. */
    private var infoLines: Set<String> = emptySet()
    private var infoGeneration = -1
    private var infoList: List<TrafficInfo>? = null
    private var infoAt = 0L

    /**
     * Ergänzt die Störungsmeldungen samt Veröffentlichungszeit, höchstens einmal pro Minute abgefragt.
     * Klappt das nicht, bleiben die Meldungen aus der Abfahrtsabfrage (ohne Zeiten).
     */
    private fun withTrafficInfos(r: MonitorResult, selection: Map<Int, Set<String>>, generation: Int): MonitorResult {
        // Einmal gesehene Linien behalten: Gerade bei einer Störung kann eine Linie ohne Abfahrten sein
        val known = if (generation == infoGeneration) infoLines else selection.values.flatten().toSet()
        val lines = (known + r.boards.map { it.line }).distinctBy { it.uppercase(Locale.GERMAN) }.toSet()
        val now = android.os.SystemClock.elapsedRealtime()
        if (generation != infoGeneration || lines != infoLines || now - infoAt >= 60_000L) {
            infoGeneration = generation
            infoLines = lines
            // Auch nach einem Fehler erst in einer Minute wieder, damit die Abfahrten nicht darauf warten
            infoAt = now
            infoList = try {
                WlApi.fetchTrafficInfos(lines, selection.keys.toList())
            } catch (e: Exception) {
                Log.w(TAG, "Störungsmeldungen konnten nicht geladen werden: ${e.javaClass.simpleName}")
                null
            }
        }
        return infoList?.let { r.copy(trafficInfos = it) } ?: r
    }

    /** Läuft im Hintergrund-Thread. Zustand (result, lastError, TabletStatus) wird erst auf dem Main Thread gesetzt. */
    private fun fetchInBackground(selection: Map<Int, Set<String>>, generation: Int) {
        val appCtx = applicationContext
        var fetchedResult: MonitorResult? = null
        var frozenBoards: List<LineBoard>? = null
        var errorText: String? = null
        try {
            val monitor = WlApi.fetch(selection.keys.toList()) { rbl, line -> settings.shows(selection, rbl, line) }
            val r = withTrafficInfos(monitor, selection, generation)
            fetchedResult = r
            if (generation == configGeneration) {
                val at = r.fetchedAt + r.clockOffset
                frozenBoards = frozenForecasts.apply(earlyDepartures.apply(r.boards, at), at)
                DelayLog.record(appCtx, r, selection, infoLines)
            }
        } catch (e: Exception) {
            errorText = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(140)
            Log.w(TAG, "Live-Abfrage fehlgeschlagen: ${e.javaClass.simpleName}")
        } finally {
            val finalResult = fetchedResult
            val finalBoards = frozenBoards
            val finalError = errorText
            handler.post {
                loading.set(false)
                if (isFinishing || isDestroyed) return@post
                val outdated = generation != configGeneration
                if (!outdated) {
                    if (finalResult != null && finalBoards != null) {
                        val offsetChanged = kotlin.math.abs(lastClockOffset - finalResult.clockOffset) > 5_000L
                        result = finalResult.copy(boards = finalBoards)
                        lastClockOffset = finalResult.clockOffset
                        lastError = null
                        TabletStatus.recordLive(finalResult.fetchedAt + finalResult.clockOffset, finalResult.clockOffset)
                        if (offsetChanged) {
                            reminder?.let { ReminderAlarm.set(this, it.dueAt - lastClockOffset + 2_000L) }
                        }
                    } else if (finalError != null) {
                        lastError = finalError
                        TabletStatus.recordLiveError(finalError)
                    }
                }
                lastSignature = ""
                updateReminder()
                render()
                // Einstellungen wurden während der Abfrage geändert: gleich neu laden
                if (outdated) refresh()
            }
        }
    }

    /**
     * @param onDone läuft nach der Prüfung im UI-Thread (nur wenn die Prüfung tatsächlich gestartet wurde)
     * @return false, wenn schon eine Prüfung läuft und keine neue gestartet wurde
     */
    private fun checkForUpdate(interactive: Boolean, onDone: (() -> Unit)? = null): Boolean {
        if (updating || updateExecutor.isShutdown) return false
        if (interactive) Updater.markRequested(this)
        // Ohne Device Owner braucht das Update eine Bestätigung am Tablet. Ist der Bildschirm
        // angeheftet, kann Android den Dialog nicht zeigen: bei manueller Suche Anheften lösen.
        if (interactive && !isDeviceOwner && inLockTask()) try {
            stopLockTask()
        } catch (e: Exception) {
            Log.w(TAG, "stopLockTask vor Update fehlgeschlagen: ${e.javaClass.simpleName}")
        }
        // Ohne Device Owner nur nachfragen, wenn jemand davorsteht (manuell) oder die App kaputt ist
        val allowPrompt = isDeviceOwner || ((interactive || safeMode) && !inLockTask())
        val appCtx = applicationContext
        updating = true
        try {
            updateExecutor.execute {
                try {
                    Updater.checkAndInstall(appCtx, interactive, allowPrompt)
                } finally {
                    updating = false
                    if (onDone != null) handler.post { if (!isFinishing && !isDestroyed) onDone() }
                }
            }
        } catch (e: RejectedExecutionException) {
            updating = false
            Log.w(TAG, "Update-Prüfung verworfen: ${e.javaClass.simpleName}")
            return false
        }
        return true
    }

    // ---------------------------------------------------------------- Anzeige (Aussehen in MonitorUi)

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun minutesUntil(dep: Departure, now: Long) = MonitorUi.minutesUntil(dep, now)
    private fun delayMinutes(d: Departure) = MonitorUi.delayMinutes(d)

    private fun render() {
        val fresh = result
        val now = correctedNow()
        // Zu alte Daten nicht mehr als Abfahrten zeigen (sonst stünde bei Netzausfall „keine Abfahrten“)
        val stale = fresh != null && System.currentTimeMillis() - fresh.fetchedAt > STALE_MS
        val r = if (stale) null else fresh

        // Fußzeile: Quelle (CC BY verlangt Namensnennung) + Stand / Fehler
        val stand = fresh?.let { "Stand " + timeSecFmt.format(Date(it.fetchedAt + it.clockOffset)) } ?: "lade …"
        val err = lastError?.let { "      Verbindung gestört: $it" } ?: ""
        val weatherCredit = if (settings.weatherEnabled && weather != null) ", Wetter: Open-Meteo.com" else ""
        val pending = Updater.pendingTag(this)?.let { "      Update $it bereit (Einstellungen)" } ?: ""
        val planProblem = Timetable.problem(now)
        val plan = planProblem?.let { "      $it" } ?: ""
        val logProblem = DelayLog.problem(this)
        val expiry = DelayLog.expiryWarning(this, now)
        val log = when {
            logProblem != null -> "      Protokoll nicht übertragen (Einstellungen)"
            expiry != null -> "      $expiry (Einstellungen)"
            else -> ""
        }
        ui.showFooter("Daten: Wiener Linien$weatherCredit (CC BY 4.0), $stand$err$plan$log$pending",
            warn = lastError != null || planProblem != null || logProblem != null || expiry != null)

        // Störungsmeldungen
        ui.showInfos(r?.trafficInfos.orEmpty(), now)

        // Tafeln nur neu aufbauen, wenn sich etwas geändert hat
        val boards = r?.boards.orEmpty()
        val walk = settings.walkMinutes
        val armed = reminder
        val reasons = boards.map { it.line }.distinct()
            .associateWith { TrafficInfo.active(r?.trafficInfos.orEmpty(), it, now) }
        val sig = listOf(
            reasons.toString(),
            walk.toString(),
            armed?.planned?.toString().orEmpty(),
            armed?.rbl?.toString().orEmpty(),
            armed?.line.orEmpty(),
            Timetable.version().toString(),
            Timetable.minuteOfDay(now).toString(),
            (r == null).toString(),
            stale.toString(),
            (lastError != null).toString(),
            boards.joinToString("||") { b ->
                val w = maxOf(0, walk[b.rbl] ?: 0)
                val deps = b.departures.filter { minutesUntil(it, now) >= w }
                    .take(3)
                    .joinToString(";") { "${minutesUntil(it, now)}:${it.realtime}:${it.towards}:${delayMinutes(it)}" }
                listOf(b.rbl.toString(), b.line, b.stopTitle, b.towards, b.trafficJam.toString(), deps).joinToString("|")
            },
        ).joinToString("|")
        // Nicht unter dem Finger neu aufbauen, sonst geht das Antippen einer Fahrt verloren
        if (sig == lastSignature || fingerDown) return
        lastSignature = sig

        if (boards.isEmpty()) {
            ui.showMessage(when {
                settings.rbls.isEmpty() -> "Noch keine Haltestellen ausgewählt.\nLange auf die Uhr drücken, um Haltestellen zu suchen."
                stale -> "Keine aktuellen Daten seit " + timeFmt.format(Date(fresh!!.fetchedAt + fresh.clockOffset)) +
                    ".\nNeuer Versuch läuft automatisch."
                r == null && lastError != null -> "Keine Verbindung zu den Wiener Linien.\nNeuer Versuch läuft automatisch."
                r == null -> "Lade Abfahrten …"
                else -> "Derzeit keine Abfahrten."
            })
            return
        }
        ui.showBoards(boards, now, walk, { b, d -> armed?.matches(b, d) == true }, { reasons[it].orEmpty() }) { rbl, line ->
            Timetable.minutesAround(rbl, line, now)
        }
    }

    // ---------------------------------------------------------------- Erinnerung zum Losgehen

    private fun correctedNow() = System.currentTimeMillis() + lastClockOffset

    private fun isReminderValid(r: Reminder, selection: Map<Int, Set<String>>): Boolean {
        val lines = selection[r.rbl] ?: return false
        return lines.isEmpty() || r.line.uppercase(Locale.GERMAN) in lines
    }

    /** Erinnerung speichern (null = löschen) und den Android-Wecker nachstellen. */
    private fun setReminder(r: Reminder?, warnIfInexact: Boolean = false) {
        if (r == reminder) return
        val alarmChanged = r?.dueAt != reminder?.dueAt
        reminder = r
        settings.reminder = r
        // 2 Sekunden Vorsprung für den Sekundentakt: Läuft die Anzeige, meldet sie sich selbst
        if (alarmChanged) {
            val ok = ReminderAlarm.set(this, r?.let { it.dueAt - lastClockOffset + 2_000L })
            if (warnIfInexact && r != null && !ok) {
                toast("Erinnerung aktiv, aber exakter Wecker ist in Android nicht erlaubt.")
            }
        }
    }

    /** Fahrt angetippt: Erinnerung stellen oder wieder ausschalten. Es gibt immer nur eine. */
    private fun toggleReminder(b: LineBoard, d: Departure) {
        val walk = settings.walkMinutes[b.rbl] ?: 0
        val r = result ?: return
        val new = Reminder.of(b, d, walk, r.fetchedAt + r.clockOffset)
        when {
            reminder?.matches(b, d) == true -> setReminder(null)
            walk <= 0 -> toast("Für die Erinnerung zuerst den Weg eintragen: lange auf die Uhr drücken, dann „Weg“.")
            correctedNow() >= new.dueAt -> toast("Für diese Fahrt musst du schon jetzt losgehen.")
            else -> setReminder(new, warnIfInexact = true)
        }
        lastSignature = ""
        render()
    }

    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show()

    /** Verspätung der gemerkten und der gerade angezeigten Erinnerung übernehmen. */
    private fun updateReminder() {
        val r = result ?: return
        reminder?.let { setReminder(it.updatedFrom(r)) }
        alert?.let { current ->
            val updated = current.updatedFrom(r)
            val now = correctedNow()
            val stale = now - updated.seenAt > STALE_MS
            if (updated != current || stale != alertStale) {
                alert = updated
                alertStale = stale
                ui.showAlert(updated, now, stale = stale)
            }
        }
    }

    private fun checkReminder(now: Long) {
        // Ist der Bus weg, hat der Hinweis keinen Zweck mehr
        alert?.let { current ->
            if (now > current.time) {
                dismissAlert()
            } else {
                val stale = now - current.seenAt > STALE_MS
                if (stale != alertStale) {
                    alertStale = stale
                    ui.showAlert(current, now, stale = stale)
                }
            }
        }
        val r = reminder ?: return
        if (now < r.dueAt) return
        setReminder(null)
        // Tablet war zur Losgehzeit aus und der Bus ist schon weg: nicht nachträglich läuten
        if (now > r.time) return
        alert = r
        val stale = now - r.seenAt > STALE_MS
        alertStale = stale
        if (!powerManager.isInteractive) turnDisplayOn()
        wakeUp()
        ui.showAlert(r, now, stale = stale)
        tone.start()
    }

    private fun dismissAlert() {
        alert = null
        alertStale = false
        tone.stop()
        ui.hideAlert()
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
        val now = correctedNow()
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

    /**
     * Ist es Zeit, den Bildschirm auszuschalten (eingestellte Minuten ohne Berührung)?
     * Nicht, solange eine Erinnerung oder ein Fenster wie die Einstellungen offen ist.
     */
    private fun screenOffDue(): Boolean {
        if (forcedOff) return true
        // Eine fällige Erinnerung darf tagsüber nicht durch screenOffMinutes ausgeblendet werden
        if (alert != null) return false
        // Im Nachtmodus gelten nach dem Antippen die zugesagten 2 Minuten
        if (nightNow() && android.os.SystemClock.elapsedRealtime() < wakeUntil) return false
        val minutes = settings.screenOffMinutes
        if (minutes <= 0) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (!hasWindowFocus()) { lastTouch = now; return false }
        return now - lastTouch >= minutes * 60_000L
    }

    private fun nightNow() = nightWindowNow() ||
        (settings.nightDim && settings.darkWhenNoDepartures && nothingWithinHour())

    private fun applyNightMode() {
        val awake = android.os.SystemClock.elapsedRealtime() < wakeUntil || alert != null
        val night = nightNow()
        val off = screenOffDue()
        screenOff = off
        val dark = (night && !awake) || off
        val wasDark = isDark
        isDark = dark
        // Bildschirm aus: ganz schwarz ohne Text; Nachtmodus wie eingestellt
        if (dark && !wasDark) {
            ui.hideInfoDetail()
            dismissAlert()
        }
        if (off) ui.showNightOverlay(true, hint = "") else ui.showNightOverlay(dark && settings.nightBlack)
        val lp = window.attributes
        // Ganz ausschalten geht nicht: Dann reagiert der Bildschirm nicht mehr auf Antippen,
        // nur noch auf die Ein-Taste. Daher schwarz und Beleuchtung so weit herunter wie möglich.
        val target = when {
            off -> 0f
            dark -> 0.02f
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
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
        } catch (e: Exception) {
            Log.w(TAG, "Akkustand konnte nicht gelesen werden: ${e.javaClass.simpleName}")
            null
        } ?: return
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
        val now = correctedNow()
        if (!prefs.contains("plugged") || prefs.getBoolean("plugged", false) != plugged) {
            prefs.edit().putBoolean("plugged", plugged).putLong("since", now).apply()
        }
        val since = prefs.getLong("since", now)
        val sinceText = if (now - since > 60_000L) " seit " + TripTracker.clock(since, now) else ""

        val state = when {
            plugged && full -> "voll, Strom$sinceText"
            plugged -> "lädt$sinceText"
            else -> "ohne Strom$sinceText"
        }
        val hot = tempC != null && tempC >= BATTERY_HOT_C
        val warn = when {
            hot -> String.format(Locale.GERMAN, ", Akku heiß: %.0f °C", tempC)
            else -> ""
        }
        ui.showBattery("Akku $pct %, $state$warn", warn = hot || (!plugged && pct <= BATTERY_LOW_PCT))
    }

    /** Bildschirm an: Berührung, Home-, Sperrtaste oder fällige Erinnerung. Nachts für 2 Minuten. */
    private fun wakeUp() {
        forcedOff = false
        lastTouch = android.os.SystemClock.elapsedRealtime()
        wakeUntil = lastTouch + 2 * 60_000L
        applyNightMode()
        render()
        if (installCheckPending) {
            installCheckPending = false
            handler.post(installCheck)
        }
    }

    private val powerManager get() = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager

    /**
     * Sperrtaste. Android schaltet das Display damit ganz aus, und dann reagiert es nicht mehr auf
     * Berührung. Deshalb geht es gleich wieder an: war die Anzeige dunkel, wird sie hell, war sie
     * hell, wird sie dunkel (schwarzer Bildschirm der App, der auf Berührung reagiert).
     */
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                handler.removeCallbacks(markLeftFront)
            }
            if (!inFront) return
            val now = android.os.SystemClock.elapsedRealtime()
            val justNow = now - lastScreenOn < REWAKE_GUARD_MS
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                // Display war wirklich aus und jemand hat es eingeschaltet
                if (!justNow) wakeUp()
                lastScreenOn = now
                return
            }
            // Gleich nach dem Einschalten wieder aus (z. B. Hülle zu): nicht dagegenhalten
            if (justNow) return
            lastScreenOn = now
            if (isDark) wakeUp() else { forcedOff = true; applyNightMode() }
            turnDisplayOn()
        }
    }

    @Suppress("DEPRECATION")
    private fun turnDisplayOn() {
        try {
            powerManager.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "oeffimonitor:display",
            ).acquire(3_000L)
        } catch (e: Exception) {
            Log.w(TAG, "Display konnte nicht geweckt werden: ${e.javaClass.simpleName}")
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
                // WLAN auch bei ausgeschaltetem Display halten, Uhr aus dem Netz stellen
                dpm.setGlobalSetting(admin, android.provider.Settings.Global.WIFI_SLEEP_POLICY, "2")
                dpm.setGlobalSetting(admin, android.provider.Settings.Global.AUTO_TIME, "1")
            } catch (e: Exception) {
                Log.w(TAG, "Globale Geräteeinstellungen fehlgeschlagen: ${e.javaClass.simpleName}")
            }
            if (settings.kioskPaused) {
                // Pausiert: nicht auf der Lock-Task-Liste, sonst startet Android die App nach
                // Neustart/Update wegen lockTaskMode="if_whitelisted" wieder gesperrt.
                try { if (inLockTask()) stopLockTask() } catch (e: Exception) { Log.w(TAG, "stopLockTask fehlgeschlagen: ${e.javaClass.simpleName}") }
                try { dpm.setLockTaskPackages(admin, arrayOf()) } catch (e: Exception) { Log.w(TAG, "setLockTaskPackages([]) fehlgeschlagen: ${e.javaClass.simpleName}") }
                try { dpm.clearPackagePersistentPreferredActivities(admin, packageName) } catch (e: Exception) { Log.w(TAG, "clearPackagePersistentPreferredActivities fehlgeschlagen: ${e.javaClass.simpleName}") }
                return
            }
            try { dpm.setLockTaskPackages(admin, arrayOf(packageName)) } catch (e: Exception) { Log.w(TAG, "setLockTaskPackages fehlgeschlagen: ${e.javaClass.simpleName}") }
            try {
                val home = IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                }
                dpm.addPersistentPreferredActivity(admin, home, ComponentName(this, MainActivity::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "addPersistentPreferredActivity fehlgeschlagen: ${e.javaClass.simpleName}")
            }
            try { dpm.setKeyguardDisabled(admin, true) } catch (e: Exception) { Log.w(TAG, "setKeyguardDisabled fehlgeschlagen: ${e.javaClass.simpleName}") }
            if (!inLockTask()) try { startLockTask() } catch (e: Exception) { Log.w(TAG, "startLockTask fehlgeschlagen: ${e.javaClass.simpleName}") }
        } else if (settings.pinScreen && !inLockTask()) {
            try { startLockTask() } catch (e: Exception) { Log.w(TAG, "startLockTask (pinScreen) fehlgeschlagen: ${e.javaClass.simpleName}") }
        }
    }

    private fun showSettings() {
        var dialog: AlertDialog? = null
        var settingsOpen = true
        var selRenderGeneration = 0

        val pad = dp(18f)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        fun label(s: String) = TextView(this).apply { text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setPadding(0, dp(12f), 0, dp(4f)) }

        // Version und Update-Suche ganz oben, damit man sie ohne Scrollen findet
        val updateBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(updateBox)
        updateBox.addView(label("Version & Updates"))

        // Arbeitskopie der Auswahl; gespeichert wird erst mit „Speichern“
        val work = LinkedHashMap<Int, Set<String>>(settings.selection)
        box.addView(label("Haltestellen (Reihenfolge = Reihenfolge der Tafeln)"))
        val selBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(selBox)
        lateinit var renderSel: () -> Unit
        val walkWork = HashMap(settings.walkMinutes)
        renderSel = {
            val gen = ++selRenderGeneration
            selBox.removeAllViews()
            if (work.isEmpty()) {
                selBox.addView(TextView(this).apply { text = "Noch keine Haltestelle ausgewählt."; setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f) })
            }
            val keys = work.keys.toList()
            val appCtx = applicationContext
            keys.forEachIndexed { index, rbl ->
                val linesCopy = work[rbl].orEmpty().toSet()
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val labelView = TextView(this).apply {
                    text = formatSelectionLabel(rbl, linesCopy, null)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setPadding(0, dp(4f), dp(8f), dp(4f))
                }
                row.addView(labelView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (!stopExecutor.isShutdown) {
                    try {
                        stopExecutor.execute {
                            val info = try {
                                StopIndex.lookup(appCtx, rbl)
                            } catch (e: Exception) {
                                Log.w(TAG, "StopIndex.lookup fehlgeschlagen (RBL $rbl): ${e.javaClass.simpleName}")
                                null
                            }
                            val labelText = formatSelectionLabel(rbl, linesCopy, info)
                            handler.post {
                                if (isFinishing || isDestroyed || !settingsOpen || gen != selRenderGeneration) return@post
                                labelView.text = labelText
                            }
                        }
                    } catch (e: RejectedExecutionException) {
                        Log.w(TAG, "StopIndex.lookup verworfen: ${e.javaClass.simpleName}")
                    }
                }
                // Gehzeit zur Haltestelle für „Jetzt losgehen“
                row.addView(Button(this).apply {
                    val w = walkWork[rbl] ?: 0
                    text = if (w > 0) "Weg $w min" else "Weg –"
                    setOnClickListener {
                        val picker = NumberPicker(this@MainActivity).apply {
                            minValue = 0; maxValue = 30; value = walkWork[rbl] ?: 0
                            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
                        }
                        showDialog(
                            AlertDialog.Builder(this@MainActivity, R.style.MonitorDialog)
                                .setTitle("Gehzeit zur Haltestelle (Minuten)")
                                .setMessage("0 = aus. Mit Gehzeit zeigt die Tafel, wann du losgehen musst, und blendet Abfahrten aus, die du nicht mehr erreichst.")
                                .setView(picker)
                                .setPositiveButton("OK") { _, _ -> walkWork[rbl] = picker.value; renderSel() }
                                .setNegativeButton("Abbrechen", null)
                        )
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                if (index > 0) row.addView(Button(this).apply {
                    text = "↑"
                    contentDescription = "Nach oben verschieben"
                    setOnClickListener {
                        val order = work.keys.toMutableList()
                        order.removeAt(index); order.add(index - 1, rbl)
                        val copy = LinkedHashMap(work); work.clear(); order.forEach { work[it] = copy[it].orEmpty() }
                        renderSel()
                    }
                }, LinearLayout.LayoutParams(dp(52f), ViewGroup.LayoutParams.WRAP_CONTENT))
                row.addView(Button(this).apply {
                    text = "×"
                    contentDescription = "Haltestelle entfernen"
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

        box.addView(label("Bildschirm aus nach … ohne Berührung"))
        val offChoices = intArrayOf(0, 1, 2, 3, 5, 10, 15, 30)
        val offPicker = NumberPicker(this).apply {
            minValue = 0; maxValue = offChoices.size - 1
            displayedValues = offChoices.map { if (it == 0) "nie" else "$it min" }.toTypedArray()
            value = offChoices.indexOf(settings.screenOffMinutes).takeIf { it >= 0 } ?: 1
            wrapSelectorWheel = false
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
        }
        box.addView(offPicker)
        box.addView(TextView(this).apply {
            text = "Der Bildschirm wird schwarz und bleibt es, bis du ihn antippst oder die Home- oder Sperrtaste drückst. " +
                "Nur eine gestellte Erinnerung schaltet ihn von selbst ein."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })

        box.addView(label("Erinnerung zum Losgehen"))
        box.addView(TextView(this).apply {
            text = "Eine Fahrt auf der Tafel antippen. Wird es Zeit, geht der Bildschirm an und es ertönt ein Ton. " +
                "Verspätet sich die Fahrt, verschiebt sich die Erinnerung mit. Nochmal antippen schaltet sie aus. " +
                "Dafür muss oben der Weg eingetragen sein. Die Lautstärketasten stellen die Lautstärke."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        box.addView(Button(this).apply {
            text = "Ton probehören"
            setOnClickListener { tone.start(3_000L) }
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

        box.addView(label("Verspätungsprotokoll auf GitHub (privates Repo)"))
        val logRepo = EditText(this).apply {
            hint = "Name/Repo"
            setText(DelayLog.repo(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        box.addView(logRepo)
        // Den gespeicherten Schlüssel nie wieder anzeigen, nur ersetzen
        val logToken = EditText(this).apply {
            hint = if (DelayLog.hasToken(this@MainActivity)) "Schlüssel gespeichert, hier nur zum Ersetzen einfügen" else "Schlüssel (github_pat_…) einfügen"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
            setSingleLine()
        }
        box.addView(logToken)
        val logStatus = TextView(this).apply {
            text = DelayLog.status(this@MainActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val logRemove = CheckBox(this).apply {
            text = "Schlüssel löschen (nur lokal protokollieren)"
            visibility = if (DelayLog.hasToken(this@MainActivity)) View.VISIBLE else View.GONE
        }
        box.addView(TextView(this).apply {
            text = "Hinweis: „Jetzt übertragen“ speichert Repo und Schlüssel sofort."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        box.addView(Button(this).apply {
            text = "Jetzt übertragen"
            setOnClickListener {
                val button = this
                val repoText = logRepo.text.toString().trim()
                if (!TripUpload.REPO_NAME.matches(repoText)) {
                    logStatus.text = "Repo bitte im Format „Name/Repo“ eintragen."
                    return@setOnClickListener
                }
                if (logRemove.isChecked) {
                    logStatus.text = "Schlüssel ist zum Löschen markiert. Zum Übertragen erst den Haken entfernen."
                    return@setOnClickListener
                }
                DelayLog.configure(this@MainActivity, repoText, logToken.text.toString().ifBlank { null })
                if (!DelayLog.hasToken(this@MainActivity)) {
                    logStatus.text = DelayLog.status(this@MainActivity)
                    return@setOnClickListener
                }
                logRemove.visibility = View.VISIBLE
                button.isEnabled = false
                logStatus.text = "Übertragung läuft …"
                val started = DelayLog.upload(this@MainActivity, correctedNow()) {
                    handler.post {
                        if (isFinishing || isDestroyed || dialog?.isShowing != true) return@post
                        button.isEnabled = true
                        logStatus.text = DelayLog.status(this@MainActivity)
                    }
                }
                if (!started) {
                    button.isEnabled = true
                    logStatus.text = "Es läuft gerade eine Übertragung, bitte gleich nochmal versuchen."
                }
            }
        })
        box.addView(logStatus)
        box.addView(logRemove)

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
        updateBox.addView(TextView(this).apply {
            text = "Version $version  ·  Android ${Build.VERSION.RELEASE}  ·  $signed  ·  " +
                (if (isDeviceOwner) "Device Owner (Updates ohne Rückfrage)" else "kein Device Owner (Updates mit Rückfrage)")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })

        val statusView = TextView(this).apply {
            text = "Update: ${Updater.status(this@MainActivity)}\nFahrplan: ${Timetable.status}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        updateBox.addView(statusView)
        // Statuszeile live nachführen (z. B. Ergebnis der Installation), solange die Einstellungen offen sind
        unregisterUpdaterListener()
        val updaterPrefs = getSharedPreferences("updater", Context.MODE_PRIVATE)
        val statusListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "status") handler.post {
                if (isFinishing || isDestroyed || dialog?.isShowing != true) return@post
                statusView.text = "Update: ${Updater.peekStatus(this@MainActivity)}\nFahrplan: ${Timetable.status}"
            }
        }
        updaterPrefsRef = updaterPrefs
        updaterStatusListener = statusListener
        updaterPrefs.registerOnSharedPreferenceChangeListener(statusListener)
        // Ergebnis der manuellen Suche direkt hier anzeigen, nicht erst beim nächsten Öffnen
        val updateResult = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            visibility = View.GONE
        }
        updateBox.addView(Button(this).apply {
            text = "Jetzt nach Update suchen"
            setOnClickListener {
                val button = this
                updateResult.visibility = View.GONE
                val started = checkForUpdate(interactive = true) {
                    if (isFinishing || isDestroyed || dialog?.isShowing != true) return@checkForUpdate
                    val outcome = Updater.checkInstallOutcome(this@MainActivity)
                    val status = Updater.peekStatus(this@MainActivity)
                    statusView.text = "Update: $status\nFahrplan: ${Timetable.status}"
                    button.isEnabled = true
                    button.text = "Jetzt nach Update suchen"
                    val upToDate = Updater.lastCheckUpToDate
                    val installing = outcome == null &&
                        (status.contains("installiere") || status.contains("wartet auf Bestätigung"))
                    val title = when {
                        upToDate -> "Kein Update verfügbar"
                        installing -> "Update gefunden"
                        else -> "Update-Suche"
                    }
                    val msg = when {
                        upToDate -> "✓ Du hast bereits die neueste Version ($version). Es gibt kein neues Update."
                        installing -> "Eine neue Version wird installiert. Android fragt gleich nach: bitte " +
                            "INSTALLIEREN drücken. Danach startet die App mit der neuen Version neu.\n\n" +
                            "Kommt die App danach nicht neu und steht hier weiterhin die alte Version, " +
                            "meldet sie den Grund nach ein paar Sekunden."
                        else -> status
                    }
                    updateResult.text = msg
                    updateResult.visibility = View.VISIBLE
                    // Ergebnis zusätzlich als eigenes Fenster zeigen, damit es nicht übersehen wird.
                    showDialog(
                        AlertDialog.Builder(this@MainActivity, R.style.MonitorDialog)
                            .setTitle(title)
                            .setMessage(msg)
                            .setPositiveButton("OK", null)
                    )
                }
                if (started) {
                    text = "Suche läuft …"
                    isEnabled = false
                } else {
                    updateResult.text = "Es läuft bereits eine Update-Prüfung, bitte gleich nochmal versuchen."
                    updateResult.visibility = View.VISIBLE
                }
            }
        })
        updateBox.addView(updateResult)

        if (owner) {
            box.addView(Button(this).apply {
                text = "Device Owner aufheben (Kiosk komplett entfernen)"
                setOnClickListener {
                    showDialog(
                        AlertDialog.Builder(this@MainActivity, R.style.MonitorDialog)
                            .setMessage("Kiosk-Modus wirklich komplett entfernen? Zum Wiedereinrichten ist ADB nötig.")
                            .setPositiveButton("Entfernen") { _, _ ->
                                dialog?.dismiss()
                                removeDeviceOwner()
                            }
                            .setNegativeButton("Abbrechen", null)
                    )
                }
            })
        }

        val scroll = ScrollView(this).apply { addView(box) }
        val builder = AlertDialog.Builder(this, R.style.MonitorDialog)
            .setTitle("Öffi Monitor – Einstellungen")
            .setView(scroll)
            .setPositiveButton("Speichern", null)
            .setNegativeButton("Abbrechen", null)
        if (owner) {
            builder.setNeutralButton(if (settings.kioskPaused) "Kiosk fortsetzen" else "Kiosk pausieren") { _, _ ->
                settings.kioskPaused = !settings.kioskPaused
                if (settings.kioskPaused && inLockTask()) try {
                    stopLockTask()
                } catch (e: Exception) {
                    Log.w(TAG, "stopLockTask beim Pausieren fehlgeschlagen: ${e.javaClass.simpleName}")
                }
                applyKiosk()
            }
        }
        val d = builder.create()
        dialog = d
        // Ein Tipper neben das Fenster (oder beim Schließen der Tastatur) würde alle Eingaben verwerfen
        d.setCanceledOnTouchOutside(false)
        trackDialog(d) {
            settingsOpen = false
            unregisterUpdaterListener()
            if (!isFinishing && !isDestroyed) {
                hideSystemUi()
                // Sonst bleibt die Tastatur über den Tafeln stehen
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(window.decorView.windowToken, 0)
            }
        }
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val repoText = logRepo.text.toString().trim()
            val newToken = if (logRemove.isChecked) "" else logToken.text.toString().ifBlank { null }
            val logChanged = newToken != null || repoText != DelayLog.repo(this)
            if (logChanged && !TripUpload.REPO_NAME.matches(repoText)) {
                logStatus.text = "Repo bitte im Format „Name/Repo“ eintragen."
                logRepo.requestFocus()
                toast("Repo bitte im Format „Name/Repo“ eintragen.")
                return@setOnClickListener
            }
            val selectionChanged = settings.selection != work
            settings.selection = work
            settings.nightDim = dim.isChecked
            settings.nightFrom = fromPicker.value
            settings.nightTo = toPicker.value
            settings.nightBlack = black.isChecked
            settings.screenOffMinutes = offChoices[offPicker.value]
            settings.darkWhenNoDepartures = noDeps.isChecked
            settings.weatherEnabled = weatherBox.isChecked
            val newWalk = walkWork.filterKeys { it in work.keys }.filterValues { it > 0 }
            settings.walkMinutes = newWalk
            // Erinnerung und aktiven Alarm an geänderte Auswahl/Gehzeit anpassen, sonst löschen
            val keptReminder = reminder?.takeIf { isReminderValid(it, work) }
                ?.let { r -> newWalk[r.rbl]?.let { r.copy(walk = it) } }
            setReminder(keptReminder)
            val updatedAlert = alert?.takeIf { isReminderValid(it, work) }
                ?.let { a -> newWalk[a.rbl]?.let { a.copy(walk = it) } }
            if (alert != null) {
                val now = correctedNow()
                if (updatedAlert == null || now > updatedAlert.time || now < updatedAlert.dueAt) {
                    dismissAlert()
                } else if (updatedAlert != alert) {
                    alert = updatedAlert
                    alertStale = now - updatedAlert.seenAt > STALE_MS
                    ui.showAlert(updatedAlert, now, stale = alertStale)
                }
            }
            if (logChanged) {
                DelayLog.configure(this, repoText, newToken)
            }
            wakeUntil = 0L
            nextWeatherAt = 0L
            val pinChanged = settings.pinScreen != pin.isChecked
            settings.pinScreen = pin.isChecked
            if (pinChanged && !pin.isChecked && inLockTask()) try {
                stopLockTask()
            } catch (e: Exception) {
                Log.w(TAG, "stopLockTask beim Speichern fehlgeschlagen: ${e.javaClass.simpleName}")
            }
            if (selectionChanged) {
                nextPlanAt = 0L
                configGeneration++
                result = null
                lastError = null
                lastSignature = ""
                refresh()
            } else {
                lastSignature = ""
                render()
                applyNightMode()
                renderWeather()
            }
            applyKiosk()
            d.dismiss()
        }
    }

    /** „Karlsplatz U: U1 → Oberlaa (RBL 4120)“ für die Auswahlliste (Formatierung ohne Blockieren). */
    private fun formatSelectionLabel(rbl: Int, lines: Set<String>, info: Pair<Station, List<Platform>>?): String {
        if (info == null) {
            return "RBL $rbl" + if (lines.isEmpty()) " (alle Linien)" else ": " + lines.joinToString(", ")
        }
        val (station, platforms) = info
        val shown = platforms.filter { lines.isEmpty() || it.line.uppercase(Locale.GERMAN) in lines }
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
            setBackgroundColor(Palette.torf)
            setPadding(pad, dp(8f), pad, 0)
        }
        var dialog: Dialog? = null
        var searchOpen = true
        var searchGeneration = 0
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this).apply {
            text = "Haltestelle suchen"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Palette.kalk)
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
            setTextColor(Palette.kalk)
            setHintTextColor(Palette.stein)
        }
        box.addView(input)
        box.addView(TextView(this).apply {
            text = "Tippe auf eine Station, um Linien und Richtungen auszuwählen."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Palette.stein)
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
                text = title; setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); setTextColor(Palette.kalk)
            })
            if (subtitle.isNotEmpty()) addView(TextView(this@MainActivity).apply {
                text = subtitle; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setTextColor(Palette.stein)
                maxLines = 1
            })
            setOnClickListener { onClick() }
        }
        val search = Runnable {
            val q = input.text.toString()
            val gen = ++searchGeneration
            if (q.isBlank()) {
                results.removeAllViews()
                scroll.scrollTo(0, 0)
                return@Runnable
            }
            if (stopExecutor.isShutdown) return@Runnable
            val appCtx = applicationContext
            try {
                stopExecutor.execute {
                    var searchError: Exception? = null
                    val found = try {
                        StopIndex.search(appCtx, q)
                    } catch (e: Exception) {
                        searchError = e
                        Log.w(TAG, "StopIndex.search fehlgeschlagen: ${e.javaClass.simpleName}")
                        emptyList()
                    }
                    val err = searchError
                    handler.post {
                        if (isFinishing || isDestroyed || !searchOpen || gen != searchGeneration) return@post
                        results.removeAllViews()
                        if (err != null) {
                            results.addView(TextView(this@MainActivity).apply {
                                text = "Haltestellenliste konnte nicht geladen werden (${err.javaClass.simpleName})."
                                setTextColor(Palette.ocker)
                                setPadding(0, dp(8f), 0, 0)
                            })
                        } else {
                            for (st in found) {
                                val lines = st.platforms.map { it.line }.distinct().joinToString(", ")
                                results.addView(row(st.label, lines) { showPlatformPicker(st, work) { onChange(); dialog?.dismiss() } })
                            }
                        }
                        // RBL-Nummer, die nicht in der Liste steht (z. B. neuer Haltepunkt): direkt übernehmen
                        val num = q.trim().toIntOrNull()
                        if (num != null && num > 0 && found.none { s -> s.platforms.any { it.rbl == num } }) {
                            results.addView(row("RBL $num direkt hinzufügen", "alle Linien an diesem Haltepunkt") {
                                work[num] = emptySet(); onChange(); dialog?.dismiss()
                            })
                        }
                        if (err == null && q.isNotBlank() && results.childCount == 0) {
                            results.addView(TextView(this@MainActivity).apply {
                                text = "Nichts gefunden."
                                setTextColor(Palette.stein)
                                setPadding(0, dp(8f), 0, 0)
                            })
                        }
                        scroll.scrollTo(0, 0)
                    }
                }
            } catch (e: RejectedExecutionException) {
                Log.w(TAG, "StopIndex.search verworfen: ${e.javaClass.simpleName}")
            }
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
        val d = Dialog(this, R.style.MonitorSearch)
        dialog = d
        d.setContentView(box)
        d.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        d.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        )
        trackDialog(d) {
            searchOpen = false
            handler.removeCallbacks(search)
            if (!isFinishing && !isDestroyed) hideSystemUi()
        }
        d.show()
        input.requestFocus()
    }

    /** Linien und Richtungen einer Station zum Ankreuzen. */
    private fun showPlatformPicker(st: Station, work: LinkedHashMap<Int, Set<String>>, onDone: () -> Unit) {
        val plats = st.platforms
        val items = plats.map { "${it.line} → ${it.towards}   (RBL ${it.rbl})" }.toTypedArray()
        val checked = BooleanArray(plats.size) { i ->
            val lines = work[plats[i].rbl]
            lines != null && (lines.isEmpty() || plats[i].line.uppercase(Locale.GERMAN) in lines)
        }
        showDialog(
            AlertDialog.Builder(this, R.style.MonitorDialog)
                .setTitle(st.label)
                .setMultiChoiceItems(items, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("Übernehmen") { _, _ ->
                    for ((rbl, group) in plats.indices.groupBy { plats[it].rbl }) {
                        val chosen = group.filter { checked[it] }.map { plats[it].line.uppercase(Locale.GERMAN) }.toSet()
                        val before = work[rbl]
                        // Linien dieses Haltepunkts, die nicht zu dieser Station gehören, bleiben erhalten
                        val others = before.orEmpty() - group.map { plats[it].line.uppercase(Locale.GERMAN) }.toSet()
                        when {
                            chosen.isEmpty() && others.isEmpty() -> work.remove(rbl)
                            else -> work[rbl] = chosen + others
                        }
                    }
                    onDone()
                }
                .setNegativeButton("Abbrechen", null)
        )
    }

    private fun removeDeviceOwner() {
        val admin = AdminReceiver.component(this)
        val errors = mutableListOf<String>()
        fun runStep(name: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "removeDeviceOwner/$name fehlgeschlagen: ${e.javaClass.simpleName}")
                errors.add("$name (${e.javaClass.simpleName})")
            }
        }
        runStep("LockTask beenden") { if (inLockTask()) stopLockTask() }
        runStep("Start-App zurücksetzen") { dpm.clearPackagePersistentPreferredActivities(admin, packageName) }
        runStep("Sperrbildschirm freigeben") { dpm.setKeyguardDisabled(admin, false) }
        runStep("LockTask-Liste leeren") { dpm.setLockTaskPackages(admin, arrayOf()) }
        @Suppress("DEPRECATION")
        runStep("Device Owner entfernen") { dpm.clearDeviceOwnerApp(packageName) }
        if (errors.isNotEmpty()) {
            showDialog(
                AlertDialog.Builder(this, R.style.MonitorDialog)
                    .setTitle("Kiosk nicht vollständig entfernt")
                    .setMessage("Folgende Schritte schlugen fehl:\n" + errors.joinToString("\n"))
                    .setPositiveButton("OK", null)
            )
        }
    }
}
