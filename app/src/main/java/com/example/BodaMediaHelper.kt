package com.example

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import android.webkit.WebResourceResponse
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.math.abs

object BodaMediaHelper {

    const val VIRTUAL_HOST = "boda.local"
    const val BASE_URL = "https://$VIRTUAL_HOST/index.html"

    val KNOWN_PERMISSION_KEYS = listOf(
        "READ_MEDIA_VIDEO",
        "READ_MEDIA_AUDIO",
        "READ_MEDIA_IMAGES",
        "READ_EXTERNAL_STORAGE",
        "WRITE_EXTERNAL_STORAGE",
        "POST_NOTIFICATIONS",
        "MANAGE_EXTERNAL_STORAGE"
    )

    fun mapKeyToManifestPermission(key: String): String? = when (key) {
        "READ_MEDIA_VIDEO" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        "READ_MEDIA_AUDIO" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        "READ_MEDIA_IMAGES" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        "READ_EXTERNAL_STORAGE" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            null
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        "WRITE_EXTERNAL_STORAGE" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            null
        } else {
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        "POST_NOTIFICATIONS" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.POST_NOTIFICATIONS
        } else {
            null
        }
        "MANAGE_EXTERNAL_STORAGE" -> null
        else -> null
    }

    fun isPermissionGranted(context: Context, key: String): Boolean {
        return when (key) {
            "READ_MEDIA_VIDEO" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
            "READ_MEDIA_AUDIO" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
            "READ_MEDIA_IMAGES" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
            "READ_EXTERNAL_STORAGE" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isPermissionGranted(context, "READ_MEDIA_VIDEO") ||
                    isPermissionGranted(context, "READ_MEDIA_IMAGES") ||
                    isPermissionGranted(context, "READ_MEDIA_AUDIO")
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
            "WRITE_EXTERNAL_STORAGE" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                true // Scoped MediaStore writes require no legacy write permission on Android 10+
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
            "POST_NOTIFICATIONS" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            "MANAGE_EXTERNAL_STORAGE" -> false // Omitted for Google Play compliance; uses MediaStore + SAF
            else -> false
        }
    }

    fun getPermissionMapJson(context: Context): String {
        val obj = JSONObject()
        for (key in KNOWN_PERMISSION_KEYS) {
            obj.put(key, isPermissionGranted(context, key))
        }
        return obj.toString()
    }

    fun streamUrlFor(contentUri: Uri, thumb: Boolean = false): String {
        val path = if (thumb) "thumb" else "media"
        return "https://$VIRTUAL_HOST/$path?uri=${Uri.encode(contentUri.toString())}"
    }

    fun scanDeviceMediaJson(context: Context): String {
        val result = JSONObject()
        result.put("videos", if (isPermissionGranted(context, "READ_MEDIA_VIDEO")) scanVideos(context) else JSONArray())
        result.put("photos", if (isPermissionGranted(context, "READ_MEDIA_IMAGES")) scanPhotos(context) else JSONArray())
        result.put("audios", if (isPermissionGranted(context, "READ_MEDIA_AUDIO")) scanAudios(context) else JSONArray())
        return result.toString()
    }

    private fun scanVideos(context: Context): JSONArray {
        val arr = JSONArray()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DATE_ADDED
        )
        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val bucketCol = c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                var count = 0
                while (c.moveToNext() && count < 150) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    val rawName = c.getString(nameCol) ?: "Video $id"
                    val title = rawName.substringBeforeLast('.')
                    val folder = if (bucketCol >= 0) c.getString(bucketCol).orEmpty().ifBlank { "Device" } else "Device"
                    val obj = JSONObject().apply {
                        put("id", "msv_$id")
                        put("name", title)
                        put("url", streamUrlFor(contentUri))
                        put("nativeUri", contentUri.toString())
                        put("size", c.getLong(sizeCol))
                        put("folder", folder)
                        put("hue", abs(title.hashCode()) % 360)
                        put("demoDur", (c.getLong(durCol) / 1000.0).coerceAtLeast(0.0))
                        put("liked", false)
                    }
                    arr.put(obj)
                    count++
                }
            }
        } catch (_: Exception) {
        }
        return arr
    }

    private fun scanPhotos(context: Context): JSONArray {
        val arr = JSONArray()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED
        )
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val bucketCol = c.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                var count = 0
                while (c.moveToNext() && count < 250) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val rawName = c.getString(nameCol) ?: "Photo $id"
                    val album = if (bucketCol >= 0) c.getString(bucketCol).orEmpty().ifBlank { "Device" } else "Device"
                    val obj = JSONObject().apply {
                        put("id", "msp_$id")
                        put("name", rawName)
                        put("url", streamUrlFor(contentUri))
                        put("nativeUri", contentUri.toString())
                        put("size", c.getLong(sizeCol))
                        put("album", album)
                        put("hue", abs(rawName.hashCode()) % 360)
                        put("fav", false)
                        put("added", c.getLong(dateCol) * 1000L)
                    }
                    arr.put(obj)
                    count++
                }
            }
        } catch (_: Exception) {
        }
        return arr
    }

    private fun scanAudios(context: Context): JSONArray {
        val arr = JSONArray()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED
        )
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Audio.Media.DURATION} > 2000",
                null,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val artistCol = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                var count = 0
                while (c.moveToNext() && count < 250) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val rawTitle = c.getString(titleCol).orEmpty().ifBlank {
                        (c.getString(nameCol) ?: "Audio $id").substringBeforeLast('.')
                    }
                    val artist = if (artistCol >= 0) c.getString(artistCol).orEmpty().takeUnless { it == "<unknown>" }.orEmpty() else ""
                    val album = if (albumCol >= 0) c.getString(albumCol).orEmpty().takeUnless { it == "<unknown>" }.orEmpty() else ""
                    val obj = JSONObject().apply {
                        put("id", "msa_$id")
                        put("name", rawTitle)
                        put("artist", artist)
                        put("album", album)
                        put("url", streamUrlFor(contentUri))
                        put("nativeUri", contentUri.toString())
                        put("size", c.getLong(sizeCol))
                        put("dur", (c.getLong(durCol) / 1000.0).coerceAtLeast(1.0))
                        put("fav", false)
                        put("plays", 0)
                        put("last", 0)
                        put("hue", abs(rawTitle.hashCode()) % 360)
                        put("added", c.getLong(dateCol) * 1000L)
                    }
                    arr.put(obj)
                    count++
                }
            }
        } catch (_: Exception) {
        }
        return arr
    }

    fun serveMediaUri(
        context: Context,
        encodedUri: String,
        rangeHeader: String?,
        asThumb: Boolean
    ): WebResourceResponse {
        val uri = try {
            Uri.parse(encodedUri)
        } catch (_: Exception) {
            return notFound()
        }
        val headers = mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store"
        )
        return try {
            if (asThumb && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val bmp = context.contentResolver.loadThumbnail(uri, Size(420, 560), null)
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
                bmp.recycle()
                return WebResourceResponse("image/jpeg", null, 200, "OK", headers, ByteArrayInputStream(out.toByteArray()))
            }

            val mime = context.contentResolver.getType(uri) ?: guessMime(uri.toString())
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return notFound()
            val totalLength = pfd.statSize

            if (totalLength > 0 && !rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                val rangeSpec = rangeHeader.removePrefix("bytes=").substringBefore(',')
                val parts = rangeSpec.split('-')
                val start = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                val end = (parts.getOrNull(1)?.toLongOrNull() ?: (totalLength - 1)).coerceAtMost(totalLength - 1)
                if (start in 0..end) {
                    val contentLength = end - start + 1
                    val fis = FileInputStream(pfd.fileDescriptor)
                    try {
                        fis.channel.position(start)
                    } catch (_: Exception) {
                        var skipped = 0L
                        while (skipped < start) {
                            val s = fis.skip(start - skipped)
                            if (s <= 0) break
                            skipped += s
                        }
                    }
                    val buffered = BufferedInputStream(fis, 64 * 1024)
                    val bounded: InputStream = object : FilterInputStream(buffered) {
                        private var remaining = contentLength
                        override fun read(): Int {
                            if (remaining <= 0) return -1
                            val b = super.read()
                            if (b >= 0) remaining--
                            return b
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (remaining <= 0) return -1
                            val toRead = len.toLong().coerceAtMost(remaining).toInt()
                            val n = super.read(b, off, toRead)
                            if (n > 0) remaining -= n
                            return n
                        }
                        override fun close() {
                            try { super.close() } finally { pfd.close() }
                        }
                    }
                    headers["Accept-Ranges"] = "bytes"
                    headers["Content-Range"] = "bytes $start-$end/$totalLength"
                    headers["Content-Length"] = contentLength.toString()
                    return WebResourceResponse(mime, null, 206, "Partial Content", headers, bounded)
                }
            }

            val fis = object : FileInputStream(pfd.fileDescriptor) {
                override fun close() {
                    try { super.close() } finally { pfd.close() }
                }
            }
            val bufferedFull = BufferedInputStream(fis, 64 * 1024)
            if (totalLength > 0) {
                headers["Accept-Ranges"] = "bytes"
                headers["Content-Length"] = totalLength.toString()
            }
            WebResourceResponse(mime, null, 200, "OK", headers, bufferedFull)
        } catch (_: Exception) {
            notFound()
        }
    }

    private fun notFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    fun guessMime(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".aac") -> "audio/aac"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".flac") -> "audio/flac"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".srt") || lower.endsWith(".vtt") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    fun extensionForMime(mime: String): String = when (mime.lowercase()) {
        "video/mp4" -> ".mp4"
        "video/x-matroska" -> ".mkv"
        "video/webm" -> ".webm"
        "video/quicktime" -> ".mov"
        "video/3gpp" -> ".3gp"
        "video/x-msvideo" -> ".avi"
        "video/mp2t" -> ".ts"
        "audio/mpeg", "audio/mp3" -> ".mp3"
        "audio/mp4", "audio/x-m4a" -> ".m4a"
        "audio/aac" -> ".aac"
        "audio/wav", "audio/x-wav" -> ".wav"
        "audio/flac" -> ".flac"
        "audio/ogg", "audio/opus" -> ".ogg"
        "image/png" -> ".png"
        "image/webp" -> ".webp"
        "image/gif" -> ".gif"
        "image/jpeg" -> ".jpg"
        else -> when {
            mime.startsWith("video/") -> ".mp4"
            mime.startsWith("audio/") -> ".m4a"
            mime.startsWith("image/") -> ".jpg"
            else -> ""
        }
    }

    fun saveDataUrlToGallery(context: Context, dataUrl: String, fileName: String, folder: String): String? {
        return try {
            val clean = dataUrl.substringAfter("base64,", dataUrl)
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            val mime = when {
                dataUrl.startsWith("data:image/jpeg") -> "image/jpeg"
                dataUrl.startsWith("data:image/webp") -> "image/webp"
                else -> "image/png"
            }
            val safeName = fileName.ifBlank { "boda-${System.currentTimeMillis()}.png" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$folder")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
                uri.toString()
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), folder)
                dir.mkdirs()
                val file = File(dir, safeName)
                FileOutputStream(file).use { it.write(bytes) }
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
                Uri.fromFile(file).toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun saveTextToDownloads(context: Context, text: String, fileName: String, mime: String): String? {
        return try {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val safeName = fileName.ifBlank { "boda-theme.json" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/Boda")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
                uri.toString()
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Boda")
                dir.mkdirs()
                val file = File(dir, safeName)
                FileOutputStream(file).use { it.write(bytes) }
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
                Uri.fromFile(file).toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun copyMediaToDownloads(context: Context, sourceUriStr: String, fileName: String): String? {
        return try {
            val srcUri = extractNativeUri(sourceUriStr) ?: return null
            val mime = context.contentResolver.getType(srcUri) ?: guessMime(fileName)
            val ext = if (fileName.contains('.')) {
                ""
            } else {
                extensionForMime(mime)
            }
            val safeName = (fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "boda_${System.currentTimeMillis()}" }) + ext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/Boda")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val outUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                context.contentResolver.openInputStream(srcUri)?.use { input ->
                    context.contentResolver.openOutputStream(outUri)?.use { output ->
                        input.copyTo(output)
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                context.contentResolver.update(outUri, values, null, null)
                outUri.toString()
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Boda")
                dir.mkdirs()
                val file = File(dir, safeName)
                context.contentResolver.openInputStream(srcUri)?.use { input ->
                    FileOutputStream(file).use { output -> input.copyTo(output) }
                }
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
                Uri.fromFile(file).toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun extractNativeUri(url: String?): Uri? {
        if (url.isNullOrBlank()) return null
        return try {
            val parsed = Uri.parse(url)
            if (parsed.host == VIRTUAL_HOST) {
                val inner = parsed.getQueryParameter("uri") ?: return null
                Uri.parse(inner)
            } else if (parsed.scheme == "content" || parsed.scheme == "file") {
                parsed
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun extractAudioOrTrim(
        context: Context,
        sourceUrl: String,
        outputBaseName: String,
        startMs: Long = 0L,
        endMs: Long = -1L,
        audioOnly: Boolean = false
    ): String? {
        val srcUri = extractNativeUri(sourceUrl) ?: return null
        val tempOut = File(context.cacheDir, "boda_mux_${System.currentTimeMillis()}.${if (audioOnly) "m4a" else "mp4"}")
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var started = false
        return try {
            extractor = MediaExtractor().apply { setDataSource(context, srcUri, null) }
            muxer = MediaMuxer(tempOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val trackMap = mutableMapOf<Int, Int>()
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                val keep = if (audioOnly) mime.startsWith("audio/") else (mime.startsWith("audio/") || mime.startsWith("video/"))
                if (keep) {
                    val outTrack = muxer.addTrack(format)
                    trackMap[i] = outTrack
                    extractor.selectTrack(i)
                }
            }
            if (trackMap.isEmpty()) return null

            val startUs = startMs * 1000L
            val endUs = if (endMs > 0) endMs * 1000L else Long.MAX_VALUE
            if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            muxer.start()
            started = true
            val buf = ByteBuffer.allocate(1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            while (true) {
                val trackIndex = extractor.sampleTrackIndex
                if (trackIndex < 0) break
                val sampleTime = extractor.sampleTime
                if (sampleTime > endUs) break
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                val outTrack = trackMap[trackIndex]
                if (outTrack != null && sampleTime >= startUs) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = (sampleTime - startUs).coerceAtLeast(0L)
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(outTrack, buf, info)
                }
                extractor.advance()
            }
            muxer.stop()
            started = false
            muxer.release()
            muxer = null

            val ext = if (audioOnly) "m4a" else "mp4"
            val mime = if (audioOnly) "audio/mp4" else "video/mp4"
            val safeName = outputBaseName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "boda_${System.currentTimeMillis()}" } + ".$ext"
            val collection = if (audioOnly) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val relPath = if (audioOnly) "Music/Boda" else "Movies/Boda"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val outUri = context.contentResolver.insert(collection, values) ?: return null
                FileInputStream(tempOut).use { input ->
                    context.contentResolver.openOutputStream(outUri)?.use { output -> input.copyTo(output) }
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(outUri, values, null, null)
                outUri.toString()
            } else {
                val pubDir = Environment.getExternalStoragePublicDirectory(
                    if (audioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                )
                val dir = File(pubDir, "Boda").apply { mkdirs() }
                val dest = File(dir, safeName)
                tempOut.copyTo(dest, overwrite = true)
                MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mime), null)
                Uri.fromFile(dest).toString()
            }
        } catch (_: Exception) {
            null
        } finally {
            try { extractor?.release() } catch (_: Exception) {}
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            tempOut.delete()
        }
    }

    fun collectTreeMediaUris(context: Context, treeUri: Uri, mimePrefix: String): List<Uri> {
        val result = mutableListOf<Uri>()
        fun walk(parentDocId: String, depth: Int) {
            if (depth > 3 || result.size >= 150) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            try {
                context.contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                    ),
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext() && result.size < 150) {
                        val docId = c.getString(0)
                        val mime = c.getString(1) ?: ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            walk(docId, depth + 1)
                        } else if (mimePrefix.isEmpty() || mime.startsWith(mimePrefix)) {
                            result.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, docId))
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        walk(rootDocId, 0)
        return result
    }

    fun shareText(context: Context, text: String, title: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun shareMedia(context: Context, urlOrUri: String, title: String) {
        val uri = extractNativeUri(urlOrUri)
        if (uri == null) {
            shareText(context, title, title)
            return
        }
        val mime = context.contentResolver.getType(uri) ?: guessMime(title)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun decodeSampledBitmap(context: Context, uri: Uri, maxDim: Int = 1024): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: Exception) {
            null
        }
    }
}
