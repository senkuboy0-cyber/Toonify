package com.anidisk

import com.fasterxml.jackson.annotation.JsonProperty
import com.google.gson.Gson
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder

// ===========================================================================
// Models - api.deadbase.host/api/v1/public (the JSON backend of anidisk.org)
// ===========================================================================

// GET /anime?{q,type,language,sort,page} -> { data: [...], page, limit, count }
private data class AnimeListResponse(
    val data: List<AnimeCard>? = null,
    val page: Int? = null,
    val limit: Int? = null,
    val count: Int? = null,
)

// One card of the list / search results.
private data class AnimeCard(
    val slug: String? = null,
    @JsonProperty("anime_name") val animeName: String? = null,
    val type: String? = null,              // "tv" | "movie"
    val poster: ImageSet? = null,
    val rating: String? = null,            // "8.78" (out of 10)
    @JsonProperty("age_rating") val ageRating: String? = null,
    val genres: List<String>? = null,
    @JsonProperty("season_count") val seasonCount: Int? = null,
)

private data class ImageSet(
    val low: String? = null,
    val mid: String? = null,
    val high: String? = null,
)

// GET /anime/{slug} -> full detail (movies carry watch_servers here)
private data class AnimeDetail(
    @JsonProperty("content_id") val contentId: Long? = null,
    val slug: String? = null,
    @JsonProperty("anime_name") val animeName: String? = null,
    val type: String? = null,              // "tv" | "movie"
    val poster: ImageSet? = null,
    val backdrop: ImageSet? = null,
    val overview: String? = null,
    val duration: Int? = null,             // minutes
    val rating: String? = null,            // "8.00"
    @JsonProperty("age_rating") val ageRating: String? = null,
    val genres: List<String>? = null,
    @JsonProperty("release_date") val releaseDate: String? = null, // "2026-12-02"
    @JsonProperty("post_slug") val postSlug: String? = null,
    val seasons: List<SeasonSummary>? = null,
    @JsonProperty("watch_servers") val watchServers: List<ServerRef>? = null,
    val screenshots: List<String>? = null,
)

private data class SeasonSummary(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("season_name") val seasonName: String? = null,
    val poster: ImageSet? = null,
    val rating: String? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null,
    val status: String? = null,            // "completed" | "ongoing" | ...
)

// GET /anime/{slug}/season/{n} -> episode list of a season
private data class SeasonDetail(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("season_name") val seasonName: String? = null,
    @JsonProperty("post_slug") val postSlug: String? = null,
    val poster: ImageSet? = null,
    val overview: String? = null,
    val rating: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("total_episodes") val totalEpisodes: Int? = null,
    val status: String? = null,
    val dubs: List<DubRef>? = null,
    val episodes: List<EpisodeEntry>? = null,
    val packs: List<PackEntry>? = null,
)

private data class DubRef(
    val platform: String? = null,
    val language: String? = null,
)

private data class EpisodeEntry(
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("episode_name") val episodeName: String? = null,
    val note: String? = null,
    val img: ImageSet? = null,
    @JsonProperty("air_date") val airDate: String? = null,      // "2023-10-22"
    @JsonProperty("episode_rating") val episodeRating: String? = null,
    @JsonProperty("link_count") val linkCount: Int? = null,
)

private data class PackEntry(
    @JsonProperty("pack_name") val packName: String? = null,
    @JsonProperty("start_ep") val startEp: Int? = null,
    @JsonProperty("end_ep") val endEp: Int? = null,
    @JsonProperty("link_count") val linkCount: Int? = null,
)

// GET /anime/{slug}/season/{n}/episode/{e} -> episode detail (servers live here)
private data class EpisodeDetail(
    @JsonProperty("content_id") val contentId: Long? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("episode_name") val episodeName: String? = null,
    val overview: String? = null,
    @JsonProperty("episode_runtime") val episodeRuntime: Int? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    @JsonProperty("episode_rating") val episodeRating: String? = null,
    val img: ImageSet? = null,
    @JsonProperty("watch_servers") val watchServers: List<ServerRef>? = null,
)

// Server reference shared by every watch endpoint.
private data class ServerRef(
    val name: String? = null,
    @JsonProperty("link_server_id") val linkServerId: Long? = null,
    val color: String? = null,
)

// GET /watch/{link_server_id}/resolve -> { embed_url }
private data class ResolveResponse(
    @JsonProperty("embed_url") val embedUrl: String? = null,
)

// ===========================================================================
// Models - TMDB (backdrop + title logo; anidisk exposes no external ids)
// ===========================================================================

private data class TmdbSearch(val results: List<TmdbResult>? = null)

private data class TmdbResult(
    val id: Int? = null,
    val title: String? = null,                        // movie title
    val name: String? = null,                         // tv name
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,       // movie
    @JsonProperty("first_air_date") val firstAirDate: String? = null,    // tv
)

private data class TmdbImages(
    val logos: List<TmdbImage>? = null,
    val backdrops: List<TmdbImage>? = null,
)

private data class TmdbImage(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val lang: String? = null,
)

// Data passed from load() to loadLinks() for one episode (or the movie).
private data class EpisodeData(
    val slug: String,          // anime slug
    val season: Int?,          // null for movies
    val episode: Int?,         // null for movies
)

// ===========================================================================
// AniDisk (anidisk.org) - everything runs on the site's public JSON api:
//   GET /anime?{q,type,language,sort,page}          list / search, paginated
//   GET /anime/{slug}                               detail (+ movie servers)
//   GET /anime/{slug}/season/{n}                    episode list of a season
//   GET /anime/{slug}/season/{n}/episode/{e}        episode detail (+ servers)
//   GET /watch/{linkServerId}/resolve               embed url of a server
// Only the "Recommended" grid has no api - it is scraped from the detail
// page html. Backdrop + title logo come from TMDB by exact name match.
// ===========================================================================
class AniDiskProvider : MainAPI() {
    override var mainUrl = "https://anidisk.org"
    override var name = "AniDisk"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val api = "https://api.deadbase.host/api/v1/public"

    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbKey = "1865f43a0549ca50d341dd9ab8b29f49"
    private val tmdbImg = "https://image.tmdb.org/t/p/original"

    private val ajaxHeaders = mapOf(
        "Accept" to "application/json",
        "Referer" to "$mainUrl/"
    )

    // Custom extractors of this extension, held as single instances.
    private val earnVids = EarnVids()
    private val streamHg = StreamHg()
    private val abyss = Abyss()

    // ------------------------------------------------------------- main page
    // data = query string fragments of the api. Every category is paginated:
    // the api answers with { count } and page size = limit (20), so
    // hasNextPage is page * limit < count.
    override val mainPage = mainPageOf(
        "sort=latest" to "Latest Added",
        "sort=trending_all" to "Most Popular",
        "type=tv" to "TV Series",
        "type=movie" to "Movies",
        "language=hindi" to "Hindi Dubbed",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val res = app.get(
            "$api/anime?${request.data}&page=$page",
            headers = ajaxHeaders
        ).parsedSafe<AnimeListResponse>() ?: throw ErrorLoadingException("No results")
        val results = res.data.orEmpty().mapNotNull { it.toSearch() }
        return newHomePageResponse(request.name, results, hasNextPage(res, page))
    }

    // ---------------------------------------------------------------- search
    // The q filter runs server side and count reflects the filtered set, so
    // pagination works exactly like the main page.
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val res = app.get(
            "$api/anime?q=${encode(query)}&page=$page",
            headers = ajaxHeaders
        ).parsedSafe<AnimeListResponse>() ?: throw ErrorLoadingException("No results")
        val results = res.data.orEmpty().mapNotNull { it.toSearch() }
        return newSearchResponseList(results, hasNextPage(res, page))
    }

    // ------------------------------------------------------------------ load
    override suspend fun load(url: String): LoadResponse? {
        val slug = url.trimEnd('/').substringAfterLast('/')
        val detail = app.get("$api/anime/$slug", headers = ajaxHeaders)
            .parsedSafe<AnimeDetail>() ?: return null

        val title = detail.animeName ?: return null
        val isMovie = detail.type.equals("movie", true)
        val year = detail.releaseDate?.substringBefore("-")?.toIntOrNull()
        val type = if (isMovie) TvType.AnimeMovie else TvType.Anime

        // TMDB backdrop + logo by exact name match.
        val tmdb = resolveTmdb(title, isMovie, year)
        val images = tmdb?.let { tmdbImages(it.first, it.second) }
        val logo = images?.bestLogo()
        val backdrop = images?.bestBackdrop() ?: detail.backdrop?.best()

        // Recommendations from the detail page html (no api for them).
        val recommendations = recommendations(detail.slug ?: slug)

        if (isMovie) {
            val data = Gson().toJson(EpisodeData(slug, null, null))
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, data) {
                this.posterUrl = detail.poster?.best()
                this.backgroundPosterUrl = backdrop
                this.logoUrl = logo
                this.plot = detail.overview
                this.year = year
                this.duration = detail.duration
                this.score = detail.rating?.toScore()
                this.contentRating = detail.ageRating
                this.recommendations = recommendations
            }
        }

        // ------------------------------------------------------- tv series
        val episodes = mutableListOf<Episode>()
        for (season in detail.seasons.orEmpty().sortedBy { it.seasonNumber }) {
            val n = season.seasonNumber ?: continue
            val seasonDetail = app.get("$api/anime/$slug/season/$n", headers = ajaxHeaders)
                .parsedSafe<SeasonDetail>() ?: continue
            for (ep in seasonDetail.episodes.orEmpty().sortedBy { it.episodeNumber }) {
                val num = ep.episodeNumber ?: continue
                episodes.add(
                    newEpisode(Gson().toJson(EpisodeData(slug, n, num))) {
                        this.name = ep.episodeName?.ifBlank { null } ?: "Episode $num"
                        this.season = n
                        this.episode = num
                        this.posterUrl = ep.img?.best()
                        this.description = ep.note?.ifBlank { null }
                        addDate(ep.airDate)
                    }
                )
            }
        }
        if (episodes.isEmpty()) return null

        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = detail.poster?.best()
            this.backgroundPosterUrl = backdrop
            this.logoUrl = logo
            this.plot = detail.overview
            this.year = year
            this.duration = detail.duration
            this.score = detail.rating?.toScore()
            this.contentRating = detail.ageRating
            this.recommendations = recommendations
        }
    }

    // ----------------------------------------------------------- loadLinks
    // Fully api driven and parallel: every server resolves + extracts at the
    // same time (amap), so a slow server (Hydrax -> enc-dec.app can take
    // 5-30s) never delays the links of the other servers.
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ep = runCatching { Gson().fromJson(data, EpisodeData::class.java) }.getOrNull()
            ?: return false

        // Movies carry their servers on the detail endpoint, series episodes
        // on the episode endpoint.
        val servers: List<ServerRef> = if (ep.season != null && ep.episode != null) {
            app.get("$api/anime/${ep.slug}/season/${ep.season}/episode/${ep.episode}", headers = ajaxHeaders)
                .parsedSafe<EpisodeDetail>()?.watchServers.orEmpty()
        } else {
            app.get("$api/anime/${ep.slug}", headers = ajaxHeaders)
                .parsedSafe<AnimeDetail>()?.watchServers.orEmpty()
        }

        val found = servers.amap { server ->
            runCatching { extractServer(server, subtitleCallback, callback) }.getOrDefault(false)
        }
        return found.any { it }
    }

    // Resolve one server id to its embed url and run the matching extractor.
    private suspend fun extractServer(
        server: ServerRef,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = server.linkServerId ?: return false
        val name = server.name ?: return false
        val embed = runCatching {
            app.get("$api/watch/$id/resolve", headers = ajaxHeaders)
                .parsedSafe<ResolveResponse>()?.embedUrl
        }.getOrNull() ?: return false
        if (embed.isNullOrBlank()) return false

        // The server name rides along as a fragment so the extractor can
        // label the link "EarnVids" / "Hydrax" / "StreamHG".
        val labelled = "$embed#$name"
        return invokeExtractor(labelled, subtitleCallback, callback)
    }

    // Route an embed url to this extension's own extractors; anything the
    // extractors do not know falls through to the app's built-in ones.
    private suspend fun invokeExtractor(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = try {
        val embed = splitLabel(url).first
        when {
            embed.contains("morencius", true) || embed.contains("earnvids", true) -> {
                earnVids.getUrl(url, "$mainUrl/", subtitleCallback, callback); true
            }
            embed.contains("hgcloud", true) || embed.contains("hanerix", true) || embed.contains("streamhg", true) -> {
                streamHg.getUrl(url, "$mainUrl/", subtitleCallback, callback); true
            }
            embed.contains("abyssplayer", true) || embed.contains("hydrax", true) -> {
                abyss.getUrl(url, "$mainUrl/", subtitleCallback, callback); true
            }
            else -> loadExtractor(embed, "$mainUrl/", subtitleCallback, callback)
        }
    } catch (e: Exception) {
        false
    }

    // ------------------------------------------------------- recommendations
    // "Recommended" grid of the detail page. The SSR html renders every card
    // as <a href="/anime/{slug}"> ... alt="Title" ... src="poster" ...
    // star-svg 8.8</span>, so slug / title / poster / rating are scraped
    // straight out of the html the load() url already points at.
    private suspend fun recommendations(slug: String): List<SearchResponse> {
        val html = runCatching { app.get("$mainUrl/anime/$slug").text }.getOrNull() ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        val seen = hashSetOf(slug)
        for (block in html.split("""href="/anime/""").drop(1)) {
            val rec = block.substringBefore('"')
            // Season links (/anime/{slug}/season/1) are not recommendation cards.
            if (rec.isBlank() || rec.contains('/') || !seen.add(rec)) continue
            // Stop at the next card so ratings never leak between cards.
            val card = block.substringBefore("""href="/anime/""")
            val title = Regex("""alt="([^"]+)"""").find(card)?.groupValues?.get(1) ?: continue
            val poster = Regex("""src="([^"]+)"""").find(card)?.groupValues?.get(1)
            val rating = Regex("""lucide-star[\s\S]{0,2500}?</svg>\s*(?:<!-- -->)?([0-9.]+)</span>""")
                .find(card)?.groupValues?.get(1)?.toDoubleOrNull()
            out.add(
                newAnimeSearchResponse(title, "$mainUrl/anime/$rec", TvType.Anime) {
                    this.posterUrl = poster
                    this.score = rating?.let { Score.from10(it) }
                }
            )
            if (out.size >= 20) break
        }
        return out
    }

    // ------------------------------------------------------------------ TMDB
    // Step 1: search with the year (primary_release_year / first_air_date_year).
    //         No results -> search again without the year.
    // Step 2: keep only results whose title matches the searched name exactly
    //         (case-insensitive, ignoring punctuation) - a matching year alone
    //         is never enough.
    // Step 3: of the name matches take
    //         a) the one with the exact same year,
    //         b) else one within +/- 1 year,
    //         c) else the single name match (even if the year differs),
    //         d) else nothing.
    private suspend fun resolveTmdb(
        title: String,
        isMovie: Boolean,
        year: Int?
    ): Pair<Int, String>? {
        val kind = if (isMovie) "movie" else "tv"
        val query = cleanTitle(title).ifBlank { return null }

        val results = searchTmdb(query, kind, year)
            .ifEmpty { searchTmdb(query, kind, null) }
        val matches = results.filter { tmdbTitleMatches(it, query) }
        if (matches.isEmpty()) return null

        val exactYear = matches.firstOrNull { it.yearOf() == year }
        if (exactYear != null) return exactYear.id?.let { it to kind }

        val nearYear = matches.firstOrNull {
            val y = it.yearOf()
            y != null && year != null && kotlin.math.abs(y - year) <= 1
        }
        if (nearYear != null) return nearYear.id?.let { it to kind }

        if (matches.size == 1) return matches.first().id?.let { it to kind }
        return null
    }

    private suspend fun searchTmdb(query: String, kind: String, year: Int?): List<TmdbResult> {
        val url = buildString {
            append("$tmdbApi/search/$kind?api_key=$tmdbKey&query=${encode(query)}")
            if (year != null) {
                append(if (kind == "movie") "&year=$year" else "&first_air_date_year=$year")
            }
        }
        return runCatching {
            app.get(url).parsedSafe<TmdbSearch>()?.results.orEmpty()
        }.getOrNull().orEmpty()
    }

    private suspend fun tmdbImages(id: Int, kind: String): TmdbImages? = runCatching {
        app.get("$tmdbApi/$kind/$id/images?api_key=$tmdbKey&include_image_language=en,null,ja")
            .parsedSafe<TmdbImages>()
    }.getOrNull()

    // Logo priority: en, no-lang, ja, any - but never .svg (players fail on it).
    private fun TmdbImages?.bestLogo(): String? {
        val logos = this?.logos.orEmpty()
            .filter { it.filePath?.endsWith(".svg", true) != true }
        return (logos.firstOrNull { it.lang == "en" }
            ?: logos.firstOrNull { it.lang == null }
            ?: logos.firstOrNull { it.lang == "ja" }
            ?: logos.firstOrNull())
            ?.filePath?.let { "$tmdbImg$it" }
    }

    // Textless backdrop first.
    private fun TmdbImages?.bestBackdrop(): String? {
        val backdrops = this?.backdrops.orEmpty()
        return (backdrops.firstOrNull { it.lang == null }
            ?: backdrops.firstOrNull { it.lang == "en" }
            ?: backdrops.firstOrNull())
            ?.filePath?.let { "$tmdbImg$it" }
    }

    // Exact name match over every title TMDB shows for an entry, compared
    // with punctuation and case normalized.
    private fun tmdbTitleMatches(result: TmdbResult, query: String): Boolean {
        val q = normalizeTitle(query)
        if (q.isBlank()) return false
        val candidates = listOfNotNull(
            result.title, result.name, result.originalTitle, result.originalName
        )
        return candidates.any { normalizeTitle(it) == q }
    }

    // Removes (...) / [...], season / part markers, Final, OVA and specials
    // from a site title before it goes into the TMDB search.
    private fun cleanTitle(raw: String): String {
        var clean = raw
        clean = clean.replace(Regex("""\s*[\(\[].*?[\)\]]"""), "")
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s*)?(?:\d+(?:st|nd|rd|th)\s+Season|Season\s+\d+|Part\s+\d+)(?:\s+Part\s+\d+)?\s*$"""), "")
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s*)?(?:The\s+Final|Final\s+Season)\s*$"""), "")
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s*)?(?:OVA|Omake)\s*$"""), "")
        val numWords = "(?:One|Two|Three|Four|Five|Six|Seven|Eight|Nine|Ten|\\d+)"
        val specials = "(?:Specials?)"
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s+|\s+)?(?:$numWords\s+$specials|$specials\s+$numWords|$specials)\s*$"""), "")
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s+|\s+)(?:I{1,3}|IV|V|VI{1,3}|IX|X)\s*$"""), "")
        return clean.trim().trimEnd(':', '-').trim()
    }

    // -------------------------------------------------------------- helpers
    private fun hasNextPage(res: AnimeListResponse?, page: Int): Boolean {
        val count = res?.count ?: return false
        return page * (res.limit ?: 20) < count
    }

    private fun encode(text: String): String =
        try { URLEncoder.encode(text, "UTF-8") } catch (_: Exception) { text }

    private fun ImageSet?.best(): String? = this?.high ?: this?.mid ?: this?.low

    private fun TmdbResult.yearOf(): Int? =
        (releaseDate ?: firstAirDate)?.substringBefore("-")?.toIntOrNull()

    private fun normalizeTitle(s: String?): String =
        s.orEmpty().lowercase()
            .replace(Regex("[^a-z0-9\\s]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun String?.toScore(): Score? =
        this?.toDoubleOrNull()?.let { Score.from10(it) }

    private fun AnimeCard.toSearch(): SearchResponse? {
        val slug = slug ?: return null
        val title = animeName ?: return null
        val type = if (type.equals("movie", true)) TvType.AnimeMovie else TvType.Anime
        return newAnimeSearchResponse(title, "$mainUrl/anime/$slug", type) {
            this.posterUrl = poster?.best()
            this.score = rating?.toScore()
        }
    }
}
