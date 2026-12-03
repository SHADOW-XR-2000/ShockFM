package com.shockfm.files

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Аудиоплеер. Одно состояние на весь процесс: очередь, текущий трек, MediaPlayer.
 * Все вызовы — из главного потока. Воспроизведение переживает закрытие окна проводника
 * благодаря PlayService (служба переднего плана с уведомлением и MediaSession).
 * Файлы с сетевых накопителей и из архивов сначала копируются в кэш (cache/play).
 */
object Player {
    class Track(val fs: Fs, val e: Entry)

    interface Listener {
        fun onPlayerChange()
    }

    private class Meta(val title: String, val artist: String, val art: Bitmap?)

    val listeners = CopyOnWriteArrayList<Listener>()

    var queue: List<Track> = emptyList()
        private set
    var index = -1
        private set

    /** 0 — ничего не играет, 1 — загрузка, 2 — играет, 3 — пауза */
    var state = 0
        private set
    var title = ""
        private set
    var artist = ""
        private set
    var art: Bitmap? = null
        private set

    var shuffle = false
    /** 0 — без повтора, 1 — весь список, 2 — один трек */
    var repeat = 0

    private val ui = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var mp: MediaPlayer? = null
    private var prepared = false
    private var wantPlay = true
    private var resumeOnGain = false
    private var gen = 0
    private var fails = 0
    private val hist = ArrayList<Int>()
    private var focus: AudioFocusRequest? = null
    private var noisyOn = false

    val position: Int
        get() = try { if (prepared) (mp?.currentPosition ?: 0) else 0 } catch (e: Exception) { 0 }

    val duration: Int
        get() = try { if (prepared) (mp?.duration ?: 0) else 0 } catch (e: Exception) { 0 }

    private fun changed() {
        for (l in listeners) l.onPlayerChange()
    }

    // ------------------------------------------------------------------ управление

    fun play(ctx: Context, tracks: List<Track>, start: Int) {
        if (tracks.isEmpty()) return
        val a = ctx.applicationContext
        app = a
        queue = tracks
        hist.clear()
        fails = 0
        wantPlay = true
        try {
            a.startForegroundService(Intent(a, PlayService::class.java))
        } catch (x: Exception) {
            // без службы играть можно, пока открыто приложение
        }
        registerNoisy(a)
        load(start.coerceIn(0, tracks.size - 1))
    }

    fun toggle() {
        when (state) {
            2 -> pause()
            3 -> resume()
            1 -> wantPlay = !wantPlay
        }
    }

    fun pause() {
        wantPlay = false
        if (state == 2) {
            try { mp?.pause() } catch (e: Exception) { }
            state = 3
            changed()
        }
    }

    fun resume() {
        wantPlay = true
        if (state == 3 && prepared && gain()) {
            try { mp?.start() } catch (e: Exception) { }
            state = 2
            changed()
        }
    }

    fun next() {
        if (queue.isEmpty()) return
        remember()
        load(pickNext())
    }

    fun prev() {
        if (queue.isEmpty()) return
        when {
            position > 3000 -> seek(0)
            hist.isNotEmpty() -> load(hist.removeAt(hist.size - 1))
            index > 0 -> load(index - 1)
            else -> seek(0)
        }
    }

    fun jump(i: Int) {
        if (i !in queue.indices) return
        remember()
        load(i)
    }

    fun seek(ms: Int) {
        if (!prepared) return
        try { mp?.seekTo(ms) } catch (e: Exception) { }
        changed()
    }

    fun stop() {
        gen++
        releasePlayer()
        queue = emptyList()
        index = -1
        state = 0
        title = ""
        artist = ""
        art = null
        hist.clear()
        abandon()
        unregisterNoisy()
        changed()
        app?.let { it.stopService(Intent(it, PlayService::class.java)) }
    }

    // ------------------------------------------------------------------ внутреннее

    private fun remember() {
        if (index >= 0) hist.add(index)
        if (hist.size > 100) hist.removeAt(0)
    }

    private fun pickNext(): Int {
        if (shuffle && queue.size > 1) {
            var r: Int
            do {
                r = (Math.random() * queue.size).toInt()
            } while (r == index)
            return r
        }
        return if (index < queue.size - 1) index + 1 else 0
    }

    private fun releasePlayer() {
        val m = mp
        mp = null
        prepared = false
        try { m?.release() } catch (e: Exception) { }
    }

    private fun load(i: Int) {
        val a = app ?: return
        val t = queue.getOrNull(i) ?: return
        gen++
        val g = gen
        releasePlayer()
        index = i
        state = 1
        title = t.e.name.substringBeforeLast('.')
        artist = ""
        art = null
        changed()

        Thread {
            var file: File? = null
            var meta: Meta? = null
            var err: String? = null
            try {
                file = resolve(a, t, g)
                if (g == gen) meta = readMeta(file)
            } catch (x: Cancelled) {
                // выбрали другой трек
            } catch (x: Throwable) {
                err = x.message ?: x.javaClass.simpleName
            }
            val f = file
            val m = meta
            val er = err
            ui.post {
                if (g == gen) {
                    if (er != null || f == null) {
                        fail(er ?: "CANNOT PLAY THIS FILE")
                    } else {
                        if (m != null) {
                            if (m.title.isNotEmpty()) title = m.title
                            artist = m.artist
                            art = m.art
                        }
                        startPlayer(f, g)
                    }
                }
            }
        }.start()
    }

    private fun startPlayer(f: File, g: Int) {
        val a = app ?: return
        val m = MediaPlayer()
        try {
            m.setAudioAttributes(attrs())
            m.setWakeMode(a, PowerManager.PARTIAL_WAKE_LOCK)
            FileInputStream(f).use { m.setDataSource(it.fd) }
            m.setOnPreparedListener { p ->
                if (g == gen) {
                    prepared = true
                    fails = 0
                    if (wantPlay && gain()) {
                        p.start()
                        state = 2
                    } else {
                        state = 3
                    }
                    changed()
                }
            }
            m.setOnCompletionListener { if (g == gen) complete() }
            m.setOnErrorListener { _, _, _ ->
                if (g == gen) fail("CANNOT PLAY THIS FILE")
                true
            }
            mp = m
            m.prepareAsync()
        } catch (x: Exception) {
            try { m.release() } catch (y: Exception) { }
            if (mp === m) mp = null
            fail(x.message ?: "CANNOT PLAY THIS FILE")
        }
    }

    private fun complete() {
        when {
            repeat == 2 -> {
                try {
                    mp?.seekTo(0)
                    mp?.start()
                } catch (e: Exception) { }
            }
            !shuffle && index >= queue.size - 1 && repeat == 0 -> stop()
            else -> {
                remember()
                load(pickNext())
            }
        }
    }

    /** Ошибка на треке: пропускаем его; если не играет ничего из очереди, останавливаемся. */
    private fun fail(msg: String) {
        fails++
        if (fails >= queue.size) {
            app?.let { Toast.makeText(it, msg, Toast.LENGTH_SHORT).show() }
            stop()
        } else {
            load(pickNext())
        }
    }

    /** Локальный файл для воспроизведения: свой путь или копия в кэше (для сети и архивов). */
    private fun resolve(a: Context, t: Track, g: Int): File {
        if (t.fs.local) return File(t.e.path)
        val dir = File(a.cacheDir, "play").apply { mkdirs() }
        val f = File(dir, Integer.toHexString(t.e.path.hashCode()) + "_" + t.e.name)
        if (f.exists() && f.length() > 0 && f.length() == t.e.size) return f
        // отдельное соединение, чтобы не мешать просмотру папок
        val d = t.fs.dup()
        try {
            d.input(t.e.path).use { i ->
                FileOutputStream(f).use { o ->
                    val b = ByteArray(128 * 1024)
                    while (true) {
                        if (g != gen) throw Cancelled()
                        val n = i.read(b)
                        if (n < 0) break
                        o.write(b, 0, n)
                    }
                }
            }
        } catch (x: Throwable) {
            f.delete()
            throw x
        } finally {
            if (d !== t.fs) d.close()
        }
        val old = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        for (x in old.drop(4)) if (x != f) x.delete()
        return f
    }

    private fun readMeta(f: File): Meta {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.path)
            val t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: ""
            val ar = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: ""
            var bmp: Bitmap? = null
            val pic = r.embeddedPicture
            if (pic != null) {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(pic, 0, pic.size, o)
                var s = 1
                while (Math.max(o.outWidth, o.outHeight) / s > 600) s *= 2
                bmp = BitmapFactory.decodeByteArray(pic, 0, pic.size, BitmapFactory.Options().apply { inSampleSize = s })
            }
            return Meta(t, ar, bmp)
        } catch (x: Exception) {
            return Meta("", "", null)
        } finally {
            try { r.release() } catch (x: Exception) { }
        }
    }

    // ------------------------------------------------------------------ звуковой фокус и наушники

    private fun attrs(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    private fun gain(): Boolean {
        val a = app ?: return true
        val am = a.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var f = focus
        if (f == null) {
            f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs())
                .setOnAudioFocusChangeListener { ch -> onFocus(ch) }
                .build()
            focus = f
        }
        return am.requestAudioFocus(f) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandon() {
        val a = app ?: return
        val f = focus ?: return
        try {
            (a.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(f)
        } catch (e: Exception) { }
    }

    private fun onFocus(ch: Int) {
        when (ch) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnGain = false
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (state == 2) {
                    resumeOnGain = true
                    try { mp?.pause() } catch (e: Exception) { }
                    state = 3
                    changed()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try { mp?.setVolume(0.25f, 0.25f) } catch (e: Exception) { }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try { mp?.setVolume(1f, 1f) } catch (e: Exception) { }
                if (resumeOnGain) {
                    resumeOnGain = false
                    resume()
                }
            }
        }
    }

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (state == 2) pause()
        }
    }

    private fun registerNoisy(a: Context) {
        if (noisyOn) return
        a.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        noisyOn = true
    }

    private fun unregisterNoisy() {
        if (!noisyOn) return
        noisyOn = false
        try { app?.unregisterReceiver(noisy) } catch (e: Exception) { }
    }
}

/** Кнопки уведомления. */
class PlayReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            "toggle" -> Player.toggle()
            "next" -> Player.next()
            "prev" -> Player.prev()
            "stop" -> Player.stop()
        }
    }
}

/**
 * Служба переднего плана: держит процесс живым при воспроизведении, показывает уведомление
 * с управлением и MediaSession (кнопки гарнитуры, экран блокировки).
 */
class PlayService : Service(), Player.Listener {
    private var session: MediaSession? = null
    private val chan = "playback"
    private val nid = 77

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(chan, "Playback", NotificationManager.IMPORTANCE_LOW))
        val s = MediaSession(this, "ShockFiles")
        s.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { Player.resume() }
            override fun onPause() { Player.pause() }
            override fun onSkipToNext() { Player.next() }
            override fun onSkipToPrevious() { Player.prev() }
            override fun onStop() { Player.stop() }
            override fun onSeekTo(pos: Long) { Player.seek(pos.toInt()) }
        })
        s.isActive = true
        session = s
        Player.listeners.add(this)
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        session?.let { update(it) }
        val n = build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(nid, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(nid, n)
        }
        if (Player.state == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Player.listeners.remove(this)
        session?.release()
        session = null
        super.onDestroy()
    }

    override fun onPlayerChange() {
        if (Player.state == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        session?.let { update(it) }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(nid, build())
    }

    private fun update(s: MediaSession) {
        val st = when (Player.state) {
            2 -> PlaybackState.STATE_PLAYING
            1 -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PAUSED
        }
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_STOP or PlaybackState.ACTION_SEEK_TO
        s.setPlaybackState(
            PlaybackState.Builder().setActions(actions).setState(st, Player.position.toLong(), 1f).build()
        )
        val md = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, Player.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, Player.artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, Player.duration.toLong())
        Player.art?.let { md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        s.setMetadata(md.build())
    }

    private fun act(icon: Int, label: String, action: String, code: Int): Notification.Action {
        val pi = PendingIntent.getBroadcast(
            this, code, Intent(this, PlayReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource("android", icon), label, pi).build()
    }

    private fun build(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, chan)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(Player.title.ifEmpty { "SHOCK//FILES" })
            .setContentText(Player.artist)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open)
        Player.art?.let { b.setLargeIcon(it) }
        b.addAction(act(android.R.drawable.ic_media_previous, "PREV", "prev", 1))
        if (Player.state == 2) {
            b.addAction(act(android.R.drawable.ic_media_pause, "PAUSE", "toggle", 2))
        } else {
            b.addAction(act(android.R.drawable.ic_media_play, "PLAY", "toggle", 2))
        }
        b.addAction(act(android.R.drawable.ic_media_next, "NEXT", "next", 3))
        b.addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "STOP", "stop", 4))
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        session?.let { style.setMediaSession(it.sessionToken) }
        b.setStyle(style)
        return b.build()
    }
}
