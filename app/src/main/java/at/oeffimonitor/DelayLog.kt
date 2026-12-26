package at.oeffimonitor

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verspätungsprotokoll: schreibt aus den ohnehin laufenden Abfragen mit und überträgt es
 * stündlich in ein privates GitHub-Repo, sobald Repo und Schlüssel eingetragen sind.
 * Ohne Eintrag bleibt alles am Gerät. Fehler hier dürfen die Anzeige nie stören.
 */
object DelayLog {
    private const val PREFS = "delaylog"
    private const val UPLOAD_INTERVAL_MS = 60 * 60_000L
    private const val COVERAGE_INTERVAL_MS = 5 * 60_000L

    private val tracker = TripTracker { rbl, line, now -> Timetable.minutesAround(rbl, line, now) }
    private var store: TripStore? = null
    private var lastSelection: Map<Int, Set<String>>? = null
    private var lastLines: Set<String> = emptySet()
    private var coverageSaved: Coverage? = null
    private val uploader = Executors.newSingleThreadExecutor()
    private val uploading = AtomicBoolean(false)
    /** Erste Übertragung bald nach dem Start, danach stündlich. */
    @Volatile private var nextUpload = SystemClock.elapsedRealtime() + 3 * 60_000L

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized private fun store(c: Context): TripStore =
        store ?: TripStore(File(c.filesDir, "protokoll")).also { store = it }

    fun repo(c: Context): String = prefs(c).getString("repo", null)
        ?: (BuildConfig.UPDATE_REPO.substringBefore('/') + "/oeffi-protokoll")

    fun hasToken(c: Context): Boolean = !prefs(c).getString("token", null).isNullOrEmpty()

    /** [token] null = bisherigen Schlüssel behalten, leer = löschen. */
    fun configure(c: Context, repo: String, token: String?) {
        if (repo.trim() != repo(c)) store(c).markAllDirty()
        val e = prefs(c).edit().putString("repo", repo.trim())
        if (token != null) e.putString("token", token.trim())
        e.remove("error").apply()
        nextUpload = 0L
    }

    fun problem(c: Context): String? = if (hasToken(c)) prefs(c).getString("error", null) else null

    fun status(c: Context): String {
        if (!hasToken(c)) return "Wird nur am Tablet gespeichert, kein Schlüssel eingetragen."
        val last = prefs(c).getLong("uploadedAt", 0L)
        val time = SimpleDateFormat("dd.MM., HH:mm", Locale("de", "AT")).apply { timeZone = TimeZone.getTimeZone("Europe/Vienna") }
        val sent = if (last == 0L) "Noch nichts übertragen." else "Zuletzt übertragen am ${time.format(last)}."
        return sent + (problem(c)?.let { "\nFehler: $it" } ?: "") + (expiryWarning(c, System.currentTimeMillis())?.let { "\n$it" } ?: "")
    }

    /** Läuft im Abfrage-Thread, nach jeder erfolgreichen Abfrage. */
    fun record(context: Context, r: MonitorResult, selection: Map<Int, Set<String>>, lines: Set<String>) {
        val c = context.applicationContext
        try {
            val now = r.fetchedAt + r.clockOffset
            val s = store(c)
            if (selection != lastSelection) {
                tracker.coverage?.let { s.addCoverage(it) }
                s.addNotices(tracker.notices(lastLines))
                tracker.reset()
                lastSelection = selection
                coverageSaved = null
            }
            lastLines = lines
            val before = tracker.coverage
            tracker.ingest(r.boards, r.trafficInfos, now).forEach { s.add(it) }
            val cov = tracker.coverage ?: return
            // Neuer Zeitraum nach einer Lücke: das Ende des alten noch festhalten
            if (before != null && before.from != cov.from) { s.addCoverage(before); coverageSaved = null }
            val saved = coverageSaved
            if (saved == null || cov.to - saved.to >= COVERAGE_INTERVAL_MS) {
                s.addCoverage(cov)
                s.addNotices(tracker.notices(lines))
                coverageSaved = cov
            }
        } catch (e: Exception) {
            prefs(c).edit().putString("error", "Aufzeichnen fehlgeschlagen: ${e.javaClass.simpleName}").apply()
        }
    }

    /** Stündlich, auch ohne Live-Daten: Gerade dann ist der Zustand des Tablets interessant. */
    fun uploadIfDue(c: Context, now: Long) {
        if (SystemClock.elapsedRealtime() >= nextUpload && hasToken(c)) upload(c, now)
    }

    /** Hinweis zwei Wochen, bevor der Schlüssel abläuft, sonst null. */
    fun expiryWarning(c: Context, now: Long): String? =
        if (hasToken(c)) TripUpload.expiryWarning(prefs(c).getLong("tokenExpires", 0L), now) else null

    /** Überträgt im Hintergrund; [onDone] läuft danach im Hintergrund-Thread. */
    fun upload(context: Context, now: Long, onDone: (() -> Unit)? = null): Boolean {
        val c = context.applicationContext
        if (!uploading.compareAndSet(false, true)) return false
        nextUpload = SystemClock.elapsedRealtime() + UPLOAD_INTERVAL_MS
        uploader.execute {
            try {
                val repo = repo(c)
                if (!TripUpload.REPO_NAME.matches(repo)) throw UploadException("Repo bitte als „Name/Repo“ eintragen")
                val token = prefs(c).getString("token", null).orEmpty()
                val up = TripUpload(repo, TripUpload.connection(token))
                up.upload(store(c), now) { TabletStatus.collect(c, up.tokenExpires).page(now) }
                prefs(c).edit().putLong("uploadedAt", now).putLong("tokenExpires", up.tokenExpires).remove("error").apply()
            } catch (e: Exception) {
                // Nur eigene Texte zeigen: Meldungen der Netzwerkschicht könnten Kopfzeilen samt Schlüssel enthalten
                val text = if (e is UploadException) e.message else "keine Verbindung zu GitHub (${e.javaClass.simpleName})"
                prefs(c).edit().putString("error", text).apply()
            } finally {
                uploading.set(false)
                onDone?.invoke()
            }
        }
        return true
    }
}
