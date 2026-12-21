package com.anikage

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.type.TypeReference
import com.google.gson.Gson
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.random.Random

/* =========================================================================
 * AniKage — anikage.cc
 * File layout:
 *   1. AniKageProvider      (CloudStream entry points + private helpers)
 *   2. API data models      (Jackson, grouped by endpoint)
 * ========================================================================= */

class AniKageProvider : MainAPI() {

    // ---------------------------------------------------------------- Basic
    override var mainUrl = "https://anikage.cc"
    override var name = "AniKage"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    // ---------------------------------------------------- Endpoints/headers
    private val apiBase = "$mainUrl/api/media/anime"
    private val aniZipApi = "https://api.ani.zip/mappings"
    // TMDB art fallback used when neither the site nor ani.zip provide a logo/backdrop.
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbKey = "1865f43a0549ca50d341dd9ab8b29f49"
    private val tmdbImg = "https://image.tmdb.org/t/p/original"
    private val titleNormalizeRegex = Regex("[^a-zA-Z0-9]")
    // Site-owned streaming proxy: sources blobs and subtitle blobs become
    // https://og.bakayaro.live/{m3u8|stream|subtitle.vtt}/... URLs (see site JS).
    private val proxyBase = "https://og.bakayaro.live"

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Accept" to "application/json"
    )

    // ------------------------------------------------------------- Home page
    // The site's filter panel uses AniList-style enums (ID_DESC = "Date Added")
    // but its JS translates them before calling the API: ID_DESC -> "updated".
    // The API itself silently falls back to popularity for an unknown sort value
    // such as ID_DESC, so the translated value is what has to be sent.
    override val mainPage = mainPageOf(
        "browse?format=TV&sort=updated" to "Latest Release",
        "browse?format=TV_SHORT,ONA&sort=updated" to "New Release",
        "browse?format=MOVIE" to "Movies",
        "browse?sort=trending" to "Trending",
        "browse?sort=popularity" to "Popular",
        "browse?genres=Ecchi" to "Ecchi",
        "browse?genres=Romance" to "Romance"
    )

    // -------------------------------------------------- MainAPI entry points
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val res = app.get(
            "$apiBase/${request.data}${sep}page=$page",
            headers = headers
        ).parsedSafe<AniKageBrowseResponse>()
        val items = res?.data.orEmpty().mapNotNull { toSearch(it) }
        val hasNext = res?.data.orEmpty().isNotEmpty() && (res?.hasNext ?: false) && page < 1000
        return newHomePageResponse(request.name, items, hasNext)
    }

    // The dedicated /search endpoint ignores `page` and always returns the same
    // top-24 matches (no hasNext field), so it cannot paginate. The site's own
    // search page therefore goes through browse?q=... which paginates properly.
    // The API has no relevance sort (unknown values fall back to popularity), so
    // each page is ranked client-side: exact match -> starts with -> contains.
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val res = app.get(
            "$apiBase/browse?q=${encode(query)}&limit=24&page=$page",
            headers = headers
        ).parsedSafe<AniKageBrowseResponse>()
        val qNorm = query.trim().lowercase()
        // sortedBy is stable, so equally-ranked items keep the API's order.
        val ranked = res?.data.orEmpty().sortedBy { item ->
            val title = displayTitle(item.title)?.lowercase().orEmpty()
            when {
                title == qNorm -> 0
                title.startsWith(qNorm) -> 1
                title.contains(qNorm) -> 2
                else -> 3
            }
        }
        val items = ranked.mapNotNull { toSearch(it) }
        val hasNext = res?.hasNext == true && page < 50
        return newSearchResponseList(items, hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = Regex("""/anime/info/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""/anime/watch/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            ?: return null

        val info = app.get("$apiBase/$slug", headers = headers)
            .parsedSafe<AniKageInfoResponse>()?.anime ?: return null

        val title = displayTitle(info.title) ?: "Anime $slug"
        val type = typeOf(info.format)
        val isMovie = type == TvType.AnimeMovie
        val plot = cleanHtml(info.description)
        val year = info.seasonYear ?: info.year ?: info.startDate?.let {
            Regex("""(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val score = info.averageScore?.let { Score.from10(it / 10.0) }
            ?: info.malScore?.let { Score.from10(it) }

        val zip = fetchZip(info.anilistId, info.malId)
        val logoList = logoCandidates(info, zip)
        val backdropList = backdropCandidates(info, zip)
        val tmdbArt = if (logoList.isEmpty() || backdropList.isEmpty()) {
            val primary = displayTitle(info.title)
            val romaji = info.title?.romaji?.ifBlank { null }
            fetchTmdbArtwork(primary, isMovie, year)
                ?: if (romaji != null && romaji != primary) fetchTmdbArtwork(romaji, isMovie, year) else null
        } else null
        val logo = logoList.randomOrNull(Random(System.nanoTime())) ?: tmdbArt?.logo
        val background = backdropList.randomOrNull(Random(System.nanoTime())) ?: tmdbArt?.backdrop

        // The recommendations endpoint returns no score or dub/sub counts, so
        // each rec gets one small browse lookup; the lookup result is only used
        // when its slug matches the rec, keeping the card data exact.
        suspend fun enrichRec(recSlug: String, recTitle: String, rec: AniKageRecommendation): SearchResponse? {
            val item = runCatching {
                app.get("$apiBase/browse?q=${encode(recTitle)}&limit=5", headers = headers)
                    .parsedSafe<AniKageBrowseResponse>()?.data.orEmpty()
                    .firstOrNull { it.slug == recSlug }
            }.getOrNull()
            return newAnimeSearchResponse(recTitle, "$mainUrl/anime/info/$recSlug", typeOf(rec.format)) {
                this.posterUrl = rec.coverImage
                item?.averageScore?.let { this.score = Score.from10(it / 10.0) }
                // Dub/sub badge next to the score on recommendation cards.
                addDubStatus(
                    dubExist = (item?.dubCount ?: 0) > 0,
                    subExist = (item?.subCount ?: 0) > 0,
                    dubEpisodes = item?.dubCount,
                    subEpisodes = item?.subCount
                )
            }
        }

        val recommendations = coroutineScope {
            info.recommendations.orEmpty().mapNotNull { rec ->
                val recSlug = rec.slug ?: return@mapNotNull null
                val recTitle = displayTitle(rec.title) ?: return@mapNotNull null
                async { runCatching { enrichRec(recSlug, recTitle, rec) }.getOrNull() }
            }.awaitAll().filterNotNull()
        }

        // parsedSafe<List<T>>() erases the generic type at runtime and yields LinkedHashMap
        // elements ("LinkedHashMap cannot be cast to AniKageEpisodeMeta"), so deserialize
        // with an explicit TypeReference instead.
        val epsMeta = runCatching {
            val text = app.get("$apiBase/$slug/episodes", headers = headers).text
            mapper.readValue(text, object : TypeReference<List<AniKageEpisodeMeta>>() {})
        }.getOrNull().orEmpty()

        if (isMovie) {
            val data = Gson().toJson(AniKageEpisodeData(slug, 1, info.anilistId))
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, data) {
                this.posterUrl = info.coverImage?.extraLarge ?: info.coverImage?.large
                this.backgroundPosterUrl = background
                this.logoUrl = logo
                this.plot = plot
                this.year = year
                this.duration = info.duration
                this.score = score
                this.recommendations = recommendations
                this.actors = emptyList()
                suppressTrailersAndCountdown()
            }
        }

        // filterIsInstance drops any stray non-matching element instead of crashing the page
        val metaByNum = epsMeta.filterIsInstance<AniKageEpisodeMeta>()
            .filter { it.number != null }.associateBy { it.number!! }
        val numbers = metaByNum.keys.sorted().ifEmpty {
            val count = info.totalEpisodes ?: info.episodeCount
                ?: info.nextAiringEpisode?.episode?.minus(1) ?: 1
            (1..maxOf(count, 1)).toList()
        }

        // The API only exposes aggregate subCount/dubCount (no per-episode flags),
        // so an episode number belongs to a language's list when it is <= that
        // count. Each episode payload carries its language; loadLinks plays only
        // that language, so the Sub list yields sub urls and the Dub list dub urls.
        fun episodeFor(num: Int, meta: AniKageEpisodeMeta?, lang: String): Episode =
            newEpisode(Gson().toJson(AniKageEpisodeData(slug, num, info.anilistId, lang))) {
                this.name = meta?.title?.ifBlank { null } ?: "Episode $num"
                this.episode = num
                this.description = cleanHtml(meta?.description)
                this.posterUrl = meta?.image
                addDate(meta?.airDate)
            }

        val subEpisodes = numbers
            .filter { num -> num <= (info.subCount ?: num) }
            .map { num -> episodeFor(num, metaByNum[num], "sub") }
        val dubEpisodes = info.dubCount?.let { dubCount ->
            numbers.filter { num -> num <= dubCount }.map { num -> episodeFor(num, metaByNum[num], "dub") }
        }.orEmpty()

        return newAnimeLoadResponse(title, url, type) {
            this.posterUrl = info.coverImage?.extraLarge ?: info.coverImage?.large
            this.backgroundPosterUrl = background
            this.logoUrl = logo
            this.plot = plot
            this.year = year
            this.duration = info.duration
            this.score = score
            this.recommendations = recommendations
            this.actors = emptyList()
            suppressTrailersAndCountdown()
            addEpisodes(DubStatus.Subbed, subEpisodes)
            addEpisodes(DubStatus.Dubbed, dubEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ep = runCatching { Gson().fromJson(data, AniKageEpisodeData::class.java) }.getOrNull() ?: return false

        val servers = runCatching {
            app.get("$apiBase/${ep.slug}/episodes/${ep.number}/servers", headers = headers)
                .parsedSafe<AniKageServersResponse>()
        }.getOrNull()?.servers.orEmpty()

        val seen = HashSet<String>()
        var found = false
        val unique: (ExtractorLink) -> Unit = { link ->
            if (seen.add(link.name + "|" + link.url)) {
                found = true
                callback(link)
            }
        }
        val subSeen = HashSet<String>()
        val uniqueSub: (SubtitleFile) -> Unit = { sub ->
            if (subSeen.add(sub.url.substringBefore('#'))) subtitleCallback(sub)
        }

        // Iframes are resolved by extractors in a second pass so the final link order is:
        // dub proxy streams -> dub extractor streams -> sub proxy streams -> sub extractor streams.
        val dubIframes = mutableListOf<Iframe>()
        val subIframes = mutableListOf<Iframe>()

        // Series episodes carry the language of the list they were opened from
        // (AniKageEpisodeData.lang), so only that language is played. Movies and
        // old cached episodes (lang == null) fall back to both.
        val langs = when (ep.lang) {
            "sub" -> listOf("sub")
            "dub" -> listOf("dub")
            else -> listOf("dub", "sub")
        }

        for (lang in langs) {
            val langLabel = if (lang == "sub") "Sub" else "Dub"
            for (server in servers) {
                val id = server.id ?: continue
                val serverLangs = server.subTypes.orEmpty()
                if (serverLangs.isNotEmpty() && !serverLangs.contains(lang)) continue

                val res = sourcesFor(ep.slug, ep.number, id, lang)

                // 1) direct proxy streams (the site plays these without any extractor)
                for (src in res?.sources.orEmpty()) {
                    val map = src as? Map<*, *> ?: continue
                    val raw = (map["url"] as? String)?.takeIf { it.isNotBlank() } ?: continue
                    val url = if (raw.startsWith("http")) raw
                    else "$proxyBase/${if (map["isM3U8"] == true) "m3u8" else "stream"}/$raw"
                    if (seen.add("stream|$url")) {
                        found = true
                        // The sources API tags every entry "Mirror 1", "Mirror 2", ... —
                        // surface that so same-server streams are tellable apart.
                        val mirror = (map["quality"] as? String)?.ifBlank { null }?.trim()
                        val serverName = id.replaceFirstChar { it.uppercase() }
                        val linkName = listOf(serverName, mirror).filterNotNull().joinToString(" ")
                        callback(
                            newExtractorLink(
                                source = name,
                                name = withLabel(linkName, langLabel),
                                url = url,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = "$mainUrl/"
                                this.quality = Qualities.P1080.value
                                this.headers = mapOf(
                                    "User-Agent" to USER_AGENT,
                                    "Referer" to "$mainUrl/"
                                )
                            }
                        )
                    }
                }

                // 2) subtitles from every sources response
                for (sub in res?.subtitles.orEmpty()) {
                    val kind = sub.kind?.lowercase()
                    if (kind == "thumbnails" || kind == "chapters") continue
                    val subLabel = sub.label?.ifBlank { null }
                        ?: sub.language?.ifBlank { null }
                        ?: "Subtitle"
                    val raw = sub.file?.ifBlank { null } ?: sub.url?.ifBlank { null } ?: continue
                    val subUrl = when {
                        raw.startsWith("http") -> raw
                        sub.format?.lowercase() == "srt" || sub.format?.lowercase() == "ass" ->
                            "$proxyBase/subtitle.vtt?url=" + encode(raw)
                        else -> "$proxyBase/stream/$raw"
                    }
                    uniqueSub(
                        newSubtitleFile(subLabel, subUrl) {
                            this.headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")
                        }
                    )
                }

                // 3) iframe url for the extractor pass (embed url, else the direct player page)
                val iframe = res?.embedOptions.orEmpty().firstNotNullOfOrNull { it.url?.ifBlank { null } }
                    ?: (if (lang == "sub") server.urls?.sub else server.urls?.dub)?.ifBlank { null }
                    ?: server.urls?.sub?.ifBlank { null }
                    ?: server.urls?.dub?.ifBlank { null }
                if (!iframe.isNullOrBlank()) {
                    val host = Regex("""^https?://[^/]+""").find(iframe)?.value ?: continue
                    (if (lang == "dub") dubIframes else subIframes).add(Iframe("$iframe#$langLabel", host))
                }
            }
        }

        for (iframe in dubIframes + subIframes) {
            runCatching {
                when {
                    iframe.host.contains("megaplay.buzz") -> {
                        Lyra().getUrl(iframe.url, "$mainUrl/", uniqueSub, unique)
                    }
                    iframe.host.contains("vidcloud.se") || iframe.host.contains("vidcloud.com") -> {
                        Kage().getUrl(iframe.url, "$mainUrl/", uniqueSub, unique)
                    }
                    iframe.host.contains("ani.pm") -> {
                        Nova().getUrl(iframe.url, "$mainUrl/", uniqueSub, unique)
                    }
                    iframe.host.contains("flixcloud.cc") -> {
                        Vega().getUrl(iframe.url, "$mainUrl/", uniqueSub, unique)
                    }
                    iframe.host.contains("gotakuplay.nl") -> {
                        Orion().getUrl(iframe.url, "$mainUrl/", uniqueSub, unique)
                    }
                    else -> {
                        loadExtractor(iframe.url.substringBefore('#'), "$mainUrl/", uniqueSub, unique)
                    }
                }
            }
        }
        return found
    }

    // -------------------------------------------------------------- Helpers
    private fun toSearch(item: AniKageListItem): SearchResponse? {
        val slug = item.slug ?: return null
        val title = displayTitle(item.title) ?: return null
        return newAnimeSearchResponse(title, "$mainUrl/anime/info/$slug", typeOf(item.format)) {
            this.posterUrl = item.coverImage?.extraLarge ?: item.coverImage?.large
            item.averageScore?.let { this.score = Score.from10(it / 10.0) }
            // Dub/sub badge next to the score on the home and search cards.
            addDubStatus(
                dubExist = (item.dubCount ?: 0) > 0,
                subExist = (item.subCount ?: 0) > 0,
                dubEpisodes = item.dubCount,
                subEpisodes = item.subCount
            )
        }
    }

    /**
     * Keeps trailers and the "next episode airs in ..." countdown off the
     * details page. CloudStream's sync metadata (AniList etc.) adds both to
     * the response after load(): addTrailer() appends to `trailers`, which
     * [NoTrailers] refuses, and the countdown UI only shows `nextAiring`
     * when its unixTime is in the future, which the 0 placeholder never is.
     * nextAiring lives on EpisodeResponse, so movies (not EpisodeResponse)
     * only get the trailer suppression.
     */
    private fun LoadResponse.suppressTrailersAndCountdown() {
        this.trailers = NoTrailers()
        (this as? EpisodeResponse)?.nextAiring = NextAiring(0, 0)
    }

    private fun typeOf(format: String?): TvType = when (format?.uppercase()) {
        "MOVIE" -> TvType.AnimeMovie
        else -> TvType.Anime
    }

    private fun displayTitle(t: AniKageTitle?): String? =
        t?.english?.ifBlank { null } ?: t?.romaji?.ifBlank { null } ?: t?.userPreferred ?: t?.native

    private fun encode(text: String): String =
        try { URLEncoder.encode(text, "UTF-8") } catch (_: Exception) { text }

    private fun cleanHtml(raw: String?): String? =
        raw?.let { Jsoup.parse(it.replace("<br>", "\n").replace("<BR>", "\n")).text().trim() }?.ifBlank { null }

    // Title logo: site artwork (clear_art/clear_logo) -> clearLogo -> ani.zip Clearlogo.
    private fun logoCandidates(info: AniKageInfo, zip: AniKageZip?): List<String> {
        val list = mutableListOf<String>()
        info.artwork.orEmpty().forEach { art ->
            when (art.type?.lowercase()) {
                "clear_art" -> art.url?.let { list.add(it) }
                "clear_logo" -> art.url?.let { list.add(it) }
            }
        }
        info.clearLogo?.ifBlank { null }?.let { list.add(it) }
        if (list.isEmpty()) {
            zip?.images.orEmpty().forEach { img ->
                when (img.coverType?.lowercase()) {
                    "clearart", "clearlogo" -> img.url?.let { list.add(it) }
                }
            }
        }
        return list.distinct()
    }

    // Background: site artwork backdrops -> fanart -> banner -> ani.zip Fanart.
    private fun backdropCandidates(info: AniKageInfo, zip: AniKageZip?): List<String> {
        val list = mutableListOf<String>()
        info.artwork.orEmpty().filter { it.type?.lowercase() == "backdrop" }
            .mapNotNull { it.url }.forEach { list.add(it) }
        info.fanart?.ifBlank { null }?.let { list.add(it) }
        info.bannerImage?.ifBlank { null }?.let { list.add(it) }
        if (list.isEmpty()) {
            zip?.images.orEmpty().filter { it.coverType?.lowercase() == "fanart" }
                .mapNotNull { it.url }.forEach { list.add(it) }
        }
        return list.distinct()
    }

    private suspend fun fetchZip(anilistId: Int?, malId: Int?): AniKageZip? {
        val query = anilistId?.let { "anilist_id=$it" } ?: malId?.let { "mal_id=$it" } ?: return null
        return runCatching {
            app.get("$aniZipApi?$query").parsedSafe<AniKageZip>()
        }.getOrNull()
    }

    // ------------------------------------------------------------ TMDB fallback
    // Site artwork and ani.zip mappings do not always carry a title logo or a
    // backdrop; when either list is empty, search TMDB for the title and pull the
    // missing piece of art from there. Logos prefer en -> none -> ja -> any (svg
    // excluded), backdrops prefer none -> en -> any.

    private fun normalizeTitle(s: String?): String =
        s?.lowercase()?.replace("uu", "u")?.replace(titleNormalizeRegex, "") ?: ""

    private fun tmdbResultYear(result: TmdbResult): Int? =
        (result.releaseDate ?: result.firstAirDate)?.substringBefore("-")?.toIntOrNull()

    private fun tmdbYearMatches(tmdbYear: Int?, siteYear: Int?): Boolean {
        if (siteYear == null || tmdbYear == null) return true
        return abs(tmdbYear - siteYear) <= 1
    }

    private fun pickBestTmdbResult(candidates: List<TmdbResult>, siteYear: Int?): TmdbResult? {
        if (candidates.isEmpty()) return null
        if (siteYear != null) {
            val matched = candidates.filter { tmdbYearMatches(tmdbResultYear(it), siteYear) }
            if (matched.isNotEmpty()) {
                if (matched.size == 1) return matched.first()
                // Genre 16 = Animation; prefer it when several candidates share the year.
                return matched.firstOrNull { it.genreIds?.contains(16) == true } ?: matched.first()
            }
        }
        return candidates.first()
    }

    private fun isTitleMatching(siteTitle: String, candidateTitles: List<String?>): Boolean {
        val normSiteFull = normalizeTitle(siteTitle)
        if (normSiteFull.isEmpty()) return false

        val hasColon = siteTitle.contains(":")
        val normSiteBase = if (hasColon) normalizeTitle(siteTitle.substringBefore(":")) else ""

        for (rawCandidate in candidateTitles) {
            if (rawCandidate.isNullOrBlank()) continue
            val normCandFull = normalizeTitle(rawCandidate)
            if (normCandFull.isEmpty()) continue

            if (normSiteFull == normCandFull) return true

            if (hasColon && normSiteBase.length >= 3) {
                val normCandBase = normalizeTitle(rawCandidate.substringBefore(":"))
                if (normSiteBase == normCandFull || normSiteBase == normCandBase) return true
            }
        }
        return false
    }

    private suspend fun fetchTmdbArtwork(title: String?, isMovie: Boolean, year: Int?): TmdbArtwork? {
        if (title.isNullOrBlank()) return null
        return runCatching {
            val endpoint = if (isMovie) "movie" else "tv"
            val searchRes = app.get(
                "$tmdbApi/search/$endpoint?api_key=$tmdbKey&query=${encode(title)}"
            ).parsedSafe<TmdbSearch>()

            var results = searchRes?.results.orEmpty()

            // Retry with the part before the colon when the full title finds nothing.
            if (results.isEmpty() && title.contains(":")) {
                val baseTitle = title.substringBefore(":").trim()
                if (baseTitle.length >= 3) {
                    results = app.get(
                        "$tmdbApi/search/$endpoint?api_key=$tmdbKey&query=${encode(baseTitle)}"
                    ).parsedSafe<TmdbSearch>()?.results.orEmpty()
                }
            }

            val normTitle = normalizeTitle(title)

            var best = pickBestTmdbResult(results.filter {
                normalizeTitle(it.title ?: it.name) == normTitle ||
                    normalizeTitle(it.originalTitle ?: it.originalName) == normTitle
            }, year)

            if (best == null && title.contains(":")) {
                best = pickBestTmdbResult(results.filter {
                    isTitleMatching(title, listOf(it.title, it.name, it.originalTitle, it.originalName))
                }, year)
            }

            if (best == null && normTitle.length >= 6 && !title.contains(":")) {
                best = pickBestTmdbResult(results.filter {
                    val tn = normalizeTitle(it.title ?: it.name)
                    tn.isNotEmpty() && tn.startsWith(normTitle)
                }, year)
            }

            val tmdbId = best?.id ?: return@runCatching null
            val images = app.get("$tmdbApi/$endpoint/$tmdbId/images?api_key=$tmdbKey")
                .parsedSafe<TmdbImages>()

            val logos = images?.logos.orEmpty()
                .filter { it.filePath?.endsWith(".svg", ignoreCase = true) != true }
            val logo = logos.firstOrNull { it.lang == "en" }
                ?: logos.firstOrNull { it.lang == null }
                ?: logos.firstOrNull { it.lang == "ja" }
                ?: logos.firstOrNull()
            val backdrops = images?.backdrops.orEmpty()
            val backdrop = backdrops.firstOrNull { it.lang == null }
                ?: backdrops.firstOrNull { it.lang == "en" }
                ?: backdrops.firstOrNull()

            TmdbArtwork(logo?.filePath?.let { "$tmdbImg$it" }, backdrop?.filePath?.let { "$tmdbImg$it" })
        }.getOrNull()
    }

    private suspend fun sourcesFor(slug: String, number: Int, provider: String, lang: String): AniKageSourcesResponse? =
        runCatching {
            app.get(
                "$apiBase/$slug/episodes/$number/sources?provider=$provider&lang=$lang&server=$provider",
                headers = headers
            ).parsedSafe<AniKageSourcesResponse>()
        }.getOrNull()
}

/* =========================================================================
 * API data models
 * ========================================================================= */

/** Embed/player url routed to a host-specific extractor in the second pass. */
private class Iframe(val url: String, val host: String)

/**
 * A trailers list that ignores addTrailer(): CloudStream's sync metadata
 * (AniList etc.) appends trailer urls to the response after load(), and
 * this keeps the details page free of them.
 */
private class NoTrailers : AbstractMutableList<TrailerData>() {
    override val size: Int get() = 0
    override fun get(index: Int): TrailerData = throw IndexOutOfBoundsException()
    override fun set(index: Int, element: TrailerData): TrailerData = throw IndexOutOfBoundsException()
    override fun add(index: Int, element: TrailerData) { /* refuse additions */ }
    override fun removeAt(index: Int): TrailerData = throw IndexOutOfBoundsException()
}

// ------------------------------------------------------------ Browse/search

data class AniKageTitle(
    @JsonProperty("english") val english: String? = null,
    @JsonProperty("romaji") val romaji: String? = null,
    @JsonProperty("native") val native: String? = null,
    @JsonProperty("userPreferred") val userPreferred: String? = null
)

data class AniKageCover(
    @JsonProperty("extraLarge") val extraLarge: String? = null,
    @JsonProperty("large") val large: String? = null,
    @JsonProperty("medium") val medium: String? = null
)

data class AniKageListItem(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("anilistId") val anilistId: Int? = null,
    @JsonProperty("malId") val malId: Int? = null,
    @JsonProperty("title") val title: AniKageTitle? = null,
    @JsonProperty("coverImage") val coverImage: AniKageCover? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("year") val year: Int? = null,
    @JsonProperty("totalEpisodes") val totalEpisodes: Int? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("averageScore") val averageScore: Int? = null,
    @JsonProperty("subCount") val subCount: Int? = null,
    @JsonProperty("dubCount") val dubCount: Int? = null
)

data class AniKageBrowseResponse(
    @JsonProperty("data") val data: List<AniKageListItem>? = null,
    @JsonProperty("hasNext") val hasNext: Boolean? = null
)

// -------------------------------------------------------------- Details

data class AniKageInfoResponse(
    @JsonProperty("anime") val anime: AniKageInfo? = null
)

data class AniKageInfo(
    @JsonProperty("anilistId") val anilistId: Int? = null,
    @JsonProperty("malId") val malId: Int? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("title") val title: AniKageTitle? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("coverImage") val coverImage: AniKageCover? = null,
    @JsonProperty("bannerImage") val bannerImage: String? = null,
    @JsonProperty("fanart") val fanart: String? = null,
    @JsonProperty("clearLogo") val clearLogo: String? = null,
    @JsonProperty("artwork") val artwork: List<AniKageArtwork>? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("seasonYear") val seasonYear: Int? = null,
    @JsonProperty("year") val year: Int? = null,
    @JsonProperty("startDate") val startDate: String? = null,
    @JsonProperty("totalEpisodes") val totalEpisodes: Int? = null,
    @JsonProperty("episodeCount") val episodeCount: Int? = null,
    @JsonProperty("subCount") val subCount: Int? = null,
    @JsonProperty("dubCount") val dubCount: Int? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("averageScore") val averageScore: Int? = null,
    @JsonProperty("malScore") val malScore: Double? = null,
    @JsonProperty("genres") val genres: List<String>? = null,
    @JsonProperty("recommendations") val recommendations: List<AniKageRecommendation>? = null,
    @JsonProperty("nextAiringEpisode") val nextAiringEpisode: AniKageNextAiring? = null
)

data class AniKageArtwork(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("width") val width: Int? = null
)

data class AniKageRecommendation(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("title") val title: AniKageTitle? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("coverImage") val coverImage: String? = null
)

data class AniKageNextAiring(
    @JsonProperty("episode") val episode: Int? = null,
    @JsonProperty("airingAt") val airingAt: Long? = null
)

// -------------------------------------------------------------- Episodes

data class AniKageEpisodeMeta(
    @JsonProperty("number") val number: Int? = null,
    @JsonProperty("seasonNumber") val seasonNumber: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("image") val image: String? = null,
    @JsonProperty("airDate") val airDate: String? = null
)

// Episode payload passed through CloudStream to loadLinks(). `lang` is the
// dub status of the list the episode was opened from ("sub"/"dub"), or null
// for movies so loadLinks plays both languages.
data class AniKageEpisodeData(
    @JsonProperty("slug") val slug: String,
    @JsonProperty("number") val number: Int,
    @JsonProperty("anilistId") val anilistId: Int? = null,
    @JsonProperty("lang") val lang: String? = null
)

// -------------------------------------------------------- Servers/sources

data class AniKageServer(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("subTypes") val subTypes: List<String>? = null,
    @JsonProperty("urls") val urls: AniKageServerUrls? = null
)

data class AniKageServerUrls(
    @JsonProperty("sub") val sub: String? = null,
    @JsonProperty("dub") val dub: String? = null
)

data class AniKageServersResponse(
    @JsonProperty("servers") val servers: List<AniKageServer>? = null
)

data class AniKageSourcesResponse(
    @JsonProperty("sources") val sources: List<Any>? = null,
    @JsonProperty("subtitles") val subtitles: List<AniKageSubtitle>? = null,
    @JsonProperty("embedOptions") val embedOptions: List<AniKageEmbedOption>? = null
)

data class AniKageEmbedOption(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("url") val url: String? = null
)

data class AniKageSubtitle(
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("language") val language: String? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("kind") val kind: String? = null
)

// --------------------------------------------------- ani.zip mappings

data class AniKageZipImage(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("coverType") val coverType: String? = null
)

data class AniKageZip(
    @JsonProperty("images") val images: List<AniKageZipImage>? = null
)

// --------------------------------------------------- TMDB fallback

data class TmdbResult(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("genre_ids") val genreIds: List<Int>? = null
)

data class TmdbSearch(
    @JsonProperty("results") val results: List<TmdbResult>? = null
)

data class TmdbImage(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val lang: String? = null
)

data class TmdbImages(
    @JsonProperty("logos") val logos: List<TmdbImage>? = null,
    @JsonProperty("backdrops") val backdrops: List<TmdbImage>? = null
)

data class TmdbArtwork(val logo: String?, val backdrop: String?)
