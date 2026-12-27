package at.oeffimonitor

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Fahrpläne (Plan-Abfahrtszeiten) der gewählten Haltepunkte.
 *
 * Quelle: fahrplan.tsv.gz aus dem GitHub-Release „fahrplan“, täglich von der CI aus den
 * GTFS-Daten der Wiener Linien erzeugt (tools/gen_timetable.py). Die Datei enthält alle
 * Haltepunkte; welche am Gerät gewählt sind, verlässt das Gerät nicht.
 */
object Timetable {
    private const val FILE = "fahrplan.tsv.gz"
    private const val MAX_AGE_MS = 20 * 60 * 60_000L
    private const val RETRY_INTERVAL_MS = 60 * 60_000L
    private const val MAX_DOWNLOAD_BYTES = 10 * 1024 * 1024L
    private val vienna: TimeZone = TimeZone.getTimeZone("Europe/Vienna")

    internal data class Snapshot(
        /** Tage (JJJJMMTT) → je (RBL, Linie) die Abfahrtsminuten des Betriebstags. */
        val dates: List<String> = emptyList(),
        val plans: Map<Pair<Int, String>, Map<Int, IntArray>> = emptyMap(),
        /** Tage (JJJJMMTT), für die die Datei überhaupt Abfahrten enthält (alle Haltepunkte). */
        val covered: Set<String> = emptySet(),
        val loadedFor: Set<Int> = emptySet(),
        val loadedFileTime: Long = 0L,
        val version: Long = 0L,
    )

    @Volatile private var snapshot = Snapshot()
    @Volatile private var lastDownloadFailed = false
    @Volatile private var checked = false
    private var lastDownloadTry: Long? = null
    private var lastDownloadOkElapsed: Long? = null

    @Volatile var status: String = "noch nicht geladen"
        private set

    private fun file(context: Context) = File(context.filesDir, FILE)

    private fun dayKey(millis: Long): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = vienna }.format(millis)

    private fun previousDayKey(millis: Long): String {
        val c = Calendar.getInstance(vienna).apply {
            timeInMillis = millis
            add(Calendar.DAY_OF_MONTH, -1)
        }
        return dayKey(c.timeInMillis)
    }

    /** Läuft im Hintergrund-Thread: lädt bei Bedarf neu herunter und liest die gewählten Haltepunkte. */
    fun refresh(context: Context, rbls: Set<Int>, now: Long) {
        val f = file(context)
        val snap = snapshot
        val today = dayKey(now)
        val elapsed = SystemClock.elapsedRealtime()
        val retryAllowed = lastDownloadTry?.let { elapsed - it > RETRY_INTERVAL_MS || elapsed < it } ?: true
        // Fehlt der heutige Tag (alte Datei oder Datenlücke der Wiener Linien), höchstens
        // stündlich neu versuchen statt bei jeder Prüfung 1 MB zu laden
        val missingToday = snap.loadedFileTime != 0L && f.lastModified() == snap.loadedFileTime &&
            today !in snap.covered && retryAllowed
        val okElapsed = lastDownloadOkElapsed
        val tooOld = if (okElapsed != null) {
            elapsed - okElapsed > MAX_AGE_MS || elapsed < okElapsed
        } else {
            val age = now - f.lastModified()
            age < 0L || age > MAX_AGE_MS
        }
        val needDownload = !f.exists() || ((tooOld || missingToday) && retryAllowed)
        var downloaded = false
        if (needDownload) {
            lastDownloadTry = elapsed
            try {
                download(f)
                lastDownloadFailed = false
                lastDownloadOkElapsed = SystemClock.elapsedRealtime()
                downloaded = true
            } catch (e: Exception) {
                lastDownloadFailed = true
                status = "Download fehlgeschlagen: ${e.javaClass.simpleName} ${e.message ?: ""}".take(120)
            }
        }
        if (f.exists() && (downloaded || rbls != snap.loadedFor || f.lastModified() != snap.loadedFileTime)) {
            try {
                val fileTime = f.lastModified()
                val next = parse(f, rbls, fileTime, snap.version + 1L)
                snapshot = next
                val days = next.covered.sorted()
                status = if (days.isEmpty()) "Fahrplandatei ohne Abfahrten (Datenlücke der Wiener Linien)"
                else "Fahrplan ${days.first()}–${days.last()}, ${next.plans.size} Linien"
            } catch (e: Exception) {
                status = "Fahrplan unlesbar: ${e.javaClass.simpleName}"
            }
        }
        checked = true
    }

    /**
     * Kurzer Hinweis für die Fußzeile, wenn der Busplan für heute fehlt, sonst null.
     * Live-Abfahrten der Wiener Linien laufen davon unabhängig weiter.
     */
    fun problem(now: Long): String? {
        if (!checked || dayKey(now) in snapshot.covered) return null
        return if (lastDownloadFailed) "Busplan fehlt: Fahrplan nicht geladen"
        else "Busplan fehlt: Wiener Linien ohne Fahrplan für heute"
    }

    private fun download(target: File) {
        val url = "https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/fahrplan/$FILE"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "OeffiMonitor/1.0 (Android)")
        }
        Http.use(conn, 5 * 60_000L) {
            if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}")
            val tmp = File(target.parentFile, "$FILE.tmp")
            var renamed = false
            try {
                conn.inputStream.use { input ->
                    java.io.FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(8192)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_DOWNLOAD_BYTES) throw RuntimeException("Datei zu groß")
                            output.write(buf, 0, n)
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
                // Prüfen, ob die Datei vollständig und lesbar ist, bevor sie die alte ersetzt
                GZIPInputStream(tmp.inputStream()).bufferedReader(Charsets.UTF_8).use { r ->
                    if (r.readLine()?.startsWith("V\t") != true) throw RuntimeException("ungültige Datei")
                    var hasDates = false
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("D\t")) hasDates = true
                    }
                    if (!hasDates) throw RuntimeException("ungültige Datei")
                }
                if (!tmp.renameTo(target)) throw RuntimeException("Speichern fehlgeschlagen")
                renamed = true
            } finally {
                if (!renamed) tmp.delete()
            }
        }
    }

    private fun parse(f: File, rbls: Set<Int>, fileTime: Long, version: Long): Snapshot =
        GZIPInputStream(f.inputStream(), 1 shl 16).bufferedReader(Charsets.UTF_8).useLines { lines ->
            parseLines(lines, rbls, fileTime, version)
        }

    internal fun parseLines(lines: Sequence<String>, rbls: Set<Int>, fileTime: Long = 0L, version: Long = 1L): Snapshot {
        var ds: List<String> = emptyList()
        val dayIdx = HashSet<Int>()
        val result = HashMap<Pair<Int, String>, HashMap<Int, IntArray>>()
        var current: HashMap<Int, IntArray>? = null
        for (line in lines) {
            when {
                line.startsWith("R\t") -> {
                    val p = line.split('\t')
                    val rbl = p.getOrNull(1)?.toIntOrNull()
                    current = if (rbl != null && rbl in rbls) {
                        result.getOrPut(rbl to p.getOrNull(2).orEmpty().uppercase(Locale.ROOT)) { HashMap() }
                    } else null
                }
                line.startsWith("T\t") -> {
                    val p = line.split('\t')
                    if (p.size < 3) continue
                    val days = p[1].split(',').mapNotNull { it.toIntOrNull() }
                    if (days.isEmpty()) continue
                    dayIdx.addAll(days)
                    val target = current ?: continue
                    val mins = p[2].split(',').mapNotNull { it.toIntOrNull() }.toIntArray()
                    days.forEach { target[it] = mins }
                }
                line.startsWith("D\t") -> ds = line.split('\t').drop(1)
            }
        }
        return Snapshot(
            dates = ds,
            plans = result,
            covered = dayIdx.mapNotNull { ds.getOrNull(it) }.toSet(),
            loadedFor = rbls.toSet(),
            loadedFileTime = fileTime,
            version = version,
        )
    }

    internal fun setSnapshotForTest(lines: Sequence<String>, rbls: Set<Int>) {
        snapshot = parseLines(lines, rbls, 1L, snapshot.version + 1L)
    }

    /**
     * Abfahrten von (RBL, Linie) rund um [now], als Minuten ab Mitternacht des heutigen Tages
     * (Wien). Fahrten nach Mitternacht vom Vortag kommen mit negativen Werten nicht vor, sondern
     * werden auf heute umgerechnet. Null, wenn kein Fahrplan vorliegt.
     */
    fun minutesAround(rbl: Int, line: String, now: Long): IntArray? {
        val snap = snapshot
        val ds = snap.dates
        val plan = snap.plans[rbl to line.uppercase(Locale.ROOT)] ?: return null
        val today = dayKey(now)
        val yesterday = previousDayKey(now)
        val ti = ds.indexOf(today)
        val yi = ds.indexOf(yesterday)
        if (ti < 0) return null
        val list = ArrayList<Int>()
        plan[ti]?.forEach { list += it }
        // Nach-Mitternacht-Fahrten des Vortags (z. B. 24:35 → heute 00:35)
        if (yi >= 0) plan[yi]?.forEach { if (it >= 1440) list += it - 1440 }
        return list.distinct().sorted().toIntArray()
    }

    fun hasData(): Boolean = snapshot.plans.isNotEmpty()

    /** Ändert sich, wenn neue Fahrplandaten gelesen wurden (für das Neuzeichnen). */
    fun version(): Long = snapshot.version

    /**
     * Uhrzeit von [t] als Minuten ab Mitternacht (Wien) des Tages von [day], am Folgetag ab 1440.
     * Nicht aus vergangenen Millisekunden gerechnet: Am Tag der Zeitumstellung läge das eine Stunde daneben.
     */
    fun minuteOn(day: Long, t: Long): Int {
        val hours = Math.round((TripTracker.timeAt(t, 0) - TripTracker.timeAt(day, 0)) / 3_600_000.0)
        return Math.round(hours / 24.0).toInt() * 1440 + minuteOfDay(t)
    }

    /** Minuten ab Mitternacht (Wien) für einen Zeitstempel. */
    fun minuteOfDay(millis: Long): Int {
        val c = Calendar.getInstance(vienna).apply { timeInMillis = millis }
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }
}
