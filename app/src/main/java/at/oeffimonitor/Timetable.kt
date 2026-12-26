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
    private val vienna: TimeZone = TimeZone.getTimeZone("Europe/Vienna")

    /** Tage (JJJJMMTT) → je (RBL, Linie) die Abfahrtsminuten des Betriebstags. */
    @Volatile private var dates: List<String> = emptyList()
    @Volatile private var plans: Map<Pair<Int, String>, Map<Int, IntArray>> = emptyMap()
    @Volatile private var loadedFor: Set<Int> = emptySet()
    @Volatile private var loadedFileTime = 0L
    /** Tage (JJJJMMTT), für die die Datei überhaupt Abfahrten enthält (alle Haltepunkte). */
    @Volatile private var covered: Set<String> = emptySet()
    @Volatile private var lastDownloadFailed = false
    @Volatile private var checked = false
    private var lastDownloadTry = 0L

    @Volatile var status: String = "noch nicht geladen"
        private set

    private fun file(context: Context) = File(context.filesDir, FILE)

    private fun dayKey(millis: Long): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = vienna }.format(millis)

    /** Läuft im Hintergrund-Thread: lädt bei Bedarf neu herunter und liest die gewählten Haltepunkte. */
    fun refresh(context: Context, rbls: Set<Int>, now: Long) {
        val f = file(context)
        val today = dayKey(now)
        // Fehlt der heutige Tag (alte Datei oder Datenlücke der Wiener Linien), höchstens
        // stündlich neu versuchen statt bei jeder Prüfung 1 MB zu laden
        val missingToday = loadedFileTime != 0L && f.lastModified() == loadedFileTime && today !in covered &&
            SystemClock.elapsedRealtime() - lastDownloadTry > 60 * 60_000L
        val needDownload = !f.exists() || System.currentTimeMillis() - f.lastModified() > MAX_AGE_MS || missingToday
        if (needDownload) {
            lastDownloadTry = SystemClock.elapsedRealtime()
            try {
                download(f)
                lastDownloadFailed = false
            } catch (e: Exception) {
                lastDownloadFailed = true
                status = "Download fehlgeschlagen: ${e.javaClass.simpleName} ${e.message ?: ""}".take(120)
            }
        }
        if (f.exists() && (rbls != loadedFor || f.lastModified() != loadedFileTime)) {
            try {
                parse(f, rbls)
                loadedFor = rbls
                loadedFileTime = f.lastModified()
                val days = covered.sorted()
                status = if (days.isEmpty()) "Fahrplandatei ohne Abfahrten (Datenlücke der Wiener Linien)"
                else "Fahrplan ${days.first()}–${days.last()}, ${plans.size} Linien"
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
        if (!checked || dayKey(now) in covered) return null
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
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            // Prüfen, ob die Datei vollständig und lesbar ist, bevor sie die alte ersetzt
            GZIPInputStream(tmp.inputStream()).bufferedReader().use { r ->
                if (r.readLine()?.startsWith("V\t") != true) throw RuntimeException("ungültige Datei")
                while (r.readLine() != null) { /* bis zum Ende lesen = Prüfsumme prüfen */ }
            }
            if (!tmp.renameTo(target)) throw RuntimeException("Speichern fehlgeschlagen")
        }
    }

    private fun parse(f: File, rbls: Set<Int>) {
        var ds: List<String> = emptyList()
        val dayIdx = HashSet<Int>()
        val result = HashMap<Pair<Int, String>, HashMap<Int, IntArray>>()
        var current: HashMap<Int, IntArray>? = null
        GZIPInputStream(f.inputStream(), 1 shl 16).bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                when {
                    line.startsWith("R\t") -> {
                        val p = line.split('\t')
                        val rbl = p.getOrNull(1)?.toIntOrNull()
                        current = if (rbl != null && rbl in rbls) {
                            result.getOrPut(rbl to p.getOrNull(2).orEmpty().uppercase()) { HashMap() }
                        } else null
                    }
                    line.startsWith("T\t") -> {
                        val tab = line.indexOf('\t', 2)
                        if (tab > 2) line.substring(2, tab).split(',').forEach { d -> d.toIntOrNull()?.let { dayIdx += it } }
                        val target = current ?: continue
                        val p = line.split('\t')
                        if (p.size < 3) continue
                        val mins = p[2].split(',').mapNotNull { it.toIntOrNull() }.toIntArray()
                        p[1].split(',').mapNotNull { it.toIntOrNull() }.forEach { target[it] = mins }
                    }
                    line.startsWith("D\t") -> ds = line.split('\t').drop(1)
                }
            }
        }
        dates = ds
        plans = result
        covered = dayIdx.mapNotNull { ds.getOrNull(it) }.toSet()
    }

    /**
     * Abfahrten von (RBL, Linie) rund um [now], als Minuten ab Mitternacht des heutigen Tages
     * (Wien). Fahrten nach Mitternacht vom Vortag kommen mit negativen Werten nicht vor, sondern
     * werden auf heute umgerechnet. Null, wenn kein Fahrplan vorliegt.
     */
    fun minutesAround(rbl: Int, line: String, now: Long): IntArray? {
        val ds = dates
        val plan = plans[rbl to line.uppercase()] ?: return null
        val today = dayKey(now)
        val yesterday = dayKey(now - 24 * 60 * 60_000L)
        val ti = ds.indexOf(today)
        val yi = ds.indexOf(yesterday)
        if (ti < 0) return null
        val list = ArrayList<Int>()
        plan[ti]?.forEach { list += it }
        // Nach-Mitternacht-Fahrten des Vortags (z. B. 24:35 → heute 00:35)
        if (yi >= 0) plan[yi]?.forEach { if (it >= 1440) list += it - 1440 }
        return list.distinct().sorted().toIntArray()
    }

    fun hasData(): Boolean = plans.isNotEmpty()

    /** Ändert sich, wenn neue Fahrplandaten gelesen wurden (für das Neuzeichnen). */
    fun version(): Long = loadedFileTime xor loadedFor.hashCode().toLong()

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
