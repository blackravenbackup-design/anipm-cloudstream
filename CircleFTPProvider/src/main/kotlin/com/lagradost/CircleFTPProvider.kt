package com.lagradost

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

class CircleFTPProvider : MainAPI() {

    override var mainUrl = "http://new.circleftp.net"
    private val apiUrl = "http://new.circleftp.net:5000/api"
    private val uploadsUrl = "http://new.circleftp.net:5000/uploads"

    override var name = "CircleFTP"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.Movie,
        TvType.TvSeries,
    )

    private val mapper = jacksonObjectMapper()

    private fun apiHeaders(): Map<String, String> = mapOf(
        "Referer" to "$mainUrl/",
        "Accept" to "application/json",
    )

    override val mainPage = mainPageOf(
        "21" to "Anime Series",
        "1" to "Animation Movies",
        "20" to "Animation Dubbed Movies",
        "6" to "English Movies",
        "9" to "TV Series",
        "22" to "Dubbed TV Series",
        "0" to "Latest Uploads",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val catParam = if (request.data != "0") "&category=${request.data}" else ""
        val url = "$apiUrl/posts?limit=30&page=$page$catParam"
        val res = app.get(url, headers = apiHeaders())
        if (!res.isSuccessful) {
            return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
        }
        val parsed = runCatching { mapper.readValue<CirclePostsDto>(res.text) }.getOrNull()
        val items = parsed?.posts.orEmpty().mapNotNull { it.toSearchResponse() }
        val hasNext = (parsed?.pagination?.active ?: 1) < (parsed?.pagination?.pages ?: 1)
        return newHomePageResponse(HomePageList(request.name, items), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val res = app.get("$apiUrl/posts?searchTerm=$encoded&limit=30&page=1", headers = apiHeaders())
        if (!res.isSuccessful) return emptyList()
        val parsed = runCatching { mapper.readValue<CirclePostsDto>(res.text) }.getOrNull()
        return parsed?.posts.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val id = Regex("""(\d+)$""").find(url.trim())?.groupValues?.getOrNull(1)
            ?: throw ErrorLoadingException("Invalid CircleFTP URL: $url")

        val res = app.get("$apiUrl/posts/$id", headers = apiHeaders())
        if (!res.isSuccessful) throw ErrorLoadingException("Failed to load post $id")
        val post = runCatching { mapper.readValue<CirclePostDetailDto>(res.text) }.getOrNull()
            ?: throw ErrorLoadingException("Failed to parse post $id")

        val displayTitle = cleanTitle(post.name?.ifBlank { post.title.orEmpty() } ?: post.title.orEmpty())
            .ifBlank { "Item #$id" }
        val poster = coverUrl(post.image ?: post.imageSm)
        val tags = post.categories?.mapNotNull { it.name?.takeIf(String::isNotBlank) }
        val yearInt = post.year?.toIntOrNull()
        val plotText = buildString {
            if (!post.quality.isNullOrBlank()) append("Quality: ${post.quality}\n")
            if (!post.tags.isNullOrBlank()) append("Tags: ${post.tags}")
        }.trim().ifBlank { null }

        val content = post.content
        if (post.type == "singleVideo" || (content != null && content.isTextual)) {
            val link = content?.asText()?.takeIf { it.startsWith("http") }
                ?: throw ErrorLoadingException("Missing video URL for $displayTitle")
            return newMovieLoadResponse(
                name = displayTitle,
                url = "$mainUrl/content/$id",
                type = TvType.Movie,
                dataUrl = link,
            ) {
                this.posterUrl = poster
                this.year = yearInt
                this.tags = tags
                this.plot = plotText
            }
        }

        val episodes = mutableListOf<Episode>()
        val seasonNodes: List<JsonNode> = when {
            content == null || content.isNull -> emptyList()
            content.isObject -> listOf(content)
            content.isArray -> content.toList()
            else -> emptyList()
        }

        var epCounter = 1
        for ((sIdx, seasonNode) in seasonNodes.withIndex()) {
            val seasonNum = sIdx + 1
            val seasonName = seasonNode.get("seasonName")?.asText()?.trim().orEmpty()
            val epArray = seasonNode.get("episodes") ?: continue
            if (!epArray.isArray) continue
            for (epNode in epArray) {
                val link = epNode.get("link")?.asText()?.takeIf { it.startsWith("http") } ?: continue
                val epTitle = epNode.get("title")?.asText()?.trim().orEmpty()
                    .ifBlank { if (seasonName.isNotBlank()) "$seasonName Episode $epCounter" else "Episode $epCounter" }
                val epNum = Regex("""[Ee](\d+)""").find(epTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: epCounter
                episodes.add(
                    newEpisode(link) {
                        this.name = cleanTitle(epTitle)
                        this.season = seasonNum
                        this.episode = epNum
                    },
                )
                epCounter++
            }
        }

        return newTvSeriesLoadResponse(
            name = displayTitle,
            url = "$mainUrl/content/$id",
            type = TvType.Anime,
            episodes = episodes,
        ) {
            this.posterUrl = poster
            this.year = yearInt
            this.tags = tags
            this.plot = plotText
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val streamUrl = data.trim()
        if (!streamUrl.startsWith("http")) return false

        val quality = Regex("""(\d{3,4}p)""").find(streamUrl)?.groupValues?.getOrNull(1)
        val qValue = when (quality) {
            "2160p" -> Qualities.P2160.value
            "1080p" -> Qualities.P1080.value
            "720p" -> Qualities.P720.value
            "480p" -> Qualities.P480.value
            "360p" -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }

        callback(
            newExtractorLink(
                source = name,
                name = if (quality != null) "$name - $quality" else "$name - Direct",
                url = streamUrl,
                type = ExtractorLinkType.VIDEO,
            ) {
                this.referer = "$mainUrl/"
                this.quality = qValue
            },
        )
        return true
    }

    private fun CirclePostDto.toSearchResponse(): SearchResponse? {
        val display = cleanTitle(name?.ifBlank { title.orEmpty() } ?: title.orEmpty())
        if (display.isBlank()) return null
        val tvType = if (type == "singleVideo") TvType.Movie else TvType.Anime
        return newAnimeSearchResponse(
            name = display,
            url = "$mainUrl/content/$id",
            type = tvType,
        ) {
            this.posterUrl = coverUrl(image ?: imageSm)
        }
    }

    private fun coverUrl(filename: String?): String? {
        if (filename.isNullOrBlank()) return null
        return if (filename.startsWith("http")) filename else "$uploadsUrl/$filename"
    }

    private fun cleanTitle(raw: String): String = raw
        .replace("& 038;", "&")
        .replace("&amp;", "&")
        .trim()

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class CirclePostsDto(
        val posts: List<CirclePostDto>? = null,
        val pagination: CirclePaginationDto? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class CirclePaginationDto(
        val active: Int? = null,
        val pages: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class CirclePostDto(
        val id: Long = 0,
        val name: String? = null,
        val title: String? = null,
        val type: String? = null,
        val image: String? = null,
        val imageSm: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class CirclePostDetailDto(
        val id: Long = 0,
        val name: String? = null,
        val title: String? = null,
        val type: String? = null,
        val image: String? = null,
        val imageSm: String? = null,
        val year: String? = null,
        val quality: String? = null,
        val tags: String? = null,
        val content: JsonNode? = null,
        val categories: List<CircleCategoryDto>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class CircleCategoryDto(
        val name: String? = null,
    )
}
