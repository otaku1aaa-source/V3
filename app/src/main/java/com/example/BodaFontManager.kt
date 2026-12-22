package com.example

import android.content.Context
import android.webkit.WebResourceResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object BodaFontManager {

    data class FontPack(
        val id: String,
        val titleAr: String,
        val titleEn: String,
        val descAr: String,
        val descEn: String,
        val cssUrl: String,
        val approxCount: Int
    )

    val PACKS: List<FontPack> = listOf(
        FontPack(
            id = "arabic",
            titleAr = "الخطوط العربية",
            titleEn = "Arabic Fonts",
            descAr = "Cairo • Tajawal • Noto Kufi • Amiri • Changa",
            descEn = "Cairo • Tajawal • Noto Kufi • Amiri • Changa",
            cssUrl = "https://fonts.googleapis.com/css2?family=Cairo:wght@600;800&family=Tajawal:wght@500;700&family=Noto+Kufi+Arabic:wght@500;700&family=Amiri:wght@700&family=Changa:wght@600;800&display=swap",
            approxCount = 5
        ),
        FontPack(
            id = "display",
            titleAr = "العناوين العريضة",
            titleEn = "Bold & Display",
            descAr = "Anton • Bebas Neue • Oswald • Bangers • Orbitron • Bungee",
            descEn = "Anton • Bebas Neue • Oswald • Bangers • Orbitron • Bungee",
            cssUrl = "https://fonts.googleapis.com/css2?family=Anton&family=Bebas+Neue&family=Oswald:wght@500;700&family=Bangers&family=Luckiest+Guy&family=Righteous&family=Black+Ops+One&family=Orbitron:wght@700;900&family=Bungee&family=Audiowide&display=swap",
            approxCount = 10
        ),
        FontPack(
            id = "script",
            titleAr = "الخطوط اليدوية والفنية",
            titleEn = "Script & Handwriting",
            descAr = "Pacifico • Lobster • Dancing Script • Caveat • Great Vibes",
            descEn = "Pacifico • Lobster • Dancing Script • Caveat • Great Vibes",
            cssUrl = "https://fonts.googleapis.com/css2?family=Lobster&family=Pacifico&family=Dancing+Script:wght@700&family=Caveat:wght@700&family=Satisfy&family=Shadows+Into+Light&family=Indie+Flower&family=Permanent+Marker&family=Great+Vibes&family=Allura&family=Sacramento&family=Courgette&family=Kaushan+Script&family=Yellowtail&display=swap",
            approxCount = 14
        ),
        FontPack(
            id = "modern",
            titleAr = "الخطوط العصرية والكلاسيكية",
            titleEn = "Modern & Classic",
            descAr = "Montserrat • Poppins • Playfair • Merriweather • Fredoka • Rubik",
            descEn = "Montserrat • Poppins • Playfair • Merriweather • Fredoka • Rubik",
            cssUrl = "https://fonts.googleapis.com/css2?family=Montserrat:wght@600;800&family=Poppins:wght@600;800&family=Raleway:wght@600;800&family=Playfair+Display:ital,wght@0,700;1,700&family=Abril+Fatface&family=Alfa+Slab+One&family=Chewy&family=Fredoka:wght@600&family=Comfortaa:wght@700&family=Press+Start+2P&family=Special+Elite&family=Cinzel:wght@700&family=Merriweather:wght@700&family=Lora:wght@700&family=Bitter:wght@700&family=Arvo:wght@700&family=Josefin+Sans:wght@700&family=Quicksand:wght@700&family=Nunito:wght@700;900&family=Rubik:wght@700&family=DM+Sans:wght@700&family=DM+Serif+Display&family=Cormorant+Garamond:wght@700&family=Monoton&family=Faster+One&family=Creepster&family=Frijole&family=Rubik+Bubbles&display=swap",
            approxCount = 28
        )
    )

    private const val DIR_NAME = "boda_fonts"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val isDownloading = AtomicBoolean(false)

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun rootDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    private fun packDir(context: Context, packId: String): File =
        File(rootDir(context), packId)

    private fun packCssFile(context: Context, packId: String): File =
        File(packDir(context, packId), "fonts.css")

    fun hasAnyDownloadedFonts(context: Context): Boolean =
        PACKS.any { packCssFile(context, it.id).exists() }

    fun getStatusJson(context: Context): String {
        val arr = JSONArray()
        var totalBytes = 0L
        for (p in PACKS) {
            val dir = packDir(context, p.id)
            val css = File(dir, "fonts.css")
            val installed = css.exists() && css.length() > 16
            val bytes = if (dir.exists()) {
                dir.listFiles()?.sumOf { it.length() } ?: 0L
            } else 0L
            totalBytes += bytes
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("titleAr", p.titleAr)
                    put("titleEn", p.titleEn)
                    put("descAr", p.descAr)
                    put("descEn", p.descEn)
                    put("approxCount", p.approxCount)
                    put("installed", installed)
                    put("bytes", bytes)
                }
            )
        }
        return JSONObject().apply {
            put("packs", arr)
            put("totalBytes", totalBytes)
            put("downloading", isDownloading.get())
        }.toString()
    }

    fun buildCombinedCss(context: Context): String {
        val sb = StringBuilder()
        for (p in PACKS) {
            val css = packCssFile(context, p.id)
            if (css.exists()) {
                sb.append("/* pack:").append(p.id).append(" */\n")
                sb.append(css.readText(Charsets.UTF_8))
                sb.append("\n")
            }
        }
        return sb.toString()
    }

    fun serveFontsCss(context: Context): WebResourceResponse {
        val css = buildCombinedCss(context)
        val headers = mapOf(
            "Cache-Control" to "no-store",
            "Access-Control-Allow-Origin" to "*"
        )
        return WebResourceResponse(
            "text/css",
            "utf-8",
            200,
            "OK",
            headers,
            ByteArrayInputStream(css.toByteArray(Charsets.UTF_8))
        )
    }

    fun serveFontFile(context: Context, packId: String, fileName: String): WebResourceResponse {
        val safePack = packId.replace(Regex("[^a-z0-9_-]"), "")
        val safeFile = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "")
        val file = File(packDir(context, safePack), safeFile)
        if (!file.exists() || !file.isFile) {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                404,
                "Not Found",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0))
            )
        }
        val mime = when {
            safeFile.endsWith(".woff2", true) -> "font/woff2"
            safeFile.endsWith(".woff", true) -> "font/woff"
            safeFile.endsWith(".ttf", true) -> "font/ttf"
            else -> "application/octet-stream"
        }
        val headers = mapOf(
            "Cache-Control" to "public, max-age=31536000, immutable",
            "Access-Control-Allow-Origin" to "*"
        )
        return WebResourceResponse(mime, null, 200, "OK", headers, FileInputStream(file))
    }

    fun downloadPack(
        context: Context,
        packId: String,
        onProgress: (packId: String, pct: Int, done: Boolean, ok: Boolean, message: String) -> Unit
    ) {
        val pack = PACKS.find { it.id == packId }
        if (pack == null) {
            onProgress(packId, 0, true, false, "Unknown font pack")
            return
        }
        if (!isDownloading.compareAndSet(false, true)) {
            onProgress(packId, 0, true, false, "Another download is already running")
            return
        }

        try {
            onProgress(pack.id, 5, false, true, "Connecting…")
            val cssReq = Request.Builder()
                .url(pack.cssUrl)
                .header("User-Agent", UA)
                .build()

            val rawCss = httpClient.newCall(cssReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}")
                }
                resp.body?.string().orEmpty()
            }
            if (rawCss.isBlank()) {
                throw IllegalStateException("Empty stylesheet")
            }

            val urlRegex = Regex("""url\((https://[^)\s"']+\.(?:woff2|woff|ttf))\)""")
            val matches = urlRegex.findAll(rawCss).map { it.groupValues[1] }.distinct().toList()
            if (matches.isEmpty()) {
                throw IllegalStateException("No font files found")
            }

            val dir = packDir(context, pack.id).apply {
                if (exists()) deleteRecursively()
                mkdirs()
            }

            val urlToLocal = mutableMapOf<String, String>()
            val total = matches.size
            for ((index, remoteUrl) in matches.withIndex()) {
                val ext = when {
                    remoteUrl.endsWith(".woff2", true) -> ".woff2"
                    remoteUrl.endsWith(".woff", true) -> ".woff"
                    else -> ".ttf"
                }
                val fileName = md5(remoteUrl).take(14) + ext
                val outFile = File(dir, fileName)
                val fontReq = Request.Builder()
                    .url(remoteUrl)
                    .header("User-Agent", UA)
                    .build()
                httpClient.newCall(fontReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes()
                        if (bytes != null && bytes.isNotEmpty()) {
                            outFile.writeBytes(bytes)
                            urlToLocal[remoteUrl] = "https://${BodaMediaHelper.VIRTUAL_HOST}/fonts/${pack.id}/$fileName"
                        }
                    }
                }
                val pct = (10 + ((index + 1) * 85) / total).coerceIn(10, 95)
                onProgress(pack.id, pct, false, true, "${index + 1}/$total")
            }

            if (urlToLocal.isEmpty()) {
                dir.deleteRecursively()
                throw IllegalStateException("Could not download font files")
            }

            var localCss = rawCss
            for ((remoteUrl, localUrl) in urlToLocal) {
                localCss = localCss.replace(remoteUrl, localUrl)
            }
            File(dir, "fonts.css").writeText(localCss, Charsets.UTF_8)
            onProgress(pack.id, 100, true, true, "Installed")
        } catch (e: Exception) {
            onProgress(pack.id, 0, true, false, e.message ?: "Download failed (check internet)")
        } finally {
            isDownloading.set(false)
        }
    }

    fun deletePack(context: Context, packId: String): Boolean {
        val dir = packDir(context, packId)
        return if (dir.exists()) dir.deleteRecursively() else true
    }

    fun deleteAll(context: Context): Boolean {
        val dir = File(context.filesDir, DIR_NAME)
        return if (dir.exists()) dir.deleteRecursively() else true
    }

    private fun md5(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
