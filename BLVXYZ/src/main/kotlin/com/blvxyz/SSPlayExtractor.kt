package com.blvxyz

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Local loopback HLS proxy chạy ngay trong tiến trình Cloudstream (127.0.0.1).
 * Giải quyết triệt để 2 rào cản của SSPlay trên Android ExoPlayer:
 *  1. Playlist .html trả Content-Type: text/html -> chuyển thành .m3u8 (application/vnd.apple.mpegurl).
 *  2. Segment TikTok CDN (/ST/) nhúng header ảnh PNG thật (~364 byte) trước gói MPEG-TS (0x47)
 *     và segment Cloudflare Pages (/SU/) gắn đuôi .png (image/png) -> tự động bóc PNG header
 *     trên luồng stream và trả đúng Content-Type: video/mp2t hoặc video/mp4.
 */
object SSPlayLocalProxy {
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val PNG_IEND_CRC = byteArrayOf(
        0x49, 0x45, 0x4E, 0x44,
        0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
    )

    private data class CachedText(val text: String, val ts: Long)
    private val playlistCache = ConcurrentHashMap<String, CachedText>()

    private var serverSocket: ServerSocket? = null
    @Volatile
    private var port: Int = 0
    private val executor = Executors.newCachedThreadPool()

    @Synchronized
    fun ensureStarted(): Int {
        val current = serverSocket
        if (current != null && !current.isClosed && port > 0) {
            return port
        }
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort

        Thread({
            while (!ss.isClosed) {
                try {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                } catch (_: Throwable) {
                    if (ss.isClosed) break
                }
            }
        }, "SSPlayLocalProxy-Accept").apply {
            isDaemon = true
            start()
        }
        return port
    }

    fun cachePlaylist(url: String, content: String) {
        val now = System.currentTimeMillis()
        if (playlistCache.size > 40) {
            val expiredKeys = playlistCache.entries
                .filter { now - it.value.ts > 300_000L }
                .map { it.key }
            expiredKeys.forEach { playlistCache.remove(it) }
            if (playlistCache.size > 40) {
                playlistCache.keys.firstOrNull()?.let { playlistCache.remove(it) }
            }
        }
        playlistCache[url] = CachedText(content, now)
    }

    fun buildPlaylistProxyUrl(upstreamUrl: String, referer: String = "https://ssplay.net/"): String {
        val p = ensureStarted()
        val encU = URLEncoder.encode(upstreamUrl, "UTF-8")
        val encRef = URLEncoder.encode(referer, "UTF-8")
        return "http://127.0.0.1:$p/playlist.m3u8?u=$encU&ref=$encRef"
    }

    private fun buildSegProxyUrl(upstreamUrl: String, referer: String, isFmp4: Boolean): String {
        val p = port
        val ep = if (isFmp4) "seg.mp4" else "seg.ts"
        val encU = URLEncoder.encode(upstreamUrl, "UTF-8")
        val encRef = URLEncoder.encode(referer, "UTF-8")
        return "http://127.0.0.1:$p/$ep?u=$encU&ref=$encRef"
    }

    private fun resolveAbs(baseUrl: String, relative: String): String {
        val clean = relative.trim().trim('"', '\'')
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        return try {
            URL(URL(baseUrl), clean).toString()
        } catch (_: Throwable) {
            if (clean.startsWith("/")) "https://ssplay.net$clean" else clean
        }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (rawQuery.isNullOrEmpty()) return map
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun findPattern(haystack: ByteArray, length: Int, needle: ByteArray): Int {
        if (length < needle.size) return -1
        outer@ for (i in 0..(length - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun startsWithPng(buf: ByteArray, len: Int): Boolean {
        if (len < PNG_MAGIC.size) return false
        for (i in PNG_MAGIC.indices) {
            if (buf[i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    private fun computeStripOffset(buf: ByteArray, len: Int, isTs: Boolean): Int {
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

    private fun readInitialChunk(input: InputStream, maxBytes: Int): Pair<ByteArray, Int> {
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
            // Đủ 8KB hoặc đã thấy hết header PNG (hoặc không phải PNG ngay từ 16 byte đầu)
            if (total >= 16 && !startsWithPng(buf, total)) break
            if (total >= 64 && findPattern(buf, total, PNG_IEND_CRC) >= 0) break
        }
        return buf to total
    }

    private fun fetchTextUpstream(targetUrl: String, ref: String): String {
        val now = System.currentTimeMillis()
        val cached = playlistCache[targetUrl]
        if (cached != null && now - cached.ts < 300_000L) {
            return cached.text
        }
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Referer", ref)
            setRequestProperty("Origin", "https://ssplay.net")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code in 200..299 && text.contains("#EXTM3U")) {
                cachePlaylist(targetUrl, text)
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    private fun rewriteM3u8(rawM3u8: String, sourceUrl: String, ref: String): String {
        val isFmp4 = rawM3u8.contains("#EXT-X-MAP", ignoreCase = true)
        val lines = rawM3u8.lines()
        val out = StringBuilder()

        for (i in lines.indices) {
            val rawLine = lines[i]
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            if (trimmed.startsWith("#EXT-X-MAP", ignoreCase = true) || trimmed.startsWith("#EXT-X-KEY", ignoreCase = true)) {
                val rewritten = Regex("""URI=["']([^"']+)["']""", RegexOption.IGNORE_CASE).replace(trimmed) { m ->
                    val abs = resolveAbs(sourceUrl, m.groupValues[1])
                    val proxied = buildSegProxyUrl(abs, ref, isFmp4 = true)
                    """URI="$proxied""""
                }
                out.append(rewritten).append('\n')
                continue
            }

            if (trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true)) {
                val rewritten = Regex("""URI=["']([^"']+)["']""", RegexOption.IGNORE_CASE).replace(trimmed) { m ->
                    val abs = resolveAbs(sourceUrl, m.groupValues[1])
                    val proxied = if (abs.contains(".m3u8") || abs.contains("/SU/") || abs.contains("/ST/")) {
                        buildPlaylistProxyUrl(abs, ref)
                    } else {
                        buildSegProxyUrl(abs, ref, isFmp4)
                    }
                    """URI="$proxied""""
                }
                out.append(rewritten).append('\n')
                continue
            }

            if (i > 0 && lines[i - 1].trim().startsWith("#EXT-X-STREAM-INF", ignoreCase = true) && !trimmed.startsWith("#")) {
                val abs = resolveAbs(sourceUrl, trimmed)
                out.append(buildPlaylistProxyUrl(abs, ref)).append('\n')
                continue
            }

            if (trimmed.startsWith("#")) {
                out.append(trimmed).append('\n')
                continue
            }

            val abs = resolveAbs(sourceUrl, trimmed)
            out.append(buildSegProxyUrl(abs, ref, isFmp4)).append('\n')
        }
        return out.toString()
    }

    private fun sendSimpleError(out: BufferedOutputStream, code: Int, msg: String) {
        val body = msg.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $msg\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 25_000
            val input = BufferedInputStream(socket.getInputStream())
            val out = BufferedOutputStream(socket.getOutputStream())

            val headerBytes = ByteArrayOutputStream()
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) break
                headerBytes.write(b)
                if (b == '\n'.code) {
                    if (prev == '\r'.code && headerBytes.size() >= 4) {
                        val arr = headerBytes.toByteArray()
                        val n = arr.size
                        if (arr[n - 4] == '\r'.code.toByte() && arr[n - 3] == '\n'.code.toByte() && arr[n - 2] == '\r'.code.toByte() && arr[n - 1] == '\n'.code.toByte()) {
                            break
                        }
                    } else if (prev == '\n'.code) {
                        break
                    }
                }
                prev = b
                if (headerBytes.size() > 16_384) break
            }

            val rawHeaders = headerBytes.toString("UTF-8")
            val headerLines = rawHeaders.split("\r\n", "\n").filter { it.isNotEmpty() }
            if (headerLines.isEmpty()) return

            val reqParts = headerLines[0].split(" ")
            if (reqParts.size < 2) return
            val method = reqParts[0].uppercase()
            val fullTarget = reqParts[1]
            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val queryMap = parseQuery(if (qIdx >= 0) fullTarget.substring(qIdx + 1) else null)

            var rangeHdr: String? = null
            for (hLine in headerLines.drop(1)) {
                val colon = hLine.indexOf(':')
                if (colon > 0 && hLine.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                    rangeHdr = hLine.substring(colon + 1).trim()
                }
            }

            val upstreamUrl = queryMap["u"]
            val ref = queryMap["ref"] ?: "https://ssplay.net/"
            if (upstreamUrl.isNullOrEmpty()) {
                sendSimpleError(out, 400, "Bad Request")
                return
            }

            if (path == "/playlist.m3u8") {
                val rawM3u8 = fetchTextUpstream(upstreamUrl, ref)
                if (!rawM3u8.contains("#EXTM3U")) {
                    sendSimpleError(out, 502, "Invalid Upstream Playlist")
                    return
                }
                val rewritten = rewriteM3u8(rawM3u8, upstreamUrl, ref).toByteArray(Charsets.UTF_8)
                val respHdr = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n")
                    append("Content-Length: ${rewritten.size}\r\n")
                    append("Cache-Control: no-cache\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(respHdr.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") {
                    out.write(rewritten)
                }
                out.flush()
                return
            }

            if (path == "/seg.ts" || path == "/seg.mp4") {
                val isTs = path == "/seg.ts"
                val refOrigin = try {
                    val u = URL(ref)
                    "${u.protocol}://${u.host}"
                } catch (_: Throwable) {
                    "https://ssplay.net"
                }

                val conn = (URL(upstreamUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 25_000
                    instanceFollowRedirects = true
                    requestMethod = if (method == "HEAD") "HEAD" else "GET"
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Referer", ref)
                    setRequestProperty("Origin", refOrigin)
                    setRequestProperty("Accept", "*/*")
                    if (!rangeHdr.isNullOrEmpty() && !rangeHdr.startsWith("bytes=0-")) {
                        setRequestProperty("Range", rangeHdr)
                    }
                }

                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        sendSimpleError(out, code.coerceIn(400, 599), "Upstream Error")
                        return
                    }

                    val outMime = if (isTs) "video/mp2t" else "video/mp4"
                    val upstreamLen = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    val upstreamRange = conn.getHeaderField("Content-Range")

                    if (method == "HEAD") {
                        val hdr = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: $outMime\r\n")
                            if (upstreamLen > 0) append("Content-Length: $upstreamLen\r\n")
                            append("Accept-Ranges: bytes\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        return
                    }

                    val upstreamStream = BufferedInputStream(conn.inputStream, 65_536)
                    val isOffsetRange = !rangeHdr.isNullOrEmpty() && !rangeHdr.startsWith("bytes=0-")
                    val (initialBuf, initialLen) = readInitialChunk(upstreamStream, 8192)
                    val stripOffset = if (!isOffsetRange) computeStripOffset(initialBuf, initialLen, isTs) else 0
                    val adjustedLen = if (upstreamLen > stripOffset) upstreamLen - stripOffset else -1L

                    val hdr = buildString {
                        append("HTTP/1.1 ${if (code == 206 && stripOffset == 0) "206 Partial Content" else "200 OK"}\r\n")
                        append("Content-Type: $outMime\r\n")
                        if (adjustedLen > 0) append("Content-Length: $adjustedLen\r\n")
                        if (code == 206 && stripOffset == 0 && !upstreamRange.isNullOrEmpty()) {
                            append("Content-Range: $upstreamRange\r\n")
                        }
                        append("Accept-Ranges: bytes\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(hdr.toByteArray(Charsets.US_ASCII))

                    if (initialLen > stripOffset) {
                        out.write(initialBuf, stripOffset, initialLen - stripOffset)
                    }

                    val copyBuf = ByteArray(65_536)
                    while (true) {
                        val n = upstreamStream.read(copyBuf)
                        if (n <= 0) break
                        out.write(copyBuf, 0, n)
                    }
                    out.flush()
                } finally {
                    conn.disconnect()
                }
                return
            }

            sendSimpleError(out, 404, "Not Found")
        } catch (_: Throwable) {
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {}
        }
    }
}

class SSPlayExtractor : ExtractorApi() {
    override val name = "SSPlay"
    override val mainUrl = "https://ssplay.net"
    override val requiresReferer = true

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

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
                )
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
                )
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

                        val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                            ?: Regex("""NAME=["']?(\d+)p?["']?""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                            ?: 0

                        if (height >= 1080 && height > bestHeight) {
                            bestHeight = height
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
                    )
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

        SSPlayLocalProxy.cachePlaylist(finalUrl, finalPlaylistText)
        val localProxiedM3u8 = SSPlayLocalProxy.buildPlaylistProxyUrl(finalUrl, "https://ssplay.net/")

        callback.invoke(
            newExtractorLink(
                source = name,
                name = "Server SS (SSPlay) - 1080p FHD",
                url = localProxiedM3u8,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "https://ssplay.net/"
                this.quality = detectedQuality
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
            val unpacked = unPackDeanEdwards(match.value)
            if (unpacked.isEmpty()) continue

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
            app.get(targetUrl, headers = headers).text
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
                    )
                ).text
                extractStreamFromHtml(childHtml, callback)
            } catch (_: Throwable) {}
        }
    }
}
