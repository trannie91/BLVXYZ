package com.blvxyz

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Bộ đệm & chuẩn hóa luồng HLS cho SSPlay:
 * - Lưu playlist đã viết lại để OkHttpDataSource đọc trực tiếp qua app.baseClient (có DoH DNS & Conscrypt TLS).
 * - Ghi nhớ độ dài header PNG cần cắt (stripOffset) theo từng URL segment để hỗ trợ cả Range resume của CacheDataSource.
 */
object SSPlayStreamCache {
    private data class CachedPlaylist(val content: String, val ts: Long)

    private val playlists = ConcurrentHashMap<String, CachedPlaylist>()
    private val stripOffsets = ConcurrentHashMap<String, Int>()

    fun putPlaylist(cleanUrl: String, rewrittenContent: String) {
        val now = System.currentTimeMillis()
        if (playlists.size > 40) {
            playlists.entries.filter { now - it.value.ts > 300_000L }.forEach { playlists.remove(it.key) }
            if (playlists.size > 40) {
                playlists.keys.firstOrNull()?.let { playlists.remove(it) }
            }
        }
        playlists[cleanUrl] = CachedPlaylist(rewrittenContent, now)
    }

    fun getPlaylist(cleanUrl: String): String? {
        val entry = playlists[cleanUrl] ?: return null
        if (System.currentTimeMillis() - entry.ts > 300_000L) {
            playlists.remove(cleanUrl)
            return null
        }
        return entry.content
    }

    fun putStripOffset(cleanUrl: String, offset: Int) {
        if (stripOffsets.size > 512) {
            stripOffsets.clear()
        }
        stripOffsets[cleanUrl] = offset
    }

    fun getStripOffset(cleanUrl: String): Int? = stripOffsets[cleanUrl]
}

object SSPlayStreamHelper {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    val PNG_IEND_CRC = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
    private val MARKER_REGEX = Regex("""([?&])(?:blv_ssplay|blv_seg)=[^&]*(&?)""")

    fun stripMarkerParams(rawUrl: String): String {
        return MARKER_REGEX.replace(rawUrl) { m ->
            val prefix = m.groupValues[1]
            val hasAfter = m.groupValues[2].isNotEmpty()
            when {
                prefix == "?" && hasAfter -> "?"
                prefix == "&" && hasAfter -> "&"
                else -> ""
            }
        }
    }

    fun markUrl(rawUrl: String, key: String, value: String): String {
        val clean = stripMarkerParams(rawUrl)
        val sep = if (clean.contains("?")) "&" else "?"
        return "$clean$sep$key=$value"
    }

    fun markPlaylistUrl(rawUrl: String): String = markUrl(rawUrl, "blv_ssplay", "1")

    fun resolveAbs(baseUrl: String, relative: String): String {
        val clean = relative.trim().trim('"', '\'')
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        return try {
            URL(URL(baseUrl), clean).toString()
        } catch (_: Throwable) {
            if (clean.startsWith("/")) "https://ssplay.net$clean" else clean
        }
    }

    fun rewriteM3u8(rawM3u8: String, sourceUrl: String): String {
        val isFmp4 = rawM3u8.contains("#EXT-X-MAP", ignoreCase = true)
        val lines = rawM3u8.lines()
        val out = StringBuilder()

        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.isEmpty()) continue

            if (trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) || trimmed.startsWith("#EXT-X-KEY", ignoreCase = true)) {
                val rewritten = Regex("""URI=["']([^"']+)["']""", RegexOption.IGNORE_CASE).replace(trimmed) { m ->
                    val abs = resolveAbs(sourceUrl, m.groupValues[1])
                    val marked = markUrl(abs, "blv_seg", "mp4")
                    """URI="$marked""""
                }
                out.append(rewritten).append('\n')
                continue
            }

            if (trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true)) {
                val rewritten = Regex("""URI=["']([^"']+)["']""", RegexOption.IGNORE_CASE).replace(trimmed) { m ->
                    val abs = resolveAbs(sourceUrl, m.groupValues[1])
                    val marked = if (abs.contains(".m3u8") || abs.contains("/SU/") || abs.contains("/ST/")) {
                        markPlaylistUrl(abs)
                    } else {
                        markUrl(abs, "blv_seg", if (isFmp4) "mp4" else "ts")
                    }
                    """URI="$marked""""
                }
                out.append(rewritten).append('\n')
                continue
            }

            if (i > 0 && lines[i - 1].trim().startsWith("#EXT-X-STREAM-INF", ignoreCase = true) && !trimmed.startsWith("#")) {
                val abs = resolveAbs(sourceUrl, trimmed)
                out.append(markPlaylistUrl(abs)).append('\n')
                continue
            }

            if (trimmed.startsWith("#")) {
                out.append(trimmed).append('\n')
                continue
            }

            val abs = resolveAbs(sourceUrl, trimmed)
            out.append(markUrl(abs, "blv_seg", if (isFmp4) "mp4" else "ts")).append('\n')
        }
        return out.toString()
    }

    fun startsWithPng(buf: ByteArray, len: Int): Boolean {
        if (len < PNG_MAGIC.size) return false
        for (i in PNG_MAGIC.indices) {
            if (buf[i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    fun findPattern(haystack: ByteArray, length: Int, needle: ByteArray): Int {
        if (length < needle.size) return -1
        outer@ for (i in 0..(length - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    fun computeStripOffset(buf: ByteArray, len: Int, isTs: Boolean): Int {
        if (!startsWithPng(buf, len)) return 0
        val iendIdx = findPattern(buf, len, PNG_IEND_CRC)
        if (iendIdx < 0) return 0
        var offset = iendIdx + PNG_IEND_CRC.size
        if (isTs && offset < len && buf[offset] != 0x47.toByte()) {
            val scanLimit = minOf(len, offset + 512)
            for (p in offset until scanLimit) {
                if (buf[p] == 0x47.toByte()) {
                    if (p + 188 >= len || buf[p + 188] == 0x47.toByte()) {
                        offset = p
                        break
                    }
                }
            }
        }
        return offset
    }

    fun detectMime(buf: ByteArray, len: Int, offset: Int, isTsHint: Boolean): String {
        if (offset < len && buf[offset] == 0x47.toByte()) {
            return "video/mp2t"
        }
        if (offset + 8 <= len) {
            val tag = String(buf, offset + 4, 4, Charsets.US_ASCII)
            if (tag in listOf("ftyp", "styp", "sidx", "moof", "free", "mdat")) {
                return "video/mp4"
            }
        }
        return if (isTsHint) "video/mp2t" else "video/mp4"
    }
}

/**
 * OkHttp Interceptor tích hợp trực tiếp vào Cloudstream OkHttpDataSource thông qua MainAPI.getVideoInterceptor:
 * - Bỏ qua CronetDataSource & HttpURLConnection, dùng trực tiếp app.baseClient (DoH DNS + Conscrypt TLS + HTTP/2).
 * - Tự động chuẩn hóa Content-Type playlist (.html -> application/vnd.apple.mpegurl).
 * - Bóc PNG header giả trên TikTok CDN (/ST/) và đổi Content-Type segment (.image/.png -> video/mp2t hoặc video/mp4)
 *   theo luồng streaming zero-copy, hỗ trợ đầy đủ cả Range resume của SimpleCache/ExoPlayer.
 */
class SSPlayOkHttpInterceptor : Interceptor {
    private fun createBytesBody(bytes: ByteArray, mimeType: String): ResponseBody {
        val buf = Buffer().write(bytes)
        val mt = mimeType.toMediaTypeOrNull()
        return object : ResponseBody() {
            override fun contentType(): MediaType? = mt
            override fun contentLength(): Long = bytes.size.toLong()
            override fun source(): BufferedSource = buf
        }
    }

    private fun wrapSourceBody(src: BufferedSource, mimeType: String, len: Long): ResponseBody {
        val mt = mimeType.toMediaTypeOrNull()
        return object : ResponseBody() {
            override fun contentType(): MediaType? = mt
            override fun contentLength(): Long = len
            override fun source(): BufferedSource = src
        }
    }

    private fun probeStripOffset(cleanUrl: String, isTsHint: Boolean): Int {
        return try {
            val probeReq = Request.Builder()
                .url(cleanUrl)
                .header("Referer", "https://ssplay.net/")
                .header("Origin", "https://ssplay.net")
                .header("User-Agent", SSPlayStreamHelper.UA)
                .header("Range", "bytes=0-2047")
                .build()
            app.baseClient.newCall(probeReq).execute().use { pr ->
                val prBody: ResponseBody? = pr.body
                if (!pr.isSuccessful || prBody == null) return 0
                val src = prBody.source()
                val buf = ByteArray(2048)
                var total = 0
                while (total < buf.size) {
                    val n = src.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                    if (total >= 16 && !SSPlayStreamHelper.startsWithPng(buf, total)) break
                    if (total >= 64 && SSPlayStreamHelper.findPattern(buf, total, SSPlayStreamHelper.PNG_IEND_CRC) >= 0) break
                }
                SSPlayStreamHelper.computeStripOffset(buf, total, isTsHint)
            }
        } catch (_: Throwable) {
            0
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val origReq = chain.request()
        val rawUrlStr = origReq.url.toString()

        val isSegment = rawUrlStr.contains("blv_seg=")
        val isPlaylist = !isSegment && (
            rawUrlStr.contains("blv_ssplay=") ||
                rawUrlStr.contains("ssplay.net/ST/", ignoreCase = true) ||
                rawUrlStr.contains("ssplay.net/SU/", ignoreCase = true)
            )

        if (!isPlaylist && !isSegment) {
            return chain.proceed(origReq)
        }

        val cleanUrlStr = SSPlayStreamHelper.stripMarkerParams(rawUrlStr)

        if (isPlaylist) {
            val cached = SSPlayStreamCache.getPlaylist(cleanUrlStr)
            if (cached != null && origReq.method.equals("GET", ignoreCase = true)) {
                val outBytes = cached.toByteArray(Charsets.UTF_8)
                return Response.Builder()
                    .request(origReq)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                    .header("Content-Length", outBytes.size.toString())
                    .header("Cache-Control", "no-store")
                    .body(createBytesBody(outBytes, "application/vnd.apple.mpegurl; charset=utf-8"))
                    .build()
            }

            val upReq = origReq.newBuilder()
                .url(cleanUrlStr)
                .header("Referer", "https://ssplay.net/")
                .header("Origin", "https://ssplay.net")
                .header("User-Agent", SSPlayStreamHelper.UA)
                .build()
            val resp = chain.proceed(upReq)
            val origBody: ResponseBody? = resp.body
            if (!resp.isSuccessful || origReq.method.equals("HEAD", ignoreCase = true) || origBody == null) {
                return resp.newBuilder()
                    .request(origReq)
                    .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                    .build()
            }

            val rawText = try {
                origBody.string()
            } finally {
                try {
                    resp.close()
                } catch (_: Throwable) {}
            }

            if (!rawText.contains("#EXTM3U")) {
                val errBytes = rawText.toByteArray(Charsets.UTF_8)
                return Response.Builder()
                    .request(origReq)
                    .protocol(resp.protocol)
                    .code(502)
                    .message("Invalid Upstream Playlist")
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .body(createBytesBody(errBytes, "text/plain; charset=utf-8"))
                    .build()
            }

            val rewritten = SSPlayStreamHelper.rewriteM3u8(rawText, cleanUrlStr)
            SSPlayStreamCache.putPlaylist(cleanUrlStr, rewritten)
            val outBytes = rewritten.toByteArray(Charsets.UTF_8)
            return Response.Builder()
                .request(origReq)
                .protocol(resp.protocol)
                .code(200)
                .message("OK")
                .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                .header("Content-Length", outBytes.size.toString())
                .header("Cache-Control", "no-store")
                .body(createBytesBody(outBytes, "application/vnd.apple.mpegurl; charset=utf-8"))
                .build()
        }

        // Nhánh xử lý segment video (/ST/ TikTok .image hoặc /SU/ fMP4 .png)
        val isTsHint = rawUrlStr.contains("blv_seg=ts", ignoreCase = true)
        val inRange = origReq.header("Range")
        val rangeMatch = if (!inRange.isNullOrEmpty()) {
            Regex("""bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE).find(inRange)
        } else {
            null
        }
        val reqStart = rangeMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val reqEnd = rangeMatch?.groupValues?.get(2)?.toLongOrNull()

        if (reqStart == 0L && reqEnd == null) {
            val upReq = origReq.newBuilder()
                .url(cleanUrlStr)
                .header("Referer", "https://ssplay.net/")
                .header("Origin", "https://ssplay.net")
                .header("User-Agent", SSPlayStreamHelper.UA)
                .removeHeader("Range")
                .build()

            val resp = chain.proceed(upReq)
            val origBody: ResponseBody? = resp.body
            if (!resp.isSuccessful || origReq.method.equals("HEAD", ignoreCase = true) || origBody == null) {
                return resp.newBuilder()
                    .request(origReq)
                    .header("Content-Type", if (isTsHint) "video/mp2t" else "video/mp4")
                    .build()
            }

            val rawSource = origBody.source()
            val peek = rawSource.peek()
            val peekBuf = ByteArray(8192)
            var peekLen = 0
            while (peekLen < peekBuf.size) {
                val n = peek.read(peekBuf, peekLen, peekBuf.size - peekLen)
                if (n <= 0) break
                peekLen += n
                if (peekLen >= 16 && !SSPlayStreamHelper.startsWithPng(peekBuf, peekLen)) break
                if (peekLen >= 64 && SSPlayStreamHelper.findPattern(peekBuf, peekLen, SSPlayStreamHelper.PNG_IEND_CRC) >= 0) break
            }

            val stripOffset = SSPlayStreamHelper.computeStripOffset(peekBuf, peekLen, isTsHint)
            SSPlayStreamCache.putStripOffset(cleanUrlStr, stripOffset)
            val outMime = SSPlayStreamHelper.detectMime(peekBuf, peekLen, stripOffset, isTsHint)

            if (stripOffset > 0 && peekLen >= stripOffset) {
                rawSource.skip(stripOffset.toLong())
            }

            val origLen = origBody.contentLength()
            val adjustedLen = if (origLen > stripOffset) origLen - stripOffset else -1L
            val wrappedBody = wrapSourceBody(rawSource, outMime, adjustedLen)

            val rb = resp.newBuilder()
                .request(origReq)
                .header("Content-Type", outMime)
                .body(wrappedBody)
            if (adjustedLen >= 0) {
                rb.header("Content-Length", adjustedLen.toString())
            } else {
                rb.removeHeader("Content-Length")
            }
            if (stripOffset > 0) {
                rb.removeHeader("Content-Encoding")
            }
            return rb.build()
        }

        // Nhánh xử lý Range có offset > 0 hoặc có giới hạn byte cuối (CacheDataSource resume/seek)
        val stripOffset = SSPlayStreamCache.getStripOffset(cleanUrlStr)
            ?: probeStripOffset(cleanUrlStr, isTsHint).also { SSPlayStreamCache.putStripOffset(cleanUrlStr, it) }

        val upStart = reqStart + stripOffset
        val upRange = if (reqEnd != null) "bytes=$upStart-${reqEnd + stripOffset}" else "bytes=$upStart-"

        val upReq = origReq.newBuilder()
            .url(cleanUrlStr)
            .header("Referer", "https://ssplay.net/")
            .header("Origin", "https://ssplay.net")
            .header("User-Agent", SSPlayStreamHelper.UA)
            .header("Range", upRange)
            .build()

        val resp = chain.proceed(upReq)
        val origBody: ResponseBody? = resp.body
        val outMime = if (isTsHint) "video/mp2t" else "video/mp4"
        if (!resp.isSuccessful || origBody == null) {
            return resp.newBuilder()
                .request(origReq)
                .header("Content-Type", outMime)
                .build()
        }

        val rawSource = origBody.source()
        if (resp.code == 206) {
            val origLen = origBody.contentLength()
            val wrappedBody = wrapSourceBody(rawSource, outMime, origLen)
            val rb = resp.newBuilder()
                .request(origReq)
                .header("Content-Type", outMime)
                .body(wrappedBody)

            val origCr = resp.header("Content-Range")
            if (stripOffset > 0 && !origCr.isNullOrEmpty()) {
                val crMatch = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE).find(origCr)
                if (crMatch != null) {
                    val x = (crMatch.groupValues[1].toLongOrNull() ?: upStart) - stripOffset
                    val y = (crMatch.groupValues[2].toLongOrNull() ?: upStart) - stripOffset
                    val zRaw = crMatch.groupValues[3]
                    val zStr = if (zRaw == "*") "*" else {
                        ((zRaw.toLongOrNull() ?: 0L) - stripOffset).coerceAtLeast(0L).toString()
                    }
                    rb.header("Content-Range", "bytes ${x.coerceAtLeast(0L)}-${y.coerceAtLeast(0L)}/$zStr")
                }
            }
            return rb.build()
        }

        // Nếu server bỏ qua Range và trả 200 từ byte 0 (VD: pages.dev): nhảy tới đúng reqStart + stripOffset
        val skipTotal = reqStart + stripOffset
        var remaining = skipTotal
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val toRead = minOf(remaining, scratch.size.toLong()).toInt()
            val n = rawSource.read(scratch, 0, toRead)
            if (n <= 0) break
            remaining -= n
        }
        val origLen = origBody.contentLength()
        val remLen = if (origLen > skipTotal) origLen - skipTotal else -1L
        val wrappedBody = wrapSourceBody(rawSource, outMime, remLen)
        val rb = resp.newBuilder()
            .request(origReq)
            .header("Content-Type", outMime)
            .body(wrappedBody)
        if (remLen >= 0) {
            rb.header("Content-Length", remLen.toString())
        } else {
            rb.removeHeader("Content-Length")
        }
        if (reqStart > 0L && remLen > 0L) {
            rb.code(206)
                .message("Partial Content")
                .header("Content-Range", "bytes $reqStart-${reqStart + remLen - 1}/${reqStart + remLen}")
        }
        return rb.build()
    }
}

class SSPlayExtractor(private val providerSourceName: String? = null) : ExtractorApi() {
    override val name = "SSPlay"
    override val mainUrl = "https://ssplay.net"
    override val requiresReferer = true

    private val userAgent = SSPlayStreamHelper.UA

    private fun unPackDeanEdwards(code: String): String {
        try {
            val pattern = Regex("""\}\s*\(\s*['"]([\s\S]*?)['"]\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*['"]([\s\S]*?)['"]\s*\.split\(['"]\|['"]\)""")
            val match = pattern.find(code) ?: return ""
            val p = match.groupValues[1]
            val a = match.groupValues[2].toIntOrNull() ?: return ""
            val k = match.groupValues[4].split("|")

            fun base62Decode(str: String): Int? {
                var num = 0
                for (ch in str) {
                    val digit = when (ch) {
                        in '0'..'9' -> ch - '0'
                        in 'a'..'z' -> ch - 'a' + 10
                        in 'A'..'Z' -> ch - 'A' + 36
                        else -> return null
                    }
                    num = num * a + digit
                }
                return num
            }

            return Regex("""\b\w+\b""").replace(p) { m ->
                val idx = base62Decode(m.value)
                if (idx != null && idx in k.indices && k[idx].isNotEmpty()) {
                    k[idx]
                } else {
                    m.value
                }
            }
        } catch (_: Throwable) {
            return ""
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, relative: String): String {
        if (relative.startsWith("http://") || relative.startsWith("https://")) return relative
        return try {
            URL(URL(baseUrl), relative).toString()
        } catch (_: Throwable) {
            if (relative.startsWith("/")) "https://ssplay.net$relative" else relative
        }
    }

    private fun isLowQualityLabel(labelHint: String): Boolean {
        val lower = labelHint.lowercase()
        return lower.contains("720") || lower.contains("480") || lower.contains("360") || lower.contains("240") || lower.contains("144")
    }

    private suspend fun verifySegmentAlive(playlistText: String, playlistUrl: String): Boolean {
        val firstSegLine = playlistText.lines()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return false
        val segUrl = resolveRelativeUrl(playlistUrl, firstSegLine)
        return try {
            val res = app.get(
                segUrl,
                headers = mapOf(
                    "Referer" to "https://ssplay.net/",
                    "Origin" to "https://ssplay.net",
                    "User-Agent" to userAgent,
                    "Range" to "bytes=0-1023"
                ),
                timeout = 15L
            )
            val ok = res.isSuccessful
            try {
                res.okhttpResponse.close()
            } catch (_: Throwable) {}
            ok
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun verifyAndEmit1080pM3u8(
        streamUrl: String,
        labelHint: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Loại bỏ ngay nếu label ghi rõ chất lượng thấp dưới 1080p
        if (isLowQualityLabel(labelHint)) {
            return false
        }

        var finalUrl = streamUrl
        var detectedQuality = Qualities.P1080.value
        var finalPlaylistText = ""

        try {
            val playlist = app.get(
                streamUrl,
                headers = mapOf(
                    "Referer" to "https://ssplay.net/",
                    "Origin" to "https://ssplay.net",
                    "User-Agent" to userAgent
                ),
                timeout = 15L
            ).text

            if (!playlist.contains("#EXTM3U")) {
                return false
            }

            if (playlist.contains("#EXT-X-STREAM-INF")) {
                val lines = playlist.lines()
                var bestHeight = 0
                var bestUrl: String? = null

                for (i in lines.indices) {
                    val line = lines[i].trim()
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        val nextUrl = lines.getOrNull(i + 1)?.trim() ?: continue
                        if (nextUrl.isEmpty() || nextUrl.startsWith("#")) continue

                        val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line)
                        val w = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val h = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                        val nameH = Regex("""NAME=["']?(\d+)p?["']?""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val effectiveHeight = maxOf(h, if (w >= 1920) 1080 else 0, nameH)

                        if (effectiveHeight >= 1080 && effectiveHeight > bestHeight) {
                            bestHeight = effectiveHeight
                            bestUrl = resolveRelativeUrl(streamUrl, nextUrl)
                        }
                    }
                }

                // Nếu là master playlist mà không có biến thể >= 1080p -> loại bỏ
                if (bestUrl == null) {
                    return false
                }
                finalUrl = bestUrl
                detectedQuality = when {
                    bestHeight >= 2160 -> Qualities.P2160.value
                    bestHeight >= 1440 -> Qualities.P1440.value
                    else -> Qualities.P1080.value
                }

                finalPlaylistText = app.get(
                    finalUrl,
                    headers = mapOf(
                        "Referer" to "https://ssplay.net/",
                        "Origin" to "https://ssplay.net",
                        "User-Agent" to userAgent
                    ),
                    timeout = 15L
                ).text
            } else {
                finalPlaylistText = playlist
            }
        } catch (_: Throwable) {
            return false
        }

        if (!finalPlaylistText.contains("#EXTM3U")) {
            return false
        }

        // Xác minh segment đầu tiên còn sống trước khi trả về link (nếu CDN chết -> nhảy sang server kế tiếp)
        if (!verifySegmentAlive(finalPlaylistText, finalUrl)) {
            return false
        }

        // Viết lại & cache playlist vào SSPlayStreamCache để SSPlayOkHttpInterceptor phục vụ trực tiếp qua OkHttpDataSource
        val rewrittenPlaylist = SSPlayStreamHelper.rewriteM3u8(finalPlaylistText, finalUrl)
        SSPlayStreamCache.putPlaylist(finalUrl, rewrittenPlaylist)
        val markedM3u8Url = SSPlayStreamHelper.markPlaylistUrl(finalUrl)

        callback.invoke(
            newExtractorLink(
                source = providerSourceName ?: "BLVXYZ",
                name = "Server SS (SSPlay) - 1080p FHD",
                url = markedM3u8Url,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "https://ssplay.net/"
                this.quality = detectedQuality
                this.headers = mapOf(
                    "Referer" to "https://ssplay.net/",
                    "Origin" to "https://ssplay.net",
                    "User-Agent" to userAgent
                )
            }
        )
        return true
    }

    private suspend fun extractStreamFromHtml(html: String, callback: (ExtractorLink) -> Unit): Boolean {
        // 1. Direct /ST/ hoặc /SU/
        val directMatches = Regex("""["'](/S[UT]/[^"']+)["']""").findAll(html).toList()
        for (dm in directMatches) {
            val candidate = dm.groupValues[1]
            val streamUrl = if (candidate.startsWith("http")) candidate else "https://ssplay.net$candidate"
            if (verifyAndEmit1080pM3u8(streamUrl, "", callback)) return true
        }

        // 2. Direct .m3u8 URL
        val m3u8Match = Regex("""https?://[^\s"']+\.m3u8[^\s"']*""").find(html)?.value
        if (m3u8Match != null) {
            if (verifyAndEmit1080pM3u8(m3u8Match, "", callback)) return true
        }

        // 3. Giải mã Dean Edwards Packer (duyệt qua tất cả các source 1080p+)
        val packedMatches = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]*?split\(['"]\|['"]\)\)\)""").findAll(html).toList()
        for (match in packedMatches) {
            val rawUnpacked = unPackDeanEdwards(match.value)
            if (rawUnpacked.isEmpty()) continue
            val unpacked = rawUnpacked.replace("\\/", "/")

            // Thử bắt từng cặp object source {file, label} nếu có nhiều mức chất lượng
            val sourceBlocks = Regex("""\{[^{}]*["']file["']\s*:\s*["']([^"']+)["'][^{}]*\}""").findAll(unpacked).toList()
            for (sb in sourceBlocks) {
                val fileVal = sb.groupValues[1]
                val lblVal = Regex("""["']label["']\s*:\s*["']([^"']+)["']""").find(sb.value)?.groupValues?.get(1) ?: ""
                if (fileVal.contains("/SU/") || fileVal.contains("/ST/") || fileVal.contains(".m3u8")) {
                    val finalUrl = if (fileVal.startsWith("http")) fileVal else "https://ssplay.net$fileVal"
                    if (verifyAndEmit1080pM3u8(finalUrl, lblVal, callback)) return true
                }
            }

            val labelHint = Regex("""["']label["']\s*:\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.get(1) ?: ""
            val suMatch = Regex("""["'](/S[UT]/[^"']+)["']""").find(unpacked)?.groupValues?.get(1)
                ?: Regex("""/S[UT]/[a-zA-Z0-9_\-./]+""").find(unpacked)?.value

            if (suMatch != null) {
                val finalUrl = if (suMatch.startsWith("http")) suMatch else "https://ssplay.net$suMatch"
                if (verifyAndEmit1080pM3u8(finalUrl, labelHint, callback)) return true
            }
        }

        return false
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val targetUrl = if (url.startsWith("http")) url else "$mainUrl$url"
        val ref = referer ?: "https://blvietsub.xyz/"
        val headers = mapOf(
            "Referer" to ref,
            "User-Agent" to userAgent
        )

        val response = try {
            app.get(targetUrl, headers = headers, timeout = 15L).text
        } catch (_: Throwable) {
            return
        }

        if (extractStreamFromHtml(response, callback)) return

        // Theo dõi iframe con (ví dụ: ssplay.net/ok/... -> ssplay.net/v/...)
        val iframeSrc = Regex("""<iframe[^>]+src=["']([^"']+)["']""").find(response)?.groupValues?.get(1)
        if (!iframeSrc.isNullOrEmpty()) {
            val nextUrl = if (iframeSrc.startsWith("http")) iframeSrc else "https://ssplay.net$iframeSrc"
            try {
                val childHtml = app.get(
                    nextUrl,
                    headers = mapOf(
                        "Referer" to targetUrl,
                        "User-Agent" to userAgent
                    ),
                    timeout = 15L
                ).text
                extractStreamFromHtml(childHtml, callback)
            } catch (_: Throwable) {}
        }
    }
}
