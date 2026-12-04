package com.juan.saltv

import android.app.Activity
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tu organización de las categorías de una sección (TV en directo, Películas o Series):
 * orden, nombres nuevos, categorías ocultas y canales movidos de una categoría a otra.
 * Se guarda en el perfil y se sincroniza con la nube.
 */
class Organizer(private val store: Store, section: Kind) {
    private val sec = section.name

    companion object {
        fun sectionOf(kind: Kind) = when (kind) {
            Kind.LIVE -> Kind.LIVE
            Kind.MOVIE -> Kind.MOVIE
            else -> Kind.SERIES
        }

        private fun now() = System.currentTimeMillis()

        private fun itemJson(i: Item): JSONObject = JSONObject()
            .put("name", i.name).put("url", i.url).put("logo", i.logo).put("kind", i.kind.name)
            .put("id", i.id).put("ua", i.ua).put("ref", i.referer).put("src", i.src).put("group", i.group)

        private fun itemFrom(o: JSONObject?): Item? {
            if (o == null) return null
            val kind = try { Kind.valueOf(o.optString("kind")) } catch (e: Exception) { return null }
            return Item(o.optString("name"), o.optString("url"), o.optString("logo"), o.optString("group"), kind,
                id = o.optString("id"), ua = o.optString("ua"), referer = o.optString("ref"), src = o.optInt("src"))
        }

        /** Diálogo para elegir categoría de destino (o crear una nueva). */
        fun chooseCategory(act: Activity, item: Item, org: Organizer, names: List<String>, done: () -> Unit) {
            val labels = names.map { org.label(it) } + "+ Nueva categoría…"
            AlertDialog.Builder(act)
                .setTitle("Mover «${item.name}» a…")
                .setItems(labels.toTypedArray()) { _, w ->
                    if (w < names.size) {
                        org.move(item, names[w])
                        Toast.makeText(act, "Movido a «${labels[w]}»", Toast.LENGTH_SHORT).show()
                        done()
                    } else {
                        askName(act, "Nombre de la nueva categoría", "") { n ->
                            org.move(item, n)
                            Toast.makeText(act, "Movido a «$n»", Toast.LENGTH_SHORT).show()
                            done()
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        fun askName(act: Activity, title: String, initial: String, done: (String) -> Unit) {
            val input = EditText(act)
            input.setText(initial)
            input.setSelection(initial.length)
            input.setSingleLine()
            AlertDialog.Builder(act)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("Guardar") { _, _ ->
                    val n = input.text.toString().trim()
                    if (n.isNotBlank()) done(n.take(40))
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    private fun alive(o: JSONObject?) = o != null && !o.optBoolean("deleted")

    private val order: List<String> = store.orgJson("catorder").optJSONObject(sec)?.optJSONArray("list")
        ?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()

    private val hidden: Set<String> = store.orgJson("cathidden").let { o ->
        o.keys().asSequence().filter { it.startsWith("$sec|") && alive(o.optJSONObject(it)) }
            .map { it.removePrefix("$sec|") }.toHashSet()
    }

    private val renames: Map<String, String> = store.orgJson("catrename").let { o ->
        o.keys().asSequence().filter { it.startsWith("$sec|") && alive(o.optJSONObject(it)) }
            .associate { it.removePrefix("$sec|") to o.getJSONObject(it).optString("to") }
    }

    private val moves: Map<String, JSONObject> = store.orgJson("moves").let { o ->
        o.keys().asSequence().mapNotNull { k ->
            val m = o.optJSONObject(k)
            if (alive(m) && m!!.optString("section") == sec) k to m else null
        }.toMap()
    }

    // ---------- Lectura ----------

    fun label(name: String) = renames[name]?.ifBlank { null } ?: name
    fun isHidden(name: String) = name in hidden
    fun movedTo(it: Item): String? = moves[store.favKey(it)]?.optString("to")?.ifBlank { null }

    /** Categorías nuevas que has creado moviendo canales. */
    fun customCategories(): List<String> = moves.values.map { it.optString("to") }.filter { it.isNotBlank() }.distinct()

    /** Tu orden primero; las categorías que no has tocado, después, en su orden original. */
    fun ordered(names: List<String>): List<String> {
        val set = names.toSet()
        val out = LinkedHashSet<String>()
        order.filter { it in set }.forEach { out.add(it) }
        names.forEach { out.add(it) }
        return out.toList()
    }

    fun visibleCategories(names: List<String>) = ordered(names.distinct()).filterNot { isHidden(it) }

    /** Canales de una categoría: sin los que has movido a otra, más los que has traído. */
    fun apply(category: String, items: List<Item>): List<Item> {
        val stay = store.visible(items).filter { val to = movedTo(it); to == null || to == category }
        val keys = stay.map { store.favKey(it) }.toHashSet()
        val incoming = moves.values.filter { it.optString("to") == category }
            .mapNotNull { itemFrom(it.optJSONObject("item"))?.copy(group = category) }
            .filter { store.favKey(it) !in keys }
        return stay + store.visible(incoming)
    }

    /** Lista completa (para el zapping y el panel): categorías movidas, ocultas fuera y en tu orden. */
    fun arrange(items: List<Item>): List<Item> {
        val res = store.visible(items).map { val to = movedTo(it); if (to != null) it.copy(group = to) else it }
            .filterNot { isHidden(it.group) }
        val pos = ordered(res.map { it.group }.distinct()).withIndex().associate { it.value to it.index }
        return res.withIndex().sortedWith(compareBy({ pos[it.value.group] ?: 0 }, { it.index })).map { it.value }
    }

    // ---------- Cambios ----------

    private fun changed() { Session.orgChanged = true }

    fun saveOrder(names: List<String>) {
        val o = store.orgJson("catorder")
        o.put(sec, JSONObject().put("list", JSONArray(names)).put("t", now()))
        store.orgWrite("catorder", o)
        changed()
    }

    fun resetOrder() {
        val o = store.orgJson("catorder")
        o.put(sec, JSONObject().put("list", JSONArray()).put("t", now()))
        store.orgWrite("catorder", o)
        changed()
    }

    fun setHidden(name: String, hide: Boolean) {
        val o = store.orgJson("cathidden")
        o.put("$sec|$name", JSONObject().put("deleted", !hide).put("t", now()))
        store.orgWrite("cathidden", o)
        changed()
    }

    fun rename(name: String, to: String) {
        val o = store.orgJson("catrename")
        o.put("$sec|$name", if (to.isBlank() || to == name) JSONObject().put("deleted", true).put("t", now())
        else JSONObject().put("to", to).put("t", now()))
        store.orgWrite("catrename", o)
        changed()
    }

    /** Mueve un canal a otra categoría (si es la suya de origen, deshace el cambio). */
    fun move(item: Item, to: String) {
        val o = store.orgJson("moves")
        val k = store.favKey(item)
        val prev = o.optJSONObject(k)
        val from = if (alive(prev)) prev!!.optString("from") else item.group
        o.put(k, if (to == from) JSONObject().put("deleted", true).put("t", now())
        else JSONObject().put("to", to).put("from", from).put("section", sec)
            .put("item", itemJson(item.copy(group = from))).put("t", now()))
        store.orgWrite("moves", o)
        changed()
    }
}
