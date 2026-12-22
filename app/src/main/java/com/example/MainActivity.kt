package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Rational
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.DownloadListener
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingFolderMimePrefix: String = ""
    private var autoPipEnabled: Boolean = false
    private var backgroundPlayEnabled: Boolean = false
    private var lastTopInsetDp: Int = 0
    private var lastBottomInsetDp: Int = 0
    private var lastScanTimeMs: Long = 0L
    private var lastPermsJson: String = ""
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val singlePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        pushPermissionsAndScan()
    }

    private val multiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        pushPermissionsAndScan()
    }

    private val openFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        if (result.resultCode != RESULT_OK || result.data == null) {
            cb.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data!!
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { u ->
                    try {
                        contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {
                    }
                    uris.add(u)
                }
            }
        } else {
            data.data?.let { u ->
                try {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                uris.add(u)
            }
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val treeUri = result.data?.data
        if (result.resultCode != RESULT_OK || treeUri == null) {
            cb.onReceiveValue(null)
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        val prefix = pendingFolderMimePrefix
        ioExecutor.execute {
            val found = BodaMediaHelper.collectTreeMediaUris(this, treeUri, prefix)
            runOnUiThread {
                cb.onReceiveValue(if (found.isEmpty()) null else found.toTypedArray())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B10"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B10"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            overScrollMode = WebView.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = true
                allowContentAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
                // Keep WebView strictly offline at all times; optional downloads happen natively in BodaFontManager
                blockNetworkLoads = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                textZoom = 100
            }

            addJavascriptInterface(
                BodaWebViewBridge(
                    context = this@MainActivity,
                    onRequestPermission = { key -> handlePermissionRequest(key) },
                    onEnterPip = { runOnUiThread { triggerPip() } },
                    onSetAutoPip = { enabled -> autoPipEnabled = enabled },
                    onSetBackgroundPlay = { enabled -> backgroundPlayEnabled = enabled },
                    onClearCache = {
                        runOnUiThread {
                            clearCache(true)
                        }
                    },
                    onToast = { msg ->
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onPushJs = { js -> pushJs(js) }
                ),
                "BodaNative"
            )

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if (uri.host != BodaMediaHelper.VIRTUAL_HOST) return null
                    return when (uri.path) {
                        "/index.html", "/" -> {
                            try {
                                val stream = assets.open("boda.html")
                                WebResourceResponse(
                                    "text/html",
                                    "utf-8",
                                    200,
                                    "OK",
                                    mapOf("Cache-Control" to "no-store"),
                                    stream
                                )
                            } catch (e: Exception) {
                                WebResourceResponse(
                                    "text/plain",
                                    "utf-8",
                                    500,
                                    "Error",
                                    emptyMap(),
                                    ByteArrayInputStream((e.message ?: "Missing asset").toByteArray())
                                )
                            }
                        }
                        "/media" -> {
                            val target = uri.getQueryParameter("uri") ?: return null
                            val range = request.requestHeaders?.get("Range")
                                ?: request.requestHeaders?.get("range")
                            BodaMediaHelper.serveMediaUri(this@MainActivity, target, range, asThumb = false)
                        }
                        "/thumb" -> {
                            val target = uri.getQueryParameter("uri") ?: return null
                            BodaMediaHelper.serveMediaUri(this@MainActivity, target, null, asThumb = true)
                        }
                        "/fonts.css" -> BodaFontManager.serveFontsCss(this@MainActivity)
                        else -> {
                            val path = uri.path.orEmpty()
                            if (path.startsWith("/fonts/")) {
                                val segs = path.removePrefix("/fonts/").split('/')
                                if (segs.size == 2) {
                                    BodaFontManager.serveFontFile(this@MainActivity, segs[0], segs[1])
                                } else null
                            } else null
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushInsets()
                    val fontStatus = BodaFontManager.getStatusJson(this@MainActivity)
                    pushJs("window.__bodaFontStatus && window.__bodaFontStatus($fontStatus);")
                    pushPermissionsAndScan(force = true)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true

                override fun onShowFileChooser(
                    webView: WebView?,
                    callback: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?
                ): Boolean {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = callback ?: return false

                    val acceptTypes = params?.acceptTypes?.filter { it.isNotBlank() }.orEmpty()
                    val acceptJoined = acceptTypes.joinToString(",")
                    val mimePrefix = when {
                        acceptJoined.contains("video") -> "video/"
                        acceptJoined.contains("image") -> "image/"
                        acceptJoined.contains("audio") -> "audio/"
                        else -> ""
                    }

                    val captureIsDir = params?.isCaptureEnabled == false &&
                        acceptTypes.any { it.contains("x-directory") || it.contains("folder") }

                    if (captureIsDir || acceptJoined.contains("directory")) {
                        pendingFolderMimePrefix = mimePrefix
                        val treeIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        return try {
                            openFolderLauncher.launch(treeIntent)
                            true
                        } catch (_: Exception) {
                            filePathCallback?.onReceiveValue(null)
                            filePathCallback = null
                            false
                        }
                    }

                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = when {
                            acceptJoined.contains("video") && !acceptJoined.contains("image") -> "video/*"
                            acceptJoined.contains("image") && !acceptJoined.contains("video") -> "image/*"
                            acceptJoined.contains("audio") -> "audio/*"
                            acceptJoined.contains("json") -> "*/*"
                            acceptJoined.contains(".srt") || acceptJoined.contains(".vtt") -> "*/*"
                            else -> "*/*"
                        }
                        if (params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    return try {
                        openFilesLauncher.launch(intent)
                        true
                    } catch (_: Exception) {
                        filePathCallback?.onReceiveValue(null)
                        filePathCallback = null
                        false
                    }
                }
            }

            setDownloadListener(DownloadListener { url, _, _, _, _ ->
                if (url.startsWith("https://${BodaMediaHelper.VIRTUAL_HOST}/media")) {
                    ioExecutor.execute {
                        val saved = BodaMediaHelper.copyMediaToDownloads(
                            this@MainActivity,
                            url,
                            "boda_${System.currentTimeMillis()}"
                        )
                        val msg = if (saved != null) "Downloaded to Download/Boda" else "Download failed"
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            })
        }

        root.addView(webView)
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            lastTopInsetDp = (bars.top / density).roundToInt()
            lastBottomInsetDp = (bars.bottom / density).roundToInt()
            pushInsets()
            insets
        }

        BodaMediaService.mediaActionListener = { action ->
            pushJs("window.__bodaMediaAction && window.__bodaMediaAction('$action');")
        }
        BodaMediaService.audioStateListener = { stateJson ->
            pushJs("window.__bodaAudioState && window.__bodaAudioState($stateJson);")
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return window.__bodaBack ? !!window.__bodaBack() : false; })()"
                ) { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        webView.loadUrl(BodaMediaHelper.BASE_URL)
        requestInitialPermissionsIfNeeded()
    }

    private fun requestInitialPermissionsIfNeeded() {
        val permsToAsk = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!BodaMediaHelper.isPermissionGranted(this, "READ_MEDIA_VIDEO")) {
                permsToAsk.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
            if (!BodaMediaHelper.isPermissionGranted(this, "READ_MEDIA_IMAGES")) {
                permsToAsk.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
            if (!BodaMediaHelper.isPermissionGranted(this, "READ_MEDIA_AUDIO")) {
                permsToAsk.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
            if (!BodaMediaHelper.isPermissionGranted(this, "POST_NOTIFICATIONS")) {
                permsToAsk.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            if (!BodaMediaHelper.isPermissionGranted(this, "READ_EXTERNAL_STORAGE")) {
                permsToAsk.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                !BodaMediaHelper.isPermissionGranted(this, "WRITE_EXTERNAL_STORAGE")
            ) {
                permsToAsk.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        val askedPrefs = getSharedPreferences("boda_app_state", MODE_PRIVATE)
        if (permsToAsk.isNotEmpty() && !askedPrefs.getBoolean("asked_initial_perms", false)) {
            askedPrefs.edit().putBoolean("asked_initial_perms", true).apply()
            multiPermissionLauncher.launch(permsToAsk.toTypedArray())
        }
    }

    private fun handlePermissionRequest(key: String) {
        runOnUiThread {
            if (key == "MANAGE_EXTERNAL_STORAGE") {
                Toast.makeText(
                    this,
                    "Scoped MediaStore & folder pickers are active (Play-compliant).",
                    Toast.LENGTH_LONG
                ).show()
                openAppSettings()
                return@runOnUiThread
            }
            val manifestPerm = BodaMediaHelper.mapKeyToManifestPermission(key)
            if (manifestPerm == null) {
                pushPermissionsAndScan()
                Toast.makeText(this, "Managed automatically by Android on this OS version.", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }
            if (checkSelfPermission(manifestPerm) == PackageManager.PERMISSION_GRANTED) {
                openAppSettings()
            } else {
                singlePermissionLauncher.launch(manifestPerm)
            }
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
            )
        } catch (_: Exception) {
        }
    }

    private fun pushPermissionsAndScan(force: Boolean = false) {
        val permsJson = BodaMediaHelper.getPermissionMapJson(this)
        val permsChanged = permsJson != lastPermsJson
        lastPermsJson = permsJson
        pushJs("window.__bodaSetPerms && window.__bodaSetPerms($permsJson);")
        val now = System.currentTimeMillis()
        if (!force && !permsChanged && (now - lastScanTimeMs) < 25_000L) return
        lastScanTimeMs = now
        ioExecutor.execute {
            val mediaJson = BodaMediaHelper.scanDeviceMediaJson(this)
            pushJs("window.__bodaSetMedia && window.__bodaSetMedia($mediaJson);")
        }
    }

    private fun pushInsets() {
        pushJs("window.__bodaSetInsets && window.__bodaSetInsets($lastTopInsetDp, $lastBottomInsetDp);")
    }

    private fun pushJs(script: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun triggerPip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(9, 16))
                    .build()
                enterPictureInPictureMode(params)
                return
            } catch (_: Exception) {
            }
        }
        Toast.makeText(this, "Picture-in-Picture is not supported on this device.", Toast.LENGTH_SHORT).show()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (autoPipEnabled) {
            triggerPip()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pushJs("window.__bodaPipChanged && window.__bodaPipChanged($isInPictureInPictureMode);")
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        webView.resumeTimers()
        pushPermissionsAndScan()
    }

    override fun onPause() {
        if (!backgroundPlayEnabled && !BodaMediaService.nativeAudioActive && !isInPictureInPictureMode) {
            webView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        BodaMediaService.mediaActionListener = null
        BodaMediaService.audioStateListener = null
        if (!backgroundPlayEnabled) {
            BodaMediaService.stop(this)
        }
        try {
            webView.destroy()
        } catch (_: Exception) {
        }
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
