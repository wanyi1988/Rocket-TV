@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.juan.saltv

import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class PlayerActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var store: Store
    private lateinit var http: DefaultHttpDataSource.Factory
    /** Lista activa (la categoría desde la que elegiste el canal): ↑/↓ se mueven por ella. */
    private var items: List<Item> = emptyList()
    /** Todos los canales con los que se abrió el reproductor. */
    private var all: List<Item> = emptyList()
    private var activeName = ""
    private var lastItem: Item? = null
    private var index = 0
    private var triedHls = false
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var banner: View
    private lateinit var bannerTitle: TextView
    private lateinit var bannerSub: TextView
    private lateinit var errorBox: View
    private lateinit var errorTitle: TextView
    private lateinit var errorText: TextView
    private lateinit var errorHint: TextView
    private lateinit var channelPanel: View
    private lateinit var channelList: RecyclerView
    private lateinit var groupList: RecyclerView
    private val groups = GroupAdapter()
    private lateinit var sleepWarn: TextView
    private val channels = ChannelAdapter()

    /** Momento en que se apaga la reproducción (0 = temporizador desactivado). */
    private var sleepAt = 0L

    private val saver = object : Runnable {
        override fun run() {
            save()
            handler.postDelayed(this, 10_000)
        }
    }
    private val sleepTick = object : Runnable {
        override fun run() {
            checkSleep()
            handler.postDelayed(this, 1_000)
        }
    }
    private val hideBanner = Runnable { banner.visibility = View.GONE }

    /** Zapping: al pulsar ↑/↓ varias veces seguidas solo se carga el canal donde te paras. */
    private var pendingIndex = -1
    private val zap = Runnable {
        val target = pendingIndex
        pendingIndex = -1
        if (target in items.indices && target != index) play(target)
    }

    private val current: Item? get() = items.getOrNull(index)
    private val isLive: Boolean get() = current?.kind == Kind.LIVE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = Store(this)
        items = Session.items
        all = items
        index = Session.index
        if (items.isEmpty()) { finish(); return }

        setContentView(R.layout.activity_player)
        view = findViewById(R.id.playerView)
        banner = findViewById(R.id.banner)
        bannerTitle = findViewById(R.id.bannerTitle)
        bannerSub = findViewById(R.id.bannerSub)
        errorBox = findViewById(R.id.errorBox)
        errorTitle = findViewById(R.id.errorTitle)
        errorText = findViewById(R.id.errorText)
        errorHint = findViewById(R.id.errorHint)
        channelPanel = findViewById(R.id.channelPanel)
        channelList = findViewById(R.id.channelList)
        sleepWarn = findViewById(R.id.sleepWarn)
        view.keepScreenOn = true

        channelList.layoutManager = LinearLayoutManager(this)
        channelList.adapter = channels
        channelList.itemAnimator = null
        groupList = findViewById(R.id.groupList)
        groupList.layoutManager = LinearLayoutManager(this)
        groupList.adapter = groups
        groupList.itemAnimator = null

        http = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(http))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        view.player = player
        view.controllerAutoShow = false
        view.setShowSubtitleButton(true)
        view.setShowNextButton(false)
        view.setShowPreviousButton(false)

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) errorBox.visibility = View.GONE
                if (state == Player.STATE_ENDED) onEnded()
            }

            override fun onPlayerError(error: PlaybackException) = handleError(error)
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    channelPanel.visibility == View.VISIBLE -> hideChannels()
                    view.isControllerFullyVisible -> view.hideController()
                    else -> finish()
                }
            }
        })

        play(index)
        view.requestFocus()
    }

    // ---------- Reproducción ----------

    private fun play(i: Int, prev: Item? = current) {
        if (i !in items.indices) return
        save()
        if (prev != null && prev != items[i]) lastItem = prev
        index = i
        triedHls = false
        errorBox.visibility = View.GONE
        val it = items[i]
        applyHeaders(it)
        val start = if (it.kind == Kind.LIVE || Session.startOver) 0L else store.position(it.url)
        Session.startOver = false
        player.setMediaItem(MediaItem.fromUri(it.url), start)
        player.prepare()
        player.playWhenReady = true
        channels.notifyDataSetChanged()
        // En directo no hay que avanzar ni retroceder, y la barra no debe tapar el canal.
        val live = it.kind == Kind.LIVE
        view.setShowFastForwardButton(!live)
        view.setShowRewindButton(!live)
        if (live) view.hideController()
        showBanner(it, start)
    }

    /** Mueve el zapping n canales y espera un momento antes de cargarlo. */
    private fun zapBy(n: Int) {
        val from = if (pendingIndex >= 0) pendingIndex else index
        pendingIndex = ((from + n) % items.size + items.size) % items.size
        showBanner(items[pendingIndex], 0, pendingIndex)
        handler.removeCallbacks(zap)
        handler.postDelayed(zap, 700)
    }

    /** Cada canal puede pedir su propio User-Agent y Referer. */
    private fun applyHeaders(it: Item) {
        http.setUserAgent(it.ua.ifBlank { USER_AGENT })
        val props = HashMap<String, String>()
        if (it.referer.isNotBlank()) {
            props["Referer"] = it.referer
            val origin = Regex("^(https?://[^/]+)").find(it.referer)?.value
            if (origin != null) props["Origin"] = origin
        }
        http.setDefaultRequestProperties(props)
    }

    private fun showBanner(it: Item, start: Long, shownIndex: Int = index) {
        if (it.kind == Kind.LIVE) {
            bannerTitle.text = "${shownIndex + 1}   ${it.name}"
            val last = lastItem
            bannerSub.text = buildString {
                if (activeName.isNotBlank()) append(activeName).append("   ·   ")
                append("OK: canales y categorías   ·   Menú: opciones")
                if (last != null && last != it) append("\n←  volver a ${last.name}")
            }
        } else {
            bannerTitle.text = it.name
            bannerSub.text = (if (start > 0) "Sigues en el min ${start / 60_000}   ·   " else "") +
                "Menú: opciones y temporizador"
        }
        banner.visibility = View.VISIBLE
        handler.removeCallbacks(hideBanner)
        handler.postDelayed(hideBanner, 5_000)
    }

    private fun save() {
        if (!::player.isInitialized) return
        val it = current ?: return
        if (it.kind == Kind.LIVE) return
        val dur = player.duration
        if (dur <= 0) return
        store.saveProgress(it, player.currentPosition, dur)
    }

    private fun onEnded() {
        save()
        val next = items.getOrNull(index + 1)
        if (Session.autoNext && next != null && next.kind == Kind.EPISODE) play(index + 1) else finish()
    }

    // ---------- Errores claros ----------

    private fun httpCode(e: Throwable): Int {
        var c: Throwable? = e
        while (c != null) {
            if (c is HttpDataSource.InvalidResponseCodeException) return c.responseCode
            c = c.cause
        }
        return 0
    }

    @Suppress("DEPRECATION")
    private fun online(): Boolean = try {
        (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetworkInfo?.isConnected == true
    } catch (e: Exception) { true }

    private fun handleError(error: PlaybackException) {
        val it = current ?: return
        // En directo, si nos hemos quedado atrás, volvemos al momento actual.
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition()
            player.prepare()
            return
        }
        // Muchos servidores Xtream solo emiten el directo en HLS: probamos .m3u8
        if (it.kind == Kind.LIVE && it.url.endsWith(".ts") && !triedHls) {
            triedHls = true
            player.setMediaItem(MediaItem.fromUri(it.url.removeSuffix(".ts") + ".m3u8"))
            player.prepare()
            player.playWhenReady = true
            return
        }
        val code = httpCode(error)
        val parsing = setOf(
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        )
        val decoding = setOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        )
        val (title, text) = when {
            code == 403 -> "Canal bloqueado" to
                "El servidor no deja verlo desde aquí. Muchos canales españoles solo se ven desde España (geobloqueo)."
            code == 401 -> "Acceso no autorizado" to
                "El servidor pide usuario y contraseña. Revisa los datos de tu lista."
            code == 404 || code == 410 -> "Enlace caído" to
                "Este canal o vídeo ya no está en esa dirección. Las listas gratuitas cambian a menudo."
            code in 500..599 -> "El servidor tiene problemas" to
                "El servidor del canal está fallando (error $code). Prueba más tarde."
            code > 0 -> "Error del servidor" to "El servidor respondió con el código $code."
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
                if (online()) "No se puede conectar" to "El servidor del canal no responde o ya no existe."
                else "Sin internet" to "El Fire Stick no tiene conexión. Revisa la wifi."
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "El servidor no responde" to "Tarda demasiado en contestar. Puede estar saturado; prueba más tarde."
            error.errorCode in parsing -> "Formato no válido" to
                "El enlace no lleva a un vídeo reproducible (puede ser una web o un enlace roto)."
            error.errorCode in decoding -> "Formato no compatible" to
                "El Fire Stick no puede reproducir este vídeo (códec o resolución no soportados)."
            else -> "No se puede reproducir" to "Error: ${error.errorCodeName}"
        }
        errorTitle.text = title
        errorText.text = text
        errorHint.text = if (it.kind == Kind.LIVE) "↑ ↓  otro canal   ·   OK  lista de canales   ·   Atrás  salir"
        else "Atrás para salir"
        errorBox.visibility = View.VISIBLE
        banner.visibility = View.GONE
    }

    // ---------- Mando ----------

    /** Teclas cuya pulsación ya hemos usado: su "soltar" no debe llegar al reproductor (sacaría la barra). */
    private val consumed = HashSet<Int>()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::view.isInitialized) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP && consumed.remove(event.keyCode)) return true
        if (event.action == KeyEvent.ACTION_DOWN && handleKey(event)) {
            consumed.add(event.keyCode)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleKey(event: KeyEvent): Boolean {
        run {
            // Aviso del temporizador: cualquier tecla lo cancela.
            if (sleepWarn.visibility == View.VISIBLE) {
                cancelSleep()
                toast("Temporizador cancelado")
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (channelPanel.visibility == View.VISIBLE) hideChannels()
                showOptions()
                return true
            }
            val it = current
            if (it != null && channelPanel.visibility != View.VISIBLE && !view.isControllerFullyVisible) {
                if (it.kind == Kind.LIVE) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                            zapBy(1); return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                            zapBy(-1); return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            showChannels(); return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            goBackToLast()
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            showBanner(it, 0); return true
                        }
                    }
                } else {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> { player.seekBack(); return true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { player.seekForward(); return true }
                    }
                }
            }
        }
        return false
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    // ---------- Lista de canales y categorías ----------

    class Group(val name: String, val items: List<Item>)

    /** Vuelve al último canal que viste (aunque sea de otra categoría). */
    private fun goBackToLast() {
        val last = lastItem
        if (last == null || last == current) { toast("Aún no has visto otro canal"); return }
        val prev = current
        var pos = items.indexOf(last)
        if (pos < 0) {
            items = all
            activeName = ""
            pos = items.indexOf(last)
            if (pos < 0) { items = listOf(last); pos = 0 }
        }
        play(pos, prev)
    }

    private fun buildGroups(): List<Group> {
        val favKeys = store.favKeys()
        val favs = store.favorites().filter { it.kind == Kind.LIVE }
            .map { f -> all.firstOrNull { store.favKey(it) == store.favKey(f) } ?: f }
        val org = Organizer(store, Kind.LIVE)
        val out = ArrayList<Group>()
        if (favs.isNotEmpty()) out.add(Group("★ Mi lista", favs))
        out.add(Group("Todos los canales", all))
        org.visibleCategories(all.map { it.group }.filter { it.isNotBlank() }).forEach { g ->
            out.add(Group(org.label(g), all.filter { it.group == g }))
        }
        channels.favs = favKeys
        return out
    }

    /** Mover un canal a otra categoría desde el panel. */
    private fun moveChannel(item: Item) {
        val org = Organizer(store, Kind.LIVE)
        val names = org.visibleCategories(all.map { it.group }.filter { it.isNotBlank() } + org.customCategories())
        Organizer.chooseCategory(this, item, org, names) {
            val cur = current
            val fresh = Organizer(store, Kind.LIVE)
            all = fresh.arrange(all)
            if (activeName.isBlank()) {
                items = all
                index = items.indexOf(cur).coerceAtLeast(0)
            }
            val gs = buildGroups()
            groups.submit(gs)
            val sel = groups.selected.coerceIn(0, gs.size - 1)
            groups.selected = sel
            channels.show(gs[sel])
        }
    }

    private fun showChannels() {
        val gs = buildGroups()
        groups.submit(gs)
        // Empieza en la categoría activa (o en "Todos").
        val active = gs.indexOfFirst { it.name == activeName }.let { if (it < 0) gs.indexOfFirst { g -> g.items === all } else it }
            .coerceAtLeast(0)
        groups.selected = active
        channels.show(gs[active])
        banner.visibility = View.GONE
        channelPanel.visibility = View.VISIBLE
        val pos = gs[active].items.indexOf(current).coerceAtLeast(0)
        (groupList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(active, 120)
        (channelList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(pos, 200)
        channelList.post { channelList.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
    }

    private fun hideChannels() {
        channelPanel.visibility = View.GONE
        view.requestFocus()
    }

    /** Columna izquierda: categorías. Al ponerte encima se ven sus canales a la derecha. */
    inner class GroupAdapter : RecyclerView.Adapter<GroupAdapter.VH>() {
        private var list: List<Group> = emptyList()
        var selected = 0

        fun submit(l: List<Group>) {
            list = l
            notifyDataSetChanged()
        }

        inner class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false) as TextView
            val h = VH(tv)
            tv.setOnFocusChangeListener { _, f ->
                val p = h.bindingAdapterPosition
                if (f && p != RecyclerView.NO_POSITION && p != selected) {
                    val old = selected
                    selected = p
                    notifyItemChanged(old)
                    notifyItemChanged(p)
                    channels.show(list[p])
                    channelList.scrollToPosition(0)
                }
            }
            tv.setOnClickListener {
                // OK sobre una categoría: salta a su primer canal.
                channelList.post { channelList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
            }
            return h
        }

        override fun getItemCount() = list.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val g = list[position]
            h.tv.text = "${g.name}  (${g.items.size})"
            h.tv.isSelected = position == selected
        }
    }

    /** Columna derecha: canales de la categoría elegida. */
    inner class ChannelAdapter : RecyclerView.Adapter<ChannelAdapter.VH>() {
        private var group: Group? = null
        private var shown: List<Item> = emptyList()
        var favs: Set<String> = emptySet()

        fun show(g: Group) {
            group = g
            shown = g.items
            notifyDataSetChanged()
        }

        inner class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false) as TextView
            val h = VH(tv)
            tv.setOnClickListener {
                val p = h.bindingAdapterPosition
                val g = group
                if (p != RecyclerView.NO_POSITION && g != null) {
                    hideChannels()
                    val prev = current
                    items = g.items
                    activeName = if (g.items === all) "" else g.name
                    play(p, prev)
                }
            }
            // ← desde un canal: vuelve a la categoría marcada (no a la que quede al lado).
            tv.setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_DPAD_LEFT && ev.action == KeyEvent.ACTION_DOWN) {
                    val sel = groups.selected
                    val vh = groupList.findViewHolderForAdapterPosition(sel)
                    if (vh != null) vh.itemView.requestFocus()
                    else {
                        groupList.scrollToPosition(sel)
                        groupList.post { groupList.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus() }
                    }
                    true
                } else false
            }
            tv.setOnLongClickListener {
                val p = h.bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) ItemMenu.show(this@PlayerActivity, shown[p],
                    moveTo = if (shown[p].kind == Kind.LIVE) ({ moveChannel(shown[p]) }) else null) {
                    val keepGroup = groups.selected
                    val gs = buildGroups()
                    groups.submit(gs)
                    val sel = keepGroup.coerceIn(0, gs.size - 1)
                    groups.selected = sel
                    show(gs[sel])
                }
                true
            }
            return h
        }

        override fun getItemCount() = shown.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val it = shown[position]
            val star = if (store.favKey(it) in favs) "★ " else ""
            h.tv.text = "${position + 1}   $star${it.name}"
            h.tv.isSelected = it == current
        }
    }

    // ---------- Opciones y temporizador ----------

    private fun showOptions() {
        val opts = ArrayList<Pair<String, () -> Unit>>()
        val left = if (sleepAt > 0) "  (quedan ${(sleepAt - System.currentTimeMillis()) / 60_000 + 1} min)" else ""
        opts.add("Temporizador de apagado$left" to { chooseSleep() })
        if (isLive) opts.add("Canales y categorías" to { showChannels() })
        opts.add("Audio y subtítulos" to { view.showController() })
        AlertDialog.Builder(this)
            .setTitle("Opciones")
            .setItems(opts.map { it.first }.toTypedArray()) { _, w -> opts[w].second() }
            .show()
    }

    private fun chooseSleep() {
        val mins = listOf(15, 30, 45, 60, 90, 120)
        val labels = mins.map { "$it minutos" } + "Desactivar"
        AlertDialog.Builder(this)
            .setTitle("Apagar dentro de…")
            .setItems(labels.toTypedArray()) { _, w ->
                if (w < mins.size) {
                    sleepAt = System.currentTimeMillis() + mins[w] * 60_000L
                    toast("Se apagará dentro de ${mins[w]} minutos")
                } else {
                    cancelSleep()
                    toast("Temporizador desactivado")
                }
            }
            .show()
    }

    private fun cancelSleep() {
        sleepAt = 0L
        sleepWarn.visibility = View.GONE
    }

    private fun checkSleep() {
        if (sleepAt == 0L) return
        val left = sleepAt - System.currentTimeMillis()
        when {
            left <= 0 -> {
                sleepAt = 0L
                save()
                player.pause()
                view.keepScreenOn = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                finishAffinity()
            }
            left <= 60_000 -> {
                sleepWarn.text = "Se apagará en ${left / 1000 + 1} s\nPulsa cualquier tecla para seguir viendo"
                sleepWarn.visibility = View.VISIBLE
            }
            else -> sleepWarn.visibility = View.GONE
        }
    }

    // ---------- Ciclo de vida ----------

    override fun onResume() {
        super.onResume()
        if (::player.isInitialized) {
            player.playWhenReady = true
            handler.post(saver)
            handler.post(sleepTick)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(saver)
        handler.removeCallbacks(sleepTick)
        if (::player.isInitialized) {
            save()
            player.pause()
        }
        Cloud.pushNow()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) player.release()
    }
}
