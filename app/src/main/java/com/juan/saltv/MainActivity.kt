package com.juan.saltv

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pantalla principal estilo plataforma de streaming:
 * menú a la izquierda, imagen grande arriba y filas de carátulas que se desplazan a los lados.
 */
class MainActivity : AppCompatActivity() {

    class Row(
        val title: String,
        val wide: Boolean,
        val isContinue: Boolean = false,
        val isHidden: Boolean = false,
        val loader: suspend () -> List<Item>,
    ) {
        var data: List<Item>? = null
        var loading = false
        var error = false
    }

    class Page(
        val name: String,
        val menu: Int,
        val dynamic: Boolean = false,
        val heroImage: String = "",
        val loader: suspend () -> List<Row>,
    ) {
        var rows: List<Row>? = null
        var focusRow = 0
        val rowPos = HashMap<String, Int>()
    }

    private val stack = ArrayList<Page>()
    private lateinit var store: Store
    private lateinit var menu: LinearLayout
    private val menuViews = ArrayList<TextView>()
    private lateinit var heroImg: ImageView
    private lateinit var heroTitle: TextView
    private lateinit var heroSub: TextView
    private lateinit var statusView: TextView
    private lateinit var rowsView: RecyclerView
    private lateinit var rowsAdapter: RowsAdapter
    private var pageJob: Job? = null
    private var pendingFocus = false

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun srcs() = store.sources

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        if (store.sources.isEmpty()) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        if (Cloud.loggedIn && !Session.profileChosen) {
            startActivity(Intent(this, ProfilesActivity::class.java).putExtra("auto", true))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        menu = findViewById(R.id.menu)
        heroImg = findViewById(R.id.heroImg)
        heroTitle = findViewById(R.id.heroTitle)
        heroSub = findViewById(R.id.heroSub)
        statusView = findViewById(R.id.status)
        rowsView = findViewById(R.id.rows)

        val profileLabel = when {
            Cloud.loggedIn && store.profileName.isNotBlank() -> "Perfil: ${store.profileName}"
            Cloud.loggedIn -> "Perfiles"
            else -> "Cuenta"
        }
        listOf("Buscar", "Inicio", "TV en directo", "Películas", "Series", "Mi lista", profileLabel, "Mis listas", "Organizar", "Actualizar app").forEachIndexed { i, label ->
            val tv = layoutInflater.inflate(R.layout.item_menu, menu, false) as TextView
            tv.text = label
            tv.setOnClickListener { onMenu(i) }
            menu.addView(tv)
            menuViews.add(tv)
        }

        rowsAdapter = RowsAdapter()
        rowsView.layoutManager = LinearLayoutManager(this)
        rowsView.adapter = rowsAdapter
        rowsView.itemAnimator = null

        open(homePage(), replace = true)

        lifecycleScope.launch {
            delay(4000)
            checkUpdate(manual = false)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    stack.size > 1 -> {
                        stack.removeAt(stack.size - 1)
                        show(stack.last())
                    }
                    rowsView.hasFocus() -> menuViews[stack.last().menu].requestFocus()
                    else -> finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        val p = stack.lastOrNull() ?: return
        if (Session.orgChanged) {
            Session.orgChanged = false
            stack.forEach { it.rows = null }
            show(p)
            return
        }
        if (p.dynamic && p.rows != null) {
            p.rows = null
            show(p)
        }
    }

    // ---------- Actualizaciones ----------

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun checkUpdate(manual: Boolean) {
        if (!manual && Updater.asked) return
        lifecycleScope.launch {
            if (manual) toast("Buscando actualizaciones…")
            val r = Updater.latest()
            when {
                r == null -> if (manual) toast("No se pudo comprobar. Revisa la conexión.")
                r.version <= BuildConfig.VERSION_CODE ->
                    if (manual) toast("Ya tienes la última versión (v${BuildConfig.VERSION_CODE}).")
                else -> {
                    Updater.asked = true
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Nueva versión disponible")
                        .setMessage("Hay una versión nueva de Rocket TV (v${r.version}). Tienes la v${BuildConfig.VERSION_CODE}.\n\n" +
                            "¿Actualizar ahora? Tu lista y tu progreso se conservan.")
                        .setPositiveButton("Actualizar") { _, _ -> doUpdate(r) }
                        .setNegativeButton("Ahora no", null)
                        .show()
                }
            }
        }
    }

    private fun doUpdate(r: Updater.Release) {
        val dlg = AlertDialog.Builder(this)
            .setTitle("Actualizando Rocket TV")
            .setMessage("Descargando… 0%")
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            try {
                val f = Updater.download(this@MainActivity, r.url) { p -> dlg.setMessage("Descargando… $p%") }
                dlg.dismiss()
                Updater.install(this@MainActivity, f)
            } catch (e: CancellationException) {
                dlg.dismiss()
                throw e
            } catch (e: Exception) {
                dlg.dismiss()
                toast("No se pudo descargar la actualización: ${e.message ?: "error de conexión"}")
            }
        }
    }

    // ---------- Páginas ----------

    private fun onMenu(i: Int) {
        when (i) {
            0 -> startActivity(Intent(this, SearchActivity::class.java))
            1 -> open(homePage(), true)
            2 -> open(sectionPage("TV en directo", 2, Kind.LIVE), true)
            3 -> open(sectionPage("Películas", 3, Kind.MOVIE), true)
            4 -> open(sectionPage("Series", 4, Kind.SERIES), true)
            5 -> open(myListPage(), true)
            6 -> startActivity(Intent(this, ProfilesActivity::class.java))
            7 -> startActivity(Intent(this, SetupActivity::class.java))
            8 -> chooseOrganize()
            9 -> checkUpdate(manual = true)
        }
    }

    private fun homePage() = Page("Inicio", 1, dynamic = true) {
        Cloud.pullIfStale(store)
        val src = srcs()
        val rows = ArrayList<Row>()
        val cont = store.continueList()
        if (cont.isNotEmpty()) {
            rows.add(Row("Seguir viendo", wide = false, isContinue = true) { store.continueList() }.also { it.data = cont })
        }
        val favs = store.favorites()
        if (favs.isNotEmpty()) rows.add(Row("Mi lista", wide = false) { favs }.also { it.data = favs })
        val recent = try { store.visible(Repo.recent(src)) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
        if (recent.isNotEmpty()) rows.add(Row("Añadidos recientemente", wide = false) { recent }.also { it.data = recent })
        for ((kind, label) in listOf(Kind.MOVIE to "Películas", Kind.SERIES to "Series", Kind.LIVE to "TV en directo")) {
            val cats = try { Repo.categories(src, kind) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            val perList = if (src.size > 1) 3 else 4
            val org = Organizer(store, kind)
            val byName = cats.associateBy { it.name }
            val ordered = org.visibleCategories(cats.map { it.name }).mapNotNull { byName[it] }
            ordered.groupBy { it.src }.values.flatMap { it.take(perList) }.forEach { c ->
                rows.add(Row("$label · ${org.label(c.name)}", wide = kind == Kind.LIVE) { org.apply(c.name, Repo.items(src, kind, c.id)) })
            }
        }
        rows
    }

    private fun sectionPage(name: String, menuIndex: Int, kind: Kind) = Page(name, menuIndex) {
        val src = srcs()
        val org = Organizer(store, kind)
        val cats = Repo.categories(src, kind)
        val byName = cats.associateBy { it.name }
        org.visibleCategories(cats.map { it.name } + org.customCategories()).map { n ->
            val c = byName[n]
            Row(org.label(n), wide = kind == Kind.LIVE) {
                org.apply(n, if (c != null) Repo.items(src, kind, c.id) else emptyList())
            }
        }
    }

    private fun myListPage() = Page("Mi lista", 5, dynamic = true) {
        val favs = store.favorites()
        val rows = listOf(Kind.MOVIE to "Películas", Kind.SERIES to "Series", Kind.LIVE to "Canales").mapNotNull { (k, label) ->
            val l = favs.filter { it.kind == k }
            if (l.isEmpty()) null else Row(label, wide = k == Kind.LIVE) { l }.also { it.data = l }
        }.toMutableList()
        val hiddenItems = store.hiddenItems()
        if (hiddenItems.isNotEmpty()) {
            rows.add(Row("Ocultos (pulsa para volver a mostrarlos)", wide = false, isHidden = true) { store.hiddenItems() }
                .also { it.data = hiddenItems })
        }
        rows
    }

    private fun open(p: Page, replace: Boolean) {
        if (replace) stack.clear()
        stack.add(p)
        show(p)
    }

    private fun show(p: Page) {
        pageJob?.cancel()
        menuViews.forEachIndexed { i, v -> v.isSelected = i == p.menu }
        setHero(p.name, "", p.heroImage, false)
        pendingFocus = true
        val cached = p.rows
        if (cached != null && !p.dynamic) {
            display(p, cached)
            return
        }
        rowsAdapter.submit(emptyList())
        status("Cargando…")
        pageJob = lifecycleScope.launch {
            try {
                val r = p.loader()
                p.rows = r
                display(p, r)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status("No se pudo cargar: ${e.message ?: "error de conexión"}")
                menuViews[p.menu].requestFocus()
            }
        }
    }

    private fun display(p: Page, rows: List<Row>) {
        status(if (rows.isEmpty()) (if (p.menu == 5) "Aún no tienes nada en Mi lista. Ábrelo desde la ficha de una película o serie." else "No hay nada aquí.") else null)
        rowsAdapter.submit(rows)
        if (rows.isNotEmpty()) rowsView.scrollToPosition(p.focusRow.coerceIn(0, rows.size - 1))
        if (!rowsView.hasFocus() && !menu.hasFocus()) menuViews[p.menu].requestFocus()
        rowsView.post { tryFocus() }
    }

    /** En cuanto usas el mando, la app deja de intentar devolverte a la carátula anterior. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) pendingFocus = false
        if (event.action == android.view.KeyEvent.ACTION_UP && event.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
            when (stack.lastOrNull()?.menu) {
                2 -> { openOrganize(Kind.LIVE); return true }
                3 -> { openOrganize(Kind.MOVIE); return true }
                4 -> { openOrganize(Kind.SERIES); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Pone el foco en la carátula donde estabas (o la primera) cuando la fila ya está cargada. */
    private fun tryFocus() {
        if (!pendingFocus) return
        // Si ya estás moviéndote por las filas, no te movemos a otro sitio.
        if (rowsView.hasFocus()) { pendingFocus = false; return }
        val p = stack.lastOrNull() ?: return
        val holder = rowsView.findViewHolderForAdapterPosition(p.focusRow) as? RowsAdapter.RowVH ?: return
        val row = holder.row ?: return
        val data = row.data ?: return
        if (data.isEmpty()) return
        val pos = (p.rowPos[row.title] ?: 0).coerceIn(0, data.size - 1)
        holder.list.scrollToPosition(pos)
        holder.list.post {
            val v = holder.list.findViewHolderForAdapterPosition(pos)?.itemView
            if (v != null && v.requestFocus()) pendingFocus = false
        }
    }

    private fun setHero(title: String, sub: String, image: String, fit: Boolean) {
        heroTitle.text = title
        heroSub.text = sub
        if (image.isBlank()) {
            heroImg.dispose()
            heroImg.setImageDrawable(null)
        } else {
            heroImg.scaleType = if (fit) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            heroImg.load(image) { crossfade(250) }
        }
    }

    private fun status(text: String?) {
        statusView.text = text ?: ""
        statusView.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    // ---------- Acciones de las carátulas ----------

    private fun remember(row: Row, pos: Int) {
        val p = stack.lastOrNull() ?: return
        val idx = rowsAdapter.rows.indexOf(row)
        if (idx >= 0) p.focusRow = idx
        p.rowPos[row.title] = pos
    }

    private fun onCardFocus(row: Row, item: Item, pos: Int) {
        remember(row, pos)
        setHero(item.name, item.sub.ifBlank { row.title }, item.logo, item.kind == Kind.LIVE)
    }

    private fun onCardClick(row: Row, item: Item, pos: Int) {
        remember(row, pos)
        val siblings = row.data ?: listOf(item)
        when {
            row.isHidden -> ItemMenu.show(this, item) { refreshAfterChange() }
            row.isContinue -> Nav.play(this, siblings, item, autoNext = false)
            // En directo, ↑/↓ y la lista de canales recorren TODOS los canales, no solo la categoría.
            item.kind == Kind.LIVE -> lifecycleScope.launch {
                val all = try { Organizer(store, Kind.LIVE).arrange(Repo.allLive(srcs())) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
                Nav.play(this@MainActivity, if (all.contains(item)) all else siblings, item, autoNext = false)
            }
            else -> Nav.open(this, item, siblings)
        }
    }

    /** Mover un canal a otra categoría (o a una nueva). */
    private fun chooseMove(item: Item) {
        val section = Organizer.sectionOf(item.kind)
        lifecycleScope.launch {
            val org = Organizer(store, section)
            val cats = try { Repo.categories(srcs(), section).map { it.name } } catch (e: Exception) { emptyList() }
            val names = org.visibleCategories(cats + org.customCategories())
            Organizer.chooseCategory(this@MainActivity, item, org, names) { refreshAfterChange(full = true) }
        }
    }

    /** Elegir qué sección organizar. */
    private fun chooseOrganize() {
        val sections = listOf(Kind.LIVE to "TV en directo", Kind.MOVIE to "Películas", Kind.SERIES to "Series")
        AlertDialog.Builder(this)
            .setTitle("Organizar categorías de…")
            .setItems(sections.map { it.second }.toTypedArray()) { _, w -> openOrganize(sections[w].first) }
            .show()
    }

    private fun openOrganize(section: Kind) {
        startActivity(Intent(this, OrganizeActivity::class.java).putExtra("section", section.name))
    }

    /** Tras cambiar Mi lista u ocultar algo: refresca la página manteniendo dónde estabas. */
    private fun refreshAfterChange(full: Boolean = false) {
        val p = stack.lastOrNull() ?: return
        Session.orgChanged = false
        if (p.dynamic || full) {
            p.rows = null
            show(p)
            return
        }
        p.rows?.forEach { r -> r.data = r.data?.let { store.visible(it) } }
        pendingFocus = true
        rowsAdapter.notifyDataSetChanged()
        rowsView.post { tryFocus() }
    }

    // ---------- Adaptadores ----------

    inner class RowsAdapter : RecyclerView.Adapter<RowsAdapter.RowVH>() {
        var rows: List<Row> = emptyList()
        private val pool = RecyclerView.RecycledViewPool()

        fun submit(l: List<Row>) {
            rows = l
            notifyDataSetChanged()
        }

        inner class RowVH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.rowTitle)
            val empty: TextView = v.findViewById(R.id.rowEmpty)
            val list: RecyclerView = v.findViewById(R.id.rowList)
            val adapter = PosterAdapter()
            var row: Row? = null

            init {
                list.layoutManager = LinearLayoutManager(v.context, LinearLayoutManager.HORIZONTAL, false)
                list.adapter = adapter
                list.itemAnimator = null
                list.setRecycledViewPool(pool)
            }

            fun fill(r: Row) {
                adapter.bind(r, r.data ?: emptyList())
                val d = r.data
                when {
                    d == null -> { empty.text = "Cargando…"; empty.visibility = View.VISIBLE }
                    d.isEmpty() -> {
                        empty.text = if (r.error) "No se pudo cargar" else "Sin contenido"
                        empty.visibility = View.VISIBLE
                    }
                    else -> empty.visibility = View.GONE
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH =
            RowVH(LayoutInflater.from(parent.context).inflate(R.layout.item_row, parent, false))

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(h: RowVH, position: Int) {
            val r = rows[position]
            h.row = r
            h.title.text = r.title
            h.fill(r)
            if (r.data == null && !r.loading) load(r, h)
        }

        private fun load(r: Row, holder: RowVH) {
            r.loading = true
            lifecycleScope.launch {
                val d = try {
                    r.loader()
                } catch (e: CancellationException) {
                    r.loading = false
                    throw e
                } catch (e: Exception) {
                    r.error = true
                    emptyList()
                }
                r.data = d
                r.loading = false
                // Los datos pueden llegar al instante (lista ya en memoria), incluso antes de que
                // la fila esté colocada en pantalla: refrescamos en el siguiente fotograma.
                rowsView.post {
                    if (holder.row === r) holder.fill(r)
                    val idx = rows.indexOf(r)
                    if (idx >= 0) {
                        val h = rowsView.findViewHolderForAdapterPosition(idx) as? RowVH
                        if (h != null && h !== holder && h.row === r) h.fill(r)
                        tryFocus()
                    }
                }
            }
        }
    }

    inner class PosterAdapter : RecyclerView.Adapter<PosterAdapter.VH>() {
        private var row: Row? = null
        private var items: List<Item> = emptyList()

        fun bind(r: Row, l: List<Item>) {
            row = r
            items = l
            notifyDataSetChanged()
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val frame: FrameLayout = v.findViewById(R.id.frame)
            val img: ImageView = v.findViewById(R.id.img)
            val fallback: TextView = v.findViewById(R.id.fallback)
            val prog: ProgressBar = v.findViewById(R.id.prog)
            val name: TextView = v.findViewById(R.id.name)
        }

        override fun getItemViewType(position: Int) = if (row?.wide == true) 1 else 0

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_poster, parent, false)
            val h = VH(v)
            val w = if (viewType == 1) dp(190) else dp(105)
            val ht = if (viewType == 1) dp(107) else dp(158)
            h.frame.layoutParams = h.frame.layoutParams.apply { width = w; height = ht }
            h.name.layoutParams = h.name.layoutParams.apply { width = w }

            v.setOnFocusChangeListener { view, focused ->
                val s = if (focused) 1.08f else 1f
                view.animate().scaleX(s).scaleY(s).setDuration(130).start()
                val p = h.bindingAdapterPosition
                val r = row
                if (focused && r != null && p != RecyclerView.NO_POSITION && p < items.size) onCardFocus(r, items[p], p)
            }
            v.setOnClickListener {
                val p = h.bindingAdapterPosition
                val r = row
                if (r != null && p != RecyclerView.NO_POSITION && p < items.size) onCardClick(r, items[p], p)
            }
            // Mantener pulsado OK: Mi lista / ocultar / quitar de "Seguir viendo".
            v.setOnLongClickListener {
                val p = h.bindingAdapterPosition
                val r = row
                if (r != null && p != RecyclerView.NO_POSITION && p < items.size) {
                    remember(r, p)
                    val item = items[p]
                    ItemMenu.show(this@MainActivity, item, r.isContinue,
                        moveTo = if (r.isContinue || r.isHidden) null else ({ chooseMove(item) })) { refreshAfterChange() }
                }
                true
            }
            return h
        }

        override fun onBindViewHolder(h: VH, position: Int) {
            val it = items[position]
            h.fallback.text = it.name
            h.fallback.visibility = View.VISIBLE
            h.name.text = it.name
            if (it.logo.isNotBlank()) {
                val live = it.kind == Kind.LIVE
                h.img.scaleType = if (live) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                val pad = if (live) dp(14) else 0
                h.img.setPadding(pad, pad, pad, pad)
                h.img.load(it.logo) {
                    crossfade(false)
                    listener(onSuccess = { _, _ -> h.fallback.visibility = View.INVISIBLE })
                }
            } else {
                h.img.dispose()
                h.img.setImageDrawable(null)
            }
            if (it.progress in 0..100) {
                h.prog.visibility = View.VISIBLE
                h.prog.progress = it.progress
            } else h.prog.visibility = View.GONE
        }
    }
}
