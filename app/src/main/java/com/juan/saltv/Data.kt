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
)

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
            .put("user", v.user).put("pass", v.pass)

        fun sourceFromJson(o: JSONObject): Source = Source(o.optString("type"), o.optString("url"),
            o.optString("server"), o.optString("user"), o.optString("pass"))
    }

    var source: Source?
        get() {
            val s = p.getString("source", null) ?: return null
            return try { sourceFromJson(JSONObject(s)) } catch (e: Exception) { null }
        }
        set(v) {
            val e = p.edit()
            if (v == null) e.remove("source") else e.putString("source", sourceToJson(v).toString())
            e.apply()
        }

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

    private fun favKey(i: Item) = if (i.kind == Kind.SERIES) "series:${i.id}" else i.url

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

    // ----- Sincronización -----

    /** Datos del perfil actual para subir a la nube. */
    fun exportData(profile: String = profileId): JSONObject =
        JSONObject().put("favs", read("favs", profile)).put("progress", read("progress", profile))

    /** Mezcla lo que viene de la nube: para cada elemento gana el cambio más reciente. */
    fun mergeRemote(data: JSONObject) {
        for (base in listOf("favs", "progress")) {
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

    @Volatile private var m3uKey = ""
    @Volatile private var m3uItems: List<Item>? = null

    private val cache = HashMap<String, String>()
    private val allCache = HashMap<Kind, List<Item>>()

    /** Carpeta del Fire Stick donde se guardan las listas para arrancar al instante. */
    private var dir: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = HashSet<String>()

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "listas").apply { mkdirs() }
    }

    fun clear() {
        m3uKey = ""; m3uItems = null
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

    private suspend fun m3u(src: Source): List<Item> {
        m3uItems?.let { if (m3uKey == src.url) return it }
        val saved = readDisk(src.url)
        val text = if (saved != null) {
            refresh(src.url, keep = false) { fresh ->
                val list = M3u.parse(fresh)
                if (list.isNotEmpty() && m3uKey == src.url) {
                    m3uItems = list
                    synchronized(allCache) { allCache.clear() }
                }
            }
            saved
        } else {
            val t = download(src.url)
            withContext(Dispatchers.IO) { writeDisk(src.url, t) }
            t
        }
        val list = withContext(Dispatchers.Default) { M3u.parse(text) }
        m3uKey = src.url; m3uItems = list
        return list
    }

    private fun sectionKind(k: Kind) = if (k == Kind.SERIES) Kind.EPISODE else k

    suspend fun categories(src: Source, section: Kind): List<Item> =
        if (src.type == "xtream") Xtream(src).categories(section)
        else m3u(src).filter { it.kind == sectionKind(section) }.map { it.group }.distinct()
            .map { Item(it, kind = Kind.FOLDER, id = it, extra = section.name) }

    suspend fun items(src: Source, section: Kind, category: String): List<Item> =
        if (src.type == "xtream") Xtream(src).items(section, category)
        else m3u(src).filter { it.kind == sectionKind(section) && it.group == category }

    suspend fun seriesInfo(src: Source, seriesId: String): Pair<Details, List<Item>> = Xtream(src).seriesInfo(seriesId)

    suspend fun details(src: Source, item: Item): Details {
        if (src.type != "xtream" || item.id.isBlank()) return Details()
        return try {
            if (item.kind == Kind.SERIES) Xtream(src).seriesInfo(item.id).first else Xtream(src).movieDetails(item.id)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Details() }
    }

    /** Todo el contenido de un tipo (para buscar y para "añadidos recientemente"). */
    private suspend fun all(src: Source, section: Kind): List<Item> {
        synchronized(allCache) { allCache[section] }?.let { return it }
        val l = if (src.type == "xtream") Xtream(src).items(section, "")
        else m3u(src).filter { it.kind == sectionKind(section) }
        synchronized(allCache) { allCache[section] = l }
        return l
    }

    private fun norm(x: String) = java.text.Normalizer.normalize(x.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")

    suspend fun search(src: Source, query: String): List<Item> {
        val words = norm(query).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val pool = ArrayList<Item>()
        for (k in listOf(Kind.MOVIE, Kind.SERIES, Kind.LIVE)) {
            try { pool.addAll(all(src, k)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { }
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
    suspend fun allLive(src: Source): List<Item> = all(src, Kind.LIVE)

    suspend fun recent(src: Source): List<Item> {
        if (src.type != "xtream") return emptyList()
        return all(src, Kind.MOVIE).filter { it.added > 0 }.sortedByDescending { it.added }.take(25)
    }
}

object M3u {
    private fun attr(line: String, key: String): String =
        Regex("$key=\"([^\"]*)\"").find(line)?.groupValues?.get(1) ?: ""

    fun parse(text: String): List<Item> {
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
                    val kind = when {
                        line.contains("/movie/") -> Kind.MOVIE
                        line.contains("/series/") -> Kind.EPISODE
                        else -> Kind.LIVE
                    }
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
