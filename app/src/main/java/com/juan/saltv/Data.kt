package com.juan.saltv

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

const val USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"

enum class Kind { LIVE, MOVIE, SERIES, EPISODE, FOLDER }

data class Item(
    val name: String,
    val url: String = "",
    val logo: String = "",
    val group: String = "",
    val kind: Kind = Kind.LIVE,
    val id: String = "",
    val extra: String = "",
    val sub: String = "",
    val progress: Int = -1,
    val added: Long = 0,
    /** Cabeceras propias del canal (de #EXTVLCOPT o de "url|User-Agent=..."). */
    val ua: String = "",
    val referer: String = "",
    /** Índice de la lista de la que viene (cuando hay varias). */
    val src: Int = 0,
)

/** Datos de la ficha (vienen de la cuenta Xtream; las listas m3u no los traen). */
data class Details(
    val plot: String = "",
    val year: String = "",
    val genre: String = "",
    val duration: String = "",
    val cast: String = "",
    val director: String = "",
    val backdrop: String = "",
    val rating: String = "",
)

/** Fuente de contenido: una URL m3u o una cuenta Xtream. */
data class Source(
    val type: String,
    val url: String = "",
    val server: String = "",
    val user: String = "",
    val pass: String = "",
    /** Nombre que le pones a la lista (TDT, Cine…). */
    val name: String = "",
) {
    fun label(i: Int) = name.ifBlank { if (type == "xtream") "Xtream ${i + 1}" else "Lista ${i + 1}" }

    /** Misma lista aunque cambie el nombre. */
    fun sameAs(o: Source) = type == o.type && url == o.url && server == o.server && user == o.user
}

/**
 * Limpia una dirección pegada desde una web o un chat: quita espacios, comillas y el
 * formato [texto](enlace) que a veces se copia junto con el enlace.
 */
fun cleanUrl(raw: String): String {
    var s = raw.trim().trim('`', '"', '\'', '<', '>')
    if ("](" in s) s = s.substringBefore("](")
    s = s.trimStart('[', '(').trimEnd(')', ']', '.', ',')
    return s.split(Regex("\\s+")).firstOrNull { it.startsWith("http") } ?: s
}

/** Lista que se está reproduciendo (para cambiar de canal o pasar al siguiente episodio). */
object Session {
    var items: List<Item> = emptyList()
    var index: Int = 0
    var autoNext: Boolean = false
    var startOver: Boolean = false
    var detailItem: Item? = null
    var related: List<Item> = emptyList()
    /** Ya se eligió perfil desde que se abrió la app. */
    var profileChosen: Boolean = false
    /** Ha cambiado la organización de categorías: hay que recargar las pantallas. */
    var orgChanged: Boolean = false
}

/**
 * Datos guardados en el Fire Stick. Mi lista y "Seguir viendo" son de cada perfil.
 * Al quitar algo se guarda una marca con la hora (en vez de borrarlo) para que la
 * sincronización entre aparatos sepa qué cambio es el más reciente.
 */
class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("saltv", Context.MODE_PRIVATE)

    companion object {
        const val LOCAL = "local"
        /** Se llama cuando cambian Mi lista o el progreso (para subirlo a la nube). */
        var onChange: (() -> Unit)? = null

        fun sourceToJson(v: Source): JSONObject = JSONObject()
            .put("type", v.type).put("url", v.url).put("server", v.server)
            .put("user", v.user).put("pass", v.pass).put("name", v.name)

        fun sourceFromJson(o: JSONObject): Source = Source(o.optString("type"), o.optString("url"),
            o.optString("server"), o.optString("user"), o.optString("pass"), o.optString("name"))

        fun sourcesToJson(l: List<Source>): JSONObject =
            JSONObject().put("lists", JSONArray().apply { l.forEach { put(sourceToJson(it)) } })

        /** Admite el formato nuevo ({"lists":[...]}) y el antiguo (una sola lista). */
        fun sourcesFromJson(o: JSONObject?): List<Source> {
            if (o == null) return emptyList()
            val arr = o.optJSONArray("lists")
            if (arr != null) return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::sourceFromJson) }
                .filter { it.type.isNotBlank() }
            val single = sourceFromJson(o)
            return if (single.type.isBlank()) emptyList() else listOf(single)
        }
    }

    /** Todas tus listas, en orden. */
    var sources: List<Source>
        get() {
            p.getString("sources", null)?.let { raw ->
                return try { sourcesFromJson(JSONObject(raw)) } catch (e: Exception) { emptyList() }
            }
            val old = p.getString("source", null) ?: return emptyList()
            return try { listOf(sourceFromJson(JSONObject(old))) } catch (e: Exception) { emptyList() }
        }
        set(v) {
            p.edit().putString("sources", sourcesToJson(v).toString()).remove("source").apply()
        }

    /** Hay cambios en las listas que aún no se han subido a la nube (no hay que pisarlos). */
    var sourcesDirty: Boolean
        get() = p.getBoolean("sources_dirty", false)
        set(v) = p.edit().putBoolean("sources_dirty", v).apply()

    var profileId: String
        get() = p.getString("profile_id", LOCAL) ?: LOCAL
        set(v) = p.edit().putString("profile_id", v).apply()

    var profileName: String
        get() = p.getString("profile_name", "") ?: ""
        set(v) = p.edit().putString("profile_name", v).apply()

    private fun key(base: String, profile: String = profileId) = if (profile == LOCAL) base else "${base}_$profile"

    private fun read(base: String, profile: String = profileId): JSONObject =
        try { JSONObject(p.getString(key(base, profile), "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    private fun write(base: String, o: JSONObject, notify: Boolean = true) {
        p.edit().putString(key(base), o.toString()).apply()
        if (notify) onChange?.invoke()
    }

    // ----- Seguir viendo -----
    private fun progress() = read("progress")

    private fun live(o: JSONObject?): JSONObject? = if (o == null || o.optBoolean("done") || o.optBoolean("deleted")) null else o

    fun position(url: String): Long = live(progress().optJSONObject(url))?.optLong("pos") ?: 0L

    fun saveProgress(item: Item, pos: Long, dur: Long) {
        val all = progress()
        when {
            dur > 0 && pos > dur * 0.95 -> {
                if (live(all.optJSONObject(item.url)) == null) return
                all.put(item.url, JSONObject().put("done", true).put("t", System.currentTimeMillis())) // terminado
            }
            pos > 15_000 -> all.put(item.url, JSONObject()
                .put("name", item.name).put("logo", item.logo).put("kind", item.kind.name)
                .put("pos", pos).put("dur", dur).put("t", System.currentTimeMillis()))
            else -> return
        }
        write("progress", all)
    }

    fun percent(url: String): Int {
        val o = live(progress().optJSONObject(url)) ?: return -1
        val dur = o.optLong("dur")
        return if (dur > 0) (o.optLong("pos") * 100 / dur).toInt() else -1
    }

    // ----- Mi lista -----
    private fun favs() = read("favs")

    fun favKey(i: Item) = if (i.kind == Kind.SERIES) "series:${i.id}" else i.url

    fun isFav(i: Item) = live(favs().optJSONObject(favKey(i))) != null

    /** Añade o quita de Mi lista. Devuelve true si ahora está en la lista. */
    fun toggleFav(i: Item): Boolean {
        val all = favs()
        val k = favKey(i)
        val now = if (live(all.optJSONObject(k)) != null) {
            all.put(k, JSONObject().put("deleted", true).put("t", System.currentTimeMillis())); false
        } else {
            all.put(k, JSONObject().put("name", i.name).put("url", i.url).put("logo", i.logo)
                .put("kind", i.kind.name).put("id", i.id).put("ua", i.ua).put("ref", i.referer)
                .put("t", System.currentTimeMillis()))
            true
        }
        write("favs", all)
        return now
    }

    fun favorites(): List<Item> {
        val all = favs()
        return all.keys().asSequence().mapNotNull { k ->
            val o = live(all.optJSONObject(k)) ?: return@mapNotNull null
            val kind = try { Kind.valueOf(o.optString("kind")) } catch (e: Exception) { Kind.MOVIE }
            Item(o.optString("name"), o.optString("url"), o.optString("logo"), kind = kind, id = o.optString("id"),
                ua = o.optString("ua"), referer = o.optString("ref")) to o.optLong("t")
        }.sortedByDescending { it.second }.map { it.first }.toList()
    }

    /** Claves de Mi lista (para marcar con ★ sin leer el archivo cada vez). */
    fun favKeys(): Set<String> {
        val all = favs()
        return all.keys().asSequence().filter { live(all.optJSONObject(it)) != null }.toHashSet()
    }

    fun removeProgress(url: String) {
        val all = progress()
        if (live(all.optJSONObject(url)) == null) return
        all.put(url, JSONObject().put("done", true).put("t", System.currentTimeMillis()))
        write("progress", all)
    }

    // ----- Ocultos -----
    private fun hidden() = read("hidden")

    fun isHidden(i: Item) = live(hidden().optJSONObject(favKey(i))) != null

    fun setHidden(i: Item, hide: Boolean) {
        val all = hidden()
        val k = favKey(i)
        all.put(k, if (hide) JSONObject().put("name", i.name).put("url", i.url).put("logo", i.logo)
            .put("kind", i.kind.name).put("id", i.id).put("ua", i.ua).put("ref", i.referer)
            .put("t", System.currentTimeMillis())
        else JSONObject().put("deleted", true).put("t", System.currentTimeMillis()))
        write("hidden", all)
    }

    fun hiddenItems(): List<Item> {
        val all = hidden()
        return all.keys().asSequence().mapNotNull { k ->
            val o = live(all.optJSONObject(k)) ?: return@mapNotNull null
            val kind = try { Kind.valueOf(o.optString("kind")) } catch (e: Exception) { Kind.LIVE }
            Item(o.optString("name"), o.optString("url"), o.optString("logo"), kind = kind, id = o.optString("id"),
                ua = o.optString("ua"), referer = o.optString("ref")) to o.optLong("t")
        }.sortedByDescending { it.second }.map { it.first }.toList()
    }

    /** Quita de una lista lo que hayas ocultado. */
    fun visible(l: List<Item>): List<Item> {
        val all = hidden()
        if (all.length() == 0) return l
        val keys = all.keys().asSequence().filter { live(all.optJSONObject(it)) != null }.toHashSet()
        if (keys.isEmpty()) return l
        return l.filter { favKey(it) !in keys }
    }

    fun continueList(): List<Item> {
        val all = progress()
        return all.keys().asSequence().mapNotNull { url ->
            val o = live(all.optJSONObject(url)) ?: return@mapNotNull null
            val kind = try { Kind.valueOf(o.optString("kind", "MOVIE")) } catch (e: Exception) { Kind.MOVIE }
            val min = o.optLong("pos") / 60_000
            val total = o.optLong("dur") / 60_000
            val dur = o.optLong("dur")
            Item(o.optString("name"), url, o.optString("logo"), kind = kind,
                sub = if (total > 0) "Vas por el min $min de $total" else "Vas por el min $min",
                progress = if (dur > 0) (o.optLong("pos") * 100 / dur).toInt() else -1) to o.optLong("t")
        }.sortedByDescending { it.second }.map { it.first }.take(40).toList()
    }

    // ----- Organización de categorías (la usa Organizer) -----
    fun orgJson(base: String): JSONObject = read(base)
    fun orgWrite(base: String, o: JSONObject) = write(base, o)

    // ----- Sincronización -----

    /** Datos del perfil actual para subir a la nube. */
    fun exportData(profile: String = profileId): JSONObject =
        JSONObject().put("favs", read("favs", profile)).put("progress", read("progress", profile))
            .put("hidden", read("hidden", profile))
            .put("catorder", read("catorder", profile)).put("cathidden", read("cathidden", profile))
            .put("catrename", read("catrename", profile)).put("moves", read("moves", profile))

    /** Mezcla lo que viene de la nube: para cada elemento gana el cambio más reciente. */
    fun mergeRemote(data: JSONObject) {
        for (base in listOf("favs", "progress", "hidden", "catorder", "cathidden", "catrename", "moves")) {
            val remote = data.optJSONObject(base) ?: continue
            val local = read(base)
            var changed = false
            for (k in remote.keys()) {
                val r = remote.optJSONObject(k) ?: continue
                val l = local.optJSONObject(k)
                if (l == null || r.optLong("t") > l.optLong("t")) {
                    local.put(k, r)
                    changed = true
                }
            }
            if (changed) write(base, local, notify = false)
        }
    }
}

object Repo {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true)
        .build()

    private val m3uCache = HashMap<String, List<Item>>()

    private val cache = HashMap<String, String>()
    private val allCache = HashMap<Kind, List<Item>>()

    /** Carpeta del Fire Stick donde se guardan las listas para arrancar al instante. */
    private var dir: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = HashSet<String>()

    /** Listas subidas como archivo desde el móvil (url "local:<id>"). */
    private var uploadsDir: File? = null

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "listas").apply { mkdirs() }
        uploadsDir = File(ctx.filesDir, "subidas").apply { mkdirs() }
    }

    fun saveUpload(id: String, text: String) {
        val d = uploadsDir ?: return
        File(d, "$id.m3u").writeText(text)
    }

    fun deleteUpload(id: String) {
        uploadsDir?.let { File(it, "$id.m3u").delete() }
    }

    /** Lee un archivo subido; si no está en este aparato, lo recupera de la nube. */
    private suspend fun readUpload(id: String): String = withContext(Dispatchers.IO) {
        val f = uploadsDir?.let { File(it, "$id.m3u") }
        if (f != null && f.exists()) return@withContext f.readText()
        val t = try { Cloud.getUpload(id) } catch (e: Exception) { null }
            ?: throw IOException("el archivo subido no está en este aparato ni en tu cuenta")
        f?.writeText(t)
        t
    }

    fun clear() {
        synchronized(m3uCache) { m3uCache.clear() }
        synchronized(cache) { cache.clear() }
        synchronized(allCache) { allCache.clear() }
        dir?.listFiles()?.forEach { it.delete() }
    }

    /** Descarga directa, sin guardar nada. */
    suspend fun download(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("el servidor respondió ${r.code}")
            r.body?.string() ?: ""
        }
    }

    private fun diskFile(url: String): File? {
        val d = dir ?: return null
        val md5 = MessageDigest.getInstance("MD5").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(d, md5)
    }

    private fun writeDisk(url: String, text: String) {
        val f = diskFile(url) ?: return
        try {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(f)
        } catch (e: Exception) { }
    }

    private suspend fun readDisk(url: String): String? = withContext(Dispatchers.IO) {
        val f = diskFile(url)
        if (f != null && f.exists() && f.length() > 0) try { f.readText() } catch (e: Exception) { null } else null
    }

    /** Vuelve a descargar en segundo plano y guarda la versión nueva para la próxima vez. */
    private fun refresh(url: String, keep: Boolean, after: ((String) -> Unit)? = null) {
        synchronized(refreshing) { if (!refreshing.add(url)) return }
        scope.launch {
            try {
                val t = download(url)
                writeDisk(url, t)
                if (keep) synchronized(cache) { cache[url] = t }
                after?.invoke(t)
            } catch (e: Exception) {
            } finally {
                synchronized(refreshing) { refreshing.remove(url) }
            }
        }
    }

    /**
     * Texto de una dirección: primero memoria, luego lo guardado en el Fire Stick (al instante,
     * y se actualiza en segundo plano) y, si no hay nada, descarga.
     */
    suspend fun fetch(url: String, keep: Boolean = true): String {
        synchronized(cache) { cache[url] }?.let { return it }
        val saved = readDisk(url)
        val text = if (saved != null) {
            refresh(url, keep)
            saved
        } else {
            val t = download(url)
            withContext(Dispatchers.IO) { writeDisk(url, t) }
            t
        }
        if (keep) synchronized(cache) { cache[url] = text }
        return text
    }

    /** Enlace a un solo canal (no a una lista): se muestra como un canal suelto. */
    private fun singleChannel(src: Source) = listOf(
        Item(src.name.ifBlank { "Canal" }, src.url, group = "Canales sueltos", kind = Kind.LIVE)
    )

    private fun looksLikeStream(text: String): Boolean {
        val head = text.take(4000)
        return "#EXT-X-STREAM-INF" in head || "#EXT-X-TARGETDURATION" in head ||
            "#EXT-X-MEDIA-SEQUENCE" in head || "#EXT-X-VERSION" in head && "#EXTINF:-1" !in head
    }

    private suspend fun m3u(src: Source): List<Item> {
        synchronized(m3uCache) { m3uCache[src.url] }?.let { return it }
        if (src.url.startsWith("local:")) {
            val text = readUpload(src.url.removePrefix("local:"))
            val list = withContext(Dispatchers.Default) { M3u.parse(text) }
            synchronized(m3uCache) { m3uCache[src.url] = list }
            return list
        }
        // Vídeo directo (no se descarga: un .ts en directo no termina nunca).
        val path = src.url.substringBefore('?').lowercase()
        if (listOf(".ts", ".mp4", ".mkv", ".avi", ".mpd", ".mp3", ".aac").any { path.endsWith(it) }) {
            return singleChannel(src).also { l -> synchronized(m3uCache) { m3uCache[src.url] = l } }
        }
        val saved = readDisk(src.url)
        val text = if (saved != null) {
            refresh(src.url, keep = false) { fresh ->
                val list = if (looksLikeStream(fresh)) singleChannel(src) else M3u.parse(fresh)
                if (list.isNotEmpty()) {
                    synchronized(m3uCache) { m3uCache[src.url] = list }
                    synchronized(allCache) { allCache.clear() }
                }
            }
            saved
        } else {
            val t = download(src.url)
            withContext(Dispatchers.IO) { writeDisk(src.url, t) }
            t
        }
        val list = if (looksLikeStream(text)) singleChannel(src)
        else withContext(Dispatchers.Default) { M3u.parse(text) }
        synchronized(m3uCache) { m3uCache[src.url] = list }
        return list
    }

    private fun sectionKind(k: Kind) = if (k == Kind.SERIES) Kind.EPISODE else k

    private suspend fun catsOf(src: Source, section: Kind): List<Item> =
        if (src.type == "xtream") Xtream(src).categories(section)
        else m3u(src).filter { it.kind == sectionKind(section) }.map { it.group }.distinct()
            .map { Item(it, kind = Kind.FOLDER, id = it, extra = section.name) }

    /** Categorías de todas las listas. Con varias listas, el nombre lleva delante el de la lista. */
    suspend fun categories(sources: List<Source>, section: Kind): List<Item> {
        val multi = sources.size > 1
        val out = ArrayList<Item>()
        sources.forEachIndexed { i, src ->
            val cats = try { catsOf(src, section) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                if (multi) emptyList() else throw e
            }
            cats.forEach { c ->
                out.add(c.copy(name = if (multi) "${src.label(i)} · ${c.name}" else c.name, id = "$i|${c.id}", src = i))
            }
        }
        return out
    }

    suspend fun items(sources: List<Source>, section: Kind, categoryId: String): List<Item> {
        val i = categoryId.substringBefore('|').toIntOrNull() ?: 0
        val cat = categoryId.substringAfter('|')
        val src = sources.getOrNull(i) ?: return emptyList()
        val l = if (src.type == "xtream") Xtream(src).items(section, cat)
        else m3u(src).filter { it.kind == sectionKind(section) && it.group == cat }
        return l.map { tag(it, i, sources) }
    }

    suspend fun seriesInfo(sources: List<Source>, series: Item): Pair<Details, List<Item>> {
        val src = sources.getOrNull(series.src) ?: throw IOException("lista no encontrada")
        val (d, eps) = Xtream(src).seriesInfo(series.id)
        return d to eps.map { it.copy(src = series.src) }
    }

    suspend fun details(sources: List<Source>, item: Item): Details {
        val src = sources.getOrNull(item.src) ?: return Details()
        if (src.type != "xtream" || item.id.isBlank()) return Details()
        return try {
            if (item.kind == Kind.SERIES) Xtream(src).seriesInfo(item.id).first else Xtream(src).movieDetails(item.id)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Details() }
    }

    /**
     * Marca de qué lista viene cada canal. Con varias listas, la categoría lleva delante
     * el nombre de la lista ("España · Noticias") para que no se mezclen entre países.
     */
    private fun tag(it: Item, i: Int, sources: List<Source>): Item {
        val g = if (sources.size > 1 && it.group.isNotBlank()) "${sources[i].label(i)} · ${it.group}" else it.group
        return it.copy(src = i, group = g)
    }

    /** Todo el contenido de un tipo en todas las listas (para buscar, zapping y "añadidos recientemente"). */
    private suspend fun all(sources: List<Source>, section: Kind): List<Item> {
        synchronized(allCache) { allCache[section] }?.let { return it }
        val l = ArrayList<Item>()
        sources.forEachIndexed { i, src ->
            try {
                val part = if (src.type == "xtream") Xtream(src).items(section, "")
                else m3u(src).filter { it.kind == sectionKind(section) }
                part.mapTo(l) { tag(it, i, sources) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { }
        }
        synchronized(allCache) { allCache[section] = l }
        return l
    }

    private fun norm(x: String) = java.text.Normalizer.normalize(x.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")

    suspend fun search(sources: List<Source>, query: String): List<Item> {
        val words = norm(query).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val pool = ArrayList<Item>()
        for (k in listOf(Kind.MOVIE, Kind.SERIES, Kind.LIVE)) {
            try { pool.addAll(all(sources, k)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { }
        }
        return withContext(Dispatchers.Default) {
            pool.asSequence()
                .map { it to norm(it.name) }
                .filter { (_, n) -> words.all { w -> n.contains(w) } }
                .sortedBy { (_, n) -> if (n.startsWith(words[0])) 0 else 1 }
                .map { it.first }
                .distinctBy { if (it.kind == Kind.SERIES) "s" + it.id else it.url }
                .take(80).toList()
        }
    }

    /** Todos los canales en directo, en el orden de la lista (para el zapping). */
    suspend fun allLive(sources: List<Source>): List<Item> = all(sources, Kind.LIVE)

    suspend fun recent(sources: List<Source>): List<Item> {
        if (sources.none { it.type == "xtream" }) return emptyList()
        return all(sources, Kind.MOVIE).filter { it.added > 0 }.sortedByDescending { it.added }.take(25)
    }
}

object M3u {
    private fun attr(line: String, key: String): String =
        Regex("$key=\"([^\"]*)\"").find(line)?.groupValues?.get(1) ?: ""

    /** Arregla listas pegadas en una sola línea ("#EXTINF:-1,Nombre http://…  #EXTINF:…"). */
    private fun normalize(text: String): String {
        val entries = Regex("#EXTINF").findAll(text).count()
        val lines = text.count { it == '\n' }
        if (entries < 2 || lines >= entries) return text
        return text
            .replace(Regex("\\s*(#EXTINF)"), "\n$1")
            .replace(Regex("\\s*(#EXTVLCOPT)"), "\n$1")
            .replace(Regex("(#EXTINF[^\\n]*?,[^\\n]*?)\\s+((?:https?|rtmp|rtsp|udp)://\\S+)"), "$1\n$2")
    }

    private val VIDEO = listOf(".mp4", ".mkv", ".avi", ".mov", ".m4v", ".webm", ".mpg", ".mpeg", ".flv", ".wmv")
    private val EPISODIO = Regex("(?i)(\\bs\\d{1,2}\\s?e\\d{1,3}\\b|\\bt\\d{1,2}\\s?e\\d{1,3}\\b|\\b\\d{1,2}x\\d{2}\\b|episodio|capitulo|capítulo)")
    private val GRUPO_PELIS = Regex("(?i)(pel[ií]culas|\\bcine\\b|movies?|\\bvod\\b|filmes?|\\bfilms?\\b)")
    private val GRUPO_SERIES = Regex("(?i)(\\bs[eé]ries?\\b|tv shows?|temporada|novelas?)")

    /**
     * Película, episodio o canal en directo:
     * - "/movie/" o "/series/" en la dirección (listas de Xtream),
     * - un archivo de vídeo (.mp4, .mkv…) o una categoría de cine/series, siempre que no sea
     *   una emisión en directo (.m3u8, .ts, .mpd).
     */
    private fun kindOf(url: String, name: String, group: String): Kind {
        val path = url.substringBefore('?').lowercase()
        if ("/movie/" in path) return Kind.MOVIE
        if ("/series/" in path) return Kind.EPISODE
        val stream = path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".ts") ||
            path.endsWith(".mpd") || "/live/" in path
        if (stream) return Kind.LIVE
        val video = VIDEO.any { path.endsWith(it) }
        val episodio = EPISODIO.containsMatchIn(name) || GRUPO_SERIES.containsMatchIn(group)
        return when {
            video || GRUPO_PELIS.containsMatchIn(group) -> if (episodio) Kind.EPISODE else Kind.MOVIE
            episodio && GRUPO_SERIES.containsMatchIn(group) -> Kind.EPISODE
            else -> Kind.LIVE
        }
    }

    fun parse(raw: String): List<Item> {
        val text = normalize(raw)
        val out = ArrayList<Item>()
        var name = ""; var logo = ""; var group = "Otros"; var pending = false
        var ua = ""; var ref = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF") -> {
                    val comma = line.indexOf(',', line.lastIndexOf('"').coerceAtLeast(0))
                    name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    logo = attr(line, "tvg-logo")
                    group = attr(line, "group-title").ifBlank { "Otros" }
                    ua = attr(line, "http-user-agent").ifBlank { attr(line, "user-agent") }
                    ref = attr(line, "http-referrer").ifBlank { attr(line, "http-referer") }
                    pending = true
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = line.substringAfter(':')
                    val key = opt.substringBefore('=').trim().lowercase()
                    val value = opt.substringAfter('=', "").trim()
                    when (key) {
                        "http-user-agent" -> ua = value
                        "http-referrer", "http-referer" -> ref = value
                    }
                }
                line.startsWith("#EXTGRP:") -> group = line.removePrefix("#EXTGRP:").trim().ifBlank { group }
                line.isNotEmpty() && !line.startsWith("#") && pending -> {
                    // Formato "url|User-Agent=...&Referer=..." (Kodi)
                    var url = line
                    if (line.contains('|')) {
                        url = line.substringBefore('|')
                        line.substringAfter('|').split('&').forEach { kv ->
                            val k = kv.substringBefore('=').trim().lowercase()
                            val v = java.net.URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
                            when (k) {
                                "user-agent" -> ua = v
                                "referer", "referrer" -> ref = v
                            }
                        }
                    }
                    val kind = kindOf(url, name, group)
                    out.add(Item(name.ifBlank { url }, url, logo, group, kind, ua = ua, referer = ref))
                    pending = false; ua = ""; ref = ""
                }
            }
        }
        return out
    }
}

class Xtream(s: Source) {
    private val base = s.server.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
    private val u = s.user.trim()
    private val pw = s.pass.trim()

    private fun enc(x: String) = URLEncoder.encode(x, "UTF-8")

    private suspend fun api(action: String, extra: String = ""): String =
        Repo.fetch("$base/player_api.php?username=${enc(u)}&password=${enc(pw)}&action=$action$extra")

    private fun array(text: String): JSONArray = try { JSONArray(text) } catch (e: Exception) {
        throw IOException("respuesta no válida (¿usuario o contraseña incorrectos?)")
    }

    private fun JSONObject.str(k: String, def: String = ""): String {
        val v = optString(k, def)
        return if (v == "null" || v.isBlank()) def else v
    }

    suspend fun categories(section: Kind): List<Item> {
        val action = when (section) {
            Kind.LIVE -> "get_live_categories"
            Kind.MOVIE -> "get_vod_categories"
            else -> "get_series_categories"
        }
        val arr = array(api(action))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Item(o.str("category_name", "Sin nombre"), kind = Kind.FOLDER, id = o.str("category_id"), extra = section.name)
        }
    }

    suspend fun items(section: Kind, category: String): List<Item> {
        val action = when (section) {
            Kind.LIVE -> "get_live_streams"
            Kind.MOVIE -> "get_vod_streams"
            else -> "get_series"
        }
        val arr = array(api(action, if (category.isBlank()) "" else "&category_id=${enc(category)}"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            when (section) {
                Kind.LIVE -> Item(o.str("name"), "$base/live/$u/$pw/${o.str("stream_id")}.ts",
                    o.str("stream_icon"), kind = Kind.LIVE)
                Kind.MOVIE -> Item(o.str("name"),
                    "$base/movie/$u/$pw/${o.str("stream_id")}.${o.str("container_extension", "mp4")}",
                    o.str("stream_icon"), kind = Kind.MOVIE, id = o.str("stream_id"),
                    added = o.str("added").toLongOrNull() ?: 0L)
                else -> Item(o.str("name"), logo = o.str("cover"), kind = Kind.SERIES, id = o.str("series_id"),
                    added = o.str("last_modified").toLongOrNull() ?: 0L)
            }
        }
    }

    private fun backdrop(o: JSONObject): String = when (val b = o.opt("backdrop_path")) {
        is JSONArray -> b.optString(0, "")
        is String -> b
        else -> ""
    }.let { if (it == "null") "" else it }

    suspend fun movieDetails(id: String): Details {
        val root = try { JSONObject(api("get_vod_info", "&vod_id=${enc(id)}")) } catch (e: Exception) { return Details() }
        val o = root.optJSONObject("info") ?: return Details()
        return Details(
            plot = o.str("plot").ifBlank { o.str("description") },
            year = o.str("releasedate").take(4).ifBlank { o.str("year") },
            genre = o.str("genre"),
            duration = o.str("duration"),
            cast = o.str("cast").ifBlank { o.str("actors") },
            director = o.str("director"),
            backdrop = backdrop(o),
            rating = o.str("rating"),
        )
    }

    suspend fun seriesInfo(seriesId: String): Pair<Details, List<Item>> {
        val root = try { JSONObject(api("get_series_info", "&series_id=${enc(seriesId)}")) } catch (e: Exception) {
            throw IOException("no se pudo leer la serie")
        }
        val info = root.optJSONObject("info")
        val details = if (info == null) Details() else Details(
            plot = info.str("plot"),
            year = info.str("releaseDate").take(4).ifBlank { info.str("year") },
            genre = info.str("genre"),
            cast = info.str("cast"),
            director = info.str("director"),
            backdrop = backdrop(info),
            rating = info.str("rating"),
        )
        val cover = info?.str("cover") ?: ""
        val out = ArrayList<Item>()
        fun addSeason(season: String, arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val img = e.optJSONObject("info")?.str("movie_image").orEmpty().ifBlank { cover }
                out.add(Item("E${e.str("episode_num")} · ${e.str("title")}",
                    "$base/series/$u/$pw/${e.str("id")}.${e.str("container_extension", "mp4")}",
                    img, group = "Temporada $season", kind = Kind.EPISODE))
            }
        }
        when (val eps = root.opt("episodes")) {
            is JSONObject -> eps.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: 0 }
                .forEach { k -> eps.optJSONArray(k)?.let { addSeason(k, it) } }
            is JSONArray -> for (i in 0 until eps.length()) eps.optJSONArray(i)?.let { addSeason("${i + 1}", it) }
        }
        return details to out
    }
}
