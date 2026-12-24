package at.oeffimonitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import kotlin.math.abs

/**
 * Erinnerung zum Losgehen für eine einzelne Fahrt. Die Fahrt wird an ihrer Planzeit wiedererkannt
 * (die bleibt gleich), [time] folgt bei jeder Abfrage der Echtzeit samt Verspätung.
 */
data class Reminder(
    val rbl: Int,
    val line: String,
    val towards: String,
    val planned: Long,
    val time: Long,
    val realtime: Boolean,
    /** Gehzeit in Minuten */
    val walk: Int,
    /** Wann die Wiener Linien diese Fahrt zuletzt gemeldet haben (Serverzeit). */
    val seenAt: Long,
) {
    /**
     * Ab hier zeigt auch die Tafel „Jetzt losgehen“: eine Minute vor dem spätesten Zeitpunkt,
     * zu dem man mit der eingestellten Gehzeit noch zur Abfahrt kommt.
     */
    val dueAt: Long get() = MonitorUi.leaveAt(time, walk) - 60_000L

    fun matches(b: LineBoard, d: Departure): Boolean =
        b.rbl == rbl && b.line == line && abs(d.planned - planned) < 30_000L

    /** Stand der letzten Abfrage übernehmen. Wird die Fahrt nicht mehr gemeldet, bleibt der alte Stand. */
    fun updatedFrom(r: MonitorResult): Reminder {
        for (b in r.boards) for (d in b.departures) if (matches(b, d)) {
            return copy(time = d.time, realtime = d.realtime, towards = d.towards, seenAt = r.fetchedAt + r.clockOffset)
        }
        return this
    }

    fun encode(): String = listOf(rbl, planned, time, realtime, walk, seenAt, line, towards).joinToString("\t")

    companion object {
        fun of(b: LineBoard, d: Departure, walk: Int, seenAt: Long) =
            Reminder(b.rbl, b.line, d.towards, d.planned, d.time, d.realtime, walk, seenAt)

        fun decode(s: String?): Reminder? {
            val p = s?.split('\t', limit = 8) ?: return null
            if (p.size < 8) return null
            return Reminder(
                rbl = p[0].toIntOrNull() ?: return null,
                planned = p[1].toLongOrNull() ?: return null,
                time = p[2].toLongOrNull() ?: return null,
                realtime = p[3].toBoolean(),
                walk = p[4].toIntOrNull() ?: return null,
                seenAt = p[5].toLongOrNull() ?: return null,
                line = p[6],
                towards = p[7],
            )
        }
    }
}

/**
 * Zweiter Weg neben dem Sekundentakt der Anzeige: Steht die App gerade nicht vorne oder schläft
 * das Tablet, holt der Android-Wecker sie zur Losgehzeit nach vorne.
 */
object ReminderAlarm {
    const val EXTRA = "reminder"

    private fun intent(context: Context) = PendingIntent.getActivity(
        context, 1,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA, true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** @param at Gerätezeit in ms, null = kein Wecker */
    fun set(context: Context, at: Long?) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            if (at == null) am.cancel(intent(context))
            else am.setAlarmClock(AlarmManager.AlarmClockInfo(at, null), intent(context))
        } catch (_: Exception) {
            // Ab Android 12 ohne Wecker-Erlaubnis: dann bleibt der Sekundentakt der Anzeige
        }
    }
}

/** Wiederholter Doppelton über die Wecker-Lautstärke, höchstens [MAX_MS] lang. */
class ReminderTone {
    companion object {
        private const val EVERY_MS = 1_500L
        const val MAX_MS = 30_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var generator: ToneGenerator? = null
    val playing: Boolean get() = remaining > 0
    private var remaining = 0

    private val beep = object : Runnable {
        override fun run() {
            if (remaining <= 0) { stop(); return }
            remaining--
            try { generator?.startTone(ToneGenerator.TONE_PROP_BEEP2) } catch (_: RuntimeException) {}
            handler.postDelayed(this, EVERY_MS)
        }
    }

    fun start(durationMs: Long = MAX_MS) {
        stop()
        // ToneGenerator wirft, wenn das Gerät gerade keinen Tonkanal frei hat: dann nur Anzeige
        generator = try { ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME) } catch (_: RuntimeException) { null }
        remaining = (durationMs / EVERY_MS).toInt().coerceAtLeast(1)
        beep.run()
    }

    fun stop() {
        handler.removeCallbacks(beep)
        remaining = 0
        generator?.release()
        generator = null
    }
}
