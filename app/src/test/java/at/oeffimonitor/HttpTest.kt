package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import kotlin.concurrent.thread

class HttpTest {
    /** Schickt [head] und danach alle 50 ms ein Zeichen, bis der Client auflegt. */
    private fun server(head: String, drip: Boolean): URL {
        val s = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            s.accept().use { c ->
                val out = c.getOutputStream()
                try {
                    out.write(head.toByteArray()); out.flush()
                    while (drip) { out.write('x'.code); out.flush(); Thread.sleep(50) }
                } catch (_: IOException) {}
            }
            s.close()
        }
        return URL("http://127.0.0.1:${s.localPort}/")
    }

    private fun read(url: URL, limitMs: Long): String =
        Http.use(url.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection, limitMs) {
            Http.readTextBounded(it.inputStream, 1024L)
        }

    @Test fun liestNormaleAntwort() {
        assertEquals("ok", read(server("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok", drip = false), 5_000))
    }

    /** readTimeout gilt nur zwischen zwei Paketen: Eine tröpfelnde Antwort hielte die Abfrage sonst ewig auf. */
    @Test(timeout = 5_000) fun troepfelndeAntwortWirdAbgebrochen() {
        val start = System.nanoTime()
        try {
            read(server("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\n", drip = true), 300)
            fail()
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("Zeitüberschreitung"))
            assertTrue(e.message!!, e.message!!.contains("300 ms"))
        }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
    }

    @Test(timeout = 5_000) fun timeoutAb1000MsInSekunden() {
        try {
            read(server("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\n", drip = true), 1_000)
            fail()
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("1 s"))
        }
    }

    @Test fun boundedReadTextUndCopy() {
        val text = "Grüß Gott Wien"
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertEquals(text, Http.readTextBounded(ByteArrayInputStream(bytes), bytes.size.toLong()))

        val out = ByteArrayOutputStream()
        assertEquals(bytes.size.toLong(), Http.copyBounded(ByteArrayInputStream(bytes), out, bytes.size.toLong()))
        assertEquals(text, out.toString(Charsets.UTF_8.name()))

        try {
            Http.readTextBounded(ByteArrayInputStream(bytes), bytes.size.toLong() - 1L)
            fail("Erwartet IOException bei Überschreitung")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("zu groß"))
        }
    }
}
