package at.oeffimonitor

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLException

/**
 * Verspätungsprotokoll: schreibt aus den ohnehin laufenden Abfragen mit und überträgt es
 * stündlich in ein privates GitHub-Repo, sobald Repo und Schlüssel eingetragen sind.
 * Ohne Eintrag bleibt alles am Gerät. Fehler hier dürfen die Anzeige nie stören.
 */
object DelayLog {
    private const val PREFS = "delaylog"
    private const val KEY_ALIAS = "delaylog_token_key"
    private const val KEY_TOKEN_PLAIN = "token"
    private const val KEY_TOKEN_ENC = "tokenEnc"
    private const val KEY_RECORD_ERROR = "recordError"
    private const val KEY_UPLOAD_ERROR = "uploadError"
    private const val KEY_LEGACY_ERROR = "error"
    private const val UPLOAD_INTERVAL_MS = 60 * 60_000L
    private const val RETRY_INTERVAL_MS = 10 * 60_000L
    private const val COVERAGE_INTERVAL_MS = 5 * 60_000L

    private val tracker = TripTracker { rbl, line, now -> Timetable.minutesAround(rbl, line, now) }
    private var store: TripStore? = null
    private var lastSelection: Map<Int, Set<String>>? = null
    private var lastLines: Set<String> = emptySet()
    private var coverageSaved: Coverage? = null
    private val uploader = Executors.newSingleThreadExecutor()
    private val uploading = AtomicBoolean(false)
    private val configGen = AtomicInteger(0)
    private val tokenLock = Any()
    @Volatile private var keyStoreBroken = false
    @Volatile private var hasRecordError = true
    /** Erste Übertragung bald nach dem Start, danach stündlich. */
    @Volatile private var nextUpload = SystemClock.elapsedRealtime() + 3 * 60_000L

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized private fun store(c: Context): TripStore =
        store ?: TripStore(File(c.filesDir, "protokoll")).also { store = it }

    private fun keyStoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun saveToken(editor: SharedPreferences.Editor, token: String) {
        if (token.isEmpty()) {
            editor.remove(KEY_TOKEN_PLAIN).remove(KEY_TOKEN_ENC)
            return
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keyStoreKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            val packed = byteArrayOf(iv.size.toByte()) + iv + ct
            editor.putString(KEY_TOKEN_ENC, Base64.encodeToString(packed, Base64.NO_WRAP))
                .remove(KEY_TOKEN_PLAIN)
            keyStoreBroken = false
        } catch (_: Exception) {
            // Fallback für ältere Android-7-Geräte mit fehlerhaftem KeyStore
            keyStoreBroken = true
            editor.putString(KEY_TOKEN_PLAIN, token).remove(KEY_TOKEN_ENC)
        }
    }

    private fun readToken(c: Context): String {
        val p = prefs(c)
        synchronized(tokenLock) {
            val enc = p.getString(KEY_TOKEN_ENC, null)
            if (!enc.isNullOrEmpty()) {
                return try {
                    val raw = Base64.decode(enc, Base64.NO_WRAP)
                    if (raw.size < 2) return ""
                    val ivLen = raw[0].toInt() and 0xFF
                    if (ivLen !in 12..16 || raw.size <= 1 + ivLen) return ""
                    val iv = raw.copyOfRange(1, 1 + ivLen)
                    val ct = raw.copyOfRange(1 + ivLen, raw.size)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, keyStoreKey(), GCMParameterSpec(128, iv))
                    String(cipher.doFinal(ct), Charsets.UTF_8)
                } catch (_: Exception) {
                    ""
                }
            }
            val legacy = p.getString(KEY_TOKEN_PLAIN, null).orEmpty()
            if (legacy.isNotEmpty() && !keyStoreBroken) {
                // Vorhandenen Klartext-Schlüssel transparent verschlüsselt ablegen
                val e = p.edit()
                saveToken(e, legacy)
                e.apply()
            }
            return legacy
        }
    }

    fun isValidRepo(repo: String): Boolean = TripUpload.REPO_NAME.matches(repo.trim())

    fun repo(c: Context): String = prefs(c).getString("repo", null)
        ?: (BuildConfig.UPDATE_REPO.substringBefore('/') + "/oeffi-protokoll")

    fun hasToken(c: Context): Boolean {
        val p = prefs(c)
        return !p.getString(KEY_TOKEN_ENC, null).isNullOrEmpty() || !p.getString(KEY_TOKEN_PLAIN, null).isNullOrEmpty()
    }

    /** [token] null = bisherigen Schlüssel behalten, leer = löschen. */
    fun configure(c: Context, repo: String, token: String?) {
        val trimmedRepo = repo.trim()
        val repoChanged: Boolean
        synchronized(tokenLock) {
            repoChanged = trimmedRepo != repo(c)
            val e = prefs(c).edit().putString("repo", trimmedRepo)
            if (token != null) {
                saveToken(e, token.trim())
                e.remove("tokenExpires")
            }
            e.remove(KEY_UPLOAD_ERROR).remove(KEY_LEGACY_ERROR).apply()
            configGen.incrementAndGet()
            nextUpload = 0L
        }
        if (repoChanged) {
            val appCtx = c.applicationContext
            uploader.execute {
                try { store(appCtx).markAllDirty() } catch (_: Exception) { }
            }
        }
    }

    fun problem(c: Context): String? {
        val p = prefs(c)
        val uploadErr = if (hasToken(c)) p.getString(KEY_UPLOAD_ERROR, null) ?: p.getString(KEY_LEGACY_ERROR, null) else null
        return uploadErr ?: p.getString(KEY_RECORD_ERROR, null)
    }

    fun status(c: Context): String {
        if (!hasToken(c)) {
            return "Wird nur am Tablet gespeichert, kein Schlüssel eingetragen." +
                (problem(c)?.let { "\nFehler: $it" } ?: "")
        }
        val last = prefs(c).getLong("uploadedAt", 0L)
        val time = SimpleDateFormat("dd.MM., HH:mm", Locale("de", "AT")).apply { timeZone = TimeZone.getTimeZone("Europe/Vienna") }
        val sent = if (last == 0L) "Noch nichts übertragen." else "Zuletzt übertragen am ${time.format(last)}."
        return sent + (problem(c)?.let { "\nFehler: $it" } ?: "") + (expiryWarning(c, System.currentTimeMillis())?.let { "\n$it" } ?: "")
    }

    /** Läuft im Abfrage-Thread, nach jeder erfolgreichen Abfrage. */
    @Synchronized fun record(context: Context, r: MonitorResult, selection: Map<Int, Set<String>>, lines: Set<String>) {
        val c = context.applicationContext
        try {
            val now = r.fetchedAt + r.clockOffset
            val s = store(c)
            if (selection != lastSelection) {
                tracker.coverage?.let { s.addCoverage(it) }
                s.addNotices(tracker.notices(lastLines))
                tracker.reset()
                lastSelection = selection
                coverageSaved = null
            }
            lastLines = lines
            val before = tracker.coverage
            tracker.ingest(r.boards, r.trafficInfos, now).forEach { s.add(it) }
            val cov = tracker.coverage ?: return
            // Neuer Zeitraum nach einer Lücke: das Ende des alten noch festhalten
            if (before != null && before.from != cov.from) { s.addCoverage(before); coverageSaved = null }
            val saved = coverageSaved
            if (saved == null || cov.to - saved.to >= COVERAGE_INTERVAL_MS) {
                s.addCoverage(cov)
                s.addNotices(tracker.notices(lines))
                coverageSaved = cov
            }
            if (hasRecordError) {
                hasRecordError = false
                prefs(c).edit().remove(KEY_RECORD_ERROR).apply()
            }
        } catch (e: Exception) {
            hasRecordError = true
            prefs(c).edit().putString(KEY_RECORD_ERROR, "Aufzeichnen fehlgeschlagen: ${e.javaClass.simpleName}").apply()
        }
    }

    /** Stündlich, auch ohne Live-Daten: Gerade dann ist der Zustand des Tablets interessant. */
    fun uploadIfDue(c: Context, now: Long) {
        if (SystemClock.elapsedRealtime() >= nextUpload && hasToken(c)) upload(c, now)
    }

    /** Hinweis zwei Wochen, bevor der Schlüssel abläuft, sonst null. */
    fun expiryWarning(c: Context, now: Long): String? =
        if (hasToken(c)) TripUpload.expiryWarning(prefs(c).getLong("tokenExpires", 0L), now) else null

    /** Überträgt im Hintergrund; [onDone] läuft danach im Hintergrund-Thread. */
    fun upload(context: Context, now: Long, onDone: (() -> Unit)? = null): Boolean {
        val c = context.applicationContext
        if (!uploading.compareAndSet(false, true)) return false
        val gen = configGen.get()
        nextUpload = SystemClock.elapsedRealtime() + UPLOAD_INTERVAL_MS
        uploader.execute {
            var up: TripUpload? = null
            try {
                if (configGen.get() != gen) return@execute
                val repo = repo(c)
                if (!TripUpload.REPO_NAME.matches(repo)) throw UploadException("Repo bitte als „Name/Repo“ eintragen")
                val token = readToken(c)
                if (token.isEmpty()) throw UploadException("Schlüssel konnte nicht gelesen werden, bitte neu eintragen")
                val uploaderClient = TripUpload(repo, TripUpload.connection(token)).also { up = it }
                uploaderClient.upload(store(c), now) { TabletStatus.collect(c, uploaderClient.tokenExpires).page(now) }
                if (configGen.get() == gen) {
                    prefs(c).edit()
                        .putLong("uploadedAt", now)
                        .putLong("tokenExpires", uploaderClient.tokenExpires)
                        .remove(KEY_UPLOAD_ERROR)
                        .remove(KEY_LEGACY_ERROR)
                        .apply()
                }
            } catch (e: Exception) {
                // Nur eigene Texte zeigen: Meldungen der Netzwerkschicht könnten Kopfzeilen samt Schlüssel enthalten
                val text = when (e) {
                    is UploadException -> e.message
                    is UnknownHostException -> "GitHub nicht erreichbar (DNS)"
                    is SocketTimeoutException -> "Zeitüberschreitung bei GitHub"
                    is SSLException -> "sichere Verbindung zu GitHub fehlgeschlagen"
                    else -> "keine Verbindung zu GitHub (${e.javaClass.simpleName})"
                }
                if (configGen.get() == gen) {
                    val edit = prefs(c).edit().putString(KEY_UPLOAD_ERROR, text).remove(KEY_LEGACY_ERROR)
                    val expires = up?.tokenExpires ?: 0L
                    if (expires > 0L) edit.putLong("tokenExpires", expires)
                    edit.apply()
                    nextUpload = SystemClock.elapsedRealtime() + RETRY_INTERVAL_MS
                }
            } finally {
                uploading.set(false)
                onDone?.invoke()
            }
        }
        return true
    }
}
