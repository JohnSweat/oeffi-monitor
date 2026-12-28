package at.oeffimonitor

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gesamtfrist für HTTP-Aufrufe. readTimeout gilt nur für die Pause zwischen zwei Paketen: Eine
 * tröpfelnde Verbindung hielte ihren Thread sonst beliebig lange auf, und weil immer nur eine
 * Abfrage gleichzeitig läuft, käme danach keine mehr dran (keine Abfahrten, keine Updates).
 */
object Http {
    private const val STATE_RUNNING = 0
    private const val STATE_FINISHED = 1
    private const val STATE_EXPIRED = 2
    private const val HARD_DISCONNECT_GRACE_MS = 250L

    private data class Deadline(val untilNs: Long, val limitMs: Long)

    private val currentDeadline = ThreadLocal<Deadline?>()

    private val timer = ScheduledThreadPoolExecutor(4) { r ->
        Thread(r, "http-frist").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private val disconnector = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "http-disconnect").apply { isDaemon = true }
    }

    private fun timeoutException(limitMs: Long, cause: Exception? = null): IOException {
        val dur = if (limitMs < 1000) "$limitMs ms" else "${limitMs / 1000} s"
        return IOException("Zeitüberschreitung nach $dur", cause)
    }

    /** Führt [block] aus und trennt die Verbindung danach, spätestens aber nach [limitMs]. */
    fun <T> use(conn: HttpURLConnection, limitMs: Long, block: (HttpURLConnection) -> T): T {
        val safeLimitMs = limitMs.coerceAtLeast(1L)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(safeLimitMs)
        val prevDeadline = currentDeadline.get()
        currentDeadline.set(Deadline(deadlineNs, safeLimitMs))

        // readTimeout begrenzen, damit selbst ein komplett stummer Server spätestens bei Fristende weckt.
        try {
            val capped = safeLimitMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (conn.readTimeout <= 0 || conn.readTimeout > capped) conn.readTimeout = capped
            if (conn.connectTimeout <= 0 || conn.connectTimeout > capped) conn.connectTimeout = capped
        } catch (_: IllegalStateException) {
            // Bereits verbunden; dann greifen Deadline und Fallback-Timer
        }

        val state = AtomicInteger(STATE_RUNNING)
        val hardDelayMs = safeLimitMs + HARD_DISCONNECT_GRACE_MS
        val limit = timer.schedule({
            if (state.compareAndSet(STATE_RUNNING, STATE_EXPIRED)) {
                disconnector.execute {
                    try { conn.disconnect() } catch (_: Exception) {}
                }
            }
        }, hardDelayMs, TimeUnit.MILLISECONDS)

        var timedOut = false
        var value: T? = null
        try {
            value = block(conn)
            limit.cancel(false)
            if (!state.compareAndSet(STATE_RUNNING, STATE_FINISHED) || System.nanoTime() >= deadlineNs) {
                timedOut = true
            }
        } catch (e: Exception) {
            limit.cancel(false)
            val wasExpired = state.get() == STATE_EXPIRED || System.nanoTime() >= deadlineNs
            state.compareAndSet(STATE_RUNNING, STATE_FINISHED)
            throw if (wasExpired) timeoutException(safeLimitMs, e) else e
        } finally {
            state.compareAndSet(STATE_RUNNING, STATE_FINISHED)
            limit.cancel(false)
            currentDeadline.set(prevDeadline)
            try { conn.disconnect() } catch (_: Exception) {}
        }
        if (timedOut) throw timeoutException(safeLimitMs)
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /** Kopiert höchstens [maxBytes] Bytes von [input] nach [output]; wirft sonst [IOException]. */
    fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        require(maxBytes >= 0L) { "maxBytes muss >= 0 sein" }
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            currentDeadline.get()?.let { d ->
                if (System.nanoTime() >= d.untilNs) throw timeoutException(d.limitMs)
            }
            val n = input.read(buf)
            currentDeadline.get()?.let { d ->
                if (System.nanoTime() >= d.untilNs) throw timeoutException(d.limitMs)
            }
            if (n < 0) break
            if (n == 0) continue
            if (n > maxBytes - total) {
                throw IOException("Antwort zu groß (mehr als $maxBytes Bytes)")
            }
            output.write(buf, 0, n)
            total += n
        }
        return total
    }

    /** Liest einen Stream als UTF-8-Text bis höchstens [maxBytes] Bytes; wirft sonst [IOException]. */
    fun readTextBounded(stream: InputStream, maxBytes: Long): String {
        val out = ByteArrayOutputStream()
        stream.use { copyBounded(it, out, maxBytes) }
        return out.toString(Charsets.UTF_8.name())
    }
}
