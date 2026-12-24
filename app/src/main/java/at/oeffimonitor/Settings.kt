package at.oeffimonitor

import android.content.Context

/**
 * Einstellungen der App. Die Haltestellen werden bewusst nicht im Code hinterlegt, sondern
 * einmal am Tablet ausgewählt (lange auf die Uhr drücken) und nur dort gespeichert.
 * RBL-Nummern stehen in der Haltepunkte-Liste der Wiener Linien (wienerlinien-ogd-haltepunkte.csv,
 * Spalte StopID). Pro Haltestelle gibt es meist eine Nummer je Fahrtrichtung.
 */
class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    companion object {
        const val REFRESH_SECONDS = 20
    }

    /**
     * Gewählte Haltepunkte: RBL-Nummer → Linien, die dort angezeigt werden (leer = alle Linien).
     * Reihenfolge = Reihenfolge der Tafeln. Gespeichert als "4120:U1;147:13A|N25;1234:".
     */
    var selection: LinkedHashMap<Int, Set<String>>
        get() {
            val raw = p.getString("selection", null)
            val map = LinkedHashMap<Int, Set<String>>()
            if (raw == null) {
                // Übernahme aus Version 1.0.x: RBL-Liste + gemeinsamer Linienfilter
                val oldLines = parseLines(p.getString("lines", null))
                parseInts(p.getString("rbls", null)).forEach { map[it] = oldLines }
                return map
            }
            for (entry in raw.split(';')) {
                val parts = entry.split(':')
                val rbl = parts[0].trim().toIntOrNull() ?: continue
                map[rbl] = parseLines(parts.getOrNull(1)?.replace('|', ','))
            }
            return map
        }
        set(v) {
            p.edit()
                .putString("selection", v.entries.joinToString(";") { (rbl, lines) -> "$rbl:" + lines.joinToString("|") })
                .putString("rbls", v.keys.joinToString(", "))
                .remove("lines")
                .apply()
        }

    /** Leere Liste = noch nicht eingerichtet. */
    val rbls: List<Int> get() = selection.keys.toList()

    /** Soll Linie [line] am Haltepunkt [rbl] angezeigt werden? */
    fun shows(sel: Map<Int, Set<String>>, rbl: Int, line: String): Boolean {
        val lines = sel[rbl] ?: return false
        return lines.isEmpty() || line.uppercase() in lines
    }

    /** Nachtmodus an/aus (Schlüssel aus Version 1.0.x übernommen). */
    var nightDim: Boolean
        get() = p.getBoolean("nightDim", true)
        set(v) = p.edit().putBoolean("nightDim", v).apply()

    /** Nachtmodus von … bis … Uhr (volle Stunden, Wiener Zeit). */
    var nightFrom: Int
        get() = p.getInt("nightFrom", 23)
        set(v) = p.edit().putInt("nightFrom", v).apply()
    var nightTo: Int
        get() = p.getInt("nightTo", 6)
        set(v) = p.edit().putInt("nightTo", v).apply()

    /** Nachts ganz schwarz statt nur gedimmt. */
    var nightBlack: Boolean
        get() = p.getBoolean("nightBlack", true)
        set(v) = p.edit().putBoolean("nightBlack", v).apply()

    /** Auch dunkel, wenn in der nächsten Stunde nichts mehr fährt. */
    var darkWhenNoDepartures: Boolean
        get() = p.getBoolean("darkNoDeps", false)
        set(v) = p.edit().putBoolean("darkNoDeps", v).apply()

    /**
     * Bildschirm nach so vielen Minuten ohne Berührung ausschalten (schwarz, Beleuchtung auf
     * Minimum); Antippen schaltet ihn wieder ein. 0 = nie.
     */
    var screenOffMinutes: Int
        get() = p.getInt("screenOffMin", 1)
        set(v) = p.edit().putInt("screenOffMin", v).apply()

    var weatherEnabled: Boolean
        get() = p.getBoolean("weather", true)
        set(v) = p.edit().putBoolean("weather", v).apply()

    /** Gehzeit zur Haltestelle in Minuten je RBL-Nummer. Gespeichert als "4120:5;147:3". */
    var walkMinutes: Map<Int, Int>
        get() = p.getString("walk", null).orEmpty().split(';').mapNotNull { e ->
            val parts = e.split(':')
            val rbl = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return@mapNotNull null
            val min = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return@mapNotNull null
            rbl to min
        }.toMap()
        set(v) = p.edit().putString("walk", v.filterValues { it > 0 }.entries.joinToString(";") { "${it.key}:${it.value}" }).apply()

    /** Scharf gestellte Erinnerung zum Losgehen; übersteht Neustart und Update. */
    var reminder: Reminder?
        get() = Reminder.decode(p.getString("reminder", null))
        set(v) = p.edit().putString("reminder", v?.encode()).apply()

    /** Liegt Stunde [hour] im Nachtfenster? Fenster über Mitternacht (23–6) werden unterstützt. */
    fun isNightHour(hour: Int): Boolean {
        val from = nightFrom
        val to = nightTo
        return when {
            from == to -> false
            from < to -> hour in from until to
            else -> hour >= from || hour < to
        }
    }

    /** Bildschirm anheften ohne Device Owner (Android fragt dann einmal nach). */
    var pinScreen: Boolean
        get() = p.getBoolean("pinScreen", false)
        set(v) = p.edit().putBoolean("pinScreen", v).apply()

    var kioskPaused: Boolean
        get() = p.getBoolean("kioskPaused", false)
        set(v) = p.edit().putBoolean("kioskPaused", v).apply()

    fun parseInts(s: String?): List<Int> =
        s.orEmpty().split(',', ';', ' ').mapNotNull { it.trim().toIntOrNull() }.distinct()

    fun parseLines(s: String?): Set<String> =
        s.orEmpty().split(',', ';', ' ').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
}
