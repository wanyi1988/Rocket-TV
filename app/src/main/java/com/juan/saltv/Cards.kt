package com.juan.saltv

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load

/** Abrir ficha o reproductor desde cualquier pantalla. */
object Nav {
    fun play(ctx: Context, list: List<Item>, item: Item, autoNext: Boolean, startOver: Boolean = false) {
        val playable = list.filter { it.kind == Kind.LIVE || it.kind == Kind.MOVIE || it.kind == Kind.EPISODE }
            .ifEmpty { listOf(item) }
        Session.items = playable
        Session.index = playable.indexOf(item).coerceAtLeast(0)
        Session.autoNext = autoNext
        Session.startOver = startOver
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
    }

    fun detail(ctx: Context, item: Item, related: List<Item>) {
        Session.detailItem = item
        Session.related = related
        ctx.startActivity(Intent(ctx, DetailActivity::class.java))
    }

    /** Qué hacer al pulsar OK sobre un título. */
    fun open(ctx: Context, item: Item, siblings: List<Item>) {
        when (item.kind) {
            Kind.MOVIE, Kind.SERIES -> detail(ctx, item, siblings)
            else -> play(ctx, siblings, item, autoNext = item.kind == Kind.EPISODE)
        }
    }
}

/** Recuadro al mantener pulsado OK: Mi lista, ocultar, quitar de "Seguir viendo". */
object ItemMenu {
    fun show(act: Activity, item: Item, inContinue: Boolean = false, moveTo: (() -> Unit)? = null,
             onChanged: () -> Unit = {}) {
        if (item.kind == Kind.FOLDER) return
        val store = Store(act)
        fun toast(t: String) = Toast.makeText(act, t, Toast.LENGTH_SHORT).show()
        val opts = ArrayList<Pair<String, () -> Unit>>()
        if (store.isHidden(item)) {
            opts.add("Volver a mostrar" to {
                store.setHidden(item, false); toast("Vuelve a aparecer"); onChanged()
            })
        } else {
            val fav = store.isFav(item)
            opts.add((if (fav) "Quitar de Mi lista" else "Añadir a Mi lista") to {
                store.toggleFav(item); toast(if (fav) "Quitado de Mi lista" else "Añadido a Mi lista"); onChanged()
            })
            if (moveTo != null) opts.add("Mover a otra categoría…" to { moveTo() })
            if (inContinue) opts.add("Quitar de «Seguir viendo»" to {
                store.removeProgress(item.url); toast("Quitado de «Seguir viendo»"); onChanged()
            })
            val what = if (item.kind == Kind.LIVE) "canal" else "título"
            opts.add("Ocultar este $what" to {
                store.setHidden(item, true); toast("Oculto. Lo recuperas en Mi lista → Ocultos"); onChanged()
            })
        }
        AlertDialog.Builder(act)
            .setTitle(item.name)
            .setItems(opts.map { it.first }.toTypedArray()) { _, w -> opts[w].second() }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}

/** Fila o rejilla de carátulas reutilizable (ficha y buscador). */
class Cards(
    private val ctx: Context,
    private val wide: Boolean,
    private val onClick: (Item, Int) -> Unit,
    private val onFocus: ((Item, Int) -> Unit)? = null,
    private val onLong: ((Item, Int) -> Unit)? = null,
) : RecyclerView.Adapter<Cards.VH>() {

    var items: List<Item> = emptyList()
        private set

    fun submit(l: List<Item>) {
        items = l
        notifyDataSetChanged()
    }

    private fun dp(x: Int) = (x * ctx.resources.displayMetrics.density).toInt()

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val frame: FrameLayout = v.findViewById(R.id.frame)
        val img: ImageView = v.findViewById(R.id.img)
        val fallback: TextView = v.findViewById(R.id.fallback)
        val prog: ProgressBar = v.findViewById(R.id.prog)
        val name: TextView = v.findViewById(R.id.name)
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_poster, parent, false)
        val h = VH(v)
        val w = if (wide) dp(190) else dp(105)
        val ht = if (wide) dp(107) else dp(158)
        h.frame.layoutParams = h.frame.layoutParams.apply { width = w; height = ht }
        h.name.layoutParams = h.name.layoutParams.apply { width = w }
        v.setOnFocusChangeListener { view, focused ->
            val s = if (focused) 1.08f else 1f
            view.animate().scaleX(s).scaleY(s).setDuration(130).start()
            val p = h.bindingAdapterPosition
            if (focused && p != RecyclerView.NO_POSITION && p < items.size) onFocus?.invoke(items[p], p)
        }
        v.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION && p < items.size) onClick(items[p], p)
        }
        if (onLong != null) v.setOnLongClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION && p < items.size) onLong.invoke(items[p], p)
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
