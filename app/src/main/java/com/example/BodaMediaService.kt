package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.PresetReverb
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import org.json.JSONObject
import kotlin.math.roundToInt

class BodaMediaService : Service() {

    companion object {
        const val CHANNEL_ID = "boda_media_playback"
        const val NOTIFICATION_ID = 4107

        const val ACTION_UPDATE = "com.example.boda.MEDIA_UPDATE"
        const val ACTION_AUDIO_LOAD = "com.example.boda.AUDIO_LOAD"
        const val ACTION_AUDIO_CMD = "com.example.boda.AUDIO_CMD"
        const val ACTION_AUDIO_FX = "com.example.boda.AUDIO_FX"
        const val ACTION_STOP = "com.example.boda.MEDIA_STOP"
        const val ACTION_PLAY = "com.example.boda.MEDIA_PLAY"
        const val ACTION_PAUSE = "com.example.boda.MEDIA_PAUSE"
        const val ACTION_TOGGLE = "com.example.boda.MEDIA_TOGGLE"
        const val ACTION_NEXT = "com.example.boda.MEDIA_NEXT"
        const val ACTION_PREV = "com.example.boda.MEDIA_PREV"

        const val EXTRA_URI = "uri"
        const val EXTRA_TRACK_ID = "track_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_PLAYING = "playing"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_POSITION_MS = "position_ms"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_REPEAT_ONE = "repeat_one"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_ART_DATA = "art_data"
        const val EXTRA_CMD = "cmd"
        const val EXTRA_VALUE = "value"
        const val EXTRA_AB_A_MS = "ab_a_ms"
        const val EXTRA_AB_B_MS = "ab_b_ms"
        const val EXTRA_EQ_JSON = "eq_json"
        const val EXTRA_BASS = "bass"
        const val EXTRA_REVERB = "reverb"
        const val EXTRA_NORM = "norm"

        @Volatile
        var mediaActionListener: ((String) -> Unit)? = null

        @Volatile
        var audioStateListener: ((String) -> Unit)? = null

        @Volatile
        var nativeAudioActive: Boolean = false

        private fun startSafe(context: Context, intent: Intent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                try {
                    context.startService(intent)
                } catch (_: Exception) {
                }
            }
        }

        fun loadAndPlay(
            context: Context,
            trackId: String,
            uri: String,
            title: String,
            artist: String,
            album: String,
            speed: Float,
            volume: Float,
            repeatOne: Boolean,
            startPlaying: Boolean
        ) {
            val intent = Intent(context, BodaMediaService::class.java).apply {
                action = ACTION_AUDIO_LOAD
                putExtra(EXTRA_TRACK_ID, trackId)
                putExtra(EXTRA_URI, uri)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_ARTIST, artist)
                putExtra(EXTRA_ALBUM, album)
                putExtra(EXTRA_SPEED, speed)
                putExtra(EXTRA_VOLUME, volume)
                putExtra(EXTRA_REPEAT_ONE, repeatOne)
                putExtra(EXTRA_PLAYING, startPlaying)
            }
            startSafe(context, intent)
        }

        fun sendAudioCmd(context: Context, cmd: String, value: Double = 0.0, abAMs: Long = -1L, abBMs: Long = -1L) {
            val intent = Intent(context, BodaMediaService::class.java).apply {
                action = ACTION_AUDIO_CMD
                putExtra(EXTRA_CMD, cmd)
                putExtra(EXTRA_VALUE, value)
                putExtra(EXTRA_AB_A_MS, abAMs)
                putExtra(EXTRA_AB_B_MS, abBMs)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun updateAudioFx(context: Context, eqJson: String, bassPct: Int, reverbPreset: String, norm: Boolean) {
            val intent = Intent(context, BodaMediaService::class.java).apply {
                action = ACTION_AUDIO_FX
                putExtra(EXTRA_EQ_JSON, eqJson)
                putExtra(EXTRA_BASS, bassPct)
                putExtra(EXTRA_REVERB, reverbPreset)
                putExtra(EXTRA_NORM, norm)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun updateNotification(
            context: Context,
            title: String,
            artist: String,
            album: String,
            isPlaying: Boolean,
            durationMs: Long,
            positionMs: Long,
            artBase64: String? = null
        ) {
            val intent = Intent(context, BodaMediaService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_ARTIST, artist)
                putExtra(EXTRA_ALBUM, album)
                putExtra(EXTRA_PLAYING, isPlaying)
                putExtra(EXTRA_DURATION_MS, durationMs)
                putExtra(EXTRA_POSITION_MS, positionMs)
                if (!artBase64.isNullOrEmpty() && artBase64.length < 350_000) {
                    putExtra(EXTRA_ART_DATA, artBase64)
                }
            }
            startSafe(context, intent)
        }

        fun stop(context: Context) {
            nativeAudioActive = false
            try {
                context.stopService(Intent(context, BodaMediaService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var presetReverb: PresetReverb? = null
    private var loudness: LoudnessEnhancer? = null
    private var attachedAudioSessionId: Int = C.AUDIO_SESSION_ID_UNSET

    private var currentTrackId: String = ""
    private var currentUri: String = ""
    private var currentTitle: String = "Boda"
    private var currentArtist: String = ""
    private var currentAlbum: String = ""
    private var currentPlaying: Boolean = false
    private var currentDurationMs: Long = 0L
    private var currentPositionMs: Long = 0L
    private var currentArt: Bitmap? = null
    private var repeatOneMode: Boolean = false
    private var abStartMs: Long = -1L
    private var abEndMs: Long = -1L

    private var desiredEq: IntArray = intArrayOf(0, 0, 0, 0, 0)
    private var desiredBassPct: Int = 0
    private var desiredReverb: String = "off"
    private var desiredNorm: Boolean = false

    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && nativeAudioActive) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: currentDurationMs
                currentPositionMs = pos
                currentDurationMs = dur
                if (abStartMs >= 0L && abEndMs > abStartMs && pos >= abEndMs) {
                    p.seekTo(abStartMs)
                }
                emitState(ended = false, errorMsg = null)
                if (p.isPlaying) {
                    mainHandler.postDelayed(this, 450L)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val session = MediaSession(this, "BodaMediaSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    if (nativeAudioActive) {
                        player?.play()
                    } else {
                        dispatchAction("play")
                    }
                }
                override fun onPause() {
                    if (nativeAudioActive) {
                        player?.pause()
                    } else {
                        dispatchAction("pause")
                    }
                }
                override fun onSeekTo(pos: Long) {
                    if (nativeAudioActive) {
                        player?.seekTo(pos.coerceAtLeast(0L))
                        emitState(false, null)
                    }
                }
                override fun onSkipToNext() = dispatchAction("next")
                override fun onSkipToPrevious() = dispatchAction("prev")
                override fun onStop() {
                    if (nativeAudioActive) {
                        player?.pause()
                    } else {
                        dispatchAction("pause")
                    }
                }
            })
            isActive = true
        }
        mediaSession = session

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Boda::AudioWakeLock").apply {
            setReferenceCounted(false)
        }
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 60_000, 1_500, 3_000)
            .build()
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                currentPlaying = isPlaying
                if (isPlaying) {
                    acquireWakeLock()
                    mainHandler.removeCallbacks(progressRunnable)
                    mainHandler.post(progressRunnable)
                } else {
                    releaseWakeLock()
                    mainHandler.removeCallbacks(progressRunnable)
                }
                updateSession()
                showForegroundNotification()
                emitState(ended = false, errorMsg = null)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val dur = exo.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: currentDurationMs
                currentDurationMs = dur
                if (playbackState == Player.STATE_READY) {
                    attachAudioFx(exo.audioSessionId)
                    emitState(ended = false, errorMsg = null)
                } else if (playbackState == Player.STATE_ENDED) {
                    if (repeatOneMode) {
                        exo.seekTo(0L)
                        exo.play()
                    } else {
                        currentPlaying = false
                        emitState(ended = true, errorMsg = null)
                        dispatchAction("ended")
                    }
                }
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                attachAudioFx(audioSessionId)
            }

            override fun onPlayerError(error: PlaybackException) {
                currentPlaying = false
                emitState(ended = false, errorMsg = error.localizedMessage ?: "Audio error")
            }
        })
        player = exo
        return exo
    }

    private fun attachAudioFx(sessionId: Int) {
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId <= 0) return
        if (sessionId == attachedAudioSessionId && equalizer != null) {
            applyAudioFx()
            return
        }
        releaseAudioFx()
        attachedAudioSessionId = sessionId
        try {
            equalizer = Equalizer(0, sessionId)
        } catch (_: Exception) {
            equalizer = null
        }
        try {
            bassBoost = BassBoost(0, sessionId)
        } catch (_: Exception) {
            bassBoost = null
        }
        try {
            presetReverb = PresetReverb(0, sessionId)
        } catch (_: Exception) {
            presetReverb = null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            try {
                loudness = LoudnessEnhancer(sessionId)
            } catch (_: Exception) {
                loudness = null
            }
        }
        applyAudioFx()
    }

    private fun applyAudioFx() {
        try {
            val eq = equalizer
            if (eq != null) {
                val range = eq.bandLevelRange
                val minLevel = range[0].toInt()
                val maxLevel = range[1].toInt()
                val hasActive = desiredEq.any { it != 0 }
                eq.enabled = hasActive
                if (hasActive) {
                    val bands = eq.numberOfBands.toInt()
                    for (b in 0 until bands) {
                        val srcIdx = ((b * desiredEq.size) / bands.coerceAtLeast(1)).coerceIn(0, desiredEq.lastIndex)
                        val db = desiredEq[srcIdx].coerceIn(-12, 12)
                        val mb = (db * 100).coerceIn(minLevel, maxLevel).toShort()
                        eq.setBandLevel(b.toShort(), mb)
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            val bb = bassBoost
            if (bb != null && bb.strengthSupported) {
                val strength = (desiredBassPct * 10).coerceIn(0, 1000).toShort()
                bb.enabled = strength > 0
                if (strength > 0) bb.setStrength(strength)
            }
        } catch (_: Exception) {
        }
        try {
            val rv = presetReverb
            if (rv != null) {
                val preset = when (desiredReverb) {
                    "room" -> PresetReverb.PRESET_SMALLROOM
                    "hall" -> PresetReverb.PRESET_LARGEHALL
                    "stadium" -> PresetReverb.PRESET_PLATE
                    else -> PresetReverb.PRESET_NONE
                }
                rv.enabled = preset != PresetReverb.PRESET_NONE
                if (preset != PresetReverb.PRESET_NONE) rv.preset = preset
            }
        } catch (_: Exception) {
        }
        try {
            val ld = loudness
            if (ld != null) {
                ld.enabled = desiredNorm
                if (desiredNorm) ld.setTargetGain(250)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseAudioFx() {
        try { equalizer?.release() } catch (_: Exception) {}
        try { bassBoost?.release() } catch (_: Exception) {}
        try { presetReverb?.release() } catch (_: Exception) {}
        try { loudness?.release() } catch (_: Exception) {}
        equalizer = null
        bassBoost = null
        presetReverb = null
        loudness = null
        attachedAudioSessionId = C.AUDIO_SESSION_ID_UNSET
    }

    private fun emitState(ended: Boolean, errorMsg: String?) {
        val obj = JSONObject().apply {
            put("trackId", currentTrackId)
            put("playing", currentPlaying)
            put("pos", currentPositionMs / 1000.0)
            put("dur", currentDurationMs / 1000.0)
            put("ended", ended)
            if (errorMsg != null) put("error", errorMsg)
        }
        audioStateListener?.invoke(obj.toString())
    }

    private fun dispatchAction(action: String) {
        mediaActionListener?.invoke(action)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                nativeAudioActive = false
                abStartMs = -1L
                abEndMs = -1L
                mainHandler.removeCallbacks(progressRunnable)
                player?.pause()
                player?.clearMediaItems()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PLAY -> {
                if (nativeAudioActive) player?.play() else dispatchAction("play")
            }
            ACTION_PAUSE -> {
                if (nativeAudioActive) player?.pause() else dispatchAction("pause")
            }
            ACTION_TOGGLE -> {
                if (nativeAudioActive) {
                    val p = player
                    if (p != null) {
                        if (p.isPlaying) p.pause() else p.play()
                    }
                } else {
                    dispatchAction("toggle")
                }
            }
            ACTION_NEXT -> dispatchAction("next")
            ACTION_PREV -> dispatchAction("prev")
            ACTION_AUDIO_LOAD -> {
                val trackId = intent.getStringExtra(EXTRA_TRACK_ID).orEmpty()
                val rawUri = intent.getStringExtra(EXTRA_URI).orEmpty()
                val parsedUri = BodaMediaHelper.extractNativeUri(rawUri) ?: try {
                    Uri.parse(rawUri)
                } catch (_: Exception) {
                    null
                }
                if (parsedUri != null) {
                    nativeAudioActive = true
                    val isSame = trackId == currentTrackId && rawUri == currentUri && player?.mediaItemCount ?: 0 > 0
                    currentTrackId = trackId
                    currentUri = rawUri
                    currentTitle = intent.getStringExtra(EXTRA_TITLE)?.ifBlank { "Boda" } ?: currentTitle
                    currentArtist = intent.getStringExtra(EXTRA_ARTIST).orEmpty()
                    currentAlbum = intent.getStringExtra(EXTRA_ALBUM).orEmpty()
                    repeatOneMode = intent.getBooleanExtra(EXTRA_REPEAT_ONE, false)
                    val speed = intent.getFloatExtra(EXTRA_SPEED, 1f).coerceIn(0.25f, 3f)
                    val vol = intent.getFloatExtra(EXTRA_VOLUME, 0.9f).coerceIn(0f, 1f)
                    val wantPlay = intent.getBooleanExtra(EXTRA_PLAYING, true)

                    val exo = ensurePlayer()
                    exo.playbackParameters = PlaybackParameters(speed)
                    exo.volume = vol
                    if (!isSame) {
                        abStartMs = -1L
                        abEndMs = -1L
                        currentPositionMs = 0L
                        currentDurationMs = 0L
                        exo.setMediaItem(MediaItem.fromUri(parsedUri))
                        exo.prepare()
                    }
                    exo.playWhenReady = wantPlay
                    currentPlaying = wantPlay
                    updateSession()
                    showForegroundNotification()
                    emitState(false, null)
                }
            }
            ACTION_AUDIO_CMD -> {
                val cmd = intent.getStringExtra(EXTRA_CMD).orEmpty()
                val value = intent.getDoubleExtra(EXTRA_VALUE, 0.0)
                val exo = player
                when (cmd) {
                    "play" -> exo?.play()
                    "pause" -> exo?.pause()
                    "toggle" -> if (exo != null) { if (exo.isPlaying) exo.pause() else exo.play() }
                    "stop" -> {
                        nativeAudioActive = false
                        abStartMs = -1L
                        abEndMs = -1L
                        exo?.pause()
                        exo?.clearMediaItems()
                        releaseWakeLock()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                    "seek" -> {
                        val ms = (value * 1000.0).toLong().coerceAtLeast(0L)
                        exo?.seekTo(ms)
                        currentPositionMs = ms
                        updateSession()
                        emitState(false, null)
                    }
                    "speed" -> {
                        val sp = value.toFloat().coerceIn(0.25f, 3f)
                        exo?.playbackParameters = PlaybackParameters(sp)
                    }
                    "volume" -> {
                        val vol = value.toFloat().coerceIn(0f, 1f)
                        exo?.volume = vol
                    }
                    "repeatOne" -> {
                        repeatOneMode = value > 0.5
                    }
                    "ab" -> {
                        abStartMs = intent.getLongExtra(EXTRA_AB_A_MS, -1L)
                        abEndMs = intent.getLongExtra(EXTRA_AB_B_MS, -1L)
                    }
                }
            }
            ACTION_AUDIO_FX -> {
                val eqJson = intent.getStringExtra(EXTRA_EQ_JSON).orEmpty()
                if (eqJson.isNotBlank()) {
                    try {
                        val arr = org.json.JSONArray(eqJson)
                        val next = IntArray(arr.length().coerceAtLeast(5))
                        for (i in 0 until arr.length()) {
                            next[i] = arr.optDouble(i, 0.0).roundToInt()
                        }
                        desiredEq = next
                    } catch (_: Exception) {
                    }
                }
                desiredBassPct = intent.getIntExtra(EXTRA_BASS, desiredBassPct).coerceIn(0, 100)
                desiredReverb = intent.getStringExtra(EXTRA_REVERB) ?: desiredReverb
                desiredNorm = intent.getBooleanExtra(EXTRA_NORM, desiredNorm)
                applyAudioFx()
            }
            ACTION_UPDATE, null -> {
                if (intent != null && !nativeAudioActive) {
                    currentTitle = intent.getStringExtra(EXTRA_TITLE)?.ifBlank { "Boda" } ?: currentTitle
                    currentArtist = intent.getStringExtra(EXTRA_ARTIST) ?: ""
                    currentAlbum = intent.getStringExtra(EXTRA_ALBUM) ?: ""
                    currentPlaying = intent.getBooleanExtra(EXTRA_PLAYING, false)
                    currentDurationMs = intent.getLongExtra(EXTRA_DURATION_MS, 0L)
                    currentPositionMs = intent.getLongExtra(EXTRA_POSITION_MS, 0L)
                    val artB64 = intent.getStringExtra(EXTRA_ART_DATA)
                    if (!artB64.isNullOrEmpty()) {
                        try {
                            val clean = artB64.substringAfter("base64,", artB64)
                            val bytes = Base64.decode(clean, Base64.DEFAULT)
                            currentArt = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        } catch (_: Exception) {
                        }
                    }
                    if (currentPlaying) acquireWakeLock() else releaseWakeLock()
                    updateSession()
                    showForegroundNotification()
                }
            }
        }
        return START_STICKY
    }

    private fun showForegroundNotification() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun updateSession() {
        val session = mediaSession ?: return
        val meta = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist.ifBlank { "Boda" })
            .putString(MediaMetadata.METADATA_KEY_ALBUM, currentAlbum)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs)
        currentArt?.let { meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        session.setMetadata(meta.build())

        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP

        val state = if (currentPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, currentPositionMs, player?.playbackParameters?.speed ?: 1f)
                .build()
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevIntent = serviceActionIntent(1, ACTION_PREV)
        val toggleIntent = serviceActionIntent(2, ACTION_TOGGLE)
        val nextIntent = serviceActionIntent(3, ACTION_NEXT)
        val closeIntent = serviceActionIntent(4, ACTION_STOP)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val toggleIcon = if (currentPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val toggleTitle = if (currentPlaying) "Pause" else "Play"

        builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist.ifBlank { currentAlbum.ifBlank { "Boda" } })
            .setContentIntent(openIntent)
            .setDeleteIntent(closeIntent)
            .setOngoing(currentPlaying)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "Previous", prevIntent).build())
            .addAction(Notification.Action.Builder(toggleIcon, toggleTitle, toggleIntent).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "Next", nextIntent).build())
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        currentArt?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun serviceActionIntent(reqCode: Int, action: String): PendingIntent {
        val intent = Intent(this, BodaMediaService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Boda Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Media playback controls for Boda"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        nativeAudioActive = false
        mainHandler.removeCallbacks(progressRunnable)
        releaseAudioFx()
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        releaseWakeLock()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
