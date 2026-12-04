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
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import fi.iki.elonen.NanoHTTPD
import java.net.Inet4Address
import java.net.NetworkInterface

/** Pantalla de la tele con el QR: desde el móvil se inicia sesión y se añaden o quitan listas. */
class SetupActivity : AppCompatActivity() {

    private var server: PhoneServer? = null
    private lateinit var store: Store
    private lateinit var statusView: TextView
    /** Se han cambiado las listas en esta visita (al salir hay que recargar todo). */
    private var changed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        store = Store(this)
        statusView = findViewById(R.id.setupStatus)

        val accountMode = intent.getBooleanExtra("account", false)
        val hasLists = store.sources.isNotEmpty()
        findViewById<TextView>(R.id.setupTitle).text = when {
            accountMode -> "Inicia sesión desde el móvil"
            hasLists -> "Mis listas"
            Cloud.enabled && !Cloud.loggedIn -> "Inicia sesión o añade tu lista desde el móvil"
            else -> "Añade tu lista desde el móvil"
        }
        findViewById<TextView>(R.id.step3).text = when {
            hasLists -> "3. Desde el móvil puedes añadir otra lista (ponle un nombre: TDT, Cine…) o quitar una."
            Cloud.enabled && !Cloud.loggedIn -> "3. Inicia sesión (o crea tu cuenta) para recuperar todo, o pega directamente tu lista."
            else -> "3. Pega tu lista m3u o tus datos Xtream y pulsa Guardar."
        }
        showLists()

        val ip = localIp()
        val address = if (ip != null) "http://$ip:$PORT" else "Sin wifi"
        findViewById<TextView>(R.id.address).text = address
        if (ip != null) findViewById<ImageView>(R.id.qr).setImageBitmap(qr(address))

        try {
            server = PhoneServer(
                PORT,
                lists = { store.sources },
                onAdd = { src -> add(src) },
                onRemove = { i -> remove(i) },
                onRename = { i, name -> rename(i, name) },
                onUpload = { name, text -> upload(name, text) },
                uploadInCloud = { lastUploadCloud },
                onAccount = { action, email, pass, name -> account(action, email, pass, name) },
            ).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo abrir la conexión con el móvil", Toast.LENGTH_LONG).show()
        }

        val manual = findViewById<EditText>(R.id.manualUrl)
        findViewById<Button>(R.id.manualSave).setOnClickListener {
            val url = cleanUrl(manual.text.toString())
            if (url.startsWith("http")) {
                add(Source("m3u", url = url))
                manual.setText("")
            } else Toast.makeText(this, "La dirección debe empezar por http", Toast.LENGTH_SHORT).show()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (changed && store.sources.isNotEmpty()) goOn() else finish()
            }
        })
    }

    private fun showLists(extra: String? = null) {
        val l = store.sources
        val text = buildString {
            if (extra != null) append(extra).append("\n")
            if (l.isNotEmpty()) append("Tus listas: ").append(l.mapIndexed { i, s -> s.label(i) }.joinToString("  ·  "))
            if (changed) append("\nPulsa Atrás para volver con las listas nuevas.")
        }
        statusView.text = text
        statusView.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    /** Siguiente pantalla: elegir perfil (si hay cuenta) o la principal. */
    private fun goOn() {
        val next = if (Cloud.loggedIn && !Session.profileChosen)
            Intent(this, ProfilesActivity::class.java).putExtra("auto", true)
        else Intent(this, MainActivity::class.java)
        startActivity(next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    /** Añade (o sustituye, si ya estaba) una lista. Devuelve cuántas hay ahora. */
    private fun add(src: Source): Int {
        val before = store.sources
        val first = before.isEmpty()
        val named = if (src.name.isBlank()) src.copy(name = src.label(before.size)) else src
        val list = before.filterNot { it.sameAs(named) } + named
        store.sources = list
        Repo.clear()
        Cloud.pushSourcesLater(list)
        changed = true
        runOnUiThread {
            Toast.makeText(this, "Lista «${named.name}» guardada", Toast.LENGTH_SHORT).show()
            if (first) goOn() else showLists("✓ Lista «${named.name}» añadida.")
        }
        return list.size
    }

    /**
     * Lista subida como archivo desde el móvil: se guarda en el Fire Stick y una copia en la nube.
     * Se ejecuta en el hilo del servidor web, así que puede esperar a la nube.
     */
    private fun upload(name: String, text: String): Int {
        val id = java.util.UUID.randomUUID().toString()
        Repo.saveUpload(id, text)
        val label = name.ifBlank { "Archivo ${store.sources.size + 1}" }.take(30)
        if (Cloud.loggedIn) {
            lastUploadCloud = try { Cloud.putUpload(id, label, text); true } catch (e: Exception) { false }
        }
        val count = add(Source("m3u", url = "local:$id", name = label))
        if (Cloud.loggedIn) {
            try { Cloud.putSources(store.sources); store.sourcesDirty = false } catch (e: Exception) { }
        }
        return count
    }

    /** Si la última subida llegó a la nube (para avisar en el móvil). */
    @Volatile var lastUploadCloud = true

    private fun rename(i: Int, name: String) {
        val l = store.sources
        if (i !in l.indices || name.isBlank()) return
        val list = l.mapIndexed { j, s -> if (j == i) s.copy(name = name.take(30)) else s }
        store.sources = list
        Repo.clear()
        Cloud.pushSourcesLater(list)
        changed = true
        runOnUiThread { showLists("Lista renombrada a «${name.take(30)}».") }
    }

    private fun remove(i: Int) {
        val l = store.sources
        if (i !in l.indices) return
        val gone = l[i]
        if (gone.url.startsWith("local:")) {
            val id = gone.url.removePrefix("local:")
            Repo.deleteUpload(id)
            Cloud.deleteUploadLater(id)
        }
        val list = l.filterIndexed { j, _ -> j != i }
        store.sources = list
        Repo.clear()
        Cloud.pushSourcesLater(list)
        changed = true
        runOnUiThread { showLists("Lista «${gone.label(i)}» quitada.") }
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
            val lists = Cloud.afterLogin(store)
            runOnUiThread {
                if (lists.isNotEmpty()) goOn()
                else showLists("✓ Sesión iniciada como ${Cloud.email}. Ahora añade tu lista desde el móvil.")
            }
            if (lists.isNotEmpty()) "done" else "need_list"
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

/** Mini servidor web en la tele: el móvil abre la página para iniciar sesión y gestionar las listas. */
class PhoneServer(
    port: Int,
    private val lists: () -> List<Source>,
    private val onAdd: (Source) -> Int,
    private val onRemove: (Int) -> Unit,
    private val onRename: (Int, String) -> Unit,
    private val onUpload: (String, String) -> Int,
    private val uploadInCloud: () -> Boolean,
    private val onAccount: (action: String, email: String, pass: String, name: String) -> String,
) : NanoHTTPD(port) {

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun accountBox(): String = when {
        !Cloud.enabled -> ""
        Cloud.loggedIn -> "<div class=box><h2>Cuenta</h2><p>✓ Sesión iniciada como <b>${esc(Cloud.email)}</b></p></div>"
        else -> ACCOUNT
    }

    private fun listsBox(): String {
        val l = lists()
        if (l.isEmpty()) return ""
        val rows = l.mapIndexed { i, s ->
            val what = when {
                s.type == "xtream" -> "Xtream · ${esc(s.server)}"
                s.url.startsWith("local:") -> "Archivo subido"
                else -> esc(s.url)
            }
            "<div class=item><div class=row><div><b>${esc(s.label(i))}</b><br><span class=small>$what</span></div>" +
                "<form method=post><input type=hidden name=type value=remove><input type=hidden name=idx value=$i>" +
                "<button class=del>Quitar</button></form></div>" +
                "<form method=post class=rename><input type=hidden name=type value=rename><input type=hidden name=idx value=$i>" +
                "<input name=name value=\"${esc(s.label(i))}\" maxlength=30><button class=ren>Cambiar nombre</button></form></div>"
        }.joinToString("")
        return "<div class=box><h2>Tus listas</h2>$rows</div>"
    }

    private fun form(msg: String = "") =
        FORM.replace(MSG, msg).replace(ACC, accountBox()).replace(LISTS, listsBox())

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (session.method != NanoHTTPD.Method.POST) return page(form())
        val files = HashMap<String, String>()
        try { session.parseBody(files) } catch (e: Exception) { return page(form(err("No se pudo leer el formulario."))) }
        val p = session.parameters
        fun v(k: String) = p[k]?.firstOrNull()?.trim().orEmpty()

        when (v("type")) {
            "account" -> {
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
            "upload" -> {
                val path = files["file"] ?: return page(form(err("Elige un archivo .m3u.")))
                val f = java.io.File(path)
                if (f.length() > 8L * 1024 * 1024) return page(form(err("El archivo es demasiado grande (máximo 8 MB).")))
                val text = try { leerTexto(f.readBytes()) } catch (e: Exception) { "" }
                if (!text.contains("#EXTINF", ignoreCase = true)) return page(form(err("Ese archivo no parece una lista m3u (no tiene líneas #EXTINF).")))
                val fileName = p["file"]?.firstOrNull().orEmpty().substringBeforeLast('.')
                val count = onUpload(v("name").ifBlank { fileName }, text)
                val channels = Regex("#EXTINF").findAll(text).count()
                val nube = if (!Cloud.loggedIn) "" else if (uploadInCloud()) " Copia guardada en tu cuenta." else
                    " Ojo: no se pudo guardar la copia en la nube (está solo en este Fire Stick)."
                return page(form(ok("Archivo subido a la tele: $channels canales. Tienes $count ${if (count == 1) "lista" else "listas"}.$nube")))
            }
            "rename" -> {
                val i = v("idx").toIntOrNull() ?: -1
                val name = v("name")
                if (name.isBlank()) return page(form(err("Escribe un nombre para la lista.")))
                onRename(i, name)
                return page(form(ok("Lista renombrada a «${esc(name.take(30))}».")))
            }
            "remove" -> {
                val i = v("idx").toIntOrNull() ?: -1
                val name = lists().getOrNull(i)?.label(i) ?: ""
                onRemove(i)
                return page(form(ok("Lista «${esc(name)}» quitada.")))
            }
        }

        val src = if (v("type") == "xtream")
            Source("xtream", server = cleanUrl(v("server")), user = v("user"), pass = v("pass"), name = v("name"))
        else Source("m3u", url = cleanUrl(v("url")), name = v("name"))
        val valid = if (src.type == "xtream") src.server.isNotEmpty() && src.user.isNotEmpty()
        else src.url.startsWith("http")
        if (!valid) return page(form(err("Faltan datos. Revisa los campos.")))
        val count = onAdd(src)
        return page(form(ok("Lista guardada en la tele. Tienes $count ${if (count == 1) "lista" else "listas"}. " +
            "Puedes añadir otra o cerrar esta página.")))
    }

    /** Texto del archivo, aunque venga en UTF-16 o con marca BOM. */
    private fun leerTexto(b: ByteArray): String = when {
        b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() -> String(b, 2, b.size - 2, Charsets.UTF_16LE)
        b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte() -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
        b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte() -> String(b, 3, b.size - 3, Charsets.UTF_8)
        else -> String(b, Charsets.UTF_8)
    }

    private fun err(t: String) = "<p class=err>$t</p>"
    private fun ok(t: String) = "<p class=ok>$t</p>"
    private fun done(t: String) = DONE.replace(MSG, t)

    private fun page(html: String) = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)

    private companion object {
        const val MSG = "<!--MSG-->"
        const val ACC = "<!--ACCOUNT-->"
        const val LISTS = "<!--LISTS-->"
        const val STYLE = """
<meta name=viewport content="width=device-width,initial-scale=1">
<style>
body{font-family:sans-serif;background:#101418;color:#fff;margin:0;padding:20px}
h1{font-size:22px}h2{font-size:17px;margin:0 0 6px;color:#6fa0ff}
p{line-height:1.4}
input{width:100%;box-sizing:border-box;padding:14px;margin:6px 0;border-radius:10px;border:0;font-size:16px}
button{width:100%;padding:15px;border:0;border-radius:10px;background:#2f6fed;color:#fff;font-size:17px;margin-top:8px}
button.alt{background:#263040}
button.del{width:auto;padding:9px 14px;font-size:14px;background:#7a1f1f;margin:0}
.item{border-top:1px solid #263040;padding:8px 0}
.row{display:flex;justify-content:space-between;align-items:center;gap:10px}
.rename{display:flex;gap:8px;align-items:center;margin-top:6px}
.rename input{margin:0;padding:10px}
button.ren{width:auto;padding:10px 12px;font-size:14px;background:#263040;margin:0;white-space:nowrap}
.row div{overflow-wrap:anywhere}
.err{background:#7a1f1f;padding:10px;border-radius:8px}
.ok{background:#14532d;padding:10px;border-radius:8px}
.box{background:#1c232b;padding:16px;border-radius:14px;margin-top:12px}
.small{color:#9aa7b4;font-size:13px}
</style>"""
        const val ACCOUNT = """<div class=box><h2>Cuenta Rocket TV</h2>
<p class=small>Inicia sesión para recuperar tus listas, Mi lista y «Seguir viendo» en cualquier Fire Stick.</p>
<form method=post><input type=hidden name=type value=account>
<input name=email type=email placeholder="Correo electrónico" autocapitalize=off required>
<input name=pass type=password placeholder="Contraseña (mínimo 6 caracteres)" required>
<input name=name placeholder="Tu nombre (solo al crear la cuenta)">
<button name=action value=login>Entrar</button>
<button name=action value=signup class=alt>Crear cuenta nueva</button></form></div>"""
        const val FORM = """<!doctype html><html><head><meta charset=utf-8>$STYLE<title>Rocket TV</title></head><body>
<h1>Rocket TV</h1>$MSG
$ACC
$LISTS
<div class=box><h2>Añadir lista m3u</h2>
<form method=post><input type=hidden name=type value=m3u>
<input name=name placeholder="Nombre (TDT, Cine, Deportes…)">
<input name=url type=url placeholder="http://servidor.com/lista.m3u" required>
<button>Guardar en la tele</button></form></div>
<div class=box><h2>Subir archivo .m3u</h2>
<p class=small>Elige una lista guardada en este móvil.</p>
<form method=post enctype="multipart/form-data"><input type=hidden name=type value=upload>
<input name=name placeholder="Nombre (Mi lista, Cine…)">
<input type=file name=file required>
<button>Subir a la tele</button></form></div>
<div class=box><h2>Añadir cuenta Xtream</h2>
<form method=post><input type=hidden name=type value=xtream>
<input name=name placeholder="Nombre (Cine, Series…)">
<input name=server placeholder="Servidor (http://servidor.com:8080)" required>
<input name=user placeholder="Usuario" autocapitalize=off required>
<input name=pass placeholder="Contraseña" autocapitalize=off required>
<button>Guardar en la tele</button></form></div>
</body></html>"""
        const val DONE = """<!doctype html><html><head><meta charset=utf-8>$STYLE</head><body>
<h1>¡Listo!</h1><p>$MSG</p></body></html>"""
    }
}
