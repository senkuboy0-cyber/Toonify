package com.anilight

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
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.net.URLEncoder
import kotlin.math.abs

/* =========================================================================
 * AniLight — anilight.live
 * File layout:
 *   1. AniLightProvider     (CloudStream entry points + private helpers)
 *   2. API data models      (Jackson, grouped by endpoint)
 * ========================================================================= */

class AniLightProvider : MainAPI() {

    // ---------------------------------------------------------------- Basic
    override var mainUrl = "https://anilight.live"
    override var name = "AniLight"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    // ---------------------------------------------------- Endpoints/headers
    private val apiBase = "https://api.anilight.live/api"
    private val aniZipApi = "https://api.ani.zip/mappings"
    // TMDB art fallback used when neither the site nor ani.zip provide a logo/backdrop.
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbKey = "1865f43a0549ca50d341dd9ab8b29f49"
    private val tmdbImg = "https://image.tmdb.org/t/p/original"
    private val titleNormalizeRegex = Regex("[^a-zA-Z0-9]")
    // Site-owned streaming proxy: source blobs and subtitle blobs become
    // https://media.satella.buzz/e/{obfuscated} URLs (see site JS).
    private val mediaBase = "https://media.satella.buzz/e"
    // Site-owned raw proxy for episode thumbnails only: hotlink-protected
    // i.animepahe.pw snapshot images are served as
    // https://raw.anilight.live/i.animepahe.pw/{path}; every other thumbnail
    // host is passed through unchanged (see episodeThumb).
    private val rawImageBase = "https://raw.anilight.live"
    private val episodeThumbHost = "i.animepahe.pw"

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Accept" to "application/json"
    )

    private val verifyBody = """{"token":"direct"}""".toRequestBody("application/json".toMediaType())

    // ------------------------------------------------------------- Home page
    override val mainPage = mainPageOf(
        // status=RELEASING keeps future NOT_YET_RELEASED premieres out of the
        // list; the plain START_DATE_DESC sort lists the 2027 titles first.
        "filter?format=TV&sort=START_DATE_DESC&status=RELEASING" to "Latest Release",
        "filter?format=MOVIE" to "Movies",
        "filter?sort=POPULARITY_DESC" to "Popular",
        "filter?genres=Ecchi" to "Ecchi",
        "filter?genres=Romance" to "Romance",
        "filter?format=OVA" to "OVA"
    )

    // -------------------------------------------------- MainAPI entry points
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val res = app.get(
            "$apiBase/${request.data}&page=$page",
            headers = headers
        ).parsedSafe<AniLightFilterResponse>()
        val items = res?.media.orEmpty().mapNotNull { toSearch(it) }
        val hasNext = res?.media.orEmpty().isNotEmpty() &&
            res?.pageInfo?.hasNextPage == true && page < 1000
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val res = app.get(
            "$apiBase/filter?search=${encode(query)}&page=$page",
            headers = headers
        ).parsedSafe<AniLightFilterResponse>()
        val items = res?.media.orEmpty().mapNotNull { toSearch(it) }
        val hasNext = res?.pageInfo?.hasNextPage == true && page < 100
        return newSearchResponseList(items, hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = Regex("""/anime/([A-Za-z0-9-]+)""").find(url)?.groupValues?.get(1) ?: return null

        val info = app.get("$apiBase/anime/$slug", headers = headers)
            .parsedSafe<AniLightMedia>() ?: return null

        val title = displayTitle(info.title) ?: "Anime $slug"
        val type = typeOf(info.format)
        val isMovie = type == TvType.AnimeMovie
        val plot = cleanHtml(info.description)
        val year = info.seasonYear ?: info.startDate?.year
        val score = info.averageScore?.let { Score.from10(it / 10.0) }

        // Artwork chain: details TMDB object -> ani.zip images -> TMDB (by mapping
        // id when present, else by title search).
        val zip = fetchZip(info.anilistId, info.idMal)
        val poster = info.coverImage?.extraLarge
            ?: info.coverImage?.large ?: info.tmdb?.poster?.ifBlank { null }
        var logo = info.tmdb?.logos?.firstLogo() ?: logoFromZip(zip)
        var background = info.tmdb?.backdrop?.ifBlank { null }
            ?: backdropFromZip(zip) ?: info.bannerImage?.ifBlank { null }
        if (logo == null || background == null) {
            val art = resolveTmdbArt(info, zip, isMovie, year)
            logo = logo ?: art?.logo
            background = background ?: art?.backdrop
        }

        val recommendations = fetchRecommendations(slug)

        if (isMovie) {
            val watch = fetchWatch(slug)
            val first = watch?.episodes.orEmpty().firstOrNull()
            val data = Gson().toJson(
                AniLightEpisodeData(
                    id = info.id ?: info.anilistId ?: 0,
                    slug = slug,
                    number = first?.number ?: 1,
                    embedSub = first?.embedUrl?.sub,
                    embedDub = first?.embedUrl?.dub
                )
            )
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, data) {
                this.posterUrl = poster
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

        // Watch order applies to TV series only; every entry becomes one season
        // and the episodes are laid out in the given order. A series that has
        // not started airing yet (NOT_YET_RELEASED) skips the watch-order call:
        // the endpoint answers with the prequel seasons, which would list the
        // earlier seasons' episodes under this unreleased entry.
        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()
        val seasonNames = mutableListOf<SeasonData>()
        val notYetReleased = info.status.equals("NOT_YET_RELEASED", true)

        // Per-episode sub/dub flags (and embed urls) from the watch API decide
        // which list an episode belongs to; the announced sub/dub totals are the
        // fallback when the flags are missing. Every episode payload carries its
        // language, so loadLinks plays only that language.
        fun isSubbed(ep: AniLightEpisode?, num: Int, subCount: Int?): Boolean = when {
            ep?.sub != null -> ep?.sub == true
            ep?.embedUrl?.sub != null -> true
            else -> num <= (subCount ?: num)
        }

        fun isDubbed(ep: AniLightEpisode?, num: Int, dubCount: Int?): Boolean = when {
            ep?.dub != null -> ep?.dub == true
            ep?.embedUrl?.dub != null -> true
            else -> num <= (dubCount ?: 0)
        }

        fun buildEpisode(id: Int, nodeSlug: String, num: Int, ep: AniLightEpisode?, seasonNo: Int?, lang: String): Episode =
            newEpisode(
                Gson().toJson(
                    AniLightEpisodeData(
                        id = id,
                        slug = nodeSlug,
                        number = num,
                        embedSub = ep?.embedUrl?.sub,
                        embedDub = ep?.embedUrl?.dub,
                        lang = lang
                    )
                )
            ) {
                this.name = ep?.title?.ifBlank { null } ?: "Episode $num"
                this.episode = num
                if (seasonNo != null) this.season = seasonNo
                this.description = cleanHtml(ep?.description)
                this.posterUrl = episodeThumb(ep?.img)
                addDate(ep?.airedAt?.substringBefore('T'))
            }

        if (type == TvType.Anime && !notYetReleased) {
            val order = fetchWatchOrder(slug)
            if (order.isNotEmpty()) {
                for (entry in order) {
                    val node = entry.node ?: continue
                    val nodeSlug = node.slug ?: continue
                    val seasonNo = entry.sequence ?: (seasonNames.size + 1)
                    val seasonName = displayTitle(node.title) ?: "Part $seasonNo"

                    val watch = fetchWatch(nodeSlug)
                    val nodeSubCount = watch?.subEpisodes ?: node.subEpisodes
                    val nodeDubCount = watch?.dubEpisodes ?: node.dubEpisodes
                    watch?.episodes.orEmpty().forEachIndexed { index, ep ->
                        val num = ep.number ?: (index + 1)
                        if (isSubbed(ep, num, nodeSubCount)) {
                            subEpisodes.add(
                                buildEpisode(node.id ?: node.anilistId ?: 0, nodeSlug, num, ep, seasonNo, "sub")
                            )
                        }
                        if (isDubbed(ep, num, nodeDubCount)) {
                            dubEpisodes.add(
                                buildEpisode(node.id ?: node.anilistId ?: 0, nodeSlug, num, ep, seasonNo, "dub")
                            )
                        }
                    }
                    seasonNames.add(SeasonData(seasonNo, seasonName))
                }

                // Open the season that matches the clicked entry on the first visit.
                val openedSeason = order.firstOrNull { it.node?.slug == slug }?.sequence ?: 1
                val mainId = url.replace(mainUrl, "").replace("/", "").hashCode()
                if (DataStoreHelper.getResultSeason(mainId) == null) {
                    DataStoreHelper.setResultSeason(mainId, openedSeason)
                }
            }
        }

        if (seasonNames.isEmpty()) {
            // No watch order (or it failed): lay the episodes out flat as one season.
            val watch = fetchWatch(slug)
            val watched = watch?.episodes.orEmpty()
            // Not-yet-released series get no placeholder episodes: the API only
            // knows the announced total, so those entries would be unplayable.
            val count = if (notYetReleased) watched.size
                else maxOf(watched.size, info.episodes ?: 1, 1)
            val subCount = watch?.subEpisodes ?: info.subEpisodes
            val dubCount = watch?.dubEpisodes ?: info.dubEpisodes
            for (index in 0 until count) {
                val ep = watched.getOrNull(index)
                val num = ep?.number ?: (index + 1)
                if (isSubbed(ep, num, subCount)) {
                    subEpisodes.add(
                        buildEpisode(info.id ?: info.anilistId ?: 0, slug, num, ep, null, "sub")
                    )
                }
                if (isDubbed(ep, num, dubCount)) {
                    dubEpisodes.add(
                        buildEpisode(info.id ?: info.anilistId ?: 0, slug, num, ep, null, "dub")
                    )
                }
            }
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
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
            addSeasonNames(seasonNames)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ep = runCatching { Gson().fromJson(data, AniLightEpisodeData::class.java) }.getOrNull()
            ?: return false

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

        val videoHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$mainUrl/"
        )

        // Series episodes carry the language of the list they were opened from
        // (AniLightEpisodeData.lang), so only that language is played. Movies and
        // old cached episodes (lang == null) fall back to both.
        val langs = when (ep.lang) {
            "sub" -> listOf("sub")
            "dub" -> listOf("dub")
            else -> listOf("dub", "sub")
        }

        // Link order: source api dub -> Megaplay dub -> source api sub -> Megaplay sub.
        for (lang in langs) {
            val langLabel = if (lang == "sub") "Sub" else "Dub"

            // Direct streams from the primary (kira) and backup (misa) servers.
            for (backup in listOf(false, true)) {
                val res = fetchSources(ep.id, ep.number, lang, backup) ?: continue
                val provider = res.provider?.ifBlank { null }
                    ?.replaceFirstChar { it.uppercase() }
                    ?: if (backup) "Backup" else "Primary"

                for (src in res.sources.orEmpty()) {
                    val raw = src.url?.ifBlank { null } ?: continue
                    val url = "$mediaBase/$raw"
                    val q = src.quality?.trim()?.lowercase()
                    val quality = if (q != null && q.endsWith("p") && q.dropLast(1).toIntOrNull() != null) {
                        getQualityFromName(q)
                    } else {
                        Qualities.P1080.value
                    }
                    unique(
                        newExtractorLink(
                            source = name,
                            name = "$provider [$langLabel]",
                            url = url,
                            type = if (src.type.equals("hls", true)) ExtractorLinkType.M3U8
                            else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = quality
                            this.headers = videoHeaders
                        }
                    )
                }

                for (track in res.tracks.orEmpty()) {
                    if (!track.kind.equals("captions", true)) continue
                    val raw = track.url?.ifBlank { null } ?: continue
                    val label = track.label?.ifBlank { null }
                        ?: track.lang?.ifBlank { null } ?: "English"
                    uniqueSub(
                        newSubtitleFile(label, "$mediaBase/$raw") {
                            this.headers = videoHeaders
                        }
                    )
                }
            }

            // Megaplay iframe for this language, resolved by the extractor.
            val embed = if (lang == "sub") ep.embedSub else ep.embedDub
            if (!embed.isNullOrBlank()) {
                runCatching {
                    Megaplay().getUrl(embed, "$mainUrl/", uniqueSub, unique)
                }
            }
        }
        return found
    }

    // -------------------------------------------------------------- Helpers
    private fun toSearch(item: AniLightMedia): SearchResponse? {
        val slug = item.slug ?: return null
        val title = displayTitle(item.title) ?: return null
        return newAnimeSearchResponse(title, "$mainUrl/anime/$slug", typeOf(item.format)) {
            this.posterUrl = item.coverImage?.extraLarge
                ?: item.coverImage?.large ?: item.tmdb?.poster?.ifBlank { null }
            item.averageScore?.let { this.score = Score.from10(it / 10.0) }
            // Dub/sub badge next to the score on the home and search cards.
            addDubStatus(
                dubExist = (item.dubEpisodes ?: 0) > 0,
                subExist = (item.subEpisodes ?: 0) > 0,
                dubEpisodes = item.dubEpisodes,
                subEpisodes = item.subEpisodes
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

    private fun displayTitle(t: AniLightTitle?): String? =
        t?.english?.ifBlank { null } ?: t?.romaji?.ifBlank { null } ?: t?.native

    private fun encode(text: String): String =
        try { URLEncoder.encode(text, "UTF-8") } catch (_: Exception) { text }

    private fun cleanHtml(raw: String?): String? =
        raw?.let { Jsoup.parse(it.replace("<br>", "\n").replace("<BR>", "\n")).text().trim() }?.ifBlank { null }

    // Episode thumbnails: https://i.animepahe.pw/ snapshot images are
    // rewritten through the site's raw proxy
    // (https://raw.anilight.live/i.animepahe.pw/...); every other host is
    // returned unchanged so it loads exactly as before.
    private fun episodeThumb(img: String?): String? {
        val raw = img?.trim()?.ifBlank { null } ?: return null
        val path = when {
            raw.startsWith("https://", true) -> raw.substring(8)
            raw.startsWith("http://", true) -> raw.substring(7)
            raw.startsWith("//") -> raw.substring(2)
            else -> return img
        }
        if (path.substringBefore('/').lowercase() != episodeThumbHost) return img
        return "$rawImageBase/$path"
    }

    private suspend fun fetchWatch(slug: String): AniLightWatchResponse? =
        runCatching {
            app.get("$apiBase/watch/$slug", headers = headers).parsedSafe<AniLightWatchResponse>()
        }.getOrNull()

    // parsedSafe<List<T>>() erases the generic type at runtime and yields LinkedHashMap
    // elements, so deserialize with an explicit TypeReference instead.
    private suspend fun fetchWatchOrder(slug: String): List<AniLightWatchOrderEntry> =
        runCatching {
            val text = app.get("$apiBase/anime/$slug/watch-order", headers = headers).text
            mapper.readValue(text, object : TypeReference<List<AniLightWatchOrderEntry>>() {})
        }.getOrNull().orEmpty()

    private suspend fun fetchRecommendations(slug: String): List<SearchResponse> {
        val extra = runCatching {
            app.get("$apiBase/anime/$slug/extra", headers = headers).parsedSafe<AniLightExtra>()
        }.getOrNull() ?: return emptyList()

        val out = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        fun add(item: AniLightMedia?) {
            val recSlug = item?.slug ?: return
            if (!seen.add(recSlug)) return
            val recTitle = displayTitle(item.title) ?: return
            out.add(
                newAnimeSearchResponse(recTitle, "$mainUrl/anime/$recSlug", typeOf(item.format)) {
                    this.posterUrl = item.coverImage?.extraLarge
                        ?: item.coverImage?.large ?: item.tmdb?.poster?.ifBlank { null }
                    item.averageScore?.let { this.score = Score.from10(it / 10.0) }
                    // Dub/sub badge next to the score on recommendation cards.
                    addDubStatus(
                        dubExist = (item.dubEpisodes ?: 0) > 0,
                        subExist = (item.subEpisodes ?: 0) > 0,
                        dubEpisodes = item.dubEpisodes,
                        subEpisodes = item.subEpisodes
                    )
                }
            )
        }
        extra.recommendations?.nodes.orEmpty().forEach { it.mediaRecommendation?.let(::add) }
        extra.relations?.edges.orEmpty().forEach { add(it.node) }
        return out
    }

    // Title logo: site TMDB logos -> ani.zip Clearlogo/Clearart.
    private fun logoFromZip(zip: AniLightZip?): String? =
        zip?.images.orEmpty().firstOrNull { img ->
            img.coverType?.lowercase() == "clearlogo" || img.coverType?.lowercase() == "clearart"
        }?.url

    // Background: site TMDB backdrop -> ani.zip Fanart.
    private fun backdropFromZip(zip: AniLightZip?): String? =
        zip?.images.orEmpty().firstOrNull { it.coverType?.lowercase() == "fanart" }?.url

    private suspend fun fetchZip(anilistId: Int?, malId: Int?): AniLightZip? {
        val query = anilistId?.let { "anilist_id=$it" } ?: malId?.let { "mal_id=$it" } ?: return null
        return runCatching {
            app.get("$aniZipApi?$query").parsedSafe<AniLightZip>()
        }.getOrNull()
    }

    // ------------------------------------------------------------ TMDB fallback
    // ani.zip mappings carry a TMDB id for most entries; when it exists the images
    // endpoint is called directly (no title matching needed). Otherwise the title
    // is searched on TMDB. Logos prefer en -> none -> ja -> any (svg excluded),
    // backdrops prefer none -> en -> any.

    private suspend fun resolveTmdbArt(
        info: AniLightMedia,
        zip: AniLightZip?,
        isMovie: Boolean,
        year: Int?
    ): TmdbArtwork? {
        val tmdbId = zip?.mappings?.tmdbId
        if (tmdbId != null) {
            return fetchTmdbArtworkById(tmdbId, isMovie)
        }
        val primary = displayTitle(info.title)
        val romaji = info.title?.romaji?.ifBlank { null }
        return fetchTmdbArtwork(primary, isMovie, year)
            ?: if (romaji != null && romaji != primary) fetchTmdbArtwork(romaji, isMovie, year) else null
    }

    private suspend fun fetchTmdbArtworkById(tmdbId: Int, isMovie: Boolean): TmdbArtwork? =
        runCatching {
            val endpoint = if (isMovie) "movie" else "tv"
            val images = app.get("$tmdbApi/$endpoint/$tmdbId/images?api_key=$tmdbKey")
                .parsedSafe<TmdbImages>()
            TmdbArtwork(pickLogo(images), pickBackdrop(images))
        }.getOrNull()

    private fun pickLogo(images: TmdbImages?): String? {
        val logos = images?.logos.orEmpty()
            .filter { it.filePath?.endsWith(".svg", ignoreCase = true) != true }
        return (logos.firstOrNull { it.lang == "en" }
            ?: logos.firstOrNull { it.lang == null }
            ?: logos.firstOrNull { it.lang == "ja" }
            ?: logos.firstOrNull())?.filePath?.let { "$tmdbImg$it" }
    }

    private fun pickBackdrop(images: TmdbImages?): String? {
        val backdrops = images?.backdrops.orEmpty()
        return (backdrops.firstOrNull { it.lang == null }
            ?: backdrops.firstOrNull { it.lang == "en" }
            ?: backdrops.firstOrNull())?.filePath?.let { "$tmdbImg$it" }
    }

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

            val bestId = best?.id ?: return@runCatching null
            val images = app.get("$tmdbApi/$endpoint/$bestId/images?api_key=$tmdbKey")
                .parsedSafe<TmdbImages>()
            TmdbArtwork(pickLogo(images), pickBackdrop(images))
        }.getOrNull()
    }

    // The source session token is single-use, so a fresh one is minted for every
    // request before it is sent as the x-source-session header.
    private suspend fun fetchSources(
        id: Int,
        number: Int,
        lang: String,
        backup: Boolean
    ): AniLightSourcesResponse? {
        if (id <= 0) return null
        val verify = runCatching {
            app.post(
                "$apiBase/sources/verify",
                headers = headers + mapOf(
                    "Content-Type" to "application/json",
                    "Origin" to mainUrl
                ),
                requestBody = verifyBody
            ).parsedSafe<AniLightVerify>()
        }.getOrNull()
        val token = verify?.sessionToken?.ifBlank { null } ?: return null

        val url = "$apiBase/sources?id=$id&episode=$number&language=$lang" +
            if (backup) "&backup=true" else ""
        return runCatching {
            app.get(
                url,
                headers = headers + mapOf(
                    "x-source-session" to token,
                    "Origin" to mainUrl
                )
            ).parsedSafe<AniLightSourcesResponse>()
        }.getOrNull()
    }
}

/* =========================================================================
 * API data models
 * ========================================================================= */

// ------------------------------------------------------------ Filter/search

data class AniLightTitle(
    @JsonProperty("english") val english: String? = null,
    @JsonProperty("romaji") val romaji: String? = null,
    @JsonProperty("native") val native: String? = null
)

data class AniLightCover(
    @JsonProperty("extraLarge") val extraLarge: String? = null,
    @JsonProperty("large") val large: String? = null,
    @JsonProperty("medium") val medium: String? = null
)

data class AniLightTmdbLogos(
    @JsonProperty("english") val english: List<String>? = null,
    @JsonProperty("japanese") val japanese: List<String>? = null
) {
    fun firstLogo(): String? =
        english?.firstOrNull()?.ifBlank { null }
            ?: (english.orEmpty() + japanese.orEmpty()).firstOrNull()?.ifBlank { null }
}

data class AniLightTmdb(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("poster") val poster: String? = null,
    @JsonProperty("backdrop") val backdrop: String? = null,
    @JsonProperty("logos") val logos: AniLightTmdbLogos? = null
)

data class AniLightStartDate(
    @JsonProperty("year") val year: Int? = null,
    @JsonProperty("month") val month: Int? = null,
    @JsonProperty("day") val day: Int? = null
)

// Shared model for filter/browse rows, details and watch-order nodes.
data class AniLightMedia(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("anilistId") val anilistId: Int? = null,
    @JsonProperty("idMal") val idMal: Int? = null,
    @JsonProperty("title") val title: AniLightTitle? = null,
    @JsonProperty("coverImage") val coverImage: AniLightCover? = null,
    @JsonProperty("bannerImage") val bannerImage: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("genres") val genres: List<String>? = null,
    @JsonProperty("averageScore") val averageScore: Int? = null,
    @JsonProperty("popularity") val popularity: Int? = null,
    @JsonProperty("episodes") val episodes: Int? = null,
    @JsonProperty("subEpisodes") val subEpisodes: Int? = null,
    @JsonProperty("dubEpisodes") val dubEpisodes: Int? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("season") val season: String? = null,
    @JsonProperty("seasonYear") val seasonYear: Int? = null,
    @JsonProperty("startDate") val startDate: AniLightStartDate? = null,
    @JsonProperty("tmdb") val tmdb: AniLightTmdb? = null
)

data class AniLightPageInfo(
    @JsonProperty("currentPage") val currentPage: Int? = null,
    @JsonProperty("perPage") val perPage: Int? = null,
    @JsonProperty("total") val total: Int? = null,
    @JsonProperty("hasNextPage") val hasNextPage: Boolean? = null,
    @JsonProperty("lastPage") val lastPage: Int? = null
)

data class AniLightFilterResponse(
    @JsonProperty("pageInfo") val pageInfo: AniLightPageInfo? = null,
    @JsonProperty("media") val media: List<AniLightMedia>? = null
)

// ---------------------------------------------------------------- Watch

data class AniLightEmbedUrl(
    @JsonProperty("dub") val dub: String? = null,
    @JsonProperty("sub") val sub: String? = null
)

data class AniLightEpisode(
    @JsonProperty("number") val number: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("jp_title") val jpTitle: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("img") val img: String? = null,
    @JsonProperty("isFiller") val isFiller: Boolean? = null,
    @JsonProperty("embed_url") val embedUrl: AniLightEmbedUrl? = null,
    @JsonProperty("airedAt") val airedAt: String? = null,
    @JsonProperty("sub") val sub: Boolean? = null,
    @JsonProperty("dub") val dub: Boolean? = null,
    @JsonProperty("subReleased") val subReleased: Boolean? = null,
    @JsonProperty("dubReleased") val dubReleased: Boolean? = null
)

data class AniLightWatchResponse(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("subEpisodes") val subEpisodes: Int? = null,
    @JsonProperty("dubEpisodes") val dubEpisodes: Int? = null,
    @JsonProperty("episodes") val episodes: List<AniLightEpisode>? = null
)

// ------------------------------------------------------------ Watch order

data class AniLightWatchOrderEntry(
    @JsonProperty("sequence") val sequence: Int? = null,
    @JsonProperty("season") val season: Int? = null,
    @JsonProperty("part") val part: Int? = null,
    @JsonProperty("node") val node: AniLightMedia? = null
)

// ----------------------------------------------------------------- Extra

data class AniLightExtraRecommendation(
    @JsonProperty("mediaRecommendation") val mediaRecommendation: AniLightMedia? = null
)

data class AniLightExtraRelation(
    @JsonProperty("relationType") val relationType: String? = null,
    @JsonProperty("node") val node: AniLightMedia? = null
)

data class AniLightExtra(
    @JsonProperty("recommendations") val recommendations: AniLightExtraRecommendations? = null,
    @JsonProperty("relations") val relations: AniLightExtraRelations? = null
)

data class AniLightExtraRecommendations(
    @JsonProperty("nodes") val nodes: List<AniLightExtraRecommendation>? = null
)

data class AniLightExtraRelations(
    @JsonProperty("edges") val edges: List<AniLightExtraRelation>? = null
)

// --------------------------------------------------- ani.zip mappings

data class AniLightZipImage(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("coverType") val coverType: String? = null
)

data class AniLightZipMappings(
    @JsonProperty("themoviedb_id") val tmdbId: Int? = null
)

data class AniLightZip(
    @JsonProperty("images") val images: List<AniLightZipImage>? = null,
    @JsonProperty("mappings") val mappings: AniLightZipMappings? = null
)

// -------------------------------------------------------- Sources/verify

data class AniLightVerify(
    @JsonProperty("sessionToken") val sessionToken: String? = null,
    @JsonProperty("expiresAt") val expiresAt: Long? = null
)

data class AniLightSource(
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("size") val size: Long? = null,
    @JsonProperty("url") val url: String? = null
)

data class AniLightTrack(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("kind") val kind: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("default") val default: Boolean? = null,
    @JsonProperty("url") val url: String? = null
)

data class AniLightSourcesResponse(
    @JsonProperty("sources") val sources: List<AniLightSource>? = null,
    @JsonProperty("tracks") val tracks: List<AniLightTrack>? = null,
    @JsonProperty("provider") val provider: String? = null
)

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

// Episode payload passed through CloudStream to loadLinks(). `lang` is the
// dub status of the list the episode was opened from ("sub"/"dub"), or null
// for movies so loadLinks plays both languages.
data class AniLightEpisodeData(
    @JsonProperty("id") val id: Int,
    @JsonProperty("slug") val slug: String,
    @JsonProperty("number") val number: Int,
    @JsonProperty("embedSub") val embedSub: String? = null,
    @JsonProperty("embedDub") val embedDub: String? = null,
    @JsonProperty("lang") val lang: String? = null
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
