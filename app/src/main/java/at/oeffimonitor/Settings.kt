package at.oeffimonitor

import android.content.Context

/**
 * Einstellungen der App. Die Haltestellen (RBL-Nummern) werden bewusst nicht im Code
 * hinterlegt, sondern einmal am Tablet eingetragen: lange auf die Uhr drücken.
 * RBL-Nummern stehen in der Haltepunkte-Liste der Wiener Linien (wienerlinien-ogd-haltepunkte.csv,
 * Spalte StopID). Pro Haltestelle gibt es meist eine Nummer je Fahrtrichtung.
 */
class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    companion object {
        const val REFRESH_SECONDS = 20
    }

    /** Leere Liste = noch nicht eingerichtet. */
    var rbls: List<Int>
        get() = parseInts(p.getString("rbls", null))
        set(v) = p.edit().putString("rbls", v.joinToString(", ")).apply()

    /** Leere Menge = alle Linien an den Haltepunkten anzeigen. */
    var lines: Set<String>
        get() = parseLines(p.getString("lines", null))
        set(v) = p.edit().putString("lines", v.joinToString(", ")).apply()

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
