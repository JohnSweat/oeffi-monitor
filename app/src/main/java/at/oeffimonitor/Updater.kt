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
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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
    private const val RECENT_REQUEST_MS = 10 * 60_000L
    private const val DOWNLOAD_TIMEOUT_MS = 10 * 60_000L
    private const val MAX_APK_BYTES = 50L * 1024 * 1024
    private const val MAX_API_JSON_BYTES = 2L * 1024 * 1024
    private const val MAX_REDIRECTS = 5

    private val TAG_REGEX = Regex("^v?\\d+\\.\\d+\\.(\\d+)$")
    private val updateRunning = AtomicBoolean(false)

    /**
     * SHA-256 des Zertifikats, mit dem die CI alle Releases signiert (öffentlich, steht in jeder APK).
     * Ist die installierte App anders signiert (z. B. lokal gebaut), kann Android kein Release
     * darüber installieren. Dann gar nicht erst nachfragen, sondern das klar anzeigen.
     */
    private const val RELEASE_CERT_SHA256 =
        "545672DB2E06DA9AF284519648259FF45A32B9A3CB2BEDDCCED7047F95FEA2B6"

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Android 9 liest die Signatur einer APK-Datei nur mit dem alten Flag ein, sonst fehlt signingInfo
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun versionCodeOf(info: PackageInfo): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { b -> "%02X".format(b) }

    /** true = installierte App ist mit dem Release-Schlüssel signiert, null = unbekannt. */
    fun isReleaseSigned(context: Context): Boolean? = try {
        val info = context.packageManager.getPackageInfo(context.packageName, signingFlags())
        val sigs = signatures(info) ?: return null
        val expected = RELEASE_CERT_SHA256.replace(" ", "")
        sigs.size == 1 && sigs.first() == expected
    } catch (_: Exception) { null }

    const val WRONG_KEY_HINT = "Diese Installation ist nicht mit dem Release-Schlüssel signiert " +
        "(vermutlich lokal gebaut). Updates sind so nicht möglich: App einmal per ADB deinstallieren " +
        "und die oeffi-monitor.apk aus dem GitHub-Release installieren."

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Ergebnis der letzten Prüfung: true = installierte Version ist die neueste auf GitHub.
     * Damit kann die Einstellungsseite nach „Jetzt nach Update suchen“ sofort klar melden,
     * dass es kein neues Update gibt.
     */
    @Volatile
    var lastCheckUpToDate: Boolean = false
        private set

    fun currentVersionCode(context: Context): Int =
        versionCodeOf(context.packageManager.getPackageInfo(context.packageName, 0))

    /** Extrahiert den Versionscode aus einem strengen Release-Tag (z. B. "v1.0.42" → 42). */
    fun parseVersionCode(tag: String): Int? =
        TAG_REGEX.matchEntire(tag.trim())?.groupValues?.get(1)?.toIntOrNull()

    /** Version, die bereitliegt, aber eine Bestätigung am Tablet braucht (sonst null). */
    fun pendingTag(context: Context): String? = prefs(context).getString("pending", null)

    /** Liest den letzten Update-Status ohne Nebenwirkungen (kein checkInstallOutcome). */
    fun peekStatus(context: Context): String =
        prefs(context).getString("status", null) ?: "noch nicht geprüft"

    fun status(context: Context): String {
        checkInstallOutcome(context)
        return peekStatus(context)
    }

    /** Hinweis, wenn Android eine bestätigte Installation ohne Rückmeldung abbricht. */
    const val ABORTED_HINT = "Android hat die Installation ohne Fehlermeldung abgebrochen. " +
        "Häufigste Ursache auf älteren Tablets: Google Play Protect stürzt beim Prüfen der App ab. " +
        "Abhilfe: Play Store öffnen → Play Protect → Einstellungen → „Apps mit Play Protect scannen“ " +
        "ausschalten, dann erneut „Jetzt nach Update suchen“. Alternativ per USB mit install.bat installieren."

    /** Nach so langer Zeit ohne Ergebnis gilt eine gestartete Installation als abgebrochen. */
    private const val INSTALL_TIMEOUT_MS = 3 * 60_000L

    /** Merkt sich eine gestartete Installation, um später zu prüfen, ob sie geklappt hat. */
    private fun rememberInstall(context: Context, sessionId: Int, tag: String, versionCode: Int) {
        prefs(context).edit()
            .putInt("instSession", sessionId)
            .putString("instTag", tag)
            .putInt("instCode", versionCode)
            .putLong("instAt", System.currentTimeMillis())
            .apply()
    }

    /** Installation abgeschlossen (Erfolg oder von Android gemeldeter Fehler): nicht mehr nachverfolgen. */
    fun clearInstall(context: Context) {
        prefs(context).edit().remove("instSession").remove("instTag").remove("instCode").remove("instAt").apply()
    }

    /**
     * Prüft eine gestartete Installation, für die Android (noch) kein Endergebnis gemeldet hat.
     * - neue Version läuft bereits: Status auf „installiert“ setzen (statt „wartet auf Bestätigung“)
     * - Installation ist weg oder hängt zu lange: als abgebrochen melden, mit Grund und Abhilfe
     * @return die Fehlermeldung, wenn die Installation gerade eben als abgebrochen erkannt wurde
     */
    fun checkInstallOutcome(context: Context): String? {
        val p = prefs(context)
        val code = p.getInt("instCode", -1)
        if (code < 0) return null
        val tag = p.getString("instTag", null) ?: "Update"
        val current = try { currentVersionCode(context) } catch (_: Exception) { return null }
        if (current >= code) {
            clearInstall(context)
            setStatus(context, "$tag installiert ✓")
            return null
        }
        val sessionId = p.getInt("instSession", -1)
        val sessionAlive = try {
            context.packageManager.packageInstaller.getSessionInfo(sessionId) != null
        } catch (_: Exception) { false }
        val tooOld = System.currentTimeMillis() - p.getLong("instAt", 0L) > INSTALL_TIMEOUT_MS
        if (sessionAlive && !tooOld) return null
        clearInstall(context)
        if (sessionAlive) {
            try { context.packageManager.packageInstaller.abandonSession(sessionId) } catch (_: Exception) {}
        }
        // Automatische Versuche erst nach der Wartezeit wieder, sonst kommt der Dialog jede Stunde
        markFailed(context, code)
        val msg = "$tag nicht installiert. $ABORTED_HINT"
        setStatus(context, msg)
        return msg
    }

    /** Merkt sich, dass jemand am Tablet nach einem Update gesucht hat. */
    fun markRequested(context: Context) {
        prefs(context).edit().putLong("requestedAt", System.currentTimeMillis()).apply()
    }

    /** Hat in den letzten 10 Minuten jemand am Tablet nach einem Update gesucht? */
    fun recentlyRequested(context: Context): Boolean =
        System.currentTimeMillis() - prefs(context).getLong("requestedAt", 0L) in 0..RECENT_REQUEST_MS

    fun setStatus(context: Context, s: String) {
        val time = java.text.SimpleDateFormat("dd.MM. HH:mm", Locale.GERMAN)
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

    private fun open(url: String, followRedirects: Boolean): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = followRedirects
            setRequestProperty("User-Agent", "OeffiMonitor-Updater")
        }

    internal fun isAllowedDownloadHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase(Locale.ROOT)
        return h == "github.com" ||
            h == "objects.githubusercontent.com" ||
            h == "release-assets.githubusercontent.com"
    }

    private fun downloadApk(startUrl: String, file: File) {
        var currentUrl = startUrl
        val deadline = System.currentTimeMillis() + DOWNLOAD_TIMEOUT_MS
        for (hop in 0..MAX_REDIRECTS) {
            val parsed = URL(currentUrl)
            if (!parsed.protocol.equals("https", ignoreCase = true) || !isAllowedDownloadHost(parsed.host)) {
                throw UpdateException("Nicht erlaubte Download-Quelle: ${parsed.host}")
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) throw UpdateException("Download-Zeitüberschreitung")
            val conn = open(currentUrl, followRedirects = false)
            val redirectTo = Http.use(conn, remaining) {
                val code = conn.responseCode
                if (code in 301..303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location")
                    conn.errorStream?.close()
                    if (loc.isNullOrBlank()) throw UpdateException("Weiterleitung ohne Ziel (HTTP $code)")
                    return@use URL(parsed, loc).toString()
                }
                if (code != 200) {
                    conn.errorStream?.close()
                    throw UpdateException("Download fehlgeschlagen (HTTP $code)")
                }
                if (!conn.url.protocol.equals("https", ignoreCase = true) || !isAllowedDownloadHost(conn.url.host)) {
                    throw UpdateException("Nicht erlaubte Download-Quelle: ${conn.url.host}")
                }
                conn.inputStream.use { input ->
                    file.outputStream().use { out ->
                        Http.copyBounded(input, out, MAX_APK_BYTES)
                    }
                }
                null
            }
            if (redirectTo == null) return
            currentUrl = redirectTo
        }
        throw UpdateException("Zu viele Weiterleitungen beim Download")
    }

    private fun signatures(info: PackageInfo?): Set<String>? {
        if (info == null) return null
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        if (sigs.isNullOrEmpty()) return null
        return sigs.map { sha256Hex(it.toByteArray()) }.toSet().takeIf { it.isNotEmpty() }
    }

    /**
     * Läuft im Hintergrund-Thread.
     * @param interactive manuell aus den Einstellungen ausgelöst (ignoriert die Wartezeit nach Fehlern)
     * @param allowPrompt false, wenn Android keinen Bestätigungsdialog zeigen kann (Bildschirm angeheftet)
     */
    fun checkAndInstall(context: Context, interactive: Boolean, allowPrompt: Boolean) {
        if (!updateRunning.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        val file = try {
            File.createTempFile("update-", ".apk", ctx.cacheDir)
        } catch (e: Exception) {
            updateRunning.set(false)
            setStatus(ctx, "Fehler: ${e.javaClass.simpleName} ${e.message ?: ""}".take(160))
            return
        }
        lastCheckUpToDate = false
        checkInstallOutcome(ctx)
        try {
            val conn = open("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest", followRedirects = true)
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val json = Http.use(conn, 60_000L) {
                val code = conn.responseCode
                if (code != 200) {
                    conn.errorStream?.close()
                    throw UpdateException("Prüfung fehlgeschlagen (HTTP $code)")
                }
                JSONObject(Http.readTextBounded(conn.inputStream, MAX_API_JSON_BYTES))
            }

            val tag = if (json.isNull("tag_name")) "" else json.optString("tag_name")
            val remote = parseVersionCode(tag)
            if (remote == null || remote <= 0) {
                setStatus(ctx, "Ungültiges Release-Tag auf GitHub: $tag")
                return
            }
            val currentInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val current = versionCodeOf(currentInfo)
            val currentName = currentInfo.versionName?.takeIf { it.isNotBlank() }
                ?.let { if (it.startsWith("v")) it else "v$it" } ?: "v$current"
            if (remote <= current) {
                prefs(ctx).edit().remove("pending").apply()
                setStatus(ctx, "Kein Update verfügbar: $currentName ist die neueste Version " +
                    "(neuestes Release auf GitHub: $tag)")
                lastCheckUpToDate = true
                return
            }
            if (!interactive && recentlyFailed(ctx, remote)) {
                // Status nicht überschreiben: dort steht der Grund des Fehlschlags
                return
            }
            when (isReleaseSigned(ctx)) {
                true -> Unit
                false -> {
                    setStatus(ctx, "$tag verfügbar. $WRONG_KEY_HINT")
                    return
                }
                null -> {
                    setStatus(ctx, "$tag verfügbar. Signatur der installierten App konnte nicht geprüft werden.")
                    return
                }
            }
            val owner = isDeviceOwner(ctx)
            if (!owner && !allowPrompt) {
                // Ohne Device Owner nicht unbeaufsichtigt den Installationsdialog öffnen: Solange er
                // offen ist, hält nichts den Bildschirm an und das Tablet geht in den Standby.
                setStatus(ctx, "$tag verfügbar. Zum Installieren „Jetzt nach Update suchen“ drücken " +
                    "(ohne Rückfrage nur mit Kiosk-Modus/Device Owner).")
                prefs(ctx).edit().putString("pending", tag).apply()
                return
            }

            var url: String? = null
            var size = -1L
            json.optJSONArray("assets")?.let { assets ->
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (!a.isNull("name") && a.optString("name") == ASSET) {
                        url = if (a.isNull("browser_download_url")) null else a.optString("browser_download_url")
                        size = a.optLong("size", -1L)
                    }
                }
            }
            val downloadUrl = url
            if (downloadUrl.isNullOrEmpty() || !downloadUrl.startsWith("https://")) {
                setStatus(ctx, "$tag hat keine $ASSET")
                return
            }
            if (size <= 0L || size > MAX_APK_BYTES) {
                setStatus(ctx, "$tag: APK-Größe ungültig ($size Bytes), übersprungen")
                markFailed(ctx, remote)
                return
            }

            setStatus(ctx, "lade $tag …")
            downloadApk(downloadUrl, file)
            if (file.length() != size) {
                setStatus(ctx, "$tag: Download unvollständig (${file.length()} von $size Bytes)")
                return
            }

            // Eigene Prüfung vor der Installation: Paket, Version, Signatur (fail-closed)
            val pm = ctx.packageManager
            val flags = signingFlags()
            val archive = pm.getPackageArchiveInfo(file.path, flags)
            val installed = pm.getPackageInfo(ctx.packageName, flags)
            val archiveCode = archive?.let { versionCodeOf(it) } ?: -1
            if (archive == null || archive.packageName != ctx.packageName || archiveCode <= current) {
                setStatus(ctx, "$tag: APK ungültig (Paket/Version), übersprungen")
                markFailed(ctx, remote)
                return
            }
            val archiveSigs = signatures(archive)
            val installedSigs = signatures(installed)
            if (archiveSigs == null || installedSigs == null || archiveSigs != installedSigs) {
                setStatus(ctx, "$tag: falsche oder fehlende Signatur, übersprungen. Neu-Installation per ADB nötig.")
                markFailed(ctx, remote)
                return
            }

            install(ctx, file, tag, archiveCode)
        } catch (e: UpdateException) {
            setStatus(ctx, e.message)
        } catch (e: Exception) {
            setStatus(ctx, "Fehler: ${e.javaClass.simpleName} ${e.message ?: ""}".take(160))
        } finally {
            file.delete()
            updateRunning.set(false)
        }
    }

    private fun install(ctx: Context, file: File, tag: String, versionCode: Int) {
        val installer = ctx.packageManager.packageInstaller
        val activeSession = prefs(ctx).getInt("instSession", -1)
        // Liegen gebliebene eigene inaktive Sitzungen aufräumen, ohne laufende/verfolgte anzufassen
        for (old in installer.mySessions) {
            if (!old.isActive && old.sessionId != activeSession) {
                try { installer.abandonSession(old.sessionId) } catch (_: Exception) {}
            }
        }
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
                setStatus(ctx, "installiere $tag …")
                rememberInstall(ctx, sessionId, tag, versionCode)
                session.commit(pi.intentSender)
            }
        } catch (e: Exception) {
            try { installer.abandonSession(sessionId) } catch (_: Exception) {}
            throw e
        }
    }
}

/** Fehler mit einem Text, der so in den Einstellungen stehen kann. */
private class UpdateException(override val message: String) : Exception(message)

/** Ergebnis der Installation. Ohne Device Owner muss am Tablet einmal bestätigt werden. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tag = intent.getStringExtra("tag") ?: ""
        val versionCode = intent.getIntExtra("versionCode", -1)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.setStatus(context, "$tag wartet auf Bestätigung am Tablet (INSTALLIEREN drücken)")
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Updater.clearInstall(context)
                        Updater.setStatus(context, "$tag: Bestätigungsdialog konnte nicht geöffnet werden")
                        Updater.markFailed(context, versionCode)
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Updater.clearInstall(context)
                Updater.setStatus(context, "$tag installiert ✓")
            }
            else -> {
                Updater.clearInstall(context)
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
                    status == PackageInstaller.STATUS_FAILURE_ABORTED ->
                        " (abgebrochen). Falls du INSTALLIEREN gedrückt hast: " + Updater.ABORTED_HINT
                    else -> ". " + Updater.ABORTED_HINT
                }
                Updater.setStatus(
                    context,
                    "$tag nicht installiert (Status $status): $msg$hint",
                )
            }
        }
    }
}
