package com.example

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import kotlin.math.abs
import kotlin.math.roundToInt

class VideoPlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URI = "video_uri"
        const val EXTRA_TITLE = "video_title"
        const val EXTRA_START_MS = "video_start_ms"
        const val EXTRA_PLAYLIST_JSON = "video_playlist_json"
        const val EXTRA_INDEX = "video_index"
        const val EXTRA_LANG = "video_lang"

        fun launch(
            context: Context,
            uri: String,
            title: String,
            startMs: Long = 0L,
            playlistJson: String = "[]",
            index: Int = 0,
            lang: String = "ar"
        ) {
            val intent = Intent(context, VideoPlayerActivity::class.java).apply {
                putExtra(EXTRA_URI, uri)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_START_MS, startMs)
                putExtra(EXTRA_PLAYLIST_JSON, playlistJson)
                putExtra(EXTRA_INDEX, index)
                putExtra(EXTRA_LANG, lang)
                if (context !is ComponentActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private data class VideoEntry(val uri: String, val title: String)

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var centerRow: LinearLayout
    private lateinit var unlockBtn: TextView
    private lateinit var hudBadge: TextView
    private lateinit var titleView: TextView
    private lateinit var playPauseBtn: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var timeView: TextView
    private lateinit var speedBtn: TextView
    private lateinit var fitBtn: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val playlist = mutableListOf<VideoEntry>()
    private var currentIndex: Int = 0
    private var isArabic: Boolean = true
    private var controlsVisible: Boolean = true
    private var locked: Boolean = false
    private var seekingByUser: Boolean = false
    private var currentSpeed: Float = 1f
    private var resizeModeIdx: Int = 0
    private val resizeModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    )
    private var isLandscape: Boolean = false
    private var externalSubUri: Uri? = null

    private var gestureMode: Int = 0 // 0 none, 1 vol, 2 bright, 3 seek
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var startVol: Int = 0
    private var startBright: Float = 0.5f
    private var startSeekMs: Long = 0L
    private var pendingSeekMs: Long = -1L
    private lateinit var audioManager: AudioManager

    private val hideRunnable = Runnable { setControlsVisible(false) }
    private val hudHideRunnable = Runnable { hudBadge.visibility = View.GONE }
    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!seekingByUser) {
                val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
                val pos = p.currentPosition.coerceAtLeast(0L)
                seekBar.max = if (dur > 0) dur.toInt() else 1000
                seekBar.progress = if (dur > 0) pos.toInt().coerceIn(0, dur.toInt()) else 0
                timeView.text = "${fmtMs(pos)} / ${fmtMs(dur)}"
            }
            if (p.isPlaying) {
                mainHandler.postDelayed(this, 300L)
            }
        }
    }

    private val pickSubtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            externalSubUri = uri
            reloadCurrentWithOptionalSub(player?.currentPosition ?: 0L)
            toast(if (isArabic) "تم تحميل ملف الترجمة" else "Subtitle loaded")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()

        isArabic = (intent.getStringExtra(EXTRA_LANG) ?: "ar") == "ar"
        parsePlaylist(intent)

        // Pause background MP3 if active so audio doesn't clash
        if (BodaMediaService.nativeAudioActive) {
            BodaMediaService.sendAudioCmd(this, "pause")
        }

        val root = buildUi()
        setContentView(root)

        val startMs = intent.getLongExtra(EXTRA_START_MS, 0L)
        initPlayer(startMs)
        scheduleHide()
    }

    private fun parsePlaylist(intent: Intent) {
        playlist.clear()
        val json = intent.getStringExtra(EXTRA_PLAYLIST_JSON).orEmpty()
        if (json.isNotBlank()) {
            try {
                val arr = JSONArray(json)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("uri")
                    if (u.isNotBlank()) {
                        playlist.add(VideoEntry(u, o.optString("title").ifBlank { "Video" }))
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (playlist.isEmpty()) {
            val singleUri = intent.getStringExtra(EXTRA_URI).orEmpty()
            if (singleUri.isNotBlank()) {
                playlist.add(VideoEntry(singleUri, intent.getStringExtra(EXTRA_TITLE)?.ifBlank { "Video" } ?: "Video"))
            }
        }
        currentIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (playlist.size - 1).coerceAtLeast(0))
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).roundToInt()

    private fun pillBg(color: Int, radiusDp: Int = 18): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun makeTextBtn(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = pillBg(0x661C1C26, 16)
        minHeight = dp(40)
        gravity = Gravity.CENTER
        setOnClickListener {
            onClick()
            scheduleHide()
        }
    }

    private fun makeIconBtn(resId: Int, desc: String, sizeDp: Int = 44, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(resId)
            setColorFilter(Color.WHITE)
            background = pillBg(0x5514141E, sizeDp / 2)
            contentDescription = desc
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            setOnClickListener {
                onClick()
                scheduleHide()
            }
        }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            useController = false
            keepScreenOn = true
            setBackgroundColor(Color.BLACK)
            resizeMode = resizeModes[resizeModeIdx]
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(playerView)

        val gestureOverlay = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        attachGestures(gestureOverlay)
        root.addView(gestureOverlay)

        // Top Bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xCC000000.toInt(), 0x00000000)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        topBar.addView(makeIconBtn(android.R.drawable.ic_menu_revert, "Back", 42) { finish() })

        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(titleView)

        topBar.addView(makeTextBtn(if (isArabic) "ترجمة" else "Subs") { showSubtitleDialog() })
        topBar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(4), 1) })
        topBar.addView(makeIconBtn(android.R.drawable.ic_menu_share, "Share", 40) { shareCurrent() })
        topBar.addView(makeIconBtn(android.R.drawable.ic_lock_idle_lock, "Lock", 40) {
            locked = true
            setControlsVisible(false)
            unlockBtn.visibility = View.VISIBLE
        })
        root.addView(topBar)

        // Center Controls
        centerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        centerRow.addView(makeIconBtn(android.R.drawable.ic_media_previous, "Previous", 50) { playPrev() })
        centerRow.addView(makeIconBtn(android.R.drawable.ic_media_rew, "-10s", 50) { seekBy(-10_000L) })
        playPauseBtn = makeIconBtn(android.R.drawable.ic_media_pause, "Play/Pause", 66) { togglePlay() }.apply {
            background = pillBg(0xE6FF4D7E.toInt(), 33)
        }
        centerRow.addView(playPauseBtn)
        centerRow.addView(makeIconBtn(android.R.drawable.ic_media_ff, "+10s", 50) { seekBy(10_000L) })
        centerRow.addView(makeIconBtn(android.R.drawable.ic_media_next, "Next", 50) { playNext() })
        root.addView(centerRow)

        // Bottom Bar
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xDD000000.toInt(), 0x00000000)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeView = TextView(this).apply {
            text = "00:00 / 00:00"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, dp(8), 0)
        }
        seekBar = SeekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF4D7E"))
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
                        timeView.text = "${fmtMs(progress.toLong())} / ${fmtMs(dur)}"
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    seekingByUser = true
                    mainHandler.removeCallbacks(hideRunnable)
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    seekingByUser = false
                    player?.seekTo(sb?.progress?.toLong() ?: 0L)
                    scheduleHide()
                }
            })
        }
        seekRow.addView(seekBar)
        seekRow.addView(timeView)
        bottomBar.addView(seekRow)

        val toolRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        speedBtn = makeTextBtn("1x") { showSpeedDialog() }
        fitBtn = makeTextBtn(if (isArabic) "ملاءمة" else "Fit") { cycleResizeMode() }
        val rotateBtn = makeTextBtn(if (isArabic) "تدوير" else "Rotate") { toggleOrientation() }
        val tracksBtn = makeTextBtn(if (isArabic) "الصوت" else "Audio") { showAudioTrackDialog() }
        val pipBtn = makeTextBtn("PiP") { enterPipNow() }

        for (b in listOf(speedBtn, fitBtn, tracksBtn, rotateBtn, pipBtn)) {
            toolRow.addView(b)
            toolRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })
        }
        bottomBar.addView(toolRow)
        root.addView(bottomBar)

        // Unlock button when locked
        unlockBtn = makeTextBtn(if (isArabic) "🔓 فتح القفل" else "🔓 Unlock") {
            locked = false
            unlockBtn.visibility = View.GONE
            setControlsVisible(true)
        }.apply {
            visibility = View.GONE
            background = pillBg(0xAAFF4D7E.toInt(), 20)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(28)
                marginEnd = dp(18)
            }
        }
        root.addView(unlockBtn)

        // HUD feedback badge (Volume / Brightness / Seek)
        hudBadge = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = pillBg(0xBB0B0B10.toInt(), 20)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(76)
            }
        }
        root.addView(hudBadge)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(10) + bars.left, dp(10) + bars.top, dp(10) + bars.right, dp(12))
            bottomBar.setPadding(dp(14) + bars.left, dp(14), dp(14) + bars.right, dp(14) + bars.bottom)
            insets
        }

        return root
    }

    private fun attachGestures(view: View) {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) {
                    unlockBtn.visibility = if (unlockBtn.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    return true
                }
                setControlsVisible(!controlsVisible)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return true
                if (e.x < view.width * 0.45f) {
                    seekBy(-10_000L)
                    showHud("⏪ -10s")
                } else if (e.x > view.width * 0.55f) {
                    seekBy(10_000L)
                    showHud("⏩ +10s")
                } else {
                    togglePlay()
                }
                return true
            }
        })

        view.setOnTouchListener { v, event ->
            detector.onTouchEvent(event)
            if (locked) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    gestureMode = 0
                    pendingSeekMs = -1L
                    startVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    startBright = window.attributes.screenBrightness.takeIf { it >= 0f } ?: 0.5f
                    startSeekMs = player?.currentPosition ?: 0L
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - startX
                    val dy = startY - event.y
                    if (gestureMode == 0 && (abs(dx) > dp(22) || abs(dy) > dp(22))) {
                        gestureMode = if (abs(dx) > abs(dy) * 1.25f) {
                            3
                        } else if (startX > v.width / 2f) {
                            1
                        } else {
                            2
                        }
                    }
                    when (gestureMode) {
                        1 -> {
                            val maxV = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            val delta = ((dy / v.height.coerceAtLeast(1)) * maxV * 1.4f).roundToInt()
                            val next = (startVol + delta).coerceIn(0, maxV)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                            val pct = (next * 100) / maxV
                            showHud("🔊 $pct%")
                        }
                        2 -> {
                            val lp = window.attributes
                            val next = (startBright + (dy / v.height.coerceAtLeast(1)) * 1.2f).coerceIn(0.03f, 1f)
                            lp.screenBrightness = next
                            window.attributes = lp
                            showHud("☀ ${(next * 100).roundToInt()}%")
                        }
                        3 -> {
                            val dur = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
                            val shiftMs = ((dx / v.width.coerceAtLeast(1)) * 90_000f).toLong()
                            pendingSeekMs = (startSeekMs + shiftMs).coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
                            showHud("${if (shiftMs >= 0) "⏩" else "⏪"} ${fmtMs(pendingSeekMs)}")
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (gestureMode == 3 && pendingSeekMs >= 0L) {
                        player?.seekTo(pendingSeekMs)
                    }
                    gestureMode = 0
                    pendingSeekMs = -1L
                }
            }
            true
        }
    }

    private fun initPlayer(startMs: Long) {
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 60_000, 1_000, 2_500)
            .build()
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playPauseBtn.setImageResource(
                    if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
                )
                if (isPlaying) {
                    mainHandler.removeCallbacks(progressRunnable)
                    mainHandler.post(progressRunnable)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && currentIndex < playlist.lastIndex) {
                    playNext()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                toast(
                    if (isArabic) "تعذر تشغيل صيغة هذا الفيديو على الجهاز: ${error.errorCodeName}"
                    else "Cannot decode this video format: ${error.errorCodeName}"
                )
            }
        })

        player = exo
        playerView.player = exo
        loadCurrent(startMs)
    }

    private fun loadCurrent(startMs: Long = 0L) {
        val entry = playlist.getOrNull(currentIndex) ?: return
        externalSubUri = null
        titleView.text = entry.title
        val uri = BodaMediaHelper.extractNativeUri(entry.uri) ?: Uri.parse(entry.uri)
        val item = MediaItem.fromUri(uri)
        player?.apply {
            setMediaItem(item)
            prepare()
            if (startMs > 0) seekTo(startMs)
            playbackParameters = PlaybackParameters(currentSpeed)
            playWhenReady = true
        }
    }

    private fun reloadCurrentWithOptionalSub(posMs: Long) {
        val entry = playlist.getOrNull(currentIndex) ?: return
        val uri = BodaMediaHelper.extractNativeUri(entry.uri) ?: Uri.parse(entry.uri)
        val subUri = externalSubUri
        val builder = MediaItem.Builder().setUri(uri)
        if (subUri != null) {
            val mime = if (subUri.toString().endsWith(".vtt", true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
            val subCfg = MediaItem.SubtitleConfiguration.Builder(subUri)
                .setMimeType(mime)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(subCfg))
        }
        player?.apply {
            setMediaItem(builder.build())
            prepare()
            seekTo(posMs.coerceAtLeast(0L))
            playWhenReady = true
        }
    }

    private fun playNext() {
        if (playlist.isEmpty()) return
        currentIndex = (currentIndex + 1) % playlist.size
        loadCurrent(0L)
    }

    private fun playPrev() {
        if (playlist.isEmpty()) return
        currentIndex = if (currentIndex - 1 < 0) playlist.lastIndex else currentIndex - 1
        loadCurrent(0L)
    }

    private fun togglePlay() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: Long.MAX_VALUE
        val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
        p.seekTo(target)
        showHud("${if (deltaMs >= 0) "⏩" else "⏪"} ${fmtMs(target)}")
    }

    private fun cycleResizeMode() {
        resizeModeIdx = (resizeModeIdx + 1) % resizeModes.size
        playerView.resizeMode = resizeModes[resizeModeIdx]
        val labelsAr = listOf("ملاءمة", "تكبير", "ملء")
        val labelsEn = listOf("Fit", "Zoom", "Fill")
        fitBtn.text = if (isArabic) labelsAr[resizeModeIdx] else labelsEn[resizeModeIdx]
    }

    private fun toggleOrientation() {
        isLandscape = !isLandscape
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        val labels = speeds.map { "${it}x" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (isArabic) "سرعة التشغيل" else "Playback Speed")
            .setItems(labels) { _, which ->
                currentSpeed = speeds[which]
                player?.playbackParameters = PlaybackParameters(currentSpeed)
                speedBtn.text = labels[which]
            }
            .show()
    }

    private fun showAudioTrackDialog() = showTrackPicker(C.TRACK_TYPE_AUDIO, if (isArabic) "مسار الصوت" else "Audio Track")

    private fun showSubtitleDialog() {
        val options = arrayOf(
            if (isArabic) "اختيار ملف ترجمة خارجي (.srt / .vtt)" else "Load external subtitle (.srt / .vtt)",
            if (isArabic) "الترجمة المدمجة في الفيديو" else "Embedded subtitles"
        )
        AlertDialog.Builder(this)
            .setTitle(if (isArabic) "الترجمة" else "Subtitles")
            .setItems(options) { _, which ->
                if (which == 0) {
                    pickSubtitleLauncher.launch(arrayOf("*/*"))
                } else {
                    showTrackPicker(C.TRACK_TYPE_TEXT, if (isArabic) "الترجمة المدمجة" else "Embedded Subtitles")
                }
            }
            .show()
    }

    private fun showTrackPicker(trackType: Int, title: String) {
        val p = player ?: return
        val groups = mutableListOf<Pair<Tracks.Group, Int>>()
        val labels = mutableListOf<String>()
        labels.add(if (isArabic) "إيقاف" else "Off")
        for (g in p.currentTracks.groups) {
            if (g.type == trackType) {
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val label = fmt.label ?: fmt.language ?: "Track ${labels.size}"
                    val selected = if (g.isTrackSelected(i)) " ✓" else ""
                    labels.add("$label$selected")
                    groups.add(g to i)
                }
            }
        }
        if (groups.isEmpty()) {
            toast(if (isArabic) "لا توجد مسارات إضافية" else "No additional tracks")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                val paramsBuilder = p.trackSelectionParameters.buildUpon()
                if (which == 0) {
                    paramsBuilder.setTrackTypeDisabled(trackType, true)
                } else {
                    val (grp, idx) = groups[which - 1]
                    paramsBuilder.setTrackTypeDisabled(trackType, false)
                    paramsBuilder.setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, idx))
                }
                p.trackSelectionParameters = paramsBuilder.build()
            }
            .show()
    }

    private fun shareCurrent() {
        val entry = playlist.getOrNull(currentIndex) ?: return
        BodaMediaHelper.shareMedia(this, entry.uri, entry.title)
    }

    private fun enterPipNow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            try {
                setControlsVisible(false)
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Exception) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        setControlsVisible(!isInPictureInPictureMode)
    }

    private fun setControlsVisible(show: Boolean) {
        controlsVisible = show
        val v = if (show && !locked) View.VISIBLE else View.GONE
        topBar.visibility = v
        centerRow.visibility = v
        bottomBar.visibility = v
        if (show) scheduleHide() else mainHandler.removeCallbacks(hideRunnable)
    }

    private fun scheduleHide() {
        mainHandler.removeCallbacks(hideRunnable)
        mainHandler.postDelayed(hideRunnable, 3500L)
    }

    private fun showHud(text: String) {
        hudBadge.text = text
        hudBadge.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hudHideRunnable)
        mainHandler.postDelayed(hudHideRunnable, 1000L)
    }

    private fun hideSystemBars() {
        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun fmtMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) {
            player?.pause()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }
}
