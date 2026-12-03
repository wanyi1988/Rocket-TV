package com.juan.saltv

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "¿Quién está viendo?": elegir, crear, renombrar o borrar perfiles, y la cuenta. */
class ProfilesActivity : AppCompatActivity() {

    private lateinit var store: Store
    private lateinit var row: LinearLayout
    private lateinit var actions: LinearLayout
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private var profiles: List<Cloud.Profile> = emptyList()

    companion object {
        val COLORS = intArrayOf(
            0xFF2F6FED.toInt(), 0xFFE84855.toInt(), 0xFF22A06B.toInt(),
            0xFFF59E0B.toInt(), 0xFF8B5CF6.toInt(), 0xFF0EA5E9.toInt(),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profiles)
        store = Store(this)
        row = findViewById(R.id.pRow)
        actions = findViewById(R.id.pActions)
        title = findViewById(R.id.pTitle)
        status = findViewById(R.id.pStatus)
        hint = findViewById(R.id.pHint)
    }

    override fun onResume() {
        super.onResume()
        if (Cloud.loggedIn) loadProfiles() else showLoggedOut()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun setStatus(t: String?) {
        status.text = t ?: ""
        status.visibility = if (t.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun button(label: String, action: () -> Unit): TextView {
        val b = layoutInflater.inflate(R.layout.item_button, actions, false) as TextView
        b.text = label
        b.setOnClickListener { action() }
        actions.addView(b)
        return b
    }

    // ---------- Sin cuenta ----------

    private fun showLoggedOut() {
        title.text = "Cuenta de Rocket TV"
        row.removeAllViews()
        actions.removeAllViews()
        hint.text = "Con una cuenta, tu lista, Mi lista y «Seguir viendo» se guardan en la nube.\n" +
            "Si cambias de Fire Stick, inicias sesión y lo recuperas todo. Además puedes tener varios perfiles."
        setStatus(if (Cloud.enabled) null else "La cuenta en la nube todavía no está activada en esta versión.")
        if (Cloud.enabled) {
            button("Iniciar sesión o crear cuenta") {
                startActivity(Intent(this, SetupActivity::class.java).putExtra("account", true))
            }.requestFocus()
        }
        button("Volver") { finish() }
    }

    // ---------- Perfiles ----------

    private fun loadProfiles() {
        title.text = "¿Quién está viendo?"
        hint.text = "Pulsa el botón Menú sobre un perfil para cambiarle el nombre o eliminarlo."
        show(Cloud.cachedProfiles())
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { try { Cloud.profiles() } catch (e: Exception) { null } }
            when {
                list == null -> setStatus("Sin conexión con la nube: se muestran los perfiles guardados.")
                list.isEmpty() -> createFirst()
                else -> {
                    setStatus(null)
                    show(list)
                    if (intent.getBooleanExtra("auto", false) && list.size == 1) choose(list[0])
                }
            }
        }
    }

    /** Cuenta nueva: crea su primer perfil con lo que ya hubiera en este Fire Stick. */
    private fun createFirst() {
        val name = Cloud.pendingName.ifBlank { Cloud.email.substringBefore('@').replaceFirstChar { it.uppercase() } }
            .ifBlank { "Yo" }
        lifecycleScope.launch {
            setStatus("Creando tu perfil…")
            val p = withContext(Dispatchers.IO) {
                try { Cloud.createProfile(name, 0, store.exportData(Store.LOCAL)) } catch (e: Exception) { null }
            }
            if (p == null) { setStatus("No se pudo crear el perfil. Revisa la conexión."); return@launch }
            choose(p)
        }
    }

    private fun show(list: List<Cloud.Profile>) {
        profiles = list
        row.removeAllViews()
        list.forEachIndexed { i, p ->
            val card = card(p.name, p.name.take(1).uppercase(), COLORS[p.avatar.mod(COLORS.size)])
            card.setOnClickListener { choose(p) }
            card.setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_MENU && ev.action == KeyEvent.ACTION_DOWN) { manage(p); true } else false
            }
            row.addView(card)
            if (p.id == store.profileId || (i == 0 && list.none { it.id == store.profileId })) card.post { card.requestFocus() }
        }
        if (list.size < 6) {
            val add = card("Añadir perfil", "+", 0xFF263040.toInt())
            add.setOnClickListener { addProfile() }
            row.addView(add)
            if (list.isEmpty()) add.post { add.requestFocus() }
        }
        actions.removeAllViews()
        button("Cerrar sesión (${Cloud.email})") { confirmSignOut() }
    }

    private fun card(name: String, letter: String, color: Int): View {
        val v = layoutInflater.inflate(R.layout.item_profile, row, false)
        val avatar = v.findViewById<TextView>(R.id.avatar)
        avatar.text = letter
        avatar.backgroundTintList = ColorStateList.valueOf(color)
        v.findViewById<TextView>(R.id.profileName).text = name
        v.setOnFocusChangeListener { view, f ->
            val s = if (f) 1.1f else 1f
            view.animate().scaleX(s).scaleY(s).setDuration(130).start()
        }
        return v
    }

    private fun choose(p: Cloud.Profile) {
        store.profileId = p.id
        store.profileName = p.name
        Session.profileChosen = true
        lifecycleScope.launch {
            setStatus("Cargando el perfil de ${p.name}…")
            withContext(Dispatchers.IO) { try { Cloud.pullProfile(store) } catch (e: Exception) { } }
            startActivity(Intent(this@ProfilesActivity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish()
        }
    }

    private fun askName(titleText: String, initial: String, done: (String) -> Unit) {
        val input = EditText(this)
        input.setText(initial)
        input.setSelection(initial.length)
        input.setSingleLine()
        AlertDialog.Builder(this)
            .setTitle(titleText)
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotBlank()) done(n.take(20))
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun addProfile() {
        askName("Nombre del perfil", "") { name ->
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try { Cloud.createProfile(name, profiles.size % COLORS.size); true } catch (e: Exception) { false }
                }
                if (ok) loadProfiles() else toast("No se pudo crear el perfil. Revisa la conexión.")
            }
        }
    }

    private fun manage(p: Cloud.Profile) {
        AlertDialog.Builder(this)
            .setTitle(p.name)
            .setItems(arrayOf("Cambiar nombre", "Eliminar perfil")) { _, w ->
                if (w == 0) askName("Nuevo nombre", p.name) { n ->
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.IO) { try { Cloud.renameProfile(p.id, n); true } catch (e: Exception) { false } }
                        if (ok) {
                            if (store.profileId == p.id) store.profileName = n
                            loadProfiles()
                        } else toast("No se pudo cambiar el nombre.")
                    }
                } else confirmDelete(p)
            }
            .show()
    }

    private fun confirmDelete(p: Cloud.Profile) {
        AlertDialog.Builder(this)
            .setTitle("¿Eliminar el perfil de ${p.name}?")
            .setMessage("Se borrarán su Mi lista y su «Seguir viendo». No se puede deshacer.")
            .setPositiveButton("Eliminar") { _, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { try { Cloud.deleteProfile(p.id); true } catch (e: Exception) { false } }
                    if (ok) {
                        if (store.profileId == p.id) { store.profileId = Store.LOCAL; Session.profileChosen = false }
                        loadProfiles()
                    } else toast("No se pudo eliminar el perfil.")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmSignOut() {
        AlertDialog.Builder(this)
            .setTitle("¿Cerrar sesión?")
            .setMessage("Tus datos seguirán guardados en la nube. Podrás volver a entrar cuando quieras.")
            .setPositiveButton("Cerrar sesión") { _, _ ->
                Cloud.signOut()
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
