package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import org.jsoup.Jsoup
import java.net.URLEncoder

class TwoDhiveProvider : MainAPI() {

    override var mainUrl = "https://2dhive.com"
    override var name = "2Dhive"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
    )

    private val aniPmOrigin = "https://ani.pm"
    private val settlarOrigin = "https://embed.settlar.io"
    private val jsonMapper = jacksonObjectMapper()
    private val cloudflareKiller by lazy { CloudflareKiller() }

    private val desktopUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun siteHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "Referer" to referer,
        "User-Agent" to desktopUserAgent,
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
    )

    override val mainPage = mainPageOf(
        "/?list=latest" to "Latest Episodes",
        "/?list=top" to "Top Rated",
        "/?list=completed" to "Completed",
        "/genre?id=2&name=Action" to "Action",
        "/genre?id=4&name=Adventure" to "Adventure",
        "/genre?id=1&name=Comedy" to "Comedy",
        "/genre?id=5&name=Drama" to "Drama",
        "/genre?id=3&name=Fantasy" to "Fantasy",
        "/genre?id=13&name=Mystery" to "Mystery",
        "/genre?id=16&name=Psychological" to "Psychological",
        "/genre?id=8&name=Romance" to "Romance",
        "/genre?id=6&name=Sci-Fi" to "Sci-Fi",
        "/genre?id=7&name=Slice%20of%20Life" to "Slice of Life",
        "/genre?id=14&name=Sports" to "Sports",
        "/genre?id=9&name=Supernatural" to "Supernatural",
        "/genre?id=11&name=Mecha" to "Mecha",
        "/genre?id=15&name=Music" to "Music",
    )

    // =========================================================================
    // 1. HOMEPAGE & GENRE LISTINGS (SSR HTML)
    // =========================================================================
    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val isLatest = request.data == "/?list=latest"
        if (isLatest && page > 1) {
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
        val seenIds = mutableSetOf<Int>()
        val items = mutableListOf<SearchResponse>()

        for (card in doc.select("article.lazy-card")) {
            val anchor = card.selectFirst("a[href]") ?: continue
            val href = anchor.attr("href")
            val malId = extractMalId(href) ?: continue
            if (!seenIds.add(malId)) continue

            val img = card.selectFirst("img")
            val title = card.selectFirst("h2")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val poster = img?.attr("src")?.takeIf { it.isNotBlank() }
            val badgeText = card.selectFirst("span.right-2.top-2")?.text()?.trim()

            items.add(
                newAnimeSearchResponse(
                    name = title,
                    url = "$mainUrl/anime?anime=$malId",
                    type = mapTvType(badgeText),
                ) {
                    this.posterUrl = poster
                },
            )
        }

        val hasNext = if (isLatest) {
            false
        } else {
            doc.selectFirst("a[href*='page=${page + 1}']") != null || items.size >= 24
        }

        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items),
            hasNext = hasNext,
        )
    }

    // =========================================================================
    // 2. SEARCH (/api/search?q=...)
    // =========================================================================
    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val json = safeGetText("$mainUrl/api/search?q=${encode(trimmed)}") ?: return emptyList()
        val response = parseJson<SearchApiResponse>(json) ?: return emptyList()

        return response.results.orEmpty().mapNotNull { item ->
            val malId = item.id ?: return@mapNotNull null
            val title = item.englishTitle?.takeIf { it.isNotBlank() }
                ?: item.title?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            newAnimeSearchResponse(
                name = title,
                url = "$mainUrl/anime?anime=$malId",
                type = mapTvType(item.type),
            ) {
                this.posterUrl = item.coverImageUrl?.takeIf { it.isNotBlank() }
                    ?: item.imageUrl?.takeIf { it.isNotBlank() }
                    ?: item.smallImageUrl?.takeIf { it.isNotBlank() }
            }
        }
    }

    // =========================================================================
    // 3. ANIME DETAILS & EPISODES (/api/anime/summary & /api/anime/episodes)
    // =========================================================================
    override suspend fun load(url: String): LoadResponse {
        val malId = extractMalId(url)
            ?: throw ErrorLoadingException("Could not read MAL ID from link: $url")

        val summary = safeGetText("$mainUrl/api/anime/summary?malId=$malId")
            ?.let { parseJson<SummaryApiResponse>(it)?.anime }

        val liveEpisodeCount = safeGetText("$mainUrl/api/anime/episodes?id=$malId")
            ?.let { parseJson<EpisodesApiResponse>(it)?.episodes }

        var title = summary?.englishTitle?.takeIf { it.isNotBlank() }
            ?: summary?.title?.takeIf { it.isNotBlank() }
        var poster = summary?.coverImageUrl?.takeIf { it.isNotBlank() }
            ?: summary?.imageUrl?.takeIf { it.isNotBlank() }
        var plot = summary?.synopsis?.replace(Regex("<[^>]+>"), "")?.trim()?.takeIf { it.isNotBlank() }

        if (title.isNullOrBlank()) {
            val html = safeGetText("$mainUrl/anime?anime=$malId")
            if (!html.isNullOrBlank()) {
                val doc = Jsoup.parse(html, mainUrl)
                title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
                    ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
                if (poster.isNullOrBlank()) {
                    poster = doc.selectFirst("meta[property='og:image']")?.attr("content")?.takeIf { it.isNotBlank() }
                }
                if (plot.isNullOrBlank()) {
                    plot = doc.selectFirst("meta[name='description']")?.attr("content")?.trim()
                }
            }
        }

        val finalTitle = title ?: "Anime #$malId"
        val tvType = mapTvType(summary?.type)
        val totalEpisodes = liveEpisodeCount?.takeIf { it > 0 }
            ?: summary?.episodes?.takeIf { it > 0 }
            ?: if (tvType == TvType.AnimeMovie) 1 else 0

        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()

        for (epNum in 1..totalEpisodes) {
            val epLabel = if (tvType == TvType.AnimeMovie && totalEpisodes == 1) {
                "Full Movie"
            } else {
                "Episode $epNum"
            }
            subEpisodes.add(
                newEpisode("$mainUrl/episode?anime=$malId&ep_num=$epNum&lang=sub") {
                    this.name = epLabel
                    this.episode = epNum
                },
            )
            dubEpisodes.add(
                newEpisode("$mainUrl/episode?anime=$malId&ep_num=$epNum&lang=dub") {
                    this.name = epLabel
                    this.episode = epNum
                },
            )
        }

        return newAnimeLoadResponse(
            name = finalTitle,
            url = "$mainUrl/anime?anime=$malId",
            type = tvType,
        ) {
            this.posterUrl = poster
            this.year = summary?.year
            this.plot = plot
            this.tags = summary?.genres?.filter { it.isNotBlank() }
            this.showStatus = mapStatus(summary?.status)
            if (subEpisodes.isNotEmpty()) {
                addEpisodes(DubStatus.Subbed, subEpisodes)
            }
            if (dubEpisodes.isNotEmpty()) {
                addEpisodes(DubStatus.Dubbed, dubEpisodes)
            }
        }
    }

    // =========================================================================
    // 4. VIDEO LINKS (PM.ANIME/Settlar + Beta Server + MegaPlay fallback)
    // =========================================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val malId = extractMalId(data) ?: return false
        val epNum = Regex("""[?&]ep_num=(\d+)""").find(data)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val preferredLang = Regex("""[?&]lang=(sub|dub)""", RegexOption.IGNORE_CASE)
            .find(data)?.groupValues?.getOrNull(1)?.lowercase() ?: "sub"

        var foundAny = false

        // 1. PM.ANIME embed (same server 2dhive offers as "PM.ANIME")
        val aniPmEmbedUrl = "$aniPmOrigin/embed/mal/$malId/$epNum/$preferredLang"
        val embedHtml = safeGetText(aniPmEmbedUrl, referer = "$mainUrl/")
        val embedConfig = embedHtml?.let { parseAniPmEmbedConfig(it) }
        val anilistId = embedConfig?.title?.anilistId
        val nonce = embedConfig?.nonce?.takeIf { it.isNotBlank() }

        // 1a. Beta Server direct multi-audio HLS
        if (anilistId != null && emitBetaServer(anilistId, epNum, callback)) {
            foundAny = true
        }

        // 1b. Settlar partner session (resolves direct M3U8 + subtitles)
        if (anilistId != null && nonce != null) {
            val tried = mutableSetOf<String>()
            val queue = ArrayDeque<Triple<String, Int, String>>()
            queue.add(
                Triple(
                    preferredLang,
                    0,
                    if (preferredLang == "dub") "Dub (Soft)" else "Sub (Soft)",
                ),
            )
            var discoveredExtras = false

            while (queue.isNotEmpty()) {
                val (langCode, hardsub, label) = queue.removeFirst()
                val key = "$langCode:$hardsub"
                if (!tried.add(key)) continue

                val sessionUrl = "$aniPmOrigin/api/partner/v1/session" +
                    "?n=${encode(nonce)}" +
                    "&id=$anilistId" +
                    "&adult=1" +
                    "&ep=$epNum" +
                    "&lang=$langCode" +
                    "&hardsub=$hardsub" +
                    "&site=2dhive.com"

                val sessionJson = safeGetText(sessionUrl, referer = aniPmEmbedUrl) ?: continue
                val session = parseJson<AniPmPartnerSession>(sessionJson) ?: continue

                if (!discoveredExtras) {
                    discoveredExtras = true
                    val avail = session.availability
                    if (preferredLang == "dub") {
                        if (avail?.dubHard == true) queue.add(Triple("dub", 1, "Dub (Hard)"))
                        if (avail?.sub == true) queue.add(Triple("sub", 0, "Sub (Soft)"))
                        if (avail?.subHard == true) queue.add(Triple("sub", 1, "Sub (Hard)"))
                    } else {
                        if (avail?.subHard == true) queue.add(Triple("sub", 1, "Sub (Hard)"))
                        if (avail?.dub == true) queue.add(Triple("dub", 0, "Dub (Soft)"))
                        if (avail?.dubHard == true) queue.add(Triple("dub", 1, "Dub (Hard)"))
                    }
                }

                val settlarEmbedUrl = session.embedUrl?.takeIf { it.isNotBlank() } ?: continue
                val resolved = resolveSettlarEmbed(settlarEmbedUrl) ?: continue
                val streamUrl = resolved.source?.takeIf { it.startsWith("http") } ?: continue

                foundAny = true
                val settlarHeaders = mapOf(
                    "Referer" to "$settlarOrigin/",
                    "User-Agent" to desktopUserAgent,
                )
                resolved.subtitles.orEmpty().forEach { sub ->
                    val subUrl = sub.url?.takeIf { it.startsWith("http") } ?: return@forEach
                    try {
                        subtitleCallback(
                            newSubtitleFile(sub.label ?: "English", subUrl) {
                                this.headers = settlarHeaders
                            },
                        )
                    } catch (_: Exception) {}
                }
                emitDirectStream(
                    streamUrl = streamUrl,
                    label = "$name - $label",
                    refererUrl = "$settlarOrigin/",
                    callback = callback,
                )
            }
        }

        // 2. MegaPlay backup via CloudStream's built-in extractors
        try {
            val megaPlayUrl = "https://megaplay.buzz/stream/mal/$malId/$epNum/$preferredLang"
            loadExtractor(megaPlayUrl, "$mainUrl/", subtitleCallback) { link ->
                foundAny = true
                callback(link)
            }
        } catch (_: Exception) {
            // Ignore backup extractor errors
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

    private fun parseAniPmEmbedConfig(html: String): AniPmEmbedConfig? {
        val raw = Regex("""id="anipm-embed-config"[^>]*>([\s\S]*?)</script>""")
            .find(html)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return parseJson<AniPmEmbedConfig>(raw)
    }

    private suspend fun resolveSettlarEmbed(embedUrl: String): SettlarStreamResponse? {
        val token = Regex("""t=([^&]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return null
        val apiUrl = "$settlarOrigin/api/embed/session?t=$token"
        return try {
            val headers = mapOf(
                "User-Agent" to desktopUserAgent,
                "Accept" to "application/json",
                "Referer" to "$settlarOrigin/embed/v1",
            )
            var res = app.get(apiUrl, headers = headers)
            if (res.code == 403 || res.code == 503) {
                res = app.get(apiUrl, headers = headers, interceptor = cloudflareKiller)
            }
            if (res.isSuccessful) parseJson<SettlarStreamResponse>(res.text) else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun emitBetaServer(
        anilistId: Int,
        epNum: Int,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val infoJson = safeGetText(
            "$aniPmOrigin/api/anime/beta-server/$anilistId",
            referer = "$aniPmOrigin/",
        ) ?: return false
        val info = parseJson<BetaServerResponse>(infoJson) ?: return false
        if (info.available != true) return false
        if (epNum !in info.episodes.orEmpty()) return false

        val watchPath = info.path?.removePrefix("/watch/")?.takeIf { it.isNotBlank() } ?: return false
        val split = watchPath.lastIndexOf('-')
        if (split <= 0) return false
        val origin = info.origin?.removeSuffix("/")?.takeIf { it.isNotBlank() } ?: return false
        val slug = watchPath.substring(0, split)
        val betaId = watchPath.substring(split + 1)
        val masterUrl = "$origin/hls/$betaId-$slug/E${"%04d".format(epNum)}/master.m3u8"

        val headers = mapOf(
            "User-Agent" to desktopUserAgent,
            "Accept" to "*/*",
            "Referer" to "$origin/",
        )
        val verified = try {
            val res = app.get(masterUrl, headers = headers)
            res.code == 200 && res.text.startsWith("#EXTM3U")
        } catch (_: Exception) {
            false
        }
        if (!verified) return false

        emitDirectStream(
            streamUrl = masterUrl,
            label = "$name - Multi Audio (HLS)",
            refererUrl = "$origin/",
            callback = callback,
        )
        return true
    }

    private suspend fun emitDirectStream(
        streamUrl: String,
        label: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
        callback(
            newExtractorLink(
                source = name,
                name = label,
                url = streamUrl,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
            ) {
                this.referer = refererUrl
                this.quality = Qualities.Unknown.value
                this.headers = mapOf(
                    "Referer" to refererUrl,
                    "User-Agent" to desktopUserAgent,
                )
            },
        )
    }

    private inline fun <reified T> parseJson(raw: String): T? {
        return try {
            jsonMapper.readValue<T>(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractMalId(url: String): Int? {
        val cleaned = url.trim()
        return Regex("""[?&](?:anime|malId|id)=(\d+)""").find(cleaned)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""/(\d+)(?:[/?#]|$)""").find(cleaned)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: cleaned.toIntOrNull()
    }

    private fun mapTvType(format: String?): TvType {
        return when (format?.uppercase()) {
            "MOVIE" -> TvType.AnimeMovie
            "OVA", "ONA", "SPECIAL" -> TvType.OVA
            else -> TvType.Anime
        }
    }

    private fun mapStatus(status: String?): ShowStatus? {
        val lower = status?.lowercase().orEmpty()
        return when {
            lower.contains("finished") || lower.contains("completed") -> ShowStatus.Completed
            lower.contains("airing") || lower.contains("releasing") || lower.contains("ongoing") -> ShowStatus.Ongoing
            else -> null
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    // =========================================================================
    // DATA MODELS
    // =========================================================================

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchApiResponse(
        val results: List<SearchItemDto>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchItemDto(
        val id: Int? = null,
        val title: String? = null,
        val englishTitle: String? = null,
        val imageUrl: String? = null,
        val coverImageUrl: String? = null,
        val smallImageUrl: String? = null,
        val type: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SummaryApiResponse(
        val anime: SummaryAnimeDto? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SummaryAnimeDto(
        val id: Int? = null,
        val title: String? = null,
        val englishTitle: String? = null,
        val imageUrl: String? = null,
        val coverImageUrl: String? = null,
        val episodes: Int? = null,
        val type: String? = null,
        val status: String? = null,
        val synopsis: String? = null,
        val genres: List<String>? = null,
        val year: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodesApiResponse(
        val episodes: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPmEmbedConfig(
        val nonce: String? = null,
        val title: AniPmEmbedTitle? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPmEmbedTitle(
        val anilistId: Int? = null,
        val malId: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPmPartnerSession(
        val embedUrl: String? = null,
        val availability: AniPmAvailability? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPmAvailability(
        val sub: Boolean? = null,
        val dub: Boolean? = null,
        val subHard: Boolean? = null,
        val dubHard: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SettlarStreamResponse(
        val source: String? = null,
        val subtitles: List<SettlarSubtitleDto>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SettlarSubtitleDto(
        val label: String? = null,
        val url: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BetaServerResponse(
        val available: Boolean? = null,
        val origin: String? = null,
        val path: String? = null,
        val episodes: List<Int>? = null,
    )
}
