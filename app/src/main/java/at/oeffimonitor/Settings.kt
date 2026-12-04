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

    var nightDim: Boolean
        get() = p.getBoolean("nightDim", true)
        set(v) = p.edit().putBoolean("nightDim", v).apply()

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
