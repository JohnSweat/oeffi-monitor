package at.oeffimonitor

import android.content.Context
import java.text.Normalizer
import java.util.Collections
import java.util.Locale

/** Ein Haltepunkt: eine Linie in eine Richtung an einer Station. */
data class Platform(val rbl: Int, val line: String, val towards: String)

data class Station(
    val name: String,
    val municipality: String,
    val platforms: List<Platform>,
    val lat: Double? = null,
    val lon: Double? = null,
) {
    val label: String get() = if (municipality.isEmpty()) name else "$name ($municipality)"
    internal val norm: String = StopIndex.normalize(if (municipality.isEmpty()) name else "$name $municipality")
    internal val tokens: List<String> = norm.split(' ').filter { it.isNotEmpty() }
    internal val compact: String = norm.replace(" ", "")
}

/**
 * Alle Haltestellen der Wiener Linien (aus assets/stops.tsv, erzeugt von tools/gen_stops.py
 * aus den offenen Daten der Wiener Linien) mit fehlertoleranter Suche.
 */
object StopIndex {
    private val COMBINING_MARKS = Regex("\\p{M}+")
    private val STR_ABBR = Regex("str\\.(\\s|$)")
    private val PL_ABBR = Regex("pl\\.(\\s|$)")
    private val NON_ALNUM = Regex("[^a-z0-9]+")

    @Volatile private var stations: List<Station>? = null
    @Volatile private var byRbl: Map<Int, Pair<Station, List<Platform>>> = emptyMap()

    fun load(context: Context): List<Station> {
        stations?.let { return it }
        synchronized(this) {
            stations?.let { return it }
            val list = ArrayList<Station>(2000)
            var name: String? = null
            var muni = ""
            var lat: Double? = null
            var lon: Double? = null
            var plats = ArrayList<Platform>()
            fun flush() {
                val n = name ?: return
                if (plats.isNotEmpty()) list += Station(n, muni, Collections.unmodifiableList(plats), lat, lon)
            }
            context.assets.open("stops.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val f = line.split('\t')
                    when (f.getOrNull(0)) {
                        "S" -> {
                            flush()
                            name = f.getOrNull(1).orEmpty()
                            muni = f.getOrNull(2).orEmpty()
                            lat = f.getOrNull(3)?.toDoubleOrNull()
                            lon = f.getOrNull(4)?.toDoubleOrNull()
                            plats = ArrayList()
                        }
                        "P" -> {
                            val rbl = f.getOrNull(1)?.toIntOrNull() ?: continue
                            plats += Platform(rbl, f.getOrNull(2).orEmpty(), f.getOrNull(3).orEmpty())
                        }
                    }
                }
            }
            flush()
            val mutable = HashMap<Int, Pair<Station, MutableList<Platform>>>()
            for (s in list) {
                for (p in s.platforms) {
                    val entry = mutable.getOrPut(p.rbl) { s to ArrayList() }
                    if (entry.first === s) {
                        entry.second += p
                    }
                }
            }
            byRbl = mutable.mapValues { (_, pair) -> pair.first to Collections.unmodifiableList(ArrayList(pair.second)) }
            val frozen = Collections.unmodifiableList(list)
            stations = frozen
            return frozen
        }
    }

    /** Station und Linien zu einer RBL-Nummer, oder null, wenn unbekannt. */
    fun lookup(context: Context, rbl: Int): Pair<Station, List<Platform>>? {
        load(context)
        return byRbl[rbl]
    }

    /** Kleinbuchstaben, Umlaute ausgeschrieben, Akzente und Satzzeichen weg, "str." -> "strasse". */
    fun normalize(s: String): String {
        var t = s.lowercase(Locale.GERMAN)
            .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss")
        t = Normalizer.normalize(t, Normalizer.Form.NFD).replace(COMBINING_MARKS, "")
        t = t.replace(STR_ABBR, "strasse ").replace(PL_ABBR, "platz ")
        return t.replace(NON_ALNUM, " ").trim()
    }

    /** Erlaubte Tippfehler je nach Wortlänge. */
    private fun allowed(len: Int) = when {
        len <= 3 -> 0
        len <= 5 -> 1
        len <= 8 -> 2
        else -> 3
    }

    /**
     * Editierdistanz mit Vertauschung benachbarter Zeichen (OSA), z. B. "nussdrof" →
     * "nussdorf" = 1. Bricht ab, sobald [max] sicher überschritten ist.
     */
    fun distance(a: String, b: String, max: Int): Int {
        if (max < 0) return Int.MAX_VALUE
        val exceeded = if (max == Int.MAX_VALUE) Int.MAX_VALUE else max + 1
        if (kotlin.math.abs(a.length - b.length) > max) return exceeded
        val n = a.length
        val m = b.length
        var prev2 = IntArray(m + 1)
        var prev = IntArray(m + 1) { it }
        var cur = IntArray(m + 1)
        for (i in 1..n) {
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var v = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = minOf(v, prev2[j - 2] + 1)
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > max) return exceeded
            val t = prev2; prev2 = prev; prev = cur; cur = t
        }
        return prev[m]
    }

    /** Kosten, um ein Suchwort auf ein Wort des Namens abzubilden (auch als Wortanfang). */
    private fun wordCost(q: String, word: String): Int {
        if (word.startsWith(q)) return 0
        val max = allowed(q.length)
        if (max == 0) return Int.MAX_VALUE
        val full = distance(q, word, max)
        // Wortanfang mit Tippfehler: "stefans" passt auf "stephansplatz"
        val prefix = if (word.length > q.length) distance(q, word.substring(0, q.length), max) else max + 1
        val best = minOf(full, prefix)
        return if (best <= max) best else Int.MAX_VALUE
    }

    /** Je kleiner, desto besser; null = passt nicht. */
    private fun score(query: String, qTokens: List<String>, s: Station): Int? {
        if (s.norm == query) return 0
        if (s.norm.startsWith(query)) return 1
        val idx = s.norm.indexOf(query)
        if (idx >= 0) return 2 + minOf(idx, 20)
        val qCompact = query.replace(" ", "")
        if (qCompact.length >= 4 && s.compact.contains(qCompact)) return 25
        var total = 0
        for (q in qTokens) {
            var best = Int.MAX_VALUE
            for (w in s.tokens) {
                val c = wordCost(q, w)
                if (c < best) best = c
                if (best == 0) break
            }
            if (best == Int.MAX_VALUE) {
                // ganzes Suchwort gegen den zusammengeschriebenen Namen ("schwedenpl")
                val c = if (qTokens.size == 1) wordCost(qCompact, s.compact) else Int.MAX_VALUE
                if (c == Int.MAX_VALUE) return null
                best = c
            }
            total += best
        }
        return 30 + total * 10 + (s.tokens.size - qTokens.size).coerceAtLeast(0)
    }

    /**
     * Sucht nach Name (fehlertolerant) oder RBL-Nummer.
     * @return Stationen, beste Treffer zuerst
     */
    fun search(context: Context, raw: String, limit: Int = 40): List<Station> {
        if (limit <= 0) return emptyList()
        val all = load(context)
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.all { it.isDigit() }) {
            val rbl = trimmed.toIntOrNull() ?: return emptyList()
            // exakte RBL zuerst, dann Nummern, die damit beginnen
            val exact = byRbl[rbl]?.first
            val starts = all.filter { s -> s !== exact && s.platforms.any { it.rbl.toString().startsWith(trimmed) } }
            return (listOfNotNull(exact) + starts).take(limit)
        }
        val query = normalize(trimmed)
        if (query.isEmpty()) return emptyList()
        val qTokens = query.split(' ').filter { it.isNotEmpty() }
        return all.asSequence()
            .mapNotNull { s -> score(query, qTokens, s)?.let { it to s } }
            .sortedWith(compareBy<Pair<Int, Station>>({ it.first }, { it.second.name.length }))
            .take(limit)
            .map { it.second }
            .toList()
    }
}
