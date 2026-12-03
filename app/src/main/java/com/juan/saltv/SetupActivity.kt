package com.juan.saltv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.View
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

/** Pantalla de la tele con el QR: desde el móvil se inicia sesión o se añade la lista. */
class SetupActivity : AppCompatActivity() {

    private var server: PhoneServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        val accountMode = intent.getBooleanExtra("account", false)
        findViewById<TextView>(R.id.setupTitle).text = when {
            accountMode -> "Inicia sesión desde el móvil"
            Cloud.enabled && !Cloud.loggedIn -> "Inicia sesión o añade tu lista desde el móvil"
            else -> "Añade tu lista desde el móvil"
        }
        if (Cloud.enabled) {
            findViewById<TextView>(R.id.step3).text =
                if (Cloud.loggedIn) "3. Pega tu lista m3u o tus datos Xtream y pulsa Guardar."
                else "3. Inicia sesión (o crea tu cuenta) para recuperar todo, o pega directamente tu lista."
        }

        val ip = localIp()
        val address = if (ip != null) "http://$ip:$PORT" else "Sin wifi"
        findViewById<TextView>(R.id.address).text = address
        if (ip != null) findViewById<ImageView>(R.id.qr).setImageBitmap(qr(address))

        try {
            server = PhoneServer(
                PORT,
                onSave = { src -> runOnUiThread { saved(src) } },
                onAccount = { action, email, pass, name -> account(action, email, pass, name) },
            ).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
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

    /** Siguiente pantalla: elegir perfil (si hay cuenta) o la principal. */
    private fun goOn() {
        val next = if (Cloud.loggedIn && !Session.profileChosen)
            Intent(this, ProfilesActivity::class.java).putExtra("auto", true)
        else Intent(this, MainActivity::class.java)
        startActivity(next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    private fun saved(src: Source) {
        Store(this).source = src
        Repo.clear()
        Cloud.pushSourceLater(src)
        Toast.makeText(this, "Lista guardada", Toast.LENGTH_SHORT).show()
        goOn()
    }

    /**
     * Inicio de sesión o cuenta nueva (se ejecuta en el hilo del servidor web).
     * Devuelve "done", "need_list", "confirm" o "error:mensaje".
     */
    private fun account(action: String, email: String, pass: String, name: String): String = try {
        if (action == "signup" && !Cloud.signUp(email, pass)) {
            "confirm"
        } else {
            if (action != "signup") Cloud.signIn(email, pass)
            Cloud.pendingName = name
            Session.profileChosen = false
            val src = Cloud.afterLogin(Store(this))
            runOnUiThread {
                if (src != null) goOn()
                else {
                    val st = findViewById<TextView>(R.id.setupStatus)
                    st.text = "✓ Sesión iniciada como ${Cloud.email}. Ahora añade tu lista desde el móvil."
                    st.visibility = View.VISIBLE
                }
            }
            if (src != null) "done" else "need_list"
        }
    } catch (e: Exception) {
        "error:" + (e.message ?: "error de conexión")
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

/** Mini servidor web en la tele: el móvil abre la página para iniciar sesión o enviar la lista. */
class PhoneServer(
    port: Int,
    private val onSave: (Source) -> Unit,
    private val onAccount: (action: String, email: String, pass: String, name: String) -> String,
) : NanoHTTPD(port) {

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun accountBox(): String = when {
        !Cloud.enabled -> ""
        Cloud.loggedIn -> "<div class=box><h2>Cuenta</h2><p>✓ Sesión iniciada como <b>${esc(Cloud.email)}</b></p></div>"
        else -> ACCOUNT
    }

    private fun form(msg: String = "") = FORM.replace(MSG, msg).replace(ACC, accountBox())

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (session.method != NanoHTTPD.Method.POST) return page(form())
        try { session.parseBody(HashMap()) } catch (e: Exception) { return page(form(err("No se pudo leer el formulario."))) }
        val p = session.parameters
        fun v(k: String) = p[k]?.firstOrNull()?.trim().orEmpty()

        if (v("type") == "account") {
            val email = v("email")
            val pass = p["pass"]?.firstOrNull().orEmpty()
            if (email.isBlank() || pass.isBlank()) return page(form(err("Escribe tu correo y tu contraseña.")))
            val r = onAccount(v("action"), email, pass, v("name"))
            return when {
                r == "done" -> page(done("Sesión iniciada. Ya puedes mirar la tele."))
                r == "need_list" -> page(form(ok("Sesión iniciada como ${esc(email)}. Ahora añade tu lista aquí abajo.")))
                r == "confirm" -> page(form(ok("Te hemos enviado un correo a ${esc(email)}. Ábrelo, confirma la cuenta y vuelve aquí para pulsar «Entrar».")))
                else -> page(form(err(esc(r.removePrefix("error:")))))
            }
        }

        val src = if (v("type") == "xtream")
            Source("xtream", server = v("server"), user = v("user"), pass = v("pass"))
        else Source("m3u", url = v("url"))
        val valid = if (src.type == "xtream") src.server.isNotEmpty() && src.user.isNotEmpty()
        else src.url.startsWith("http")
        if (!valid) return page(form(err("Faltan datos. Revisa los campos.")))
        onSave(src)
        return page(done("La lista ya está en la tele. Puedes cerrar esta página."))
    }

    private fun err(t: String) = "<p class=err>$t</p>"
    private fun ok(t: String) = "<p class=ok>$t</p>"
    private fun done(t: String) = DONE.replace(MSG, t)

    private fun page(html: String) = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)

    private companion object {
        const val MSG = "<!--MSG-->"
        const val ACC = "<!--ACCOUNT-->"
        const val STYLE = """
<meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{font-family:sans-serif;background:#101418;color:#fff;margin:0;padding:20px}
h1{font-size:22px}h2{font-size:17px;margin:0 0 6px;color:#6fa0ff}
p{line-height:1.4}
input{width:100%;box-sizing:border-box;padding:14px;margin:6px 0;border-radius:10px;border:0;font-size:16px}
button{width:100%;padding:15px;border:0;border-radius:10px;background:#2f6fed;color:#fff;font-size:17px;margin-top:8px}
button.alt{background:#263040}
.err{background:#7a1f1f;padding:10px;border-radius:8px}
.ok{background:#14532d;padding:10px;border-radius:8px}
.box{background:#1c232b;padding:16px;border-radius:14px;margin-top:12px}
.small{color:#9aa7b4;font-size:13px}
</style>"""
        const val ACCOUNT = """<div class=box><h2>Cuenta Rocket TV</h2>
<p class=small>Inicia sesión para recuperar tu lista, Mi lista y «Seguir viendo» en cualquier Fire Stick.</p>
<form method=post><input type=hidden name=type value=account>
<input name=email type=email placeholder="Correo electrónico" autocapitalize=off required>
<input name=pass type=password placeholder="Contraseña (mínimo 6 caracteres)" required>
<input name=name placeholder="Tu nombre (solo al crear la cuenta)">
<button name=action value=login>Entrar</button>
<button name=action value=signup class=alt>Crear cuenta nueva</button></form></div>"""
        const val FORM = """<!doctype html><html><head><meta charset=utf-8>$STYLE<title>Rocket TV</title></head><body>
<h1>Rocket TV</h1>$MSG
$ACC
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
<h1>¡Listo!</h1><p>$MSG</p></body></html>"""
    }
}
