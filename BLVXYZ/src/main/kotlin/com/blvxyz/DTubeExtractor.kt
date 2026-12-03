package com.blvxyz

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URL

class DTubeExtractor : ExtractorApi() {
    override val name = "DTube"
    override val mainUrl = "https://play.d.tube"
    override val requiresReferer = false

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private fun resolveUrl(base: String, rel: String): String {
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel
        return try {
            URL(URL(base), rel).toString()
        } catch (_: Throwable) {
            rel
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.replace("&amp;", "&").trim()
        val uuid = Regex("""[?&]v=([a-zA-Z0-9-]+)""").find(cleanUrl)?.groupValues?.get(1) ?: return

        val nodes = listOf("https://nas1.d.tube", "https://nas2.d.tube")
        for (node in nodes) {
            val masterUrl = "$node/videos/$uuid/master.m3u8"
            val masterText = try {
                app.get(
                    masterUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to "https://play.d.tube/")
                ).text
            } catch (_: Throwable) {
                ""
            }

            if (!masterText.contains("#EXT-X-STREAM-INF")) continue

            val lines = masterText.lines()
            var bestHeight = 0
            var bestSubUrl: String? = null

            for (i in lines.indices) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val nextUrl = lines.getOrNull(i + 1)?.trim() ?: continue
                    if (nextUrl.isEmpty() || nextUrl.startsWith("#")) continue

                    val h = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""NAME=["']?(\d+)p?["']?""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: 0

                    if (h >= 1080 && h > bestHeight) {
                        bestHeight = h
                        bestSubUrl = resolveUrl(masterUrl, nextUrl)
                    }
                }
            }

            // Loại bỏ hoàn toàn nếu video chỉ có 720p/360p
            if (bestSubUrl == null) return

            val qVal = when {
                bestHeight >= 2160 -> Qualities.P2160.value
                bestHeight >= 1440 -> Qualities.P1440.value
                else -> Qualities.P1080.value
            }

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "Server DT (DTube) - ${bestHeight}p FHD",
                    url = bestSubUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = qVal
                    this.referer = "https://play.d.tube/"
                    this.headers = mapOf("Referer" to "https://play.d.tube/", "User-Agent" to userAgent)
                }
            )
            return
        }
    }
}
