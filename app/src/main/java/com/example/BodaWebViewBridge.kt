package com.example

import android.content.Context
import android.webkit.JavascriptInterface
import java.util.concurrent.Executors

class BodaWebViewBridge(
    private val context: Context,
    private val onRequestPermission: (String) -> Unit,
    private val onEnterPip: () -> Unit,
    private val onSetAutoPip: (Boolean) -> Unit,
    private val onSetBackgroundPlay: (Boolean) -> Unit,
    private val onClearCache: () -> Unit,
    private val onToast: (String) -> Unit,
    private val onPushJs: (String) -> Unit
) {
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val fontExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { context.getSharedPreferences("boda_app_state", Context.MODE_PRIVATE) }

    @JavascriptInterface
    fun isNativeAndroid(): Boolean = true

    @JavascriptInterface
    fun getPermissionsJson(): String = BodaMediaHelper.getPermissionMapJson(context)

    @JavascriptInterface
    fun requestPermission(permissionKey: String) {
        onRequestPermission(permissionKey)
    }

    @JavascriptInterface
    fun scanMedia() {
        ioExecutor.execute {
            val json = BodaMediaHelper.scanDeviceMediaJson(context)
            onPushJs("window.__bodaSetMedia && window.__bodaSetMedia($json);")
        }
    }

    @JavascriptInterface
    fun saveState(json: String) {
        try {
            prefs.edit().putString("state_v1", json).apply()
        } catch (_: Exception) {
        }
    }

    @JavascriptInterface
    fun loadState(): String {
        return try {
            prefs.getString("state_v1", "") ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    // ---- Native ExoPlayer MP3 / Audio Engine ----

    @JavascriptInterface
    fun audioLoadAndPlay(
        trackId: String,
        uri: String,
        title: String,
        artist: String,
        album: String,
        speed: Double,
        volume: Double,
        repeatOne: Boolean,
        startPlaying: Boolean
    ) {
        BodaMediaService.loadAndPlay(
            context = context,
            trackId = trackId,
            uri = uri,
            title = title,
            artist = artist,
            album = album,
            speed = speed.toFloat().coerceIn(0.25f, 3f),
            volume = volume.toFloat().coerceIn(0f, 1f),
            repeatOne = repeatOne,
            startPlaying = startPlaying
        )
    }

    @JavascriptInterface
    fun audioCmd(cmd: String, value: Double) {
        BodaMediaService.sendAudioCmd(context, cmd, value)
    }

    @JavascriptInterface
    fun audioSetAb(startSec: Double, endSec: Double) {
        val aMs = if (startSec >= 0.0) (startSec * 1000.0).toLong() else -1L
        val bMs = if (endSec >= 0.0) (endSec * 1000.0).toLong() else -1L
        BodaMediaService.sendAudioCmd(context, "ab", 0.0, aMs, bMs)
    }

    @JavascriptInterface
    fun audioSetFx(eqJson: String, bassPct: Int, reverbPreset: String, norm: Boolean) {
        BodaMediaService.updateAudioFx(context, eqJson, bassPct, reverbPreset, norm)
    }

    // ---- Native Classic ExoPlayer Video Player ----

    @JavascriptInterface
    fun openNativeVideoPlayer(
        uri: String,
        title: String,
        startSec: Double,
        playlistJson: String,
        index: Int,
        lang: String
    ) {
        VideoPlayerActivity.launch(
            context = context,
            uri = uri,
            title = title,
            startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L),
            playlistJson = playlistJson,
            index = index,
            lang = lang.ifBlank { "ar" }
        )
    }

    // ---- Offline Font Downloader (ONLY triggered from Settings > Online) ----

    @JavascriptInterface
    fun getFontPacksJson(): String = BodaFontManager.getStatusJson(context)

    @JavascriptInterface
    fun hasLocalFonts(): Boolean = BodaFontManager.hasAnyDownloadedFonts(context)

    @JavascriptInterface
    fun downloadFontPack(packId: String) {
        fontExecutor.execute {
            BodaFontManager.downloadPack(context, packId) { id, pct, done, ok, msg ->
                onPushJs(
                    "window.__bodaFontProgress && window.__bodaFontProgress(${jsonQuote(id)}, $pct, $done, $ok, ${jsonQuote(msg)});"
                )
                if (done) {
                    val status = BodaFontManager.getStatusJson(context)
                    onPushJs("window.__bodaFontStatus && window.__bodaFontStatus($status);")
                }
            }
        }
    }

    @JavascriptInterface
    fun deleteFontPack(packId: String) {
        fontExecutor.execute {
            BodaFontManager.deletePack(context, packId)
            val status = BodaFontManager.getStatusJson(context)
            onPushJs("window.__bodaFontStatus && window.__bodaFontStatus($status);")
        }
    }

    @JavascriptInterface
    fun deleteAllFonts() {
        fontExecutor.execute {
            BodaFontManager.deleteAll(context)
            val status = BodaFontManager.getStatusJson(context)
            onPushJs("window.__bodaFontStatus && window.__bodaFontStatus($status);")
        }
    }

    @JavascriptInterface
    fun saveDataUrl(dataUrl: String, fileName: String, folder: String): Boolean {
        ioExecutor.execute {
            val saved = BodaMediaHelper.saveDataUrlToGallery(context, dataUrl, fileName, folder.ifBlank { "Boda" })
            val msg = if (saved != null) "Saved to Pictures/$folder" else "Failed to save image"
            onPushJs("window.__bodaToast && window.__bodaToast(${jsonQuote(msg)});")
        }
        return true
    }

    @JavascriptInterface
    fun saveTextFile(text: String, fileName: String, mime: String): Boolean {
        ioExecutor.execute {
            val saved = BodaMediaHelper.saveTextToDownloads(context, text, fileName, mime.ifBlank { "application/json" })
            val msg = if (saved != null) "Saved to Download/Boda/$fileName" else "Failed to save file"
            onPushJs("window.__bodaToast && window.__bodaToast(${jsonQuote(msg)});")
        }
        return true
    }

    @JavascriptInterface
    fun downloadMedia(url: String, fileName: String) {
        ioExecutor.execute {
            val saved = BodaMediaHelper.copyMediaToDownloads(context, url, fileName)
            val msg = if (saved != null) "Downloaded to Download/Boda" else "Could not download file"
            onPushJs("window.__bodaToast && window.__bodaToast(${jsonQuote(msg)});")
        }
    }

    @JavascriptInterface
    fun extractAudio(url: String, outputName: String, bitrateKbps: Int) {
        ioExecutor.execute {
            val saved = BodaMediaHelper.extractAudioOrTrim(
                context = context,
                sourceUrl = url,
                outputBaseName = outputName,
                audioOnly = true
            )
            val ok = saved != null
            val msg = if (ok) {
                "Extracted audio to Music/Boda ($bitrateKbps kbps)"
            } else {
                "Unsupported audio codec for fast MP4/M4A extraction"
            }
            onPushJs("window.__bodaConvertDone && window.__bodaConvertDone($ok, ${jsonQuote(msg)});")
            if (ok) scanMedia()
        }
    }

    @JavascriptInterface
    fun trimMedia(url: String, outputName: String, startSec: Double, endSec: Double, isVideo: Boolean) {
        ioExecutor.execute {
            val saved = BodaMediaHelper.extractAudioOrTrim(
                context = context,
                sourceUrl = url,
                outputBaseName = outputName,
                startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L),
                endMs = (endSec * 1000.0).toLong(),
                audioOnly = !isVideo
            )
            val msg = if (saved != null) {
                if (isVideo) "Saved trimmed video to Movies/Boda" else "Saved trimmed audio to Music/Boda"
            } else {
                "Trim loop active (export supports local MP4/M4A/AAC media)"
            }
            onPushJs("window.__bodaToast && window.__bodaToast(${jsonQuote(msg)});")
            if (saved != null) scanMedia()
        }
    }

    @JavascriptInterface
    fun shareText(text: String, title: String) {
        BodaMediaHelper.shareText(context, text, title.ifBlank { "Boda" })
    }

    @JavascriptInterface
    fun shareMedia(url: String, title: String) {
        BodaMediaHelper.shareMedia(context, url, title.ifBlank { "Boda" })
    }

    @JavascriptInterface
    fun enterPip() {
        onEnterPip()
    }

    @JavascriptInterface
    fun setAutoPip(enabled: Boolean) {
        onSetAutoPip(enabled)
    }

    @JavascriptInterface
    fun setBackgroundPlayback(enabled: Boolean) {
        onSetBackgroundPlay(enabled)
    }

    @JavascriptInterface
    fun updateMediaNotification(
        title: String,
        artist: String,
        album: String,
        isPlaying: Boolean,
        durationMs: Double,
        positionMs: Double,
        active: Boolean
    ) {
        // When native ExoPlayer is playing real audio, the service updates itself directly.
        if (BodaMediaService.nativeAudioActive) return
        if (!active) {
            BodaMediaService.stop(context)
            return
        }
        BodaMediaService.updateNotification(
            context = context,
            title = title,
            artist = artist,
            album = album,
            isPlaying = isPlaying,
            durationMs = durationMs.toLong().coerceAtLeast(0L),
            positionMs = positionMs.toLong().coerceAtLeast(0L)
        )
    }

    @JavascriptInterface
    fun clearCache() {
        onClearCache()
    }

    @JavascriptInterface
    fun showToast(message: String) {
        onToast(message)
    }

    private fun jsonQuote(value: String): String {
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "")
        return "\"$escaped\""
    }
}
