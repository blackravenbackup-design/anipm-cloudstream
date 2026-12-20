package com.lagradost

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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

class ArrowTVProvider : MainAPI() {

    override var mainUrl = "https://arrowtv.net"
    override var name = "ArrowTV"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun webHeaders(): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Referer" to "$mainUrl/",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    )

    override val mainPage = mainPageOf(
        "" to "Trending",
        "/movies" to "Movies",
        "/tv" to "TV Shows",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val url = if (page <= 1) "$mainUrl${request.data}" else "$mainUrl${request.data}?page=$page"
        val res = app.get(url, headers = webHeaders())
        if (!res.isSuccessful) {
            return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
        }
        val items = parseCards(res.document)
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.size >= 15,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val res = app.get("$mainUrl/search?q=$encoded", headers = webHeaders())
        if (!res.isSuccessful) return emptyList()
        return parseCards(res.document)
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        val results = mutableListOf<SearchResponse>()

        doc.select("a[href^=/movie/], a[href^=/tv/]").forEach { el ->
            val href = el.attr("href").trim()
            val match = Regex("""^/(movie|tv)/(\d+)$""").find(href) ?: return@forEach
            val kind = match.groupValues[1]
            val id = match.groupValues[2]
            if (!seen.add("$kind/$id")) return@forEach

            val img = el.selectFirst("img")
            val title = el.attr("title").trim()
                .ifBlank { img?.attr("alt")?.trim().orEmpty() }
                .ifBlank { el.selectFirst("h3, h2, p, span")?.text()?.trim().orEmpty() }
                .ifBlank { el.text().trim() }
            if (title.isBlank()) return@forEach

            val poster = img?.attr("src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("srcset")?.split(",")?.lastOrNull()?.trim()?.split(" ")?.firstOrNull()
                    ?.takeIf { it.startsWith("http") }

            results.add(
                newMovieSearchResponse(
                    name = title,
                    url = "$mainUrl$href",
                    type = if (kind == "movie") TvType.Movie else TvType.TvSeries,
                ) {
                    this.posterUrl = poster
                },
            )
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val match = Regex("""/(movie|tv)/(\d+)""").find(url)
            ?: throw ErrorLoadingException("Invalid ArrowTV URL: $url")
        val kind = match.groupValues[1]
        val id = match.groupValues[2]

        val res = app.get("$mainUrl/$kind/$id", headers = webHeaders())
        if (!res.isSuccessful) throw ErrorLoadingException("Failed to load $kind/$id")
        val doc = res.document

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - ")?.trim()
            ?: "Title #$id"
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
            ?: doc.selectFirst("img[src*=image.tmdb.org]")?.attr("src")
        val plot = doc.selectFirst("meta[name=description], meta[property=og:description]")?.attr("content")?.trim()

        if (kind == "movie") {
            return newMovieLoadResponse(
                name = title,
                url = "$mainUrl/movie/$id",
                type = TvType.Movie,
                dataUrl = "$mainUrl/watch/movie/$id",
            ) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        val episodes = mutableListOf<Episode>()
        val html = doc.html()
        // Parse season/episode counts if embedded in Next.js flight data, or default to Season 1
        val epMatches = Regex("""/watch/tv/$id\?season=(\d+)&(?:amp;)?episode=(\d+)""").findAll(html).toList()
        if (epMatches.isNotEmpty()) {
            val seenEp = mutableSetOf<String>()
            for (m in epMatches) {
                val s = m.groupValues[1].toIntOrNull() ?: 1
                val e = m.groupValues[2].toIntOrNull() ?: 1
                if (!seenEp.add("$s-$e")) continue
                episodes.add(
                    newEpisode("$mainUrl/watch/tv/$id?season=$s&episode=$e") {
                        this.season = s
                        this.episode = e
                        this.name = "Episode $e"
                    },
                )
            }
        } else {
            val epCount = Regex(""""number_of_episodes":(\d+)""").find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(1, 100) ?: 24
            for (e in 1..epCount) {
                episodes.add(
                    newEpisode("$mainUrl/watch/tv/$id?season=1&episode=$e") {
                        this.season = 1
                        this.episode = e
                        this.name = "Episode $e"
                    },
                )
            }
        }

        return newTvSeriesLoadResponse(
            name = title,
            url = "$mainUrl/tv/$id",
            type = TvType.TvSeries,
            episodes = episodes,
        ) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val watchUrl = data.trim()
        val html = runCatching { app.get(watchUrl, headers = webHeaders()).text }.getOrNull().orEmpty()

        val embedUrls = Regex("""https?://player\.cinezo\.live/embed/[^"'\s<>\\]+""")
            .findAll(html)
            .map { it.value }
            .distinct()
            .toMutableList()

        if (embedUrls.isEmpty()) {
            val movieMatch = Regex("""/watch/movie/(\d+)""").find(watchUrl)
            val tvMatch = Regex("""/watch/tv/(\d+)\?season=(\d+)&episode=(\d+)""").find(watchUrl)
            if (movieMatch != null) {
                embedUrls.add("https://player.cinezo.live/embed/movie/${movieMatch.groupValues[1]}")
            } else if (tvMatch != null) {
                val (id, s, e) = tvMatch.destructured
                embedUrls.add("https://player.cinezo.live/embed/tv/$id/$s/$e")
            }
        }

        var found = false
        for (embedUrl in embedUrls) {
            var extracted = false
            try {
                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                    extracted = true
                    found = true
                    callback(link)
                }
            } catch (_: Exception) {}

            if (!extracted) {
                found = true
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name - Cinezo Player",
                        url = embedUrl,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf(
                            "Referer" to "$mainUrl/",
                            "User-Agent" to userAgent,
                        )
                    },
                )
            }
        }
        return found
    }
}
