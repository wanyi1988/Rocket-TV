package com.juan.saltv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import fi.iki.elonen.NanoHTTPD
import java.net.Inet4Address
import java.net.NetworkInterface

class SetupActivity : AppCompatActivity() {

    private var server: PhoneServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        val ip = localIp()
        val address = if (ip != null) "http://$ip:$PORT" else "Sin wifi"
        findViewById<TextView>(R.id.address).text = address
        if (ip != null) findViewById<ImageView>(R.id.qr).setImageBitmap(qr(address))

        try {
            server = PhoneServer(PORT) { src -> runOnUiThread { saved(src) } }.also {
                it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo abrir la conexión con el móvil", Toast.LENGTH_LONG).show()
        }

        val manual = findViewById<EditText>(R.id.manualUrl)
        findViewById<Button>(R.id.manualSave).setOnClickListener {
            val url = manual.text.toString().trim()
            if (url.startsWith("http")) saved(Source("m3u", url = url))
            else Toast.makeText(this, "La dirección debe empezar por http", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saved(src: Source) {
        Store(this).source = src
        Repo.clear()
        Toast.makeText(this, "Lista guardada", Toast.LENGTH_SHORT).show()
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        server?.stop()
    }

    private fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    } catch (e: Exception) { null }

    private fun qr(text: String): Bitmap {
        val size = 500
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        return bmp
    }

    companion object { const val PORT = 8080 }
}

/** Mini servidor web en la tele: el móvil abre la página y envía la lista. */
class PhoneServer(port: Int, private val onSave: (Source) -> Unit) : NanoHTTPD(port) {

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (session.method == NanoHTTPD.Method.POST) {
            try { session.parseBody(HashMap()) } catch (e: Exception) { return page(FORM.replace(MSG, ERR)) }
            val p = session.parameters
            fun v(k: String) = p[k]?.firstOrNull()?.trim().orEmpty()
            val src = if (v("type") == "xtream")
                Source("xtream", server = v("server"), user = v("user"), pass = v("pass"))
            else Source("m3u", url = v("url"))
            val ok = if (src.type == "xtream") src.server.isNotEmpty() && src.user.isNotEmpty()
            else src.url.startsWith("http")
            if (!ok) return page(FORM.replace(MSG, ERR))
            onSave(src)
            return page(DONE)
        }
        return page(FORM.replace(MSG, ""))
    }

    private fun page(html: String) = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)

    private companion object {
        const val MSG = "<!--MSG-->"
        const val ERR = "<p class=err>Faltan datos. Revisa los campos.</p>"
        const val STYLE = """
<meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{font-family:sans-serif;background:#101418;color:#fff;margin:0;padding:20px}
h1{font-size:22px}h2{font-size:17px;margin-top:28px;color:#6fa0ff}
input{width:100%;box-sizing:border-box;padding:14px;margin:6px 0;border-radius:10px;border:0;font-size:16px}
button{width:100%;padding:15px;border:0;border-radius:10px;background:#2f6fed;color:#fff;font-size:17px;margin-top:8px}
.err{background:#7a1f1f;padding:10px;border-radius:8px}
.box{background:#1c232b;padding:16px;border-radius:14px;margin-top:12px}
</style>"""
        const val FORM = """<!doctype html><html><head><meta charset=utf-8>$STYLE<title>Rocket TV</title></head><body>
<h1>Añadir lista a Rocket TV</h1>$MSG
<div class=box><h2>Lista m3u</h2>
<form method=post><input type=hidden name=type value=m3u>
<input name=url type=url placeholder="http://servidor.com/lista.m3u" required>
<button>Guardar en la tele</button></form></div>
<div class=box><h2>Cuenta Xtream</h2>
<form method=post><input type=hidden name=type value=xtream>
<input name=server placeholder="Servidor (http://servidor.com:8080)" required>
<input name=user placeholder="Usuario" autocapitalize=off required>
<input name=pass placeholder="Contraseña" autocapitalize=off required>
<button>Guardar en la tele</button></form></div>
</body></html>"""
        const val DONE = """<!doctype html><html><head><meta charset=utf-8>$STYLE</head><body>
<h1>¡Listo!</h1><p>La lista ya está en la tele. Puedes cerrar esta página.</p></body></html>"""
    }
}
