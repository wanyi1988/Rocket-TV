package com.juan.saltv

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Buscador con teclado propio: los resultados aparecen mientras escribes. */
class SearchActivity : AppCompatActivity() {

    private var query = ""
    private lateinit var queryView: TextView
    private lateinit var statusView: TextView
    private lateinit var results: Cards
    private var job: Job? = null

    private val rows = listOf(
        listOf("A", "B", "C", "D", "E", "F", "G"),
        listOf("H", "I", "J", "K", "L", "M", "N"),
        listOf("Ñ", "O", "P", "Q", "R", "S", "T"),
        listOf("U", "V", "W", "X", "Y", "Z", "-"),
        listOf("1", "2", "3", "4", "5", "6", "7"),
        listOf("8", "9", "0", "ESPACIO", "BORRAR", "LIMPIAR"),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        queryView = findViewById(R.id.sQuery)
        statusView = findViewById(R.id.sStatus)

        val keyboard = findViewById<LinearLayout>(R.id.sKeyboard)
        rows.forEach { keys ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            keys.forEach { k ->
                val v = layoutInflater.inflate(R.layout.item_key, row, false) as TextView
                v.text = when (k) { "ESPACIO" -> "Espacio"; "BORRAR" -> "⌫"; "LIMPIAR" -> "Limpiar"; else -> k }
                if (k.length > 1) {
                    v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply {
                        width = 0; weight = if (k == "BORRAR") 1f else 1.6f
                    }
                }
                v.setOnClickListener { press(k) }
                row.addView(v)
            }
            keyboard.addView(row)
        }

        results = Cards(this, wide = false,
            onClick = { item, _ -> Nav.open(this, item, results.items) },
            onLong = { item, _ -> ItemMenu.show(this, item) { render() } })
        findViewById<RecyclerView>(R.id.sResults).apply {
            layoutManager = GridLayoutManager(this@SearchActivity, 4)
            adapter = results
        }
        render()
        keyboard.post { (keyboard.getChildAt(0) as? LinearLayout)?.getChildAt(0)?.requestFocus() }
    }

    private fun press(k: String) {
        query = when (k) {
            "ESPACIO" -> if (query.isEmpty() || query.endsWith(" ")) query else "$query "
            "BORRAR" -> query.dropLast(1)
            "LIMPIAR" -> ""
            else -> query + k.lowercase()
        }
        render()
    }

    private fun render() {
        queryView.text = if (query.isEmpty()) "Busca películas, series o canales" else query.uppercase()
        queryView.alpha = if (query.isEmpty()) 0.5f else 1f
        job?.cancel()
        if (query.trim().length < 2) {
            results.submit(emptyList())
            statusView.text = "Escribe al menos 2 letras"
            return
        }
        statusView.text = "Buscando…"
        job = lifecycleScope.launch {
            delay(350)
            val srcs = Store(this@SearchActivity).sources
            if (srcs.isEmpty()) return@launch
            val found = try { Repo.search(srcs, query) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                statusView.text = "No se pudo buscar: ${e.message ?: "error de conexión"}"
                return@launch
            }
            results.submit(Store(this@SearchActivity).visible(found))
            statusView.text = when (found.size) {
                0 -> "Sin resultados para «$query»"
                1 -> "1 resultado"
                else -> "${found.size} resultados"
            }
        }
    }
}
