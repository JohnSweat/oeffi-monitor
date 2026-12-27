package at.oeffimonitor

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Antwort eines HTTP-Aufrufs. */
class HttpReply(val code: Int, val body: String, /** Ablauf des Schlüssels laut GitHub, null = keine Angabe. */ val expires: String? = null)

/** Fehler mit einem Text, der so in den Einstellungen stehen kann. */
class UploadException(message: String) : Exception(message)

/**
 * Überträgt das Protokoll in ein privates GitHub-Repo, je Übertragung ein Commit.
 * Der Schlüssel braucht nur „Contents: Read and write“ für dieses eine Repo.
 */
class TripUpload(
    private val repo: String,
    private val http: (method: String, path: String, accept: String, body: String?) -> HttpReply,
    private val base64: (ByteArray) -> String = { Base64.encodeToString(it, Base64.NO_WRAP) },
) {
    init {
        require(REPO_NAME.matches(repo)) { "Ungültiges Repo: $repo" }
    }

    companion object {
        private const val API = "https://api.github.com"
        private const val JSON = "application/vnd.github+json"
        private const val RAW = "application/vnd.github.raw+json"
        private const val MAX_RESPONSE_BYTES = 10 * 1024 * 1024
        private val MONTH_NAME = Regex("\\d{4}-\\d{2}")
        private val MONTH_PAGE = Regex("(\\d{4}-\\d{2})\\.md")
        val REPO_NAME = Regex("[A-Za-z0-9-]+/(?!\\.{1,2}$)[A-Za-z0-9._-]+")

        private fun encSegment(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        private fun encPath(path: String): String = path.split('/').joinToString("/") { encSegment(it) }

        private fun readLimited(stream: InputStream, limit: Int): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (out.size() + n > limit) throw UploadException("Antwort von GitHub zu groß")
                out.write(buf, 0, n)
            }
            return out.toString("UTF-8")
        }

        /** GitHub schreibt „2027-03-01 12:00:00 UTC“, „… +0100“, „… +01:00“ oder ISO 8601. */
        fun parseExpiry(s: String?): Long? {
            val trimmed = s?.trim()
            if (trimmed.isNullOrEmpty()) return null
            val patterns = listOf(
                "yyyy-MM-dd HH:mm:ss z",
                "yyyy-MM-dd HH:mm:ss XXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
            )
            for (p in patterns) {
                try {
                    val d = SimpleDateFormat(p, Locale.US).parse(trimmed)
                    if (d != null) return d.time
                } catch (_: ParseException) {
                }
            }
            return null
        }

        /** Zwei Wochen vor dem Ablauf warnen: Einen neuen Schlüssel kann man nur am Tablet eintragen. */
        fun expiryWarning(expires: Long, now: Long): String? {
            if (expires <= 0L || expires - now > 14 * 24 * 60 * 60_000L) return null
            val date = SimpleDateFormat("dd.MM.", Locale.GERMAN).apply { timeZone = TimeZone.getTimeZone("Europe/Vienna") }.format(expires)
            return if (expires <= now) "Protokoll-Schlüssel ist am $date abgelaufen"
            else "Protokoll-Schlüssel läuft am $date ab"
        }

        fun connection(token: String): (String, String, String, String?) -> HttpReply = { method, path, accept, body ->
            val conn = (URL(API + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = 60_000
                // Weiterleitungen nicht folgen, damit der Schlüssel nur an api.github.com geht
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "OeffiMonitor/1.0 (Android)")
                setRequestProperty("Accept", accept)
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            Http.use(conn, 2 * 60_000L) {
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val text = if (code >= 400) {
                    conn.errorStream?.use { readLimited(it, MAX_RESPONSE_BYTES) }.orEmpty()
                } else {
                    conn.inputStream.use { readLimited(it, MAX_RESPONSE_BYTES) }
                }
                HttpReply(code, text, conn.getHeaderField("github-authentication-token-expiration"))
            }
        }
    }

    private fun fail(step: String, r: HttpReply): Nothing = throw UploadException(when (r.code) {
        401 -> "Schlüssel ungültig oder abgelaufen"
        403, 429 -> "GitHub lehnt ab ($step): Darf der Schlüssel in $repo schreiben (Contents: Read and write)?"
        404 -> "Repo $repo nicht gefunden, oder der Schlüssel gilt nicht dafür"
        else -> "GitHub-Fehler ${r.code} ($step)"
    })

    private fun json(method: String, path: String, step: String, body: JSONObject? = null): JSONObject {
        val r = http(method, "/repos/$repo$path", JSON, body?.toString())
        if (r.code !in 200..299) fail(step, r)
        return JSONObject(r.body)
    }

    /** Ablauf des Schlüssels, wie GitHub ihn bei der letzten Übertragung genannt hat (0 = läuft nicht ab). */
    var tokenExpires: Long = 0L
        private set

    /**
     * Überträgt alle offenen Monate und liefert deren Anzahl.
     * @param status liefert die Seite über den Zustand des Tablets, sobald [tokenExpires] bekannt ist
     */
    fun upload(store: TripStore, now: Long, status: (() -> String)? = null): Int {
        val months = store.dirtyMonths().filter { MONTH_NAME.matches(it) }
        if (months.isEmpty() && status == null) return 0
        val reply = http("GET", "/repos/$repo", JSON, null)
        if (reply.code !in 200..299) fail("Repo lesen", reply)
        tokenExpires = parseExpiry(reply.expires) ?: 0L
        val info = JSONObject(reply.body)
        // Das Protokoll zeigt die Haltestellen und damit ungefähr den Wohnort
        if (!info.optBoolean("private", false)) {
            throw UploadException("$repo ist öffentlich. Das Protokoll wird nur in ein privates Repo übertragen.")
        }
        val branch = info.getString("default_branch")

        val page = status?.invoke()
        // Wird das Repo gleichzeitig geändert, von vorne beginnen statt etwas zu überschreiben
        repeat(3) {
            val uploaded = commit(store, months, branch, now, page)
            if (uploaded != null) {
                uploaded.forEach { (m, data) -> store.markUploaded(m, data) }
                return months.size
            }
        }
        throw UploadException("Repo wurde gleichzeitig geändert, neuer Versuch später")
    }

    /** Null, wenn der Branch inzwischen weitergewandert ist. */
    private fun commit(store: TripStore, months: List<String>, branch: String, now: Long, status: String?): Map<String, MonthData>? {
        val head = head(branch)
        val baseTree = json("GET", "/git/commits/${encSegment(head)}", "Commit lesen").getJSONObject("tree").getString("sha")
        val root = json("GET", "/git/trees/${encSegment(baseTree)}", "Dateiliste lesen").getJSONArray("tree")
        val pages = (0 until root.length()).mapNotNull { MONTH_PAGE.matchEntire(root.getJSONObject(it).optString("path"))?.groupValues?.get(1) }

        val files = JSONArray()
        fun file(path: String, content: String) {
            files.put(JSONObject().put("path", path).put("mode", "100644").put("type", "blob").put("content", content))
        }
        val merged = months.associateWith { m -> remoteMonth(m, head).merge(store.read(m)) }
        merged.forEach { (m, data) ->
            file("daten/fahrten-$m.csv", TripCsv.trips(data))
            file("daten/beobachtung-$m.csv", TripCsv.coverage(data))
            file("daten/stoerungen-$m.csv", TripCsv.notices(data))
            file("$m.md", TripReport.month(m, data, now))
        }
        if (status != null) file("tablet.md", status)
        if (months.isNotEmpty()) {
            // Die Statistik reicht über den Monat hinaus. Remote und lokal zusammenführen, damit weder
            // Korrekturen im Repo noch lokale Einträge verloren gehen.
            val stats = TripStats.months(now).filter { it in months || it in pages }
                .map { m -> merged[m] ?: remoteMonth(m, head).let { remote -> if (store.has(m)) remote.merge(store.read(m)) else remote } }
                .fold(MonthData(emptyList(), emptyList())) { a, b -> a.merge(b) }
            file("statistik.md", TripStats.page(stats, now))
            file("README.md", TripReport.readme((pages + months).distinct()))
        }

        val tree = json("POST", "/git/trees", "Dateien schreiben", JSONObject().put("base_tree", baseTree).put("tree", files)).getString("sha")
        val commit = json("POST", "/git/commits", "Commit schreiben", JSONObject()
            .put("message", "Protokoll ergänzt")
            .put("tree", tree)
            .put("parents", JSONArray().put(head))).getString("sha")
        val r = http("PATCH", "/repos/$repo/git/refs/heads/${encPath(branch)}", JSON, JSONObject().put("sha", commit).put("force", false).toString())
        if (r.code == 409) return null
        if (r.code == 422) {
            if (r.body.contains("fast forward", ignoreCase = true)) return null
            val current = try {
                val ref = http("GET", "/repos/$repo/git/ref/heads/${encPath(branch)}", JSON, null)
                if (ref.code in 200..299) JSONObject(ref.body).getJSONObject("object").getString("sha") else null
            } catch (_: Exception) {
                null
            }
            if (current != null && current != head) return null
            fail("Branch aktualisieren", r)
        }
        if (r.code !in 200..299) fail("Branch aktualisieren", r)
        return merged
    }

    private fun remoteMonth(m: String, ref: String) = MonthData(
        TripCsv.parseTrips(remote("daten/fahrten-$m.csv", ref)),
        TripCsv.parseCoverage(remote("daten/beobachtung-$m.csv", ref)),
        TripCsv.parseNotices(remote("daten/stoerungen-$m.csv", ref)),
    )

    private fun head(branch: String): String {
        val r = http("GET", "/repos/$repo/git/ref/heads/${encPath(branch)}", JSON, null)
        if (r.code in 200..299) return JSONObject(r.body).getJSONObject("object").getString("sha")
        // Ganz leeres Repo (ohne README angelegt): ersten Commit erzeugen
        if (r.code != 409 && r.code != 404) fail("Branch lesen", r)
        val readme = base64("# Verspätungsprotokoll\n".toByteArray(Charsets.UTF_8))
        return json("PUT", "/contents/README.md", "Repo vorbereiten", JSONObject()
            .put("message", "Protokoll angelegt").put("content", readme).put("branch", branch))
            .getJSONObject("commit").getString("sha")
    }

    private fun remote(path: String, ref: String): String {
        val r = http("GET", "/repos/$repo/contents/${encPath(path)}?ref=${encSegment(ref)}", RAW, null)
        if (r.code == 404) return ""
        // Ohne den bisherigen Stand nicht weitermachen, sonst gingen Einträge verloren
        if (r.code !in 200..299) fail("bisheriges Protokoll lesen", r)
        return r.body
    }
}
