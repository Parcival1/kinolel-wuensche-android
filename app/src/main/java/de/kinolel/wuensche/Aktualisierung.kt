package de.kinolel.wuensche

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * KinoLel Wünsche: Auto-Update (wie in der KinoLel-App, Lel 16.10.).
 *
 * Bei jedem Öffnen/Zurückkehren (Lel 22.10.2026) die Versionsliste auf kinolel.de abfragen. Gibt es eine neuere
 * Version, fragt ein Dialog nach; „Jetzt aktualisieren“ lädt die APK und öffnet den Installationsdialog von Android.
 * Fehlt die Erlaubnis „Unbekannte Apps installieren“, wird sie erklärt und die passende Einstellungsseite geöffnet;
 * danach geht es in [fortsetzen] (onResume) automatisch weiter. Die APK ist mit demselben Schlüssel signiert,
 * Android installiert sie daher als Update über die vorhandene App.
 */
object Aktualisierung {
    private const val VORLIEBEN = "kinolel_update"
    // Lel 22.10.2026: bei jedem Öffnen/Zurückkehren prüfen (statt alle 6 Stunden), höchstens einmal pro Minute.
    // „Später“ unterdrückt dieselbe Version 4 Stunden lang.
    private const val MIN_ABSTAND_MS = 60_000L
    private const val SPAETER_MS = 4L * 60 * 60 * 1000
    /** Neueste Versionen aller KinoLel-Apps auf kinolel.de (stündlich aus den GitHub-Releases, CT 103 apps_links.py) */
    private const val APPS_LISTE = "https://kinolel.de/web/kinolel/apps.json"
    private const val APPS_SCHLUESSEL = "wuensche-android"
    private var ausstehend: File? = null
    private var zeigt = false

    private data class Neu(val version: String, val url: String)

    /** Beim Öffnen und Zurückkehren (onResume). */
    fun pruefen(activity: AppCompatActivity, vonHand: Boolean = false) {
        if (zeigt || ausstehend != null) return
        activity.lifecycleScope.launch {
            val vorlieben = activity.getSharedPreferences(VORLIEBEN, Context.MODE_PRIVATE)
            val jetzt = System.currentTimeMillis()
            if (!vonHand && jetzt - vorlieben.getLong("zuletzt", 0) < MIN_ABSTAND_MS) return@launch
            vorlieben.edit().putLong("zuletzt", jetzt).apply()

            val ergebnis = withContext(Dispatchers.IO) { runCatching { suchen() } }
            if (activity.isFinishing || activity.isDestroyed || zeigt) return@launch
            val neu = ergebnis.getOrNull()
            if (neu == null) {
                // Lel 25.10.: „Nach Updates suchen“ – immer eine Antwort
                if (vonHand) {
                    val texte = activity.inKinoLelSprache
                    AlertDialog.Builder(texte)
                        .setMessage(if (ergebnis.isFailure) texte.getString(R.string.update_keine_verbindung)
                                    else texte.getString(R.string.update_aktuell, BuildConfig.VERSION_NAME))
                        .setPositiveButton(R.string.neu_ok, null)
                        .show()
                }
                return@launch
            }
            val spaeterGewaehlt = vorlieben.getString("spaeter_version", null) == neu.version &&
                jetzt - vorlieben.getLong("spaeter_zeit", 0) < SPAETER_MS
            if (spaeterGewaehlt && !vonHand) return@launch
            zeigt = true
            val texte = activity.inKinoLelSprache
            AlertDialog.Builder(texte)
                .setTitle(R.string.update_titel)
                .setMessage(texte.getString(R.string.update_text, BuildConfig.APP_NAME, neu.version))
                .setPositiveButton(R.string.update_jetzt) { _, _ -> laden(activity, neu) }
                .setNegativeButton(R.string.update_spaeter) { _, _ -> vorlieben.edit().putString("spaeter_version", neu.version).putLong("spaeter_zeit", System.currentTimeMillis()).apply() }
                .setOnDismissListener { zeigt = false }
                .show()
        }
    }

    /** Aus onResume: nach dem Erteilen der Installations-Erlaubnis weitermachen */
    fun fortsetzen(activity: AppCompatActivity) {
        val datei = ausstehend ?: return
        if (darfInstallieren(activity)) {
            ausstehend = null
            installieren(activity, datei)
        }
    }

    /** Liste und Datei kommen beide von kinolel.de (Lel 30.12.2026: „… von Kinolel.de und nicht von github“) */
    private fun suchen(): Neu? = ausListe()

    private fun lese(adresse: String): String {
        val verbindung = URL(adresse).openConnection() as HttpURLConnection
        verbindung.useCaches = false
        verbindung.setRequestProperty("User-Agent", "${BuildConfig.APP_NAME}-Android/${BuildConfig.VERSION_NAME}")
        verbindung.connectTimeout = 15_000
        verbindung.readTimeout = 15_000
        return verbindung.inputStream.bufferedReader().use { it.readText() }
    }

    private fun ausListe(): Neu? {
        val eintrag = JSONObject(lese(APPS_LISTE)).getJSONObject(APPS_SCHLUESSEL)
        val v = version(eintrag.getString("version"))
        if (vergleiche(v, version(BuildConfig.VERSION_NAME)) <= 0) return null
        return Neu(v.joinToString("."), eintrag.getString("url"))
    }

    private fun version(text: String): List<Int> =
        text.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

    private fun vergleiche(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val unterschied = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (unterschied != 0) return unterschied
        }
        return 0
    }

    private fun laden(activity: AppCompatActivity, neu: Neu) {
        // Balken und darunter „12,3 MB von 31,6 MB“ (Lel 31.12.2026); Zahlen in der Schreibweise der KinoLel-Sprache
        val texte = activity.inKinoLelSprache
        val bau = AlertDialog.Builder(texte)
        val dichte = activity.resources.displayMetrics.density
        val fortschritt = ProgressBar(bau.context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val menge = TextView(bau.context).apply {
            textSize = 15f
            gravity = Gravity.END
        }
        val inhalt = LinearLayout(bau.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dichte).toInt(), (16 * dichte).toInt(), (24 * dichte).toInt(), (20 * dichte).toInt())
            addView(fortschritt, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(menge, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        fun zeige(gelesen: Long, gesamt: Long) {
            if (gesamt > 0) fortschritt.progress = (gelesen * 100 / gesamt).toInt()
            menge.text = if (gesamt > 0) texte.getString(R.string.update_menge, gelesen / 1e6, gesamt / 1e6)
                else texte.getString(R.string.update_menge_ohne, gelesen / 1e6)
        }
        val dialog = bau
            .setTitle(R.string.update_laedt)
            .setView(inhalt)
            .setCancelable(false)
            .show()
        activity.lifecycleScope.launch {
            val datei = withContext(Dispatchers.IO) {
                runCatching {
                    val ordner = File(activity.cacheDir, "updates").apply {
                        mkdirs()
                        listFiles()?.forEach { it.delete() }
                    }
                    val ziel = File(ordner, "update-${neu.version}.apk")
                    val verbindung = URL(neu.url).openConnection() as HttpURLConnection
                    verbindung.instanceFollowRedirects = true
                    verbindung.setRequestProperty("User-Agent", "${BuildConfig.APP_NAME}-Android/${BuildConfig.VERSION_NAME}")
                    // unkomprimiert, sonst fehlt die Gesamtgröße
                    verbindung.setRequestProperty("Accept-Encoding", "identity")
                    val gesamt = verbindung.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
                    verbindung.inputStream.use { eingang ->
                        ziel.outputStream().use { ausgang ->
                            val puffer = ByteArray(64 * 1024)
                            var gelesen = 0L
                            var gezeigt = -1L
                            while (true) {
                                val n = eingang.read(puffer)
                                if (n < 0) break
                                ausgang.write(puffer, 0, n)
                                gelesen += n
                                // nur neu zeichnen, wenn sich die Anzeige (0,1 MB) ändert
                                if (gelesen / 100_000 != gezeigt || gelesen == gesamt) {
                                    gezeigt = gelesen / 100_000
                                    val stand = gelesen
                                    activity.runOnUiThread { zeige(stand, gesamt) }
                                }
                            }
                        }
                    }
                    ziel
                }.getOrNull()
            }
            dialog.dismiss()
            if (datei == null || datei.length() < 1_000_000) {
                Toast.makeText(activity, activity.inKinoLelSprache.getText(R.string.update_fehler), Toast.LENGTH_LONG).show()
                return@launch
            }
            installieren(activity, datei)
        }
    }

    private fun darfInstallieren(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    private fun installieren(activity: AppCompatActivity, datei: File) {
        if (!darfInstallieren(activity)) {
            ausstehend = datei
            val texte = activity.inKinoLelSprache
            AlertDialog.Builder(texte)
                .setTitle(R.string.update_erlaubnis_titel)
                .setMessage(texte.getString(R.string.update_erlaubnis_text, BuildConfig.APP_NAME))
                .setPositiveButton(R.string.update_erlaubnis_oeffnen) { _, _ ->
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
                    )
                }
                .setNegativeButton(R.string.update_spaeter) { _, _ -> ausstehend = null }
                .show()
            return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", datei)
        val absicht = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        activity.startActivity(absicht)
    }
}

/** Eigene Unterklasse, damit es keinen Konflikt mit FileProvidern aus Bibliotheken gibt */
class UpdateDateiProvider : FileProvider()
