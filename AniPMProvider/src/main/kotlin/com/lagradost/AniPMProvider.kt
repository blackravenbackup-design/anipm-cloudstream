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
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

class AniPMProvider : MainAPI() {

    // =========================================================================
    // EASY DOMAIN SETTING: If anipm.pk ever moves to a new website address,
    // just change the link inside the quotes below!
    // =========================================================================
    override var mainUrl = "https://anipm.pk"

    override var name = "AniPM"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
    )

    private val anilistApiUrl = "https://graphql.anilist.co"
    private val jsonMapper = jacksonObjectMapper()
    private val cloudflareKiller by lazy { CloudflareKiller() }

    private val desktopUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private fun siteHeaders(): Map<String, String> = mapOf(
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
        "User-Agent" to desktopUserAgent,
        "Accept" to "application/json, text/plain, */*",
    )

    override val mainPage = mainPageOf(
        "TRENDING_DESC" to "Trending Now",
        "POPULARITY_DESC" to "Popular Anime",
        "SCORE_DESC" to "Top Rated",
        "LATEST" to "Latest Episodes",
        "MOVIES" to "Anime Movies",
        "OVAS" to "OVAs & Specials",
        "GENRE:Action" to "Action",
        "GENRE:Adventure" to "Adventure",
        "GENRE:Comedy" to "Comedy",
        "GENRE:Drama" to "Drama",
        "GENRE:Fantasy" to "Fantasy",
        "GENRE:Romance" to "Romance",
        "GENRE:Sci-Fi" to "Sci-Fi",
    )

    // =========================================================================
    // 1. HOMEPAGE & FILTER CATEGORIES (AniList GraphQL + anipm.pk fallback)
    // =========================================================================
    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val key = request.data.ifBlank { "TRENDING_DESC" }

        if (key == "LATEST") {
            val latestJson = safeGetText("$mainUrl/api/anime/latest-episodes?page=$page")
            val latest = latestJson?.let { parseJson<AniPMBrowseDto>(it) }
            val items = latest?.items.orEmpty().mapNotNull { it.toSearchResponse() }
            return newHomePageResponse(
                list = HomePageList(name = request.name, list = items),
                hasNext = latest?.hasNextPage == true,
            )
        }

        val (query, variables) = when {
            key == "MOVIES" -> {
                val q = """
                    query (${'$'}page: Int) {
                        Page(page: ${'$'}page, perPage: 20) {
                            pageInfo { hasNextPage }
                            media(type: ANIME, format: MOVIE, sort: POPULARITY_DESC, isAdult: false) {
                                id
                                format
                                title { english romaji }
                                coverImage { extraLarge large }
                            }
                        }
                    }
                """.trimIndent()
                q to mapOf<String, Any>("page" to page)
            }
            key == "OVAS" -> {
                val q = """
                    query (${'$'}page: Int) {
                        Page(page: ${'$'}page, perPage: 20) {
                            pageInfo { hasNextPage }
                            media(type: ANIME, format_in: [OVA, ONA, SPECIAL], sort: POPULARITY_DESC, isAdult: false) {
                                id
                                format
                                title { english romaji }
                                coverImage { extraLarge large }
                            }
                        }
                    }
                """.trimIndent()
                q to mapOf<String, Any>("page" to page)
            }
            key.startsWith("GENRE:") -> {
                val genre = key.removePrefix("GENRE:")
                val q = """
                    query (${'$'}page: Int, ${'$'}genre: String) {
                        Page(page: ${'$'}page, perPage: 20) {
                            pageInfo { hasNextPage }
                            media(type: ANIME, genre: ${'$'}genre, sort: POPULARITY_DESC, isAdult: false) {
                                id
                                format
                                title { english romaji }
                                coverImage { extraLarge large }
                            }
                        }
                    }
                """.trimIndent()
                q to mapOf<String, Any>("page" to page, "genre" to genre)
            }
            else -> {
                val q = """
                    query (${'$'}page: Int, ${'$'}sort: [MediaSort]) {
                        Page(page: ${'$'}page, perPage: 20) {
                            pageInfo { hasNextPage }
                            media(type: ANIME, sort: ${'$'}sort, isAdult: false) {
                                id
                                format
                                title { english romaji }
                                coverImage { extraLarge large }
                            }
                        }
                    }
                """.trimIndent()
                q to mapOf<String, Any>("page" to page, "sort" to listOf(key))
            }
        }

        val response = queryAniList(query = query, variables = variables)
        val pageData = response?.data?.page
        val items = pageData?.media.orEmpty().mapNotNull { it.toSearchResponse() }
        if (items.isNotEmpty()) {
            return newHomePageResponse(
                list = HomePageList(
                    name = request.name,
                    list = items,
                ),
                hasNext = pageData?.pageInfo?.hasNextPage == true,
            )
        }

        // Fallback to anipm.pk browse API if AniList POST is unavailable
        val siteSort = when (key) {
            "POPULARITY_DESC", "SCORE_DESC" -> "popular"
            else -> "trending"
        }
        val formatParam = if (key == "MOVIES") "&format=Movie" else ""
        val browseJson = safeGetText("$mainUrl/api/anime/browse?sort=$siteSort&page=$page&limit=20$formatParam")
        val browse = browseJson?.let { parseJson<AniPMBrowseDto>(it) }
        val fallbackItems = browse?.items.orEmpty().mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = fallbackItems,
            ),
            hasNext = browse?.hasNextPage == true,
        )
    }

    // =========================================================================
    // 2. SEARCH (Powered by AniList GraphQL)
    // =========================================================================
    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val gql = """
            query (${'$'}search: String) {
                Page(page: 1, perPage: 25) {
                    media(type: ANIME, search: ${'$'}search, sort: SEARCH_MATCH, isAdult: false) {
                        id
                        format
                        title { english romaji }
                        coverImage { extraLarge large }
                    }
                }
            }
        """.trimIndent()

        val response = queryAniList(
            query = gql,
            variables = mapOf("search" to trimmed),
        )

        val anilistItems = response?.data?.page?.media.orEmpty().mapNotNull { it.toSearchResponse() }
        if (anilistItems.isNotEmpty()) return anilistItems

        // Fallback to anipm.pk search API
        val searchJson = safeGetText("$mainUrl/api/anime/search?q=${encode(trimmed)}") ?: return emptyList()
        val searchRes = parseJson<AniPMBrowseDto>(searchJson)
        return searchRes?.items.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    // =========================================================================
    // 3. ANIME DETAILS & EPISODES (AniList metadata + anipm.pk Sub/Dub)
    // =========================================================================
    override suspend fun load(url: String): LoadResponse {
        val anilistId = extractAniListId(url)
            ?: throw ErrorLoadingException("Could not read anime ID from link: $url")

        // Fetch full anime details + episodes from anipm.pk first (fast GET)
        val siteData = fetchAniPMDetails(anilistId)

        // Also fetch AniList metadata if needed (or as fallback)
        val media = if (siteData?.title.isNullOrBlank()) {
            val gql = """
                query (${'$'}id: Int) {
                    Media(id: ${'$'}id, type: ANIME) {
                        id
                        format
                        status
                        seasonYear
                        episodes
                        description(asHtml: false)
                        genres
                        title { english romaji }
                        coverImage { extraLarge large }
                        bannerImage
                        startDate { year }
                        nextAiringEpisode { episode }
                    }
                }
            """.trimIndent()
            queryAniList(query = gql, variables = mapOf("id" to anilistId))?.data?.media
        } else {
            null
        }

        val title = siteData?.title?.takeIf { it.isNotBlank() }
            ?: media?.title?.english?.takeIf { it.isNotBlank() }
            ?: media?.title?.romaji?.takeIf { it.isNotBlank() }
            ?: "Anime #$anilistId"

        val tvType = mapTvType(siteData?.type ?: media?.format)
        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()

        val siteEpisodes = siteData?.episodes.orEmpty()

        if (siteEpisodes.isNotEmpty()) {
            for (ep in siteEpisodes) {
                val rawNum = ep.number ?: continue
                val epLabel = formatEpNumber(rawNum)
                val epInt = rawNum.toInt()
                val defaultName = "Episode $epLabel"
                val cleanTitle = ep.title?.trim().orEmpty()
                val epName = if (cleanTitle.isNotEmpty() && !cleanTitle.equals(defaultName, ignoreCase = true)) {
                    "$defaultName: $cleanTitle"
                } else {
                    defaultName
                }

                val hasSub = ep.sub == true || ep.dub != true
                val hasDub = ep.dub == true

                if (hasSub) {
                    subEpisodes.add(
                        newEpisode("$mainUrl/watch/$anilistId/$epLabel/sub") {
                            this.name = epName
                            this.episode = epInt
                        },
                    )
                }
                if (hasDub) {
                    dubEpisodes.add(
                        newEpisode("$mainUrl/watch/$anilistId/$epLabel/dub") {
                            this.name = epName
                            this.episode = epInt
                        },
                    )
                }
            }
        } else if (media != null) {
            // Fallback: build episode list using AniList's episode count
            val totalEps = media.episodes
                ?: media.nextAiringEpisode?.episode?.minus(1)?.coerceAtLeast(1)
                ?: if (tvType == TvType.AnimeMovie) 1 else 0

            for (epNum in 1..totalEps) {
                subEpisodes.add(
                    newEpisode("$mainUrl/watch/$anilistId/$epNum/sub") {
                        this.name = if (tvType == TvType.AnimeMovie && totalEps == 1) {
                            "Full Movie"
                        } else {
                            "Episode $epNum"
                        }
                        this.episode = epNum
                    },
                )
            }
        }

        val cleanPlot = (siteData?.synopsis ?: media?.description)
            ?.replace(Regex("<[^>]+>"), "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val poster = absoluteUrl(siteData?.poster)
            ?: media?.coverImage?.extraLarge
            ?: media?.coverImage?.large

        return newAnimeLoadResponse(
            name = title,
            url = "$mainUrl/anime/ani/$anilistId",
            type = tvType,
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = absoluteUrl(siteData?.banner) ?: media?.bannerImage
            this.year = siteData?.year ?: media?.seasonYear ?: media?.startDate?.year
            this.plot = cleanPlot
            this.tags = (siteData?.genres ?: media?.genres)?.filter { it.isNotBlank() }
            this.showStatus = mapStatus(siteData?.status ?: media?.status)
            if (subEpisodes.isNotEmpty()) {
                addEpisodes(DubStatus.Subbed, subEpisodes)
            }
            if (dubEpisodes.isNotEmpty()) {
                addEpisodes(DubStatus.Dubbed, dubEpisodes)
            }
        }
    }

    // =========================================================================
    // 4. VIDEO LINKS (Connects episode to anipm.pk player / extractors)
    // =========================================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val watchMatch = Regex("""/watch/(\d+)/([^/]+)/([^/?#]+)""").find(data)
        val anilistId: String
        val epLabel: String
        val preferredLang: String
        if (watchMatch != null) {
            anilistId = watchMatch.groupValues[1]
            epLabel = watchMatch.groupValues[2]
            preferredLang = watchMatch.groupValues[3].lowercase()
        } else {
            val parts = data.split("|")
            if (parts.size < 2) return false
            anilistId = parts[0].trim()
            epLabel = parts[1].trim()
            preferredLang = parts.getOrNull(2)?.trim()?.lowercase() ?: "sub"
        }

        val bootstrapUrl =
            "$mainUrl/api/anime/playback-bootstrap/anilist/${encode(anilistId)}?ep=${encode(epLabel)}&lang=${encode(preferredLang)}"

        val bootstrapJson = safeGetText(bootstrapUrl) ?: return false
        val bootstrap = parseJson<PlaybackBootstrapResponse>(bootstrapJson) ?: return false

        val selection = bootstrap.settlarSelection?.takeIf { it.isNotBlank() } ?: return false
        val pkg = bootstrap.anipmPackages?.episodes?.get(epLabel)

        val channels = buildList {
            if (preferredLang == "dub") {
                if (bootstrap.availability?.dub == true) {
                    add("dub" to "Dub (Soft)")
                    if (pkg?.dubhard == true) add("dubhard" to "Dub (Hard)")
                }
                if (bootstrap.availability?.sub == true) {
                    add("sub" to "Sub (Soft)")
                    if (pkg?.subhard == true) add("subhard" to "Sub (Hard)")
                }
            } else {
                if (bootstrap.availability?.sub == true) {
                    add("sub" to "Sub (Soft)")
                    if (pkg?.subhard == true) add("subhard" to "Sub (Hard)")
                }
                if (bootstrap.availability?.dub == true) {
                    add("dub" to "Dub (Soft)")
                    if (pkg?.dubhard == true) add("dubhard" to "Dub (Hard)")
                }
            }
            if (isEmpty()) {
                add(preferredLang to preferredLang.replaceFirstChar { it.uppercase() })
            }
        }

        var foundAny = false

        // 1. Try Beta Server direct multi-audio M3U8 first (fast, no embed needed)
        if (emitBetaServer(anilistId, epLabel, callback)) {
            foundAny = true
        }

        // 2. Try Settlar channels (resolves embed.settlar.io/api/embed/session -> M3U8 + subtitles)
        for ((channel, label) in channels) {
            val sessionUrl = "$mainUrl/api/anime/settlar/session" +
                "?selection=${encode(selection)}" +
                "&provider=anipm" +
                "&ep=${encode(epLabel)}" +
                "&channel=${encode(channel)}" +
                "&telemetry=0"

            val sessionJson = safeGetText(sessionUrl) ?: continue
            val session = parseJson<SettlarSessionResponse>(sessionJson) ?: continue
            val embedUrl = session.embedUrl?.takeIf { it.isNotBlank() } ?: continue

            val resolved = resolveSettlarEmbed(embedUrl)
            val resolvedSource = resolved?.source?.takeIf { it.startsWith("http") }
            if (resolvedSource != null) {
                foundAny = true
                val settlarHeaders = mapOf(
                    "Referer" to "https://embed.settlar.io/",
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
                    streamUrl = resolvedSource,
                    label = "$name - $label",
                    refererUrl = "https://embed.settlar.io/",
                    callback = callback,
                )
                continue
            }

            if (isDirectStream(embedUrl)) {
                foundAny = true
                emitDirectStream(
                    streamUrl = embedUrl,
                    label = "$name - $label",
                    refererUrl = "$mainUrl/",
                    callback = callback,
                )
            } else {
                var extracted = false
                try {
                    loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                        extracted = true
                        foundAny = true
                        callback(link)
                    }
                } catch (_: Exception) {
                    // Ignore extractor errors and try fallback below
                }

                if (!extracted) {
                    foundAny = true
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name - $label",
                            url = embedUrl,
                            type = ExtractorLinkType.VIDEO,
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                            this.headers = mapOf(
                                "Referer" to "$mainUrl/",
                                "User-Agent" to desktopUserAgent,
                            )
                        },
                    )
                }
            }
        }

        // 3. Try MegaPlay backup via CloudStream's built-in extractors
        try {
            val backupUrl = "https://megaplay.buzz/stream/ani/$anilistId/$epLabel/$preferredLang"
            loadExtractor(backupUrl, "$mainUrl/", subtitleCallback) { link ->
                foundAny = true
                callback(link)
            }
        } catch (_: Exception) {
            // Ignore backup extractor errors
        }

        return foundAny
    }

    // =========================================================================
    // HELPERS: Cloudflare fallback, AniList GraphQL, JSON parsing, Mapping
    // =========================================================================

    /**
     * Fetches a URL using a fast plain request first.
     * If the site responds with Cloudflare's 403 or 503 block, retries with CloudflareKiller.
     */
    private suspend fun safeGetText(url: String): String? {
        return try {
            val headers = siteHeaders()
            var response: NiceResponse = app.get(url, headers = headers)
            if (response.code == 403 || response.code == 503) {
                response = app.get(url, headers = headers, interceptor = cloudflareKiller)
            }
            if (response.isSuccessful) response.text else null
        } catch (_: Exception) {
            try {
                val fallback = app.get(url, headers = siteHeaders(), interceptor = cloudflareKiller)
                if (fallback.isSuccessful) fallback.text else null
            } catch (_: Exception) {
                null
            }
        }
    }

    private suspend fun queryAniList(
        query: String,
        variables: Map<String, Any>,
    ): AniListGraphQLResponse? {
        return try {
            val bodyJson = jsonMapper.writeValueAsString(
                mapOf(
                    "query" to query,
                    "variables" to variables,
                ),
            )
            val requestBody = bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType())
            val response = app.post(
                url = anilistApiUrl,
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                ),
                requestBody = requestBody,
            )
            if (!response.isSuccessful) return null
            parseJson<AniListGraphQLResponse>(response.text)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchAniPMDetails(anilistId: Int): AniPMAnimeDto? {
        val text = safeGetText("$mainUrl/api/anime/ani/$anilistId") ?: return null
        return parseJson<AniPMAnimeDto>(text)
    }

    private inline fun <reified T> parseJson(raw: String): T? {
        return try {
            jsonMapper.readValue<T>(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun AniListMedia.toSearchResponse(): SearchResponse? {
        val mediaId = id ?: return null
        val displayTitle = title?.english?.takeIf { it.isNotBlank() }
            ?: title?.romaji?.takeIf { it.isNotBlank() }
            ?: return null

        return newAnimeSearchResponse(
            name = displayTitle,
            url = "$mainUrl/anime/ani/$mediaId",
            type = mapTvType(format),
        ) {
            this.posterUrl = coverImage?.extraLarge ?: coverImage?.large
        }
    }

    private fun AniPMBrowseItemDto.toSearchResponse(): SearchResponse? {
        val aniId = anilistId?.toIntOrNull() ?: id ?: return null
        val displayTitle = title?.takeIf { it.isNotBlank() } ?: return null
        return newAnimeSearchResponse(
            name = displayTitle,
            url = "$mainUrl/anime/ani/$aniId",
            type = mapTvType(type),
        ) {
            this.posterUrl = absoluteUrl(poster)
        }
    }

    private fun absoluteUrl(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return if (path.startsWith("http")) path else "$mainUrl${if (path.startsWith("/")) "" else "/"}$path"
    }

    private fun extractAniListId(url: String): Int? {
        val cleaned = url.trim()
        val match = Regex("""(?:anilist\.co/anime/|/anime/ani/|anilist:)(\d+)""").find(cleaned)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""(\d+)$""").find(cleaned)?.groupValues?.getOrNull(1)?.toIntOrNull()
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
        return when (status?.uppercase()) {
            "FINISHED" -> ShowStatus.Completed
            "RELEASING" -> ShowStatus.Ongoing
            else -> null
        }
    }

    private fun formatEpNumber(value: Double): String {
        return if (value % 1.0 == 0.0) {
            value.toInt().toString()
        } else {
            value.toString()
        }
    }

    private fun isDirectStream(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains(".mp4")
    }

    private suspend fun emitDirectStream(
        streamUrl: String,
        label: String,
        refererUrl: String = "$mainUrl/",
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

    private suspend fun resolveSettlarEmbed(embedUrl: String): SettlarStreamResponse? {
        val token = Regex("""t=([^&]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return null
        val apiUrl = "https://embed.settlar.io/api/embed/session?t=$token"
        return try {
            val headers = mapOf(
                "User-Agent" to desktopUserAgent,
                "Accept" to "application/json",
                "Referer" to "https://embed.settlar.io/embed/v1",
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
        anilistId: String,
        epLabel: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val epNum = epLabel.toDoubleOrNull()?.toInt() ?: return false
        val infoJson = safeGetText("$mainUrl/api/anime/beta-server/$anilistId") ?: return false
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

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    // =========================================================================
    // DATA MODELS (Safe JSON mapping with unknown fields ignored)
    // =========================================================================

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListGraphQLResponse(
        val data: AniListData? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListData(
        @JsonProperty("Page") val page: AniListPage? = null,
        @JsonProperty("Media") val media: AniListMedia? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListPage(
        val pageInfo: AniListPageInfo? = null,
        val media: List<AniListMedia>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListPageInfo(
        val hasNextPage: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListMedia(
        val id: Int? = null,
        val format: String? = null,
        val status: String? = null,
        val seasonYear: Int? = null,
        val episodes: Int? = null,
        val description: String? = null,
        val genres: List<String>? = null,
        val title: AniListTitle? = null,
        val coverImage: AniListCover? = null,
        val bannerImage: String? = null,
        val startDate: AniListDate? = null,
        val nextAiringEpisode: AniListAiring? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListTitle(
        val english: String? = null,
        val romaji: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListCover(
        val extraLarge: String? = null,
        val large: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListDate(
        val year: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniListAiring(
        val episode: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPMBrowseDto(
        val items: List<AniPMBrowseItemDto>? = null,
        val hasNextPage: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPMBrowseItemDto(
        val id: Int? = null,
        val anilistId: String? = null,
        val title: String? = null,
        val poster: String? = null,
        val type: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPMAnimeDto(
        val title: String? = null,
        val poster: String? = null,
        val banner: String? = null,
        val synopsis: String? = null,
        val status: String? = null,
        val type: String? = null,
        val year: Int? = null,
        val genres: List<String>? = null,
        val episodes: List<AniPMEpisodeDto>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AniPMEpisodeDto(
        val number: Double? = null,
        val title: String? = null,
        val sub: Boolean? = null,
        val dub: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlaybackBootstrapResponse(
        val settlarSelection: String? = null,
        val availability: AvailabilityDto? = null,
        val anipmPackages: AnipmPackagesDto? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AvailabilityDto(
        val sub: Boolean? = null,
        val dub: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnipmPackagesDto(
        val episodes: Map<String, EpisodePackageDto>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodePackageDto(
        val subhard: Boolean? = null,
        val dubhard: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SettlarSessionResponse(
        val embedUrl: String? = null,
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
