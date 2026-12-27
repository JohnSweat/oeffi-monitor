package at.oeffimonitor

import android.app.admin.DeviceAdminReceiver
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Wird für den Kiosk-Modus gebraucht. Einrichtung per ADB:
 * adb shell dpm set-device-owner at.oeffimonitor/.AdminReceiver
 */
class AdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun component(context: Context) = ComponentName(context, AdminReceiver::class.java)
    }
}

/** Startet den Monitor nach einem Neustart des Tablets bzw. nach einem App-Update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // Zuerst: Klappt der Start gleich darunter nicht, holt der Wächter ihn nach
        Watchdog.schedule(context)
        // Von selbst gestartet bleibt der Bildschirm dunkel. Ausnahme: Das Update wurde gerade
        // am Tablet angestoßen, dann steht jemand davor und will das Ergebnis sehen.
        var standby = true
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // Neue Version: Absturz-Zähler zurücksetzen, damit sie nicht im Sicherheitsmodus startet
            context.getSharedPreferences("crash", Context.MODE_PRIVATE).edit().putInt("count", 0).commit()
            // Update hat geklappt: alten Zwischenstand („wartet auf Bestätigung“) ersetzen
            Updater.clearInstall(context)
            standby = !Updater.recentlyRequested(context)
            val name = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName } catch (_: Exception) { null }
            Updater.setStatus(context, "v${name ?: "?"} installiert ✓")
        }
        val start = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(MainActivity.EXTRA_STANDBY, standby)
        try {
            context.startActivity(start)
        } catch (e: Exception) {
            Log.w("BootReceiver", "Activity-Start fehlgeschlagen", e)
        }
    }
}
