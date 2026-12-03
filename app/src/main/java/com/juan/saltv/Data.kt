package com.juan.saltv

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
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
}

class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("saltv", Context.MODE_PRIVATE)

    var source: Source?
        get() {
            val s = p.getString("source", null) ?: return null
            val o = JSONObject(s)
            return Source(o.optString("type"), o.optString("url"), o.optString("server"),
                o.optString("user"), o.optString("pass"))
        }
        set(v) {
            val e = p.edit()
            if (v == null) e.remove("source") else e.putString("source", JSONObject()
                .put("type", v.type).put("url", v.url).put("server", v.server)
                .put("user", v.user).put("pass", v.pass).toString())
            e.apply()
        }

    private fun progress(): JSONObject =
        try { JSONObject(p.getString("progress", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    fun position(url: String): Long = progress().optJSONObject(url)?.optLong("pos") ?: 0L

    fun saveProgress(item: Item, pos: Long, dur: Long) {
        val all = progress()
        when {
            dur > 0 && pos > dur * 0.95 -> all.remove(item.url) // terminado
            pos > 15_000 -> all.put(item.url, JSONObject()
                .put("name", item.name).put("logo", item.logo).put("kind", item.kind.name)
                .put("pos", pos).put("dur", dur).put("t", System.currentTimeMillis()))
            else -> return
        }
        p.edit().putString("progress", all.toString()).apply()
    }

    fun continueList(): List<Item> {
        val all = progress()
        return all.keys().asSequence().mapNotNull { url ->
            val o = all.optJSONObject(url) ?: return@mapNotNull null
            val kind = try { Kind.valueOf(o.optString("kind", "MOVIE")) } catch (e: Exception) { Kind.MOVIE }
            val min = o.optLong("pos") / 60_000
            val total = o.optLong("dur") / 60_000
            val dur = o.optLong("dur")
            Item(o.optString("name"), url, o.optString("logo"), kind = kind,
                sub = if (total > 0) "Vas por el min $min de $total" else "Vas por el min $min",
                progress = if (dur > 0) (o.optLong("pos") * 100 / dur).toInt() else -1) to o.optLong("t")
        }.sortedByDescending { it.second }.map { it.first }.take(40).toList()
    }
}

object Repo {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true)
        .build()

    private var m3uKey = ""
    private var m3uItems: List<Item>? = null

    private val cache = HashMap<String, String>()

    fun clear() { m3uKey = ""; m3uItems = null; synchronized(cache) { cache.clear() } }

    /** Descarga texto. Las respuestas de la API se guardan en memoria para no repetir peticiones. */
    suspend fun fetch(url: String, keep: Boolean = true): String {
        synchronized(cache) { cache[url] }?.let { return it }
        val text = withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IOException("el servidor respondió ${r.code}")
                r.body?.string() ?: ""
            }
        }
        if (keep) synchronized(cache) { cache[url] = text }
        return text
    }

    private suspend fun m3u(src: Source): List<Item> {
        m3uItems?.let { if (m3uKey == src.url) return it }
        val text = fetch(src.url, keep = false)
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

    suspend fun episodes(src: Source, seriesId: String): List<Item> = Xtream(src).episodes(seriesId)
}

object M3u {
    private fun attr(line: String, key: String): String =
        Regex("$key=\"([^\"]*)\"").find(line)?.groupValues?.get(1) ?: ""

    fun parse(text: String): List<Item> {
        val out = ArrayList<Item>()
        var name = ""; var logo = ""; var group = "Otros"; var pending = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF") -> {
                    val comma = line.indexOf(',', line.lastIndexOf('"').coerceAtLeast(0))
                    name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    logo = attr(line, "tvg-logo")
                    group = attr(line, "group-title").ifBlank { "Otros" }
                    pending = true
                }
                line.startsWith("#EXTGRP:") -> group = line.removePrefix("#EXTGRP:").trim().ifBlank { group }
                line.isNotEmpty() && !line.startsWith("#") && pending -> {
                    val kind = when {
                        line.contains("/movie/") -> Kind.MOVIE
                        line.contains("/series/") -> Kind.EPISODE
                        else -> Kind.LIVE
                    }
                    out.add(Item(name.ifBlank { line }, line, logo, group, kind))
                    pending = false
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
        val arr = array(api(action, "&category_id=${enc(category)}"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            when (section) {
                Kind.LIVE -> Item(o.str("name"), "$base/live/$u/$pw/${o.str("stream_id")}.ts",
                    o.str("stream_icon"), kind = Kind.LIVE)
                Kind.MOVIE -> Item(o.str("name"),
                    "$base/movie/$u/$pw/${o.str("stream_id")}.${o.str("container_extension", "mp4")}",
                    o.str("stream_icon"), kind = Kind.MOVIE)
                else -> Item(o.str("name"), logo = o.str("cover"), kind = Kind.SERIES, id = o.str("series_id"))
            }
        }
    }

    suspend fun episodes(seriesId: String): List<Item> {
        val root = try { JSONObject(api("get_series_info", "&series_id=${enc(seriesId)}")) } catch (e: Exception) {
            throw IOException("no se pudo leer la serie")
        }
        val cover = root.optJSONObject("info")?.str("cover") ?: ""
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
        return out
    }
}
