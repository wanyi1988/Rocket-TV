package com.juan.saltv

import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.launch

/** Ficha de película o serie: imagen grande, datos, botones, temporadas y "Más como esto". */
class DetailActivity : AppCompatActivity() {

    private lateinit var item: Item
    private lateinit var store: Store
    private lateinit var buttons: LinearLayout
    private lateinit var seasons: LinearLayout
    private lateinit var seasonsBlock: View
    private lateinit var episodesAdapter: Cards
    private var episodes: List<Item> = emptyList()
    private var currentSeason = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        item = Session.detailItem ?: run { finish(); return }
        val related = Session.related
            .filter { (it.kind == Kind.MOVIE || it.kind == Kind.SERIES) && it.name != item.name }
            .take(30)
        store = Store(this)
        setContentView(R.layout.activity_detail)

        findViewById<TextView>(R.id.dTitle).text = item.name
        val backdrop = findViewById<ImageView>(R.id.dBackdrop)
        if (item.logo.isNotBlank()) backdrop.load(item.logo) { crossfade(250) }
        buttons = findViewById(R.id.dButtons)
        seasons = findViewById(R.id.dSeasons)
        seasonsBlock = findViewById(R.id.dSeasonsBlock)

        episodesAdapter = Cards(this, wide = true, onClick = { ep, _ ->
            Nav.play(this, episodes.filter { it.group == currentSeason }, ep, autoNext = true)
        })
        findViewById<RecyclerView>(R.id.dEpisodes).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = episodesAdapter
        }

        val relatedList = findViewById<RecyclerView>(R.id.dRelated)
        if (related.isEmpty()) {
            findViewById<View>(R.id.dRelatedTitle).visibility = View.GONE
            relatedList.visibility = View.GONE
        } else {
            val ra = Cards(this, wide = false, onClick = { r, _ -> Nav.detail(this, r, related) })
            relatedList.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            relatedList.adapter = ra
            ra.submit(related)
        }

        buildButtons()
        buttons.post { buttons.getChildAt(0)?.requestFocus() }

        lifecycleScope.launch {
            val srcs = store.sources
            if (srcs.isEmpty()) return@launch
            val d: Details = if (item.kind == Kind.SERIES) {
                try {
                    val (det, eps) = Repo.seriesInfo(srcs, item)
                    episodes = eps
                    showSeasons()
                    buildButtons()
                    det
                } catch (e: Exception) {
                    findViewById<TextView>(R.id.dMeta).text = "No se pudieron cargar los episodios"
                    Details()
                }
            } else Repo.details(srcs, item)
            showDetails(d)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::buttons.isInitialized) {
            val hadFocus = buttons.hasFocus()
            buildButtons()
            refreshEpisodes()
            if (hadFocus) buttons.getChildAt(0)?.requestFocus()
        }
    }

    private fun showDetails(d: Details) {
        val meta = listOf(d.year, d.genre, d.duration, if (d.rating.isNotBlank() && d.rating != "0") "★ ${d.rating}" else "")
            .filter { it.isNotBlank() }.joinToString("  ·  ")
        val metaView = findViewById<TextView>(R.id.dMeta)
        if (meta.isNotBlank()) metaView.text = meta
        setOrHide(R.id.dPlot, d.plot)
        setOrHide(R.id.dCast, if (d.cast.isBlank()) "" else "Reparto: ${d.cast}")
        setOrHide(R.id.dDirector, if (d.director.isBlank()) "" else "Dirección: ${d.director}")
        if (d.backdrop.isNotBlank()) findViewById<ImageView>(R.id.dBackdrop).load(d.backdrop) { crossfade(300) }
    }

    private fun setOrHide(id: Int, text: String) {
        val v = findViewById<TextView>(id)
        v.text = text
        v.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    private fun addButton(label: String, action: (TextView) -> Unit) {
        val b = layoutInflater.inflate(R.layout.item_button, buttons, false) as TextView
        b.text = label
        b.setOnClickListener { action(b) }
        buttons.addView(b)
    }

    private fun favLabel() = if (store.isFav(item)) "✓ En Mi lista" else "+ Mi lista"

    private fun buildButtons() {
        buttons.removeAllViews()
        if (item.kind == Kind.SERIES) {
            if (episodes.isNotEmpty()) {
                val started = episodes.firstOrNull { store.position(it.url) > 0 }
                val ep = started ?: episodes.first()
                val label = "${ep.group.replace("Temporada ", "T")} ${ep.name.substringBefore(" ·")}"
                addButton(if (started != null) "▶  Continuar $label" else "▶  Ver $label") {
                    Nav.play(this, episodes.filter { it.group == ep.group }, ep, autoNext = true)
                }
            }
        } else {
            val pos = store.position(item.url)
            if (pos > 0) {
                addButton("▶  Continuar (min ${pos / 60_000})") { Nav.play(this, listOf(item), item, autoNext = false) }
                addButton("Desde el principio") { Nav.play(this, listOf(item), item, autoNext = false, startOver = true) }
            } else {
                addButton("▶  Reproducir") { Nav.play(this, listOf(item), item, autoNext = false) }
            }
        }
        addButton(favLabel()) { b ->
            store.toggleFav(item)
            b.text = favLabel()
        }
    }

    private fun showSeasons() {
        if (episodes.isEmpty()) return
        seasonsBlock.visibility = View.VISIBLE
        seasons.removeAllViews()
        val groups = episodes.map { it.group }.distinct()
        currentSeason = groups.first()
        groups.forEach { g ->
            val b = layoutInflater.inflate(R.layout.item_button, seasons, false) as TextView
            b.text = g
            b.setOnClickListener {
                currentSeason = g
                refreshEpisodes()
                markSeason()
            }
            seasons.addView(b)
        }
        markSeason()
        refreshEpisodes()
    }

    private fun markSeason() {
        for (i in 0 until seasons.childCount) {
            val v = seasons.getChildAt(i) as TextView
            v.isSelected = v.text == currentSeason
        }
    }

    private fun refreshEpisodes() {
        if (episodes.isEmpty()) return
        episodesAdapter.submit(episodes.filter { it.group == currentSeason }
            .map { it.copy(progress = store.percent(it.url)) })
    }
}
