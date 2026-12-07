package at.oeffimonitor

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Selbst-Update über WLAN: prüft das neueste GitHub-Release und installiert eine neuere
 * oeffi-monitor.apk. Als Device Owner geschieht das ohne Rückfrage, sonst fragt Android nach.
 *
 * Sicherheit: Android installiert ein Update nur, wenn es mit demselben Schlüssel signiert ist
 * wie die installierte App. Zusätzlich prüft die App Paketname, Version, Dateigröße und
 * Signatur selbst, bevor sie überhaupt eine Installation anstößt.
 */
object Updater {
    private const val ASSET = "oeffi-monitor.apk"
    private const val PREFS = "updater"
    /** Nach einer fehlgeschlagenen/abgelehnten Version so lange warten, bevor sie erneut versucht wird. */
    private const val RETRY_AFTER_FAILURE_MS = 24 * 60 * 60_000L
    private const val MAX_APK_BYTES = 50L * 1024 * 1024
    /** Spätestens nach dieser Zeit endet eine Suche mit Meldung, auch wenn das Netz hängt. */
    private const val DEADLINE_MS = 4 * 60_000L
    /** Kommt nach dem Installieren so lange keine Rückmeldung, gilt die Installation als gescheitert. */
    private const val INSTALL_TIMEOUT_MS = 10 * 60_000L

    /** Nummer der aktuellen Suche. Ältere (abgebrochene) Suchen dürfen den Status nicht mehr ändern. */
    @Volatile private var runId = 0
    /** Startzeit der laufenden Suche (elapsedRealtime), 0 = keine Suche aktiv. */
    @Volatile private var runningSince = 0L
    /** Offene Verbindung der laufenden Suche, damit der Abbruch einen hängenden Download beendet. */
    @Volatile private var activeConn: HttpURLConnection? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** true, solange eine Suche (Prüfen + Download) läuft. */
    fun isRunning(): Boolean = runningSince != 0L

    /**
     * SHA-256 des Zertifikats, mit dem die CI alle Releases signiert (öffentlich, steht in jeder APK).
     * Ist die installierte App anders signiert (z. B. lokal gebaut), kann Android kein Release
     * darüber installieren. Dann gar nicht erst nachfragen, sondern das klar anzeigen.
     */
    private const val RELEASE_CERT_SHA256 =
        "545672DB2E06DA9AF284519648259FF45A32B9A3CB2BEDDCCED7047F95FEA2B6"

    /** true = installierte App ist mit dem Release-Schlüssel signiert, null = unbekannt. */
    fun isReleaseSigned(context: Context): Boolean? = try {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        @Suppress("DEPRECATION")
        val sig = info.signatures?.firstOrNull()?.toByteArray()
        sig?.let {
            val hex = java.security.MessageDigest.getInstance("SHA-256").digest(it)
                .joinToString("") { b -> "%02X".format(b) }
            hex == RELEASE_CERT_SHA256.replace(" ", "")
        }
    } catch (_: Exception) { null }

    const val WRONG_KEY_HINT = "Diese Installation ist nicht mit dem Release-Schlüssel signiert " +
        "(vermutlich lokal gebaut). Updates sind so nicht möglich: App einmal per ADB deinstallieren " +
        "und die oeffi-monitor.apk aus dem GitHub-Release installieren."

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun currentVersionCode(context: Context): Int =
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode

    /** Version, die bereitliegt, aber eine Bestätigung am Tablet braucht (sonst null). */
    fun pendingTag(context: Context): String? = prefs(context).getString("pending", null)

    fun status(context: Context): String = prefs(context).getString("status", null) ?: "noch nicht geprüft"

    fun setStatus(context: Context, s: String) {
        val time = java.text.SimpleDateFormat("dd.MM. HH:mm", java.util.Locale.GERMAN)
            .apply { timeZone = java.util.TimeZone.getTimeZone("Europe/Vienna") }
            .format(java.util.Date())
        prefs(context).edit().putString("status", "$time: $s").apply()
    }

    /** Merkt sich eine Version, deren Installation fehlschlug oder abgelehnt wurde. */
    fun markFailed(context: Context, versionCode: Int) {
        prefs(context).edit()
            .putInt("failedCode", versionCode)
            .putLong("failedAt", System.currentTimeMillis())
            .apply()
    }

    private fun recentlyFailed(context: Context, versionCode: Int): Boolean {
        val p = prefs(context)
        return p.getInt("failedCode", -1) == versionCode &&
            System.currentTimeMillis() - p.getLong("failedAt", 0L) < RETRY_AFTER_FAILURE_MS
    }

    private fun isDeviceOwner(context: Context): Boolean =
        (context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager)
            .isDeviceOwnerApp(context.packageName)

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("User-Agent", "OeffiMonitor-Updater")
            activeConn = this
        }

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo?): Set<String>? =
        info?.signatures?.map { it.toCharsString() }?.toSet()?.takeIf { it.isNotEmpty() }

    /**
     * Startet eine Suche in einem eigenen Hintergrund-Thread. Jede Suche endet mit einer Meldung
     * im Status: Ergebnis, Fehler oder spätestens nach [DEADLINE_MS] „keine Antwort“.
     * @param interactive manuell aus den Einstellungen ausgelöst (ignoriert die Wartezeit nach Fehlern)
     * @param allowPrompt false, wenn Android keinen Bestätigungsdialog zeigen kann (Bildschirm angeheftet)
     * @return false, wenn bereits eine Suche läuft
     */
    fun start(context: Context, interactive: Boolean, allowPrompt: Boolean): Boolean {
        val ctx = context.applicationContext
        val id: Int
        synchronized(this) {
            if (isRunning()) {
                if (SystemClock.elapsedRealtime() - runningSince < DEADLINE_MS) return false
                // Sollte der Wächter nicht gegriffen haben: hängende Suche verwerfen
                abort(ctx, runId)
            }
            id = ++runId
            runningSince = SystemClock.elapsedRealtime()
        }
        if (interactive) setStatus(ctx, "suche nach Update …")
        // Eigener Thread statt Executor: Eine hängende Suche (z. B. DNS ohne Antwort) blockiert
        // so nie die nächste.
        val worker = Thread({
            try {
                checkAndInstall(ctx, id, interactive, allowPrompt)
            } catch (t: Throwable) {
                // Auch schwere Fehler (z. B. zu wenig Speicher) dürfen die Suche nicht offen lassen
                setStatus(ctx, id, "Fehler: ${t.javaClass.simpleName} ${t.message ?: ""}".take(160))
            } finally {
                synchronized(this) {
                    if (runId == id) {
                        runningSince = 0L
                        activeConn = null
                    }
                }
            }
        }, "updater-$id")
        worker.isDaemon = true
        worker.start()
        mainHandler.postDelayed({ abort(ctx, id) }, DEADLINE_MS)
        return true
    }

    /** Bricht Suche [id] ab, falls sie noch läuft. */
    private fun abort(ctx: Context, id: Int) {
        val conn: HttpURLConnection?
        synchronized(this) {
            if (runId != id || !isRunning()) return
            runId++ // ab jetzt darf der alte Thread den Status nicht mehr ändern
            runningSince = 0L
            conn = activeConn
            activeConn = null
        }
        setStatus(ctx, "abgebrochen: keine Antwort von GitHub nach ${DEADLINE_MS / 60_000} Minuten. " +
            "WLAN prüfen und erneut suchen.")
        try { conn?.disconnect() } catch (_: Exception) {}
    }

    /** Status nur setzen, wenn Suche [id] noch die aktuelle ist. */
    private fun setStatus(ctx: Context, id: Int, s: String) {
        if (runId == id) setStatus(ctx, s)
    }

    /**
     * Nach einem App-Start: Ergebnis einer vorher angestoßenen Installation nachtragen. Als Device
     * Owner beendet Android die App beim Installieren, die Erfolgsmeldung kommt dann oft nicht an.
     */
    fun onAppStart(context: Context) {
        val ctx = context.applicationContext
        readyUpdate(ctx) // bereits installierte Update-Datei aufräumen
        val p = prefs(ctx)
        val code = p.getInt("installingCode", -1)
        if (code < 0) return
        val tag = p.getString("installingTag", null) ?: "v1.0.$code"
        val current = try { currentVersionCode(ctx) } catch (_: Exception) { -1 }
        when {
            current >= code -> {
                p.edit().remove("installingCode").remove("installingTag").remove("pending").apply()
                setStatus(ctx, "$tag installiert")
            }
            System.currentTimeMillis() - p.getLong("installingAt", 0L) > INSTALL_TIMEOUT_MS -> {
                p.edit().remove("installingCode").remove("installingTag").apply()
                setStatus(ctx, "$tag: keine Rückmeldung vom Installer, nicht installiert. Erneut suchen.")
            }
        }
    }

    /** Installation angestoßen: nach dem Neustart der App wird das Ergebnis nachgetragen. */
    fun markInstalling(context: Context, versionCode: Int, tag: String) {
        prefs(context).edit()
            .putInt("installingCode", versionCode)
            .putString("installingTag", tag)
            .putLong("installingAt", System.currentTimeMillis())
            .apply()
    }

    /** Abschluss der Installation (Erfolg oder Fehlschlag) vermerken. */
    fun installFinished(context: Context) {
        prefs(context).edit().remove("installingCode").remove("installingTag").apply()
    }

    private fun checkAndInstall(ctx: Context, id: Int, interactive: Boolean, allowPrompt: Boolean) {
        val file = File(ctx.cacheDir, "update.apk")
        fun status(s: String) = setStatus(ctx, id, s)
        // Zwischenstände nur bei manueller Suche: Die stündliche Prüfung soll eine vorherige
        // Fehlermeldung nicht durch „frage GitHub …“ überschreiben.
        fun progress(s: String) { if (interactive) status(s) }
        try {
            progress("frage GitHub nach der neuesten Version …")
            val conn = open("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val json = try {
                val code = conn.responseCode
                if (code != 200) {
                    status(when (code) {
                        403, 429 -> "GitHub hat zu viele Anfragen gemeldet (HTTP $code). In einer Stunde erneut versuchen."
                        404 -> "kein Release gefunden (HTTP 404)"
                        else -> "Prüfung fehlgeschlagen (HTTP $code)"
                    })
                    return
                }
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            } finally {
                conn.disconnect()
            }

            val tag = json.optString("tag_name")
            val remote = Regex("(\\d+)$").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val current = currentVersionCode(ctx)
            if (remote <= current) {
                prefs(ctx).edit().remove("pending").apply()
                status("aktuell (installiert v1.0.$current, neuestes Release $tag)")
                return
            }
            if (!interactive && recentlyFailed(ctx, remote)) {
                // Status nicht überschreiben: dort steht der Grund des Fehlschlags
                return
            }
            if (isReleaseSigned(ctx) == false) {
                status("$tag verfügbar. $WRONG_KEY_HINT")
                return
            }
            val owner = isDeviceOwner(ctx)
            if (!owner && !allowPrompt) {
                // Ohne Device Owner nicht unbeaufsichtigt den Installationsdialog öffnen: Solange er
                // offen ist, hält nichts den Bildschirm an und das Tablet geht in den Standby.
                status("$tag verfügbar. Zum Installieren „Jetzt nach Update suchen“ drücken " +
                    "(ohne Rückfrage nur mit Kiosk-Modus/Device Owner).")
                prefs(ctx).edit().putString("pending", tag).apply()
                return
            }

            var url: String? = null
            var size = -1L
            json.optJSONArray("assets")?.let { assets ->
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name") == ASSET) {
                        url = a.optString("browser_download_url")
                        size = a.optLong("size", -1L)
                    }
                }
            }
            val downloadUrl = url
            if (downloadUrl.isNullOrEmpty() || !downloadUrl.startsWith("https://")) {
                status("$tag hat keine $ASSET")
                return
            }
            if (size > MAX_APK_BYTES) {
                status("$tag: APK unplausibel groß, übersprungen")
                markFailed(ctx, remote)
                return
            }

            status("lade $tag …")
            val dl = open(downloadUrl)
            try {
                if (dl.responseCode != 200) {
                    status("Download fehlgeschlagen (HTTP ${dl.responseCode})")
                    return
                }
                dl.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        var shown = -1L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                            if (total > MAX_APK_BYTES) throw java.io.IOException("APK zu groß")
                            if (size > 0) {
                                val pct = total * 100 / size / 10 * 10
                                if (pct != shown) { shown = pct; progress("lade $tag … $pct %") }
                            }
                        }
                    }
                }
            } finally {
                dl.disconnect()
            }
            if (size > 0 && file.length() != size) {
                status("$tag: Download unvollständig (${file.length()} von $size Bytes)")
                return
            }

            // Eigene Prüfung vor der Installation: Paket, Version, Signatur
            val pm = ctx.packageManager
            @Suppress("DEPRECATION")
            val archive = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            val installed = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            val archiveCode = archive?.versionCode ?: -1
            if (archive == null || archive.packageName != ctx.packageName || archiveCode <= current) {
                status("$tag: APK ungültig (Paket/Version), übersprungen")
                markFailed(ctx, remote)
                return
            }
            val archiveSigs = signatures(archive)
            if (archiveSigs != null && archiveSigs != signatures(installed)) {
                status("$tag: falsche Signatur, übersprungen. Neu-Installation per ADB nötig.")
                markFailed(ctx, remote)
                return
            }

            if (runId != id) return // inzwischen abgebrochen
            if (owner) {
                install(ctx, file, tag, archiveCode) { status(it) }
            } else {
                // Ohne Device Owner: APK bereitlegen, die Anzeige öffnet den Android-Installer
                // selbst im Vordergrund (zuverlässiger als der Bestätigungsdialog einer
                // PackageInstaller-Sitzung, der z. B. auf Huawei/Android 7 nicht erscheint).
                abandonOwnSessions(ctx)
                val ready = readyFile(ctx)
                ready.parentFile?.mkdirs()
                ready.delete()
                if (!file.renameTo(ready)) file.copyTo(ready, overwrite = true)
                prefs(ctx).edit()
                    .putInt("readyCode", archiveCode)
                    .putString("readyTag", tag)
                    .remove("pending")
                    .apply()
                status("$tag geladen. Android-Installation wird geöffnet …")
                val listener = readyListener
                if (listener != null) mainHandler.post(listener)
                else status("$tag geladen. Zum Installieren „Jetzt nach Update suchen“ drücken.")
            }
        } catch (e: Exception) {
            status(errorText(e))
        } finally {
            file.delete()
        }
    }

    /** Verständliche Meldung für typische Netzfehler. */
    private fun errorText(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "keine Internetverbindung (GitHub nicht erreichbar)"
        is java.net.SocketTimeoutException -> "Zeitüberschreitung: GitHub antwortet nicht. Später erneut versuchen."
        is javax.net.ssl.SSLException -> "sichere Verbindung zu GitHub fehlgeschlagen (Uhrzeit am Tablet prüfen): ${e.message ?: ""}"
        is java.net.ConnectException -> "Verbindung zu GitHub fehlgeschlagen (WLAN prüfen)"
        else -> "Fehler: ${e.javaClass.simpleName} ${e.message ?: ""}"
    }.take(160)

    /** Liegen gebliebene eigene Sitzungen (z. B. nie bestätigte) aufräumen, sonst erreicht ein Dauerbetrieb irgendwann das Sitzungs-Limit. */
    private fun abandonOwnSessions(ctx: Context) {
        val installer = ctx.packageManager.packageInstaller
        for (old in installer.mySessions) {
            try { installer.abandonSession(old.sessionId) } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------ Installation ohne Device Owner

    /**
     * Wird aufgerufen (Haupt-Thread), sobald eine geprüfte APK zur Installation bereitliegt.
     * Setzt die Anzeige, solange sie im Vordergrund ist.
     */
    @Volatile var readyListener: Runnable? = null

    fun readyFile(context: Context) = File(context.filesDir, "update/oeffi-monitor.apk")

    /** Bereitliegendes, neueres Update als (Datei, Tag) oder null. Veraltete Dateien werden entfernt. */
    fun readyUpdate(context: Context): Pair<File, String>? {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        val file = readyFile(ctx)
        val code = p.getInt("readyCode", -1)
        val current = try { currentVersionCode(ctx) } catch (_: Exception) { Int.MAX_VALUE }
        if (code > current && file.exists()) return file to (p.getString("readyTag", null) ?: "v1.0.$code")
        if (code >= 0 || file.exists()) {
            file.delete()
            p.edit().remove("readyCode").remove("readyTag").apply()
        }
        return null
    }

    fun readyCode(context: Context): Int = prefs(context).getInt("readyCode", -1)

    /** Ergebnis des Android-Installers (ohne Device Owner). Bei Erfolg wird die App vorher beendet. */
    fun installerResult(context: Context, tag: String, resultCode: Int, error: Int) {
        installFinished(context)
        when (resultCode) {
            android.app.Activity.RESULT_OK -> setStatus(context, "$tag installiert")
            android.app.Activity.RESULT_CANCELED -> setStatus(context, "$tag: Installation abgebrochen. " +
                "Falls Android „Installation blockiert“ meldete: in den Android-Einstellungen unter " +
                "Sicherheit „Unbekannte Quellen“ erlauben und erneut suchen.")
            else -> setStatus(context, "$tag nicht installiert (Fehler $error)" +
                if (error == -7 || error == -104) ". $WRONG_KEY_HINT" else "")
        }
    }

    private fun install(ctx: Context, file: File, tag: String, versionCode: Int, status: (String) -> Unit) {
        val installer = ctx.packageManager.packageInstaller
        abandonOwnSessions(ctx)
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        params.setSize(file.length())
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("oeffi-monitor.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(
                    ctx, sessionId,
                    Intent(ctx, UpdateResultReceiver::class.java)
                        .putExtra("tag", tag)
                        .putExtra("versionCode", versionCode),
                    flags,
                )
                status(if (isDeviceOwner(ctx)) "installiere $tag … (die Anzeige startet danach neu)"
                    else "installiere $tag … (gleich am Tablet bestätigen)")
                markInstalling(ctx, versionCode, tag)
                session.commit(pi.intentSender)
            }
        } catch (e: Exception) {
            try { installer.abandonSession(sessionId) } catch (_: Exception) {}
            throw e
        }
    }
}

/** Ergebnis der Installation. Ohne Device Owner muss am Tablet einmal bestätigt werden. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tag = intent.getStringExtra("tag") ?: ""
        val versionCode = intent.getIntExtra("versionCode", -1)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.setStatus(context, "$tag wartet auf Bestätigung am Tablet")
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Updater.installFinished(context)
                        Updater.setStatus(context, "$tag: Bestätigungsdialog konnte nicht geöffnet werden")
                        Updater.markFailed(context, versionCode)
                    }
                } else {
                    Updater.installFinished(context)
                    Updater.setStatus(context, "$tag: Android hat keinen Bestätigungsdialog geliefert")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Updater.installFinished(context)
                Updater.setStatus(context, "$tag installiert")
            }
            else -> {
                Updater.installFinished(context)
                // Abgelehnt, Signaturkonflikt, zu wenig Speicher, …: 24 h nicht erneut versuchen
                Updater.markFailed(context, versionCode)
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                val hint = when {
                    status == PackageInstaller.STATUS_FAILURE_BLOCKED ->
                        " (am Tablet „Unbekannte Quellen“ erlauben oder Kiosk-Modus einrichten)"
                    status == PackageInstaller.STATUS_FAILURE_CONFLICT ||
                        msg.contains("INCOMPATIBLE", true) || msg.contains("signature", true) ->
                        ". " + Updater.WRONG_KEY_HINT
                    status == PackageInstaller.STATUS_FAILURE_STORAGE -> " (zu wenig Speicher)"
                    status == PackageInstaller.STATUS_FAILURE_ABORTED -> " (abgebrochen)"
                    else -> ""
                }
                Updater.setStatus(
                    context,
                    "$tag nicht installiert (Status $status): $msg$hint",
                )
            }
        }
    }
}

/**
 * Stellt die bereitliegende Update-APK dem Android-Installer zur Verfügung (ab Android 7 sind
 * file://-Adressen verboten). Nicht exportiert: Zugriff nur über die beim Start erteilte Leseerlaubnis.
 */
class UpdateFileProvider : android.content.ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: android.net.Uri): File? {
        val ctx = context ?: return null
        return if (uri.lastPathSegment == "oeffi-monitor.apk") Updater.readyFile(ctx) else null
    }

    override fun getType(uri: android.net.Uri) = "application/vnd.android.package-archive"

    override fun openFile(uri: android.net.Uri, mode: String): android.os.ParcelFileDescriptor {
        val f = file(uri)?.takeIf { it.exists() } ?: throw java.io.FileNotFoundException(uri.toString())
        return android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: android.net.Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): android.database.Cursor? {
        val f = file(uri)?.takeIf { it.exists() } ?: return null
        val cols = arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)
        return android.database.MatrixCursor(cols, 1).apply { addRow(arrayOf<Any>(f.name, f.length())) }
    }

    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
    override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(
        uri: android.net.Uri, values: android.content.ContentValues?, selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
