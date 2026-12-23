package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import org.jsoup.Jsoup
import java.net.URLEncoder

class NineImeProvider : MainAPI() {

    override var mainUrl = "https://9ime.live"
    override var name = "9ime"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
    )

    private val jsonMapper = jacksonObjectMapper()
    private val cloudflareKiller by lazy { CloudflareKiller() }

    private val desktopUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun siteHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "Referer" to referer,
        "User-Agent" to desktopUserAgent,
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
    )

    private fun proxyUrl(targetUrl: String): String {
        if (targetUrl.startsWith("$mainUrl/api/stream/proxy")) return targetUrl
        if (targetUrl.startsWith("/api/stream/proxy")) return "$mainUrl$targetUrl"
        return "$mainUrl/api/stream/proxy?u=${encode(targetUrl)}"
    }

    private fun needsProxy(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("nexabloom.top") ||
            lower.contains("crystaldrift.world") ||
            lower.contains("emeralddrift.world") ||
            lower.contains("megavid.buzz") ||
            lower.contains("mysubsplay.com") ||
            lower.contains("nekotube.cc")
    }

    override val mainPage = mainPageOf(
        "/latest-updates" to "Latest Episodes",
        "/browse?status=ongoing&sort=popular" to "Ongoing",
        "/browse?sort=rating" to "Top Rated",
        "/browse?sort=newest" to "Newest",
        "/browse?type=Movie&sort=popular" to "Movies",
        "/browse?genre=Action" to "Action",
        "/browse?genre=Adventure" to "Adventure",
        "/browse?genre=Comedy" to "Comedy",
        "/browse?genre=Drama" to "Drama",
        "/browse?genre=Fantasy" to "Fantasy",
        "/browse?genre=Mystery" to "Mystery",
        "/browse?genre=Romance" to "Romance",
        "/browse?genre=Sci-Fi" to "Sci-Fi",
        "/browse?genre=Slice%20of%20Life" to "Slice of Life",
        "/browse?genre=Supernatural" to "Supernatural",
        "/browse?genre=Thriller" to "Thriller",
    )

    // =========================================================================
    // 1. HOMEPAGE & BROWSE LISTINGS (SSR HTML)
    // =========================================================================
    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        if (page > 1 && request.data == "/latest-updates") {
            return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
        }

        val pageUrl = if (page <= 1) {
            "$mainUrl${request.data}"
        } else {
            val sep = if (request.data.contains("?")) "&" else "?"
            "$mainUrl${request.data}${sep}page=$page"
        }

        val html = safeGetText(pageUrl) ?: return newHomePageResponse(
            HomePageList(request.name, emptyList()),
            hasNext = false,
        )

        val doc = Jsoup.parse(html, mainUrl)
        val seenSlugs = mutableSetOf<String>()
        val items = mutableListOf<SearchResponse>()

        val anchors = doc.select("a[href^='/anime/'], a[href^='/watch/']")
        for (anchor in anchors) {
            val href = anchor.attr("href")
            val slug = extractSlug(href) ?: continue
            if (!seenSlugs.add(slug)) continue

            val img = anchor.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: anchor.attr("title").trim().takeIf { it.isNotBlank() }
                ?: anchor.text().trim().takeIf { it.isNotBlank() && it.length < 120 }
                ?: continue
            val poster = img?.attr("src")?.takeIf { it.startsWith("http") }

            items.add(
                newAnimeSearchResponse(
                    name = title,
                    url = "$mainUrl/anime/$slug",
                    type = TvType.Anime,
                ) {
                    this.posterUrl = poster
                },
            )
        }

        val hasNext = request.data != "/latest-updates" &&
            doc.selectFirst("a[href*='page=${page + 1}']") != null

        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items),
            hasNext = hasNext,
        )
    }

    // =========================================================================
    // 2. SEARCH (/api/search/suggest?q=...)
    // =========================================================================
    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val json = safeGetText("$mainUrl/api/search/suggest?q=${encode(trimmed)}") ?: return emptyList()
        val response = parseJson<SuggestResponse>(json) ?: return emptyList()

        return response.suggestions.orEmpty().mapNotNull { item ->
            val slug = item.slug?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newAnimeSearchResponse(
                name = title,
                url = "$mainUrl/anime/$slug",
                type = mapTvType(item.type),
            ) {
                this.posterUrl = item.thumbnail?.takeIf { it.isNotBlank() }
            }
        }
    }

    // =========================================================================
    // 3. ANIME DETAILS & EPISODES (JSON-LD + Next.js RSC episode data)
    // =========================================================================
    override suspend fun load(url: String): LoadResponse {
        val slug = extractSlug(url)
            ?: throw ErrorLoadingException("Could not read anime slug from link: $url")

        val html = safeGetText("$mainUrl/anime/$slug")
            ?: throw ErrorLoadingException("Failed to load anime page: $slug")

        val doc = Jsoup.parse(html, mainUrl)

        var jsonLd: AnimeJsonLd? = null
        for (script in doc.select("script[type='application/ld+json']")) {
            val raw = script.data().trim()
            if (raw.contains("numberOfEpisodes") || raw.contains("\"TVSeries\"") || raw.contains("\"Movie\"")) {
                val parsed = parseJson<AnimeJsonLd>(raw)
                if (parsed?.name != null) {
                    jsonLd = parsed
                    break
                }
            }
        }

        val title = jsonLd?.name?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")
                ?.replace(Regex("""\s*-\s*Watch Online Free.*$""", RegexOption.IGNORE_CASE), "")
                ?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: slug

        val poster = jsonLd?.image?.takeIf { it.isNotBlank() }
            ?: jsonLd?.thumbnailUrl?.takeIf { it.isNotBlank() }
        val plot = jsonLd?.description?.trim()?.takeIf { it.isNotBlank() }
        val tags = jsonLd?.genre?.filter { it.isNotBlank() }
        val year = jsonLd?.datePublished?.take(4)?.toIntOrNull()
        val tvType = mapTvType(jsonLd?.schemaType)

        val unescapedHtml = html.replace("\\\"", "\"")
        val statusText = Regex(""""status"\s*:\s*"([^"]+)"""").find(unescapedHtml)?.groupValues?.getOrNull(1)

        val rscEpisodes = parseRscEpisodes(unescapedHtml)
        val totalEpisodes = rscEpisodes.maxOfOrNull { it.number ?: 0 }
            ?.takeIf { it > 0 }
            ?: jsonLd?.numberOfEpisodes?.takeIf { it > 0 }
            ?: Regex(""""episodeCount"\s*:\s*(\d+)""").find(unescapedHtml)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: if (tvType == TvType.AnimeMovie) 1 else 0

        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()

        if (rscEpisodes.isNotEmpty()) {
            val sorted = rscEpisodes.filter { (it.number ?: 0) > 0 }.sortedBy { it.number }
            for (ep in sorted) {
                val epNum = ep.number ?: continue
                val cleanTitle = ep.title?.trim().orEmpty()
                val epName = if (cleanTitle.isNotEmpty() && !cleanTitle.equals("Episode $epNum", ignoreCase = true)) {
                    "Episode $epNum: $cleanTitle"
                } else {
                    "Episode $epNum"
                }
                subEpisodes.add(
                    newEpisode("$mainUrl/watch/$slug?ep=$epNum&type=sub") {
                        this.name = epName
                        this.episode = epNum
                    },
                )
                dubEpisodes.add(
                    newEpisode("$mainUrl/watch/$slug?ep=$epNum&type=dub") {
                        this.name = epName
                        this.episode = epNum
                    },
                )
            }
        } else {
            for (epNum in 1..totalEpisodes) {
                val epName = if (tvType == TvType.AnimeMovie && totalEpisodes == 1) {
                    "Full Movie"
                } else {
                    "Episode $epNum"
                }
                subEpisodes.add(
                    newEpisode("$mainUrl/watch/$slug?ep=$epNum&type=sub") {
                        this.name = epName
                        this.episode = epNum
                    },
                )
                dubEpisodes.add(
                    newEpisode("$mainUrl/watch/$slug?ep=$epNum&type=dub") {
                        this.name = epName
                        this.episode = epNum
                    },
                )
            }
        }

        return newAnimeLoadResponse(
            name = title,
            url = "$mainUrl/anime/$slug",
            type = tvType,
        ) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.showStatus = mapStatus(statusText)
            if (subEpisodes.isNotEmpty()) {
                addEpisodes(DubStatus.Subbed, subEpisodes)
            }
            if (dubEpisodes.isNotEmpty()) {
                addEpisodes(DubStatus.Dubbed, dubEpisodes)
            }
        }
    }

    // =========================================================================
    // 4. VIDEO LINKS (eren, zoro, yuta, yami, papa via 9ime JSON APIs)
    // =========================================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val slug = extractSlug(data) ?: return false
        val epNum = Regex("""[?&]ep=(\d+)""").find(data)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val type = Regex("""[?&]type=(sub|dub)""", RegexOption.IGNORE_CASE)
            .find(data)?.groupValues?.getOrNull(1)?.lowercase() ?: "sub"

        val referer = "$mainUrl/watch/$slug?ep=$epNum"
        val servers = listOf("eren", "zoro", "yuta", "yami", "papa")
        val seenVideoUrls = mutableSetOf<String>()
        val seenSubUrls = mutableSetOf<String>()
        var foundAny = false

        for (srv in servers) {
            val apiUrl = "$mainUrl/api/watch/$srv?slug=${encode(slug)}&ep=$epNum&type=$type"
            val rawJson = safeGetText(apiUrl, referer = referer) ?: continue
            val payload = parseJson<WatchApiResponse>(rawJson) ?: continue
            if (payload.ok != true) continue

            // Emit subtitles (skip preview thumbnail sprite tracks)
            payload.subtitleTracks.orEmpty().forEach { track ->
                val rawSubUrl = track.url?.takeIf { it.startsWith("http") } ?: return@forEach
                val lowerUrl = rawSubUrl.lowercase()
                val label = track.language?.trim()?.takeIf { it.isNotBlank() } ?: "Subtitle"
                if (lowerUrl.contains("thumbnails.vtt") || lowerUrl.contains("/preview/")) return@forEach
                if (label.equals("unknown", ignoreCase = true)) return@forEach

                val finalSubUrl = if (needsProxy(rawSubUrl)) proxyUrl(rawSubUrl) else rawSubUrl
                if (!seenSubUrls.add(finalSubUrl)) return@forEach

                try {
                    subtitleCallback(
                        newSubtitleFile(label, finalSubUrl) {
                            this.headers = mapOf(
                                "Referer" to "$mainUrl/",
                                "User-Agent" to desktopUserAgent,
                            )
                        },
                    )
                } catch (_: Exception) {}
            }

            // Emit video sources
            payload.sources.orEmpty().forEach { source ->
                val rawUrl = source.url?.takeIf { it.startsWith("http") } ?: return@forEach
                val finalUrl = if (needsProxy(rawUrl)) proxyUrl(rawUrl) else rawUrl
                if (!seenVideoUrls.add(finalUrl)) return@forEach

                val isM3u8 = rawUrl.lowercase().contains(".m3u8") ||
                    finalUrl.lowercase().contains(".m3u8")
                val serverTag = source.server?.takeIf { it.isNotBlank() } ?: srv.uppercase()
                val qualityVal = parseQuality(source.quality)
                val label = "$name - ${srv.uppercase()} ($serverTag)"

                foundAny = true
                callback(
                    newExtractorLink(
                        source = name,
                        name = label,
                        url = finalUrl,
                        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = qualityVal
                        this.headers = mapOf(
                            "Referer" to "$mainUrl/",
                            "User-Agent" to desktopUserAgent,
                        )
                    },
                )
            }
        }

        return foundAny
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private suspend fun safeGetText(
        url: String,
        referer: String = "$mainUrl/",
    ): String? {
        return try {
            val headers = siteHeaders(referer)
            var response: NiceResponse = app.get(url, headers = headers)
            if (response.code == 403 || response.code == 503) {
                response = app.get(url, headers = headers, interceptor = cloudflareKiller)
            }
            if (response.isSuccessful) response.text else null
        } catch (_: Exception) {
            try {
                val fallback = app.get(url, headers = siteHeaders(referer), interceptor = cloudflareKiller)
                if (fallback.isSuccessful) fallback.text else null
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun parseRscEpisodes(unescapedHtml: String): List<RscEpisodeDto> {
        val arrayMatch = Regex(""""episodes"\s*:\s*(\[\{"id":"ep_[\s\S]*?\])""").find(unescapedHtml)
            ?.groupValues?.getOrNull(1) ?: return emptyList()
        return try {
            jsonMapper.readValue<List<RscEpisodeDto>>(arrayMatch)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private inline fun <reified T> parseJson(raw: String): T? {
        return try {
            jsonMapper.readValue<T>(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractSlug(url: String): String? {
        val match = Regex("""/(?:anime|watch)/([^/?#]+)""").find(url)
        return match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun mapTvType(raw: String?): TvType {
        return when (raw?.uppercase()) {
            "MOVIE" -> TvType.AnimeMovie
            "OVA", "ONA", "SPECIAL" -> TvType.OVA
            else -> TvType.Anime
        }
    }

    private fun mapStatus(raw: String?): ShowStatus? {
        val lower = raw?.lowercase().orEmpty()
        return when {
            lower.contains("completed") || lower.contains("finished") -> ShowStatus.Completed
            lower.contains("ongoing") || lower.contains("airing") || lower.contains("releasing") -> ShowStatus.Ongoing
            else -> null
        }
    }

    private fun parseQuality(raw: String?): Int {
        val digits = Regex("""(\d{3,4})""").find(raw.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()
        return when (digits) {
            2160 -> Qualities.P2160.value
            1440 -> Qualities.P1440.value
            1080 -> Qualities.P1080.value
            720 -> Qualities.P720.value
            480 -> Qualities.P480.value
            360 -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    // =========================================================================
    // DATA MODELS
    // =========================================================================

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SuggestResponse(
        val suggestions: List<SuggestItemDto>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SuggestItemDto(
        val slug: String? = null,
        val title: String? = null,
        val type: String? = null,
        val thumbnail: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnimeJsonLd(
        @JsonProperty("@type") val schemaType: String? = null,
        val name: String? = null,
        val description: String? = null,
        val image: String? = null,
        val thumbnailUrl: String? = null,
        val numberOfEpisodes: Int? = null,
        val genre: List<String>? = null,
        val datePublished: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class RscEpisodeDto(
        val id: String? = null,
        val number: Int? = null,
        val title: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WatchApiResponse(
        val ok: Boolean? = null,
        val sources: List<WatchSourceDto>? = null,
        val subtitleTracks: List<WatchSubtitleDto>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WatchSourceDto(
        val url: String? = null,
        val quality: String? = null,
        val server: String? = null,
        val type: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WatchSubtitleDto(
        val url: String? = null,
        val language: String? = null,
        val kind: String? = null,
    )
}
