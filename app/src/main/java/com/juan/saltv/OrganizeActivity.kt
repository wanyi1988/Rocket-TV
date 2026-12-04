package com.juan.saltv

import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch

/**
 * Ordenar, renombrar y ocultar las categorías de una sección.
 * OK: coger la categoría · ↑ ↓: moverla · OK: soltarla · Mantener OK: renombrar u ocultar.
 */
class OrganizeActivity : AppCompatActivity() {

    private lateinit var store: Store
    private lateinit var org: Organizer
    private lateinit var section: Kind
    private lateinit var list: RecyclerView
    private lateinit var status: TextView
    private val names = ArrayList<String>()
    private val adapter = Adapter()
    /** Posición de la categoría que estás moviendo (-1 = ninguna). */
    private var moving = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_organize)
        store = Store(this)
        section = try { Kind.valueOf(intent.getStringExtra("section") ?: "LIVE") } catch (e: Exception) { Kind.LIVE }
        org = Organizer(store, section)
        val title = when (section) { Kind.LIVE -> "TV en directo"; Kind.MOVIE -> "Películas"; else -> "Series" }
        findViewById<TextView>(R.id.oTitle).text = "Organizar categorías · $title"
        status = findViewById(R.id.oStatus)
        list = findViewById(R.id.oList)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.itemAnimator = null

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (moving >= 0) drop() else finish()
            }
        })
        load()
    }

    private fun load() {
        status.text = "Cargando…"
        lifecycleScope.launch {
            val cats = try { Repo.categories(store.sources, section).map { it.name } } catch (e: Exception) {
                status.text = "No se pudieron cargar las categorías: ${e.message ?: "error de conexión"}"
                return@launch
            }
            org = Organizer(store, section)
            names.clear()
            names.addAll(org.ordered((cats + org.customCategories()).distinct()))
            adapter.notifyDataSetChanged()
            status.text = if (names.isEmpty()) "No hay categorías en esta sección." else
                "OK: coger y soltar · ↑ ↓: mover · Mantén pulsado OK: cambiar nombre u ocultar"
            list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        }
    }

    private fun focus(pos: Int) {
        list.scrollToPosition(pos)
        list.post { list.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
    }

    private fun drop() {
        val p = moving
        moving = -1
        org.saveOrder(names)
        if (p >= 0) adapter.notifyItemChanged(p)
        Toast.makeText(this, "Orden guardado", Toast.LENGTH_SHORT).show()
    }

    private fun swap(from: Int, to: Int) {
        if (to !in names.indices) return
        val n = names.removeAt(from)
        names.add(to, n)
        moving = to
        adapter.notifyItemMoved(from, to)
        adapter.notifyItemChanged(minOf(from, to))
        adapter.notifyItemChanged(maxOf(from, to))
        focus(to)
    }

    private fun options(pos: Int) {
        val n = names.getOrNull(pos) ?: return
        val hidden = org.isHidden(n)
        val opts = arrayOf("Cambiar nombre", if (hidden) "Mostrar categoría" else "Ocultar categoría",
            "Restablecer el orden original de todas")
        AlertDialog.Builder(this)
            .setTitle(org.label(n))
            .setItems(opts) { _, w ->
                when (w) {
                    0 -> Organizer.askName(this, "Nuevo nombre", org.label(n)) { to ->
                        org.rename(n, to); org = Organizer(store, section); adapter.notifyItemChanged(pos)
                    }
                    1 -> { org.setHidden(n, !hidden); org = Organizer(store, section); adapter.notifyItemChanged(pos) }
                    2 -> { org.resetOrder(); load() }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false) as TextView
            val h = VH(tv)
            tv.setOnClickListener {
                val p = h.bindingAdapterPosition
                if (p == RecyclerView.NO_POSITION) return@setOnClickListener
                if (moving == p) drop() else {
                    val old = moving
                    moving = p
                    if (old >= 0) notifyItemChanged(old)
                    notifyItemChanged(p)
                }
            }
            tv.setOnLongClickListener {
                val p = h.bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION && moving < 0) options(p)
                true
            }
            tv.setOnKeyListener { _, code, ev ->
                val p = h.bindingAdapterPosition
                if (ev.action == KeyEvent.ACTION_DOWN && moving >= 0 && p == moving) {
                    when (code) {
                        KeyEvent.KEYCODE_DPAD_UP -> { swap(p, p - 1); true }
                        KeyEvent.KEYCODE_DPAD_DOWN -> { swap(p, p + 1); true }
                        else -> false
                    }
                } else false
            }
            return h
        }

        override fun getItemCount() = names.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val n = names[position]
            val mark = if (position == moving) "↕  " else ""
            val extra = if (org.isHidden(n)) "   (oculta)" else ""
            h.tv.text = "$mark${position + 1}.  ${org.label(n)}$extra"
            h.tv.isSelected = position == moving
            h.tv.alpha = if (org.isHidden(n)) 0.5f else 1f
        }
    }
}
