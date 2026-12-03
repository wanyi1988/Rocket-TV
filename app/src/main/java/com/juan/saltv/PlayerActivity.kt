@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.juan.saltv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

class PlayerActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var store: Store
    private var items: List<Item> = emptyList()
    private var index = 0
    private var triedHls = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var http: DefaultHttpDataSource.Factory

    private val saver = object : Runnable {
        override fun run() {
            save()
            handler.postDelayed(this, 10_000)
        }
    }

    private val current: Item? get() = items.getOrNull(index)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = Store(this)
        items = Session.items
        index = Session.index
        if (items.isEmpty()) { finish(); return }

        view = PlayerView(this)
        view.keepScreenOn = true
        setContentView(view)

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
        view.setShowSubtitleButton(true)
        view.setShowNextButton(false)
        view.setShowPreviousButton(false)

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) onEnded()
            }

            override fun onPlayerError(error: PlaybackException) {
                val it = current ?: return
                // Muchos servidores Xtream solo emiten el directo en HLS: probamos .m3u8
                if (it.kind == Kind.LIVE && it.url.endsWith(".ts") && !triedHls) {
                    triedHls = true
                    player.setMediaItem(MediaItem.fromUri(it.url.removeSuffix(".ts") + ".m3u8"))
                    player.prepare()
                    player.playWhenReady = true
                    return
                }
                Toast.makeText(this@PlayerActivity, "No se puede reproducir: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
            }
        })

        play(index)
    }

    private fun play(i: Int) {
        save()
        index = i
        triedHls = false
        val it = current ?: return
        applyHeaders(it)
        val start = if (it.kind == Kind.LIVE || Session.startOver) 0L else store.position(it.url)
        Session.startOver = false
        player.setMediaItem(MediaItem.fromUri(it.url), start)
        player.prepare()
        player.playWhenReady = true
        val msg = if (start > 0) "${it.name}\nSigues en el min ${start / 60_000}" else it.name
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val it = current
        if (event.action == KeyEvent.ACTION_DOWN && it != null && !view.isControllerFullyVisible) {
            if (it.kind == Kind.LIVE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                        play((index + 1) % items.size); return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                        play((index - 1 + items.size) % items.size); return true
                    }
                }
            } else {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { player.seekBack(); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { player.seekForward(); return true }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        if (::player.isInitialized) {
            player.playWhenReady = true
            handler.post(saver)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(saver)
        if (::player.isInitialized) {
            save()
            player.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::player.isInitialized) player.release()
    }
}
