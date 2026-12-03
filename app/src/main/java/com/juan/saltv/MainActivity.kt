package com.juan.saltv

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private class Screen(val title: String, val dynamic: Boolean = false, val loader: suspend () -> List<Item>) {
        var data: List<Item>? = null
        var focus = 0
    }

    private val stack = ArrayList<Screen>()
    private lateinit var store: Store
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var list: RecyclerView
    private lateinit var adapter: CardAdapter
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        if (store.source == null) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        titleView = findViewById(R.id.title)
        statusView = findViewById(R.id.status)
        list = findViewById(R.id.list)
        adapter = CardAdapter { item, pos -> onClick(item, pos) }
        list.layoutManager = GridLayoutManager(this, 5)
        list.adapter = adapter
        stack.add(homeScreen())

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (stack.size > 1) {
                    job?.cancel()
                    stack.removeAt(stack.size - 1)
                    show(stack.last())
                } else finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        val top = stack.lastOrNull() ?: return
        if (top.dynamic || top.data == null) show(top)
    }

    private fun src() = store.source ?: Source("m3u")

    private fun homeScreen() = Screen("Inicio", dynamic = true) {
        val l = ArrayList<Item>()
        if (store.continueList().isNotEmpty()) l.add(Item("Seguir viendo", kind = Kind.FOLDER, id = "continue"))
        l.add(Item("TV en directo", kind = Kind.FOLDER, id = "section", extra = Kind.LIVE.name))
        l.add(Item("Películas", kind = Kind.FOLDER, id = "section", extra = Kind.MOVIE.name))
        l.add(Item("Series", kind = Kind.FOLDER, id = "section", extra = Kind.SERIES.name))
        l.add(Item("Cambiar lista", kind = Kind.FOLDER, id = "setup"))
        l
    }

    private fun push(s: Screen, fromPos: Int) {
        stack.lastOrNull()?.focus = fromPos
        stack.add(s)
        show(s)
    }

    private fun onClick(item: Item, pos: Int) {
        val current = stack.last()
        when {
            item.kind == Kind.FOLDER && item.id == "setup" ->
                startActivity(Intent(this, SetupActivity::class.java))
            item.kind == Kind.FOLDER && item.id == "continue" ->
                push(Screen("Seguir viendo", dynamic = true) { store.continueList() }, pos)
            item.kind == Kind.FOLDER && item.id == "section" -> {
                val k = Kind.valueOf(item.extra)
                push(Screen(item.name) { Repo.categories(src(), k) }, pos)
            }
            item.kind == Kind.FOLDER -> {
                val k = Kind.valueOf(item.extra)
                push(Screen(item.name) { Repo.items(src(), k, item.id) }, pos)
            }
            item.kind == Kind.SERIES ->
                push(Screen(item.name) { Repo.episodes(src(), item.id) }, pos)
            else -> {
                current.focus = pos
                val playable = (current.data ?: listOf(item)).filter { it.kind != Kind.FOLDER && it.kind != Kind.SERIES }
                Session.items = playable
                Session.index = playable.indexOf(item).coerceAtLeast(0)
                Session.autoNext = item.kind == Kind.EPISODE && !current.dynamic
                startActivity(Intent(this, PlayerActivity::class.java))
            }
        }
    }

    private fun show(s: Screen) {
        job?.cancel()
        titleView.text = stack.joinToString("  ›  ") { it.title }
        val cached = s.data
        if (cached != null && !s.dynamic) {
            display(s, cached)
            return
        }
        adapter.submit(emptyList())
        status("Cargando…")
        job = lifecycleScope.launch {
            try {
                val d = s.loader()
                s.data = d
                display(s, d)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status("No se pudo cargar: ${e.message ?: "error de conexión"}. Pulsa Atrás y vuelve a intentarlo.")
            }
        }
    }

    private fun display(s: Screen, d: List<Item>) {
        adapter.submit(d)
        status(if (d.isEmpty()) "No hay nada aquí." else null)
        val f = s.focus.coerceIn(0, (d.size - 1).coerceAtLeast(0))
        list.post {
            list.scrollToPosition(f)
            list.post { list.findViewHolderForAdapterPosition(f)?.itemView?.requestFocus() }
        }
    }

    private fun status(text: String?) {
        statusView.text = text ?: ""
        statusView.visibility = if (text == null) View.GONE else View.VISIBLE
    }
}

class CardAdapter(private val onClick: (Item, Int) -> Unit) : RecyclerView.Adapter<CardAdapter.VH>() {
    private var items: List<Item> = emptyList()

    fun submit(l: List<Item>) {
        items = l
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val img: ImageView = v.findViewById(R.id.img)
        val name: TextView = v.findViewById(R.id.name)
        val sub: TextView = v.findViewById(R.id.sub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_card, parent, false)
        v.setOnFocusChangeListener { view, focused ->
            val s = if (focused) 1.07f else 1f
            view.animate().scaleX(s).scaleY(s).setDuration(120).start()
        }
        return VH(v)
    }

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val it = items[position]
        h.name.text = it.name
        h.sub.text = it.sub
        h.sub.visibility = if (it.sub.isBlank()) View.GONE else View.VISIBLE
        if (it.logo.isNotBlank()) {
            h.img.visibility = View.VISIBLE
            h.img.load(it.logo) { crossfade(false) }
        } else {
            h.img.dispose()
            h.img.setImageDrawable(null)
            h.img.visibility = View.GONE
        }
        h.itemView.setOnClickListener { _ ->
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(items[p], p)
        }
    }
}
