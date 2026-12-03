package com.blvxyz

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URL

class SixEClubExtractor : ExtractorApi() {
    override val name = "6EClub"
    override val mainUrl = "https://6eclub.tv"
    override val requiresReferer = true

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private fun resolveUrl(base: String, rel: String): String {
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel
        return try {
            URL(URL(base), rel).toString()
        } catch (_: Throwable) {
            if (rel.startsWith("/")) "$mainUrl$rel" else rel
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.replace("&amp;", "&").trim()
        val videoId = Regex("""6eclub\.tv/(?:embed|video)/([a-zA-Z0-9_-]+)""").find(cleanUrl)?.groupValues?.get(1) ?: return
        val embedUrl = "$mainUrl/embed/$videoId"

        val html = try {
            app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to (referer ?: "https://blvietsub.xyz/")
                )
            ).text
        } catch (_: Throwable) {
            return
        }

        val unescaped = html.replace("\\\"", "\"").replace("\\/", "/")
        val hlsPath = Regex(""""hls"\s*:\s*"([^"]+)"""").find(unescaped)?.groupValues?.get(1)
        val mp4Path = Regex(""""mp4"\s*:\s*"([^"]+)"""").find(unescaped)?.groupValues?.get(1)

        // 1. Ưu tiên kiểm tra luồng HLS master.m3u8 và CHỈ giữ >= 1080p FHD
        if (!hlsPath.isNullOrEmpty()) {
            val masterUrl = resolveUrl(mainUrl, hlsPath)
            val masterText = try {
                app.get(
                    masterUrl,
                    headers = mapOf("User-Agent" to userAgent, "Referer" to embedUrl)
                ).text
            } catch (_: Throwable) {
                ""
            }

            if (masterText.contains("#EXT-X-STREAM-INF")) {
                val lines = masterText.lines()
                var bestHeight = 0
                var bestSubUrl: String? = null

                for (i in lines.indices) {
                    val line = lines[i].trim()
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        val nextUrl = lines.getOrNull(i + 1)?.trim() ?: continue
                        if (nextUrl.isEmpty() || nextUrl.startsWith("#")) continue

                        val resHeight = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                            ?: Regex("""NAME=["']?(\d+)p?["']?""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                            ?: 0

                        if (resHeight >= 1080 && resHeight > bestHeight) {
                            bestHeight = resHeight
                            bestSubUrl = resolveUrl(masterUrl, nextUrl)
                        }
                    }
                }

                // Nếu video có trong master nhưng KHÔNG có >= 1080p -> loại bỏ hoàn toàn
                if (bestSubUrl == null) return

                val qVal = when {
                    bestHeight >= 2160 -> Qualities.P2160.value
                    bestHeight >= 1440 -> Qualities.P1440.value
                    else -> Qualities.P1080.value
                }

                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "Server 6E (6EClub) - ${bestHeight}p FHD",
                        url = bestSubUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.quality = qVal
                        this.referer = embedUrl
                        this.headers = mapOf("Referer" to embedUrl, "User-Agent" to userAgent)
                    }
                )
                return
            }
        }

        // 2. Nếu chỉ có file MP4 gốc (chưa tách HLS) -> xác minh độ phân giải từ trang /video/<id> >= 1080p mới phát
        if (!mp4Path.isNullOrEmpty()) {
            val videoHeight = try {
                val pageHtml = app.get(
                    "$mainUrl/video/$videoId",
                    headers = mapOf("User-Agent" to userAgent, "Referer" to "https://blvietsub.xyz/")
                ).text
                Regex("""(?:og:video:height|twitter:player:height)["']\s+content=["'](\d+)["']""")
                    .find(pageHtml)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            } catch (_: Throwable) {
                0
            }

            if (videoHeight < 1080) return

            val fullMp4 = resolveUrl(mainUrl, mp4Path)
            val qVal = when {
                videoHeight >= 2160 -> Qualities.P2160.value
                videoHeight >= 1440 -> Qualities.P1440.value
                else -> Qualities.P1080.value
            }

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "Server 6E (6EClub) - ${videoHeight}p FHD (MP4)",
                    url = fullMp4,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = qVal
                    this.referer = embedUrl
                    this.headers = mapOf("Referer" to embedUrl, "User-Agent" to userAgent)
                }
            )
        }
    }
}
