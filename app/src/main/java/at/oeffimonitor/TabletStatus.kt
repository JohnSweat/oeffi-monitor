package at.oeffimonitor

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Zustand des Tablets als Seite im privaten Protokoll-Repo. Damit lässt sich von überall
 * nachsehen, ob alles läuft, ohne das Tablet per USB anzustecken.
 */
data class TabletStatus(
    val version: String,
    val android: String,
    val deviceOwner: Boolean,
    val kioskPaused: Boolean,
    /** Seit wann die App läuft. */
    val startedAt: Long,
    /** Letzte erfolgreiche Abfrage der Abfahrten, null = noch keine seit dem Start. */
    val lastLive: Long?,
    val liveError: String?,
    val timetable: String,
    val update: String,
    val battery: String,
    val freeMb: Long,
    /** Serverzeit minus Tablet-Uhr in ms. */
    val clockOffset: Long,
    /** 0 = GitHub nennt kein Ablaufdatum. */
    val tokenExpires: Long,
    val crash: String?,
    val crashAt: Long,
) {
    fun problems(now: Long): List<String> = buildList {
        if (lastLive == null || now - lastLive > LIVE_LATE_MS) {
            add("Keine aktuellen Abfahrten" + (lastLive?.let { " seit " + TripTracker.clock(it, now) } ?: "") + (liveError?.let { " ($it)" } ?: ""))
        }
        if (!deviceOwner) add("Kiosk-Modus fehlt, Updates brauchen eine Bestätigung am Tablet")
        TripUpload.expiryWarning(tokenExpires, now)?.let { add(it) }
        if (crash != null && now - crashAt in 0 until DAY_MS) add("Absturz um ${TripTracker.clock(crashAt, now)}: $crash")
        if (abs(clockOffset) > CLOCK_WRONG_MS) add("Uhr des Tablets geht ${abs(clockOffset) / 1000} s falsch (die Anzeige gleicht es aus)")
    }

    fun page(now: Long): String = buildString {
        val problems = problems(now)
        append("# Zustand des Tablets\n\n")
        append("Stand ${format("dd.MM.yyyy, HH:mm", now)} Uhr. ")
        append(if (problems.isEmpty()) "**Alles in Ordnung.**\n\n" else "**Bitte ansehen:**\n\n")
        problems.forEach { append("- ${flat(it)}\n") }
        if (problems.isNotEmpty()) append("\n")
        append("Das Tablet schreibt diese Seite stündlich. Ist der Stand älter als 2 Stunden, ist es aus, ohne WLAN oder die App läuft nicht.\n\n")
        append("| Was | Wert |\n|---|---|\n")
        fun row(k: String, v: String) = append("| $k | ${flat(v).replace("\\", "\\\\").replace("|", "\\|")} |\n")
        row("Version", "$version, Android $android")
        row("Update", update)
        row("Kiosk-Modus", if (deviceOwner) "eingerichtet, ${if (kioskPaused) "pausiert" else "aktiv"}, Updates ohne Rückfrage" else "nicht eingerichtet")
        row("App läuft seit", format("dd.MM., HH:mm", startedAt))
        row("Letzte Abfahrten", lastLive?.let { format("dd.MM., HH:mm:ss", it) } ?: "noch keine seit dem Start")
        row("Fahrplan", timetable)
        row("Akku", battery)
        row("Freier Speicher", "$freeMb MB")
        row("Uhr", "${clockOffset / 1000} s Abweichung zu den Wiener Linien")
        row("Schlüssel", if (tokenExpires > 0L) "läuft am ${format("dd.MM.yyyy", tokenExpires)} ab" else "GitHub nennt kein Ablaufdatum")
        if (crash != null) row("Letzter Absturz", "${format("dd.MM., HH:mm", crashAt)}: $crash")
    }

    companion object {
        private const val LIVE_LATE_MS = 5 * 60_000L
        private const val CLOCK_WRONG_MS = 2 * 60_000L
        private const val DAY_MS = 24 * 60 * 60_000L

        data class LiveState(
            val lastLive: Long? = null,
            val clockOffset: Long = 0L,
            val liveError: String? = null,
        )

        /** Beim ersten Zugriff gesetzt, also beim Start der App. */
        private val started = System.currentTimeMillis()
        private val liveLock = Any()
        @Volatile private var liveState = LiveState()

        fun recordLive(at: Long, offset: Long) {
            synchronized(liveLock) {
                liveState = LiveState(lastLive = at, clockOffset = offset, liveError = null)
            }
        }

        fun recordLiveError(err: String?) {
            synchronized(liveLock) {
                liveState = liveState.copy(liveError = err)
            }
        }

        var lastLive: Long?
            get() = liveState.lastLive
            set(v) { synchronized(liveLock) { liveState = liveState.copy(lastLive = v) } }
        var liveError: String?
            get() = liveState.liveError
            set(v) { synchronized(liveLock) { liveState = liveState.copy(liveError = v) } }
        var clockOffset: Long
            get() = liveState.clockOffset
            set(v) { synchronized(liveLock) { liveState = liveState.copy(clockOffset = v) } }

        private fun format(pattern: String, t: Long) =
            SimpleDateFormat(pattern, Locale.GERMAN).apply { timeZone = TimeZone.getTimeZone("Europe/Vienna") }.format(t)
        private fun flat(s: String) = s.replace(Regex("\\s+"), " ").trim()

        fun collect(c: Context, tokenExpires: Long): TabletStatus {
            val crash = c.getSharedPreferences("crash", Context.MODE_PRIVATE)
            val dpm = c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val battery = if (b == null) "unbekannt" else {
                val pct = b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / b.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val power = if (b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) "am Strom" else "ohne Strom"
                val tempTenths = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                val tempC = if (tempTenths >= 0) (tempTenths + 5) / 10 else (tempTenths - 5) / 10
                "$pct %, $power, $tempC °C"
            }
            val version = try {
                c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "?"
            } catch (_: Exception) { "?" }
            val live = liveState
            return TabletStatus(
                version = version,
                android = Build.VERSION.RELEASE,
                deviceOwner = dpm.isDeviceOwnerApp(c.packageName),
                kioskPaused = Settings(c).kioskPaused,
                startedAt = started, lastLive = live.lastLive, liveError = live.liveError,
                timetable = Timetable.status, update = Updater.peekStatus(c), battery = battery,
                freeMb = c.filesDir.usableSpace / (1024 * 1024),
                clockOffset = live.clockOffset, tokenExpires = tokenExpires,
                crash = crash.getString("msg", null), crashAt = crash.getLong("at", 0L),
            )
        }
    }
}
