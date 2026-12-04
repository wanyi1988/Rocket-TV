package com.juan.saltv

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cuenta en la nube (Supabase): inicio de sesión, perfiles y sincronización de
 * la lista, Mi lista y "Seguir viendo" entre aparatos.
 * Si la app se compila sin cloud.properties, todo esto queda desactivado.
 */
object Cloud {
    data class Profile(val id: String, val name: String, val avatar: Int)

    class CloudException(msg: String) : Exception(msg)

    val enabled: Boolean get() = BuildConfig.SUPABASE_URL.isNotBlank() && BuildConfig.SUPABASE_KEY.isNotBlank()
    private val base get() = BuildConfig.SUPABASE_URL.trimEnd('/')
    private val key get() = BuildConfig.SUPABASE_KEY
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    private lateinit var prefs: SharedPreferences
    private lateinit var appCtx: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pushJob: Job? = null
    private var lastPull = 0L

    /** Nombre que puso al crear la cuenta, para su primer perfil. */
    var pendingName = ""

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        prefs = ctx.getSharedPreferences("cloud", Context.MODE_PRIVATE)
        Store.onChange = { schedulePush() }
    }

    val loggedIn: Boolean get() = enabled && ::prefs.isInitialized && prefs.getString("refresh", null) != null
    val email: String get() = prefs.getString("email", "") ?: ""
    private val userId: String get() = prefs.getString("uid", "") ?: ""

    // ---------- Peticiones ----------

    private fun errorMessage(code: Int, text: String): String {
        val raw = try {
            val o = JSONObject(text)
            o.optString("msg").ifBlank { o.optString("error_description") }.ifBlank { o.optString("message") }
                .ifBlank { o.optString("error") }
        } catch (e: Exception) { "" }
        val low = raw.lowercase()
        return when {
            "invalid login" in low -> "Correo o contraseña incorrectos."
            "already registered" in low || "already exists" in low -> "Ya existe una cuenta con ese correo. Usa «Entrar»."
            "at least" in low && "password" in low -> "La contraseña debe tener al menos 6 caracteres."
            "not confirmed" in low -> "Falta confirmar el correo: abre el enlace que te hemos enviado."
            "rate limit" in low || code == 429 -> "Demasiados intentos. Espera un poco y vuelve a probar."
            "invalid" in low && "email" in low -> "El correo no es válido."
            code == 401 || code == 403 -> "La sesión ha caducado. Vuelve a iniciar sesión."
            raw.isNotBlank() -> raw
            else -> "Error de la nube ($code)."
        }
    }

    private fun request(path: String, method: String = "GET", body: String? = null,
                        token: String? = null, prefer: String? = null): String {
        val b = Request.Builder().url(base + path)
            .header("apikey", key)
            .header("Authorization", "Bearer ${token ?: key}")
        if (prefer != null) b.header("Prefer", prefer)
        val rb = when {
            body != null -> body.toRequestBody(JSON_TYPE)
            method == "GET" || method == "DELETE" -> null
            else -> "{}".toRequestBody(JSON_TYPE)
        }
        b.method(method, rb)
        Repo.http.newCall(b.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            if (!r.isSuccessful) throw CloudException(errorMessage(r.code, text))
            return text
        }
    }

    // ---------- Sesión ----------

    private fun saveSession(o: JSONObject) {
        val exp = System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000 - 60_000
        val user = o.optJSONObject("user")
        prefs.edit()
            .putString("access", o.optString("access_token"))
            .putString("refresh", o.optString("refresh_token"))
            .putLong("exp", exp)
            .putString("uid", user?.optString("id")?.ifBlank { null } ?: userId)
            .putString("email", user?.optString("email")?.ifBlank { null } ?: email)
            .apply()
    }

    /** Crea la cuenta. Devuelve false si Supabase pide confirmar el correo antes de entrar. */
    fun signUp(email: String, pass: String): Boolean {
        val o = JSONObject(request("/auth/v1/signup", "POST",
            JSONObject().put("email", email).put("password", pass).toString()))
        if (o.optString("access_token").isBlank()) return false
        saveSession(o)
        return true
    }

    fun signIn(email: String, pass: String) {
        val o = JSONObject(request("/auth/v1/token?grant_type=password", "POST",
            JSONObject().put("email", email).put("password", pass).toString()))
        saveSession(o)
    }

    fun signOut() {
        prefs.edit().clear().apply()
        val s = Store(appCtx)
        s.profileId = Store.LOCAL
        s.profileName = ""
        Session.profileChosen = false
    }

    @Synchronized
    private fun token(): String {
        val access = prefs.getString("access", null) ?: throw CloudException("No has iniciado sesión.")
        if (System.currentTimeMillis() < prefs.getLong("exp", 0)) return access
        val refresh = prefs.getString("refresh", null) ?: throw CloudException("No has iniciado sesión.")
        val o = JSONObject(request("/auth/v1/token?grant_type=refresh_token", "POST",
            JSONObject().put("refresh_token", refresh).toString()))
        saveSession(o)
        return o.optString("access_token")
    }

    // ---------- Perfiles ----------

    private fun parseProfiles(arr: JSONArray) = (0 until arr.length()).mapNotNull {
        val o = arr.optJSONObject(it) ?: return@mapNotNull null
        Profile(o.optString("id"), o.optString("name"), o.optInt("avatar"))
    }

    fun profiles(): List<Profile> {
        val arr = JSONArray(request("/rest/v1/profiles?select=id,name,avatar&order=created_at", token = token()))
        prefs.edit().putString("profiles_cache", arr.toString()).apply()
        return parseProfiles(arr)
    }

    fun cachedProfiles(): List<Profile> = try {
        parseProfiles(JSONArray(prefs.getString("profiles_cache", "[]") ?: "[]"))
    } catch (e: Exception) { emptyList() }

    fun createProfile(name: String, avatar: Int, data: JSONObject? = null): Profile {
        val body = JSONObject().put("name", name).put("avatar", avatar).put("user_id", userId)
        if (data != null) body.put("data", data)
        val arr = JSONArray(request("/rest/v1/profiles", "POST", body.toString(), token(), "return=representation"))
        return parseProfiles(arr).first()
    }

    fun renameProfile(id: String, name: String) {
        request("/rest/v1/profiles?id=eq.$id", "PATCH", JSONObject().put("name", name).toString(), token())
    }

    fun deleteProfile(id: String) {
        request("/rest/v1/profiles?id=eq.$id", "DELETE", null, token())
    }

    // ---------- Listas (comunes a toda la cuenta) ----------

    fun getSources(): List<Source>? {
        val arr = JSONArray(request("/rest/v1/accounts?select=source", token = token()))
        if (arr.length() == 0) return null
        val l = Store.sourcesFromJson(arr.getJSONObject(0).optJSONObject("source"))
        return l.ifEmpty { null }
    }

    fun putSources(l: List<Source>) {
        request("/rest/v1/accounts?on_conflict=user_id", "POST",
            JSONObject().put("user_id", userId).put("source", Store.sourcesToJson(l)).toString(),
            token(), "resolution=merge-duplicates")
    }

    /** Sube las listas en segundo plano (al añadir o quitar una). */
    fun pushSourcesLater(l: List<Source>) {
        if (!loggedIn) return
        val store = Store(appCtx)
        store.sourcesDirty = true
        scope.launch {
            try {
                putSources(l)
                if (store.sources == l) store.sourcesDirty = false
            } catch (e: Exception) { }
        }
    }

    // ---------- Archivos .m3u subidos ----------

    fun putUpload(id: String, name: String, content: String) {
        request("/rest/v1/uploads?on_conflict=id", "POST",
            JSONObject().put("id", id).put("user_id", userId).put("name", name).put("content", content).toString(),
            token(), "resolution=merge-duplicates")
    }

    fun getUpload(id: String): String? {
        if (!loggedIn) return null
        val arr = JSONArray(request("/rest/v1/uploads?id=eq.$id&select=content", token = token()))
        return arr.optJSONObject(0)?.optString("content")?.ifBlank { null }
    }

    fun uploadLater(id: String, name: String, content: String) {
        if (!loggedIn) return
        scope.launch { try { putUpload(id, name, content) } catch (e: Exception) { } }
    }

    fun deleteUploadLater(id: String) {
        if (!loggedIn) return
        scope.launch { try { request("/rest/v1/uploads?id=eq.$id", "DELETE", null, token()) } catch (e: Exception) { } }
    }

    // ---------- Sincronizar Mi lista y Seguir viendo ----------

    fun pullProfile(store: Store) {
        val id = store.profileId
        if (id == Store.LOCAL) return
        val arr = JSONArray(request("/rest/v1/profiles?id=eq.$id&select=data", token = token()))
        val data = arr.optJSONObject(0)?.optJSONObject("data") ?: return
        store.mergeRemote(data)
    }

    /** Primero mezcla lo que haya en la nube (por si otro aparato cambió algo) y luego sube. */
    fun pushProfile(store: Store) {
        val id = store.profileId
        if (id == Store.LOCAL) return
        pullProfile(store)
        request("/rest/v1/profiles?id=eq.$id", "PATCH",
            JSONObject().put("data", store.exportData()).toString(), token())
    }

    private fun schedulePush() {
        if (!loggedIn || pushJob?.isActive == true) return
        pushJob = scope.launch {
            delay(15_000)
            try { pushProfile(Store(appCtx)) } catch (e: Exception) { }
        }
    }

    /** Subir ya (al salir del reproductor). */
    fun pushNow() {
        if (!loggedIn) return
        pushJob?.cancel()
        scope.launch { try { pushProfile(Store(appCtx)) } catch (e: Exception) { } }
    }

    /** Trae los cambios de otros aparatos (como mucho una vez por minuto). */
    suspend fun pullIfStale(store: Store) = withContext(Dispatchers.IO) {
        if (!loggedIn) return@withContext
        val now = System.currentTimeMillis()
        if (now - lastPull < 60_000) return@withContext
        lastPull = now
        try {
            pullProfile(store)
            val local = store.sources
            // Cambios hechos en este aparato que aún no llegaron a la nube: se suben, no se pisan.
            if (store.sourcesDirty) {
                putSources(local)
                store.sourcesDirty = false
                return@withContext
            }
            val remote = getSources()
            if (remote != null && remote != local) {
                store.sources = remote
                Repo.clear()
            } else if (remote == null && local.isNotEmpty()) {
                putSources(local)
            }
        } catch (e: Exception) { }
    }

    /**
     * Tras iniciar sesión en un aparato: recupera las listas de la cuenta (o sube las de este aparato).
     * Devuelve las listas que quedan guardadas.
     */
    fun afterLogin(store: Store): List<Source> {
        val remote = try { getSources() } catch (e: Exception) { null }
        val local = store.sources
        if (remote != null) {
            if (remote != local) { store.sources = remote; Repo.clear() }
        } else if (local.isNotEmpty()) {
            try { putSources(local) } catch (e: Exception) { }
        }
        lastPull = System.currentTimeMillis()
        return store.sources
    }
}
