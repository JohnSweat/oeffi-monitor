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

    /**
     * Ergebnis der letzten Prüfung: true = installierte Version ist die neueste auf GitHub.
     * Damit kann die Einstellungsseite nach „Jetzt nach Update suchen“ sofort klar melden,
     * dass es kein neues Update gibt.
     */
    @Volatile
    var lastCheckUpToDate: Boolean = false
        private set

    fun currentVersionCode(context: Context): Int =
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode

    /** Version, die bereitliegt, aber eine Bestätigung am Tablet braucht (sonst null). */
    fun pendingTag(context: Context): String? = prefs(context).getString("pending", null)

    fun status(context: Context): String {
        checkInstallOutcome(context)
        return prefs(context).getString("status", null) ?: "noch nicht geprüft"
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
        System.currentTimeMillis() - prefs(context).getLong("requestedAt", 0L) in 0..10 * 60_000L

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
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "OeffiMonitor-Updater")
        }

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo?): Set<String>? =
        info?.signatures?.map { it.toCharsString() }?.toSet()?.takeIf { it.isNotEmpty() }

    /**
     * Läuft im Hintergrund-Thread.
     * @param interactive manuell aus den Einstellungen ausgelöst (ignoriert die Wartezeit nach Fehlern)
     * @param allowPrompt false, wenn Android keinen Bestätigungsdialog zeigen kann (Bildschirm angeheftet)
     */
    fun checkAndInstall(context: Context, interactive: Boolean, allowPrompt: Boolean) {
        val ctx = context.applicationContext
        val file = File(ctx.cacheDir, "update.apk")
        lastCheckUpToDate = false
        checkInstallOutcome(ctx)
        try {
            val conn = open("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val json = Http.use(conn, 60_000L) {
                val code = conn.responseCode
                if (code != 200) throw UpdateException("Prüfung fehlgeschlagen (HTTP $code)")
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            }

            val tag = json.optString("tag_name")
            val remote = Regex("(\\d+)$").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val current = currentVersionCode(ctx)
            if (remote <= current) {
                prefs(ctx).edit().remove("pending").apply()
                setStatus(ctx, "Kein Update verfügbar: v1.0.$current ist die neueste Version " +
                    "(neuestes Release auf GitHub: $tag)")
                lastCheckUpToDate = true
                return
            }
            if (!interactive && recentlyFailed(ctx, remote)) {
                // Status nicht überschreiben: dort steht der Grund des Fehlschlags
                return
            }
            if (isReleaseSigned(ctx) == false) {
                setStatus(ctx, "$tag verfügbar. $WRONG_KEY_HINT")
                return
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
                    val a = assets.getJSONObject(i)
                    if (a.optString("name") == ASSET) {
                        url = a.optString("browser_download_url")
                        size = a.optLong("size", -1L)
                    }
                }
            }
            val downloadUrl = url
            if (downloadUrl.isNullOrEmpty() || !downloadUrl.startsWith("https://")) {
                setStatus(ctx, "$tag hat keine $ASSET")
                return
            }
            if (size > MAX_APK_BYTES) {
                setStatus(ctx, "$tag: APK unplausibel groß, übersprungen")
                markFailed(ctx, remote)
                return
            }

            setStatus(ctx, "lade $tag …")
            val dl = open(downloadUrl)
            Http.use(dl, 10 * 60_000L) {
                if (dl.responseCode != 200) throw UpdateException("Download fehlgeschlagen (HTTP ${dl.responseCode})")
                dl.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
            }
            if (size > 0 && file.length() != size) {
                setStatus(ctx, "$tag: Download unvollständig (${file.length()} von $size Bytes)")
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
                setStatus(ctx, "$tag: APK ungültig (Paket/Version), übersprungen")
                markFailed(ctx, remote)
                return
            }
            val archiveSigs = signatures(archive)
            if (archiveSigs != null && archiveSigs != signatures(installed)) {
                setStatus(ctx, "$tag: falsche Signatur, übersprungen. Neu-Installation per ADB nötig.")
                markFailed(ctx, remote)
                return
            }

            install(ctx, file, tag, archiveCode)
        } catch (e: UpdateException) {
            setStatus(ctx, e.message!!)
        } catch (e: Exception) {
            setStatus(ctx, "Fehler: ${e.javaClass.simpleName} ${e.message ?: ""}".take(160))
        } finally {
            file.delete()
        }
    }

    private fun install(ctx: Context, file: File, tag: String, versionCode: Int) {
        val installer = ctx.packageManager.packageInstaller
        // Liegen gebliebene eigene Sitzungen (z. B. nie bestätigte) aufräumen,
        // sonst erreicht ein Dauerbetrieb irgendwann das Sitzungs-Limit.
        for (old in installer.mySessions) {
            try { installer.abandonSession(old.sessionId) } catch (_: Exception) {}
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
private class UpdateException(message: String) : Exception(message)

/** Ergebnis der Installation. Ohne Device Owner muss am Tablet einmal bestätigt werden. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tag = intent.getStringExtra("tag") ?: ""
        val versionCode = intent.getIntExtra("versionCode", -1)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.setStatus(context, "$tag wartet auf Bestätigung am Tablet (INSTALLIEREN drücken)")
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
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
