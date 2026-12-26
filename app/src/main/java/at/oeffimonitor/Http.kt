package at.oeffimonitor

import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gesamtfrist für HTTP-Aufrufe. readTimeout gilt nur für die Pause zwischen zwei Paketen: Eine
 * tröpfelnde Verbindung hielte ihren Thread sonst beliebig lange auf, und weil immer nur eine
 * Abfrage gleichzeitig läuft, käme danach keine mehr dran (keine Abfahrten, keine Updates).
 */
object Http {
    private val timer = Executors.newScheduledThreadPool(2) { r -> Thread(r, "http-frist").apply { isDaemon = true } }

    /** Führt [block] aus und trennt die Verbindung danach, spätestens aber nach [limitMs]. */
    fun <T> use(conn: HttpURLConnection, limitMs: Long, block: (HttpURLConnection) -> T): T {
        val expired = AtomicBoolean(false)
        val limit = timer.schedule({ expired.set(true); conn.disconnect() }, limitMs, TimeUnit.MILLISECONDS)
        fun timeout(e: Exception? = null) = IOException("Zeitüberschreitung nach ${limitMs / 1000} s", e)
        return try {
            val result = block(conn)
            // Nach dem Trennen könnte die Antwort unvollständig sein
            if (expired.get()) throw timeout()
            result
        } catch (e: Exception) {
            throw if (expired.get()) timeout(e) else e
        } finally {
            limit.cancel(false)
            conn.disconnect()
        }
    }
}
