package com.juan.saltv

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Busca versiones nuevas en GitHub, las descarga y las instala encima de la actual. */
object Updater {
    private const val REPO = "wanyi1988/Rocket-TV"

    /** Para no preguntar más de una vez cada vez que se abre la app. */
    var asked = false

    data class Release(val version: Int, val url: String)

    suspend fun latest(): Release? = try {
        val o = JSONObject(Repo.download("https://api.github.com/repos/$REPO/releases/latest"))
        val version = o.optString("tag_name").removePrefix("v").toIntOrNull()
        val assets = o.optJSONArray("assets")
        var url = ""
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url")
        }
        if (version == null || url.isBlank()) null else Release(version, url)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    suspend fun download(act: Activity, url: String, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = act.getExternalFilesDir(null) ?: act.cacheDir
        val f = File(dir, "rockettv-update.apk")
        Repo.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("error ${r.code}")
            val body = r.body ?: throw IOException("respuesta vacía")
            val total = body.contentLength()
            body.byteStream().use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val p = (read * 100 / total).toInt()
                            if (p != last) {
                                last = p
                                withContext(Dispatchers.Main) { onProgress(p) }
                            }
                        }
                    }
                }
            }
        }
        f
    }

    fun install(act: Activity, f: File) {
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(act)
                .setTitle("Falta un permiso")
                .setMessage("Para actualizarse sola, Rocket TV necesita permiso para instalar apps.\n\n" +
                    "Ve a Ajustes → Mi Fire TV → Opciones para desarrolladores → Instalar apps desconocidas → " +
                    "Rocket TV → Activado.\n\nDespués vuelve y elige «Actualizar app» en el menú.")
                .setPositiveButton("Abrir ajustes") { _, _ ->
                    try {
                        act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")))
                    } catch (e: Exception) {
                        try { act.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (e2: Exception) { }
                    }
                }
                .setNegativeButton("Cerrar", null)
                .show()
            return
        }
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(act, "${act.packageName}.files", f)
        else Uri.fromFile(f)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        act.startActivity(i)
    }
}
