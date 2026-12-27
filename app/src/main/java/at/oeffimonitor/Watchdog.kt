package at.oeffimonitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * Holt die App zurück, wenn sie nicht mehr läuft: nach einem Absturz, wenn Android sie beendet hat
 * oder wenn jemand sie mit der Home-Taste verlassen hat. Abfragen, Aufzeichnung und Updates laufen
 * nur, solange die Anzeige vorne ist. Mit aktivem Kiosk startet Android sie selbst neu, bei
 * pausiertem nicht. Der Wecker liegt bei Android und übersteht deshalb auch einen Absturz.
 */
object Watchdog {
    private const val EVERY_MS = 10 * 60_000L
    /** Ohne Lebenszeichen seit so langer Zeit gilt die Anzeige als weg. */
    private const val SILENT_MS = 5 * 60_000L

    /** Letzter Sekundentakt der Anzeige (elapsedRealtime), 0 = in diesem Prozess noch keiner. */
    @Volatile private var lastTick = 0L

    fun tick() { lastTick = SystemClock.elapsedRealtime() }

    fun isSilent(lastTick: Long, now: Long) = lastTick == 0L || now - lastTick > SILENT_MS

    fun schedule(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            context, 2, Intent(context, WatchdogReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + EVERY_MS, pi)
    }

    fun check(context: Context) {
        if (!isSilent(lastTick, SystemClock.elapsedRealtime())) return
        try {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(MainActivity.EXTRA_STANDBY, true)
            )
        } catch (e: Exception) {
            Log.w("Watchdog", "Activity-Start fehlgeschlagen", e)
        }
    }
}

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Watchdog.schedule(context)
        Watchdog.check(context)
    }
}
