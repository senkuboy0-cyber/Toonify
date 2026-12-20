package com.haz

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import com.haz.settings.CfBypass
import com.haz.settings.CfStore
import com.haz.settings.WvLog
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * hindianimeszone.com - multi-audio anime, series, movies and Hindi fan-dubs.
 *
 * Site map (WordPress, "haz-*" theme):
 *   Latest releases   https://hindianimeszone.com/?haz_all_posts=1
 *   Series            https://hindianimeszone.com/category/series/   (paged /page/N/)
 *   Movies            https://hindianimeszone.com/category/movie/
 *   Fandub            https://hindianimeszone.com/category/hindi_fandub/
 *   Search            https://hindianimeszone.com/?s=<query>
 *
 * Cards:      article.haz-card -> a.haz-card-art (href + img data-src), .haz-card-title a
 * Post page:  h1 title, .haz-synopsis-text plot, og:image poster,
 *             div.episode blocks -> span.episode-title (series) or plain .btn-group (movie)
 *             with a.download-480p/720p/1080p links to
 *             https://002.hindianimeszone.com/download1.php?code=<code>&q=<quality>
 * Download:   download1.php pages (https://002.hindianimeszone.com/download1.php?...)
 *             are the ONLY Cloudflare-walled pages of this site. Wherever one of
 *             those download urls is used - load OR loadLinks, wherever the code
 *             works with it - the CfBypass WebView opens for it, solves the
 *             "Bot Verification" wall once per host and auto-reopens whenever the
 *             saved cookies stop working. Mainpage, search and load pages NEVER
 *             open the WebView; they just retry with refreshed cookies if another
 *             request refreshed them in the meantime.
 *             The page lists a.server-btn links (GDFlix, MEGA, GDShare, FilePress, PixelDrain)
 *             which are resolved by the extractors in Extractor.kt.
 *
 * Download-link markup (verified against the live site):
 *             div.episode > span.episode-title + span.language + div.button-group (older: div.btn-group)
 *             > a.download-480p/720p/1080p.server-btn[href=https://002.hindianimeszone.com/download1.php?file=...]
 */
class HindiAnimesZoneProvider : MainAPI() {
    override var mainUrl = "https://hindianimeszone.com"
    override var name = "HindiAnimesZone"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasDownloadSupport = true

    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.Cartoon
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        private const val TMDB_API = "https://api.themoviedb.org/3"
        private const val TMDB_KEY = "1865f43a0549ca50d341dd9ab8b29f49"
        private const val TMDB_IMG = "https://image.tmdb.org/t/p/original"

        private val normalizeRegex = Regex("[^a-zA-Z0-9]")
    }

    // Custom extractors (invoked directly from loadLinks by the server label)
    private val gdflix = Gdflix()
    private val filepress = Filepress()
    private val gdshare = GDShare()
    private val pixeldrain = PixelDrain()

    /** poster from the home/search lists, keyed by post url, reused in load() */
    private val posterCache = ConcurrentHashMap<String, String>()
    private fun key(u: String) = u.substringAfter("://").removePrefix("www.").trimEnd('/')

    // =========================================================================
    // Cloudflare / Bot-Verification handling
    // =========================================================================

    /** Headers with the WebView cookies saved for the url's host (main site or download host). */
    private fun headersFor(url: String, referer: String? = null): Map<String, String> {
        val h = mutableMapOf(
            "User-Agent" to CfStore.userAgent.ifBlank { USER_AGENT },
            "Referer" to (referer ?: "$mainUrl/")
        )
        val c = CfStore.cookiesFor(url)
        if (c.isNotBlank()) h["Cookie"] = c
        return h
    }

    /** download1.php pages on the numbered subhosts are the only Cloudflare-walled pages. */
    private fun isDownloadUrl(url: String): Boolean {
        if (url.contains("download1.php", ignoreCase = true)) return true
        val host = CfStore.hostOf(url)
        return host != "hindianimeszone.com" && host.endsWith(".hindianimeszone.com")
    }

    /**
     * GET with the saved cookies.
     *
     * Only download urls (002.hindianimeszone.com/download1.php...) may open the
     * WebView on a block - and they do so wherever they are used (load OR loadLinks).
     * Every other url (mainpage, search, post pages) NEVER opens the WebView: on a
     * block it only retries once when a parallel request has refreshed the cookies
     * in the meantime.
     */
    private suspend fun cfGet(url: String, referer: String? = null): NiceResponse {
        val sentCookies = CfStore.cookiesFor(url)
        WvLog.i("cfGet", "GET $url | sentCookies=[${WvLog.cookieNames(sentCookies)}]")
        val r = app.get(url, headers = headersFor(url, referer), timeout = 60)
        if (!CfBypass.isBlocked(r)) return r

        val solved = if (isDownloadUrl(url)) {
            WvLog.i("cfGet", "$url is a DOWNLOAD url -> WebView is ALLOWED here")
            CfBypass.solveOnce(url, sentCookies, hardWall = CfBypass.isHardWall(r))
        } else {
            val now = CfStore.cookiesFor(url)
            WvLog.e("cfGet", "$url is NOT a download url -> WebView NEVER opens here; only retrying if cookies were refreshed by another request meanwhile")
            now.isNotBlank() && now != sentCookies
        }
        return if (solved) {
            val r2 = app.get(url, headers = headersFor(url, referer), timeout = 60)
            if (CfBypass.isBlocked(r2)) {
                // the fresh cookies do NOT unblock this host: remember it, so the next
                // block can never be waved away as a "false positive with fresh cookies"
                CfBypass.markCookiesFailed(url)
                WvLog.e("cfGet", "RETRY $url after solve -> code=${r2.code} STILL BLOCKED")
                r2
            } else {
                WvLog.i("cfGet", "RETRY $url after solve -> code=${r2.code} OK")
                r2
            }
        } else {
            WvLog.e("cfGet", "solve failed for $url -> returning the BLOCKED page (code=${r.code})")
            r
        }
    }

    // =========================================================================
    // Main CloudStream Overrides
    // =========================================================================

    override val mainPage = mainPageOf(
        "$mainUrl/?haz_all_posts=1" to "Latest releases",
        "$mainUrl/category/series/" to "Series",
        "$mainUrl/category/movie/" to "Movies",
        "$mainUrl/category/hindi_fandub/" to "Fandub"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val isAllPosts = request.data.contains("haz_all_posts")

        val url = when {
            isAllPosts && page <= 1 -> request.data
            isAllPosts -> "$mainUrl/?haz_all_posts=1&paged=$page"
            page <= 1 -> request.data
            else -> "${request.data.trimEnd('/')}/page/$page/"
        }

        val doc = cfGet(url).document
        var items = parseCards(doc)

        // alternative pagination format for the custom "all posts" template
        if (items.isEmpty() && isAllPosts && page > 1) {
            val altUrl = "$mainUrl/page/$page/?haz_all_posts=1"
            items = parseCards(cfGet(altUrl).document)
        }

        val hasNext = items.isNotEmpty() && (
            doc.selectFirst("a.page-numbers.next, a.next.page-numbers") != null || items.size >= 20
            )
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val q = encodeUri(query)
        val url = if (page <= 1) "$mainUrl/?s=$q" else "$mainUrl/?s=$q&paged=$page"
        val doc = cfGet(url).document
        val items = parseCards(doc)
        return newSearchResponseList(items, items.size >= 20)
    }

    // =========================================================================
    // Card / post parsing
    // =========================================================================

    private fun parseCards(doc: Document): List<SearchResponse> {
        return doc.select("article.haz-card").mapNotNull { card ->
            val a = card.selectFirst(".haz-card-title a") ?: card.selectFirst("a.haz-card-art")
            ?: return@mapNotNull null
            val href = a.attr("href").ifBlank { return@mapNotNull null }
            val url = if (href.startsWith("http")) href else "$mainUrl$href"

            val rawTitle = a.attr("title").ifBlank { a.text() }.trim()
            if (rawTitle.isBlank()) return@mapNotNull null
            val title = displayTitle(rawTitle)

            val img = card.selectFirst("img")
            val poster = img?.attr("data-src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("data-lazy-src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("src")?.takeIf { it.startsWith("http") && !it.startsWith("data:") }

            if (!poster.isNullOrBlank()) posterCache.putIfAbsent(key(url), poster)

            val cardClasses = card.className()
            val isSeries = cardClasses.contains("category-series") ||
                card.selectFirst(".haz-episode-summary") != null

            if (isSeries) {
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
            } else {
                newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
            }
        }
    }

    /** One download block on a post page (an "episode" for series, the file itself for movies). */
    private data class EpisodeBlock(
        val title: String?,          // "Episode 144" for series, null for movies
        val language: String?,       // "Hindi-Eng-Jpn" / "Multi Audio"
        val links: List<String>      // download1.php urls (one per quality)
    )

    /**
     * Parses every div.episode that carries download links. Only DIRECT children count:
     * some posts wrap the blocks inside another div.episode (nested copies), and the
     * "How to Download" guide block uses the same class without any links.
     *
     * The site wraps the quality buttons in a div whose class is "button-group"
     * (older posts use "btn-group") - both are accepted, plus a fallback that
     * takes any child div containing download1.php anchors.
     */
    private fun parseEpisodeBlocks(doc: Document): List<EpisodeBlock> {
        return doc.select("div.episode").mapNotNull { el ->
            val titleEl = el.children().firstOrNull {
                it.tagName() == "span" && it.hasClass("episode-title")
            }
            val langEl = el.children().firstOrNull {
                it.tagName() == "span" && it.hasClass("language")
            }
            val group = el.children().firstOrNull {
                it.tagName() == "div" && (it.hasClass("button-group") || it.hasClass("btn-group"))
            } ?: el.children().firstOrNull { div ->
                div.tagName() == "div" && div.select("a[href]")
                    .any { it.attr("href").contains("download1.php", ignoreCase = true) }
            } ?: return@mapNotNull null

            val links = group.select("a[href]")
                .map { it.attr("abs:href").ifBlank { it.attr("href") }.trim() }
                .filter { it.contains("download1.php", ignoreCase = true) }
            if (links.isEmpty()) return@mapNotNull null

            EpisodeBlock(
                title = titleEl?.text()?.trim()?.takeIf { it.isNotBlank() },
                language = langEl?.text()?.trim()?.takeIf { it.isNotBlank() },
                links = links
            )
        }
    }

    // =========================================================================
    // Title cleaning + TMDB
    // =========================================================================

    /**
     * Cleans a site title for display and TMDB search (applied on the main page,
     * search results and the load page):
     *   "Overgeared Season 1 Multi Audio [Hindi-...] 480p ..."          -> "Overgeared"
     *   "Doraemon ... BluRay (2026) MultiAudio [Hindi-...] 480p ..."    -> "Doraemon ..."
     *   anything "(...)" / "{...}"                                      -> cut from the bracket on
     */
    private fun cleanTitle(raw: String): String {
        var t = raw.trim()
        // 1) cut from "Season" onward
        Regex("""(?i)\bseason\b""").find(t)?.let { t = t.substring(0, it.range.first) }
        // 2) cut from "BluRay" (any case) onward
        Regex("""(?i)\bbluray\b""").find(t)?.let { t = t.substring(0, it.range.first) }
        // 3) cut from the first "(" or "{" onward
        val bracketIndex = listOf('(', '{')
            .mapNotNull { ch -> t.indexOf(ch).takeIf { idx -> idx >= 0 } }
            .minOrNull()
        if (bracketIndex != null) t = t.substring(0, bracketIndex)
        return t.trim().trimEnd('-', '|').trim()
    }

    /**
     * A leading bracket group such as "(18+)" is part of the on-site title but
     * must not be sent to TMDB. Splits it off and returns (tagOrNull, rest):
     *   "(18+) Adams Sweet Agony (2025) Multi Audio 480p" -> ("(18+)", "Adams Sweet Agony (2025) Multi Audio 480p")
     */
    private fun splitLeadingTag(raw: String): Pair<String?, String> {
        val t = raw.trim()
        val m = Regex("""^(\([^)]*\)|\{[^}]*\})\s*""").find(t) ?: return null to t
        val tag = m.groupValues[1]
        return tag to t.removePrefix(tag).trim()
    }

    /**
     * Title shown in the app. A leading bracket tag is PRESERVED:
     *   "(18+) Adams Sweet Agony (2025) Multi Audio 480p" -> "(18+) Adams Sweet Agony"
     */
    private fun displayTitle(raw: String): String {
        val (tag, rest) = splitLeadingTag(raw)
        val cleaned = cleanTitle(rest)
        if (tag == null) return cleaned
        return if (cleaned.isBlank()) raw.trim() else "$tag $cleaned"
    }

    /**
     * Title used for the TMDB search. A leading bracket tag is STRIPPED:
     *   "(18+) Adams Sweet Agony (2025) Multi Audio 480p" -> "Adams Sweet Agony"
     */
    private fun searchTitle(raw: String): String {
        val (_, rest) = splitLeadingTag(raw)
        return cleanTitle(rest)
    }

    /** "Season 7" in the raw title -> 7 (episodes keep their global numbering). */
    private fun seasonFromTitle(raw: String): Int =
        Regex("""(?i)\bseason\s*(\d{1,2})\b""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    /** "(2026)" or a bare 19xx/20xx year inside the raw title. */
    private fun yearFromTitle(raw: String): Int? =
        Regex("""\((19\d{2}|20\d{2})\)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()

    private fun encodeUri(text: String): String = try {
        URLEncoder.encode(text, "UTF-8")
    } catch (e: Exception) {
        text.replace(" ", "%20")
    }

    private fun normalizeTitle(s: String?): String =
        s?.lowercase()?.replace(normalizeRegex, "") ?: ""

    private fun getResultYear(result: TmdbResult): Int? =
        (result.releaseDate ?: result.firstAirDate)?.substringBefore("-")?.toIntOrNull()

    private fun yearMatches(tmdbYear: Int?, siteYear: Int?): Boolean {
        if (siteYear == null || tmdbYear == null) return true
        return kotlin.math.abs(tmdbYear - siteYear) <= 1
    }

    private suspend fun fetchTmdbDetails(title: String, isSeries: Boolean, year: Int?): TmdbDetails {
        return try {
            val searchEndpoint = if (isSeries) "tv" else "movie"
            val safeTitle = encodeUri(title)
            val searchRes = app.get("$TMDB_API/search/$searchEndpoint?api_key=$TMDB_KEY&query=$safeTitle")
                .parsedSafe<TmdbSearch>()

            val results = searchRes?.results ?: emptyList()
            if (results.isEmpty()) return TmdbDetails(null, null, null, null, null)

            val norm = normalizeTitle(title)
            var best = results.firstOrNull {
                normalizeTitle(it.title ?: it.name) == norm ||
                    normalizeTitle(it.originalTitle ?: it.originalName) == norm
            }
            if (best == null) best = results.firstOrNull { yearMatches(getResultYear(it), year) }
            if (best == null) best = results.firstOrNull {
                val tn = normalizeTitle(it.title ?: it.name)
                tn.isNotEmpty() && (tn.startsWith(norm) || norm.startsWith(tn))
            }
            val tmdbId = best?.id ?: return TmdbDetails(null, null, null, null, null)

            val images = app.get("$TMDB_API/$searchEndpoint/$tmdbId/images?api_key=$TMDB_KEY")
                .parsedSafe<TmdbImages>()

            var logoUrl: String? = null
            var backdropUrl: String? = null
            var posterUrl: String? = null

            if (images != null) {
                val validLogos = images.logos?.filter { it.filePath?.endsWith(".svg", true) != true } ?: emptyList()
                val bestLogo = validLogos.firstOrNull { it.lang == "en" }
                    ?: validLogos.firstOrNull { it.lang == null }
                    ?: validLogos.firstOrNull { it.lang == "ja" }
                    ?: validLogos.firstOrNull()
                bestLogo?.filePath?.let { logoUrl = "$TMDB_IMG$it" }

                val backdrops = images.backdrops ?: emptyList()
                val bestBackdrop = backdrops.firstOrNull { it.lang == null }
                    ?: backdrops.firstOrNull { it.lang == "en" }
                    ?: backdrops.firstOrNull()
                bestBackdrop?.filePath?.let { backdropUrl = "$TMDB_IMG$it" }

                val posters = images.posters ?: emptyList()
                val bestPoster = posters.firstOrNull { it.lang == "en" }
                    ?: posters.firstOrNull { it.lang == null }
                    ?: posters.firstOrNull()
                bestPoster?.filePath?.let { posterUrl = "$TMDB_IMG$it" }
            }

            TmdbDetails(tmdbId, searchEndpoint, logoUrl, backdropUrl, posterUrl)
        } catch (e: Exception) {
            TmdbDetails(null, null, null, null, null)
        }
    }

    /** Enriches episodes with TMDB names / stills for the season this post covers. */
    private suspend fun applyTmdbEpisodeMetadata(
        entries: List<EpisodeEntry>,
        tmdbDetails: TmdbDetails,
        season: Int
    ) {
        val tmdbId = tmdbDetails.id ?: return
        if (tmdbDetails.type != "tv" || entries.isEmpty()) return
        try {
            val seasonData = app.get("$TMDB_API/tv/$tmdbId/season/$season?api_key=$TMDB_KEY")
                .parsedSafe<TmdbSeason>()
            val tmdbEps = seasonData?.episodes ?: return

            entries.forEachIndexed { index, entry ->
                val byNumber = if (entry.number != null) {
                    tmdbEps.firstOrNull { it.episodeNumber == entry.number }
                } else {
                    null
                }
                val match = byNumber
                    ?: tmdbEps.getOrNull(index)
                    ?: return@forEachIndexed

                match.name?.takeIf { it.isNotEmpty() }?.let { entry.finalName = it }
                match.stillPath?.takeIf { it.isNotEmpty() }?.let { entry.finalPoster = "$TMDB_IMG$it" }
            }
        } catch (e: Exception) {
            Log.e("HindiAnimesZone", "TMDB episode metadata failed: ${e.message}")
        }
    }

    /** One series episode ready for newEpisode(). */
    private class EpisodeEntry(
        val number: Int?,
        val language: String?,
        val data: String
    ) {
        var finalName: String = number?.let { "Episode $it" } ?: "Episode"
        var finalPoster: String? = null
    }

    // =========================================================================
    // load
    // =========================================================================

    override suspend fun load(url: String): LoadResponse {
        WvLog.i("load", "details page: $url")
        val document = try {
            cfGet(url).document
        } catch (e: Exception) {
            WvLog.e("load", "details page request FAILED: ${e.message}")
            return newMovieLoadResponse("Error", url, TvType.Movie, "")
        }

        val rawTitle = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - Hindi Anime Zone")?.trim()
            ?: url.trimEnd('/').substringAfterLast("/").replace("-", " ")

        val display = displayTitle(rawTitle)
        val clean = searchTitle(rawTitle)
        val year = yearFromTitle(rawTitle)
        val plot = document.selectFirst(".haz-synopsis-text")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        var poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: posterCache[key(url)]

        val blocks = parseEpisodeBlocks(document)

        // structure diagnostics: WHY did we get 0/N download links?
        run {
            val eps = document.select("div.episode").size
            val groups = document.select("div.episode > div.button-group, div.episode > div.btn-group").size
            val anchors = document.select("a[href*=download1.php]").size
            val fallbackGroups = document.select("div.episode > div").count { div ->
                div.select("a[href]").any { it.attr("href").contains("download1.php", ignoreCase = true) }
            }
            WvLog.i("load", "download-link structure: div.episode=$eps buttonGroups=$groups fallbackGroups=$fallbackGroups downloadAnchors=$anchors -> parsed blocks=${blocks.size} links=${blocks.sumOf { it.links.size }}")
            if (blocks.isEmpty()) {
                if (anchors > 0) WvLog.e("load", "download anchors EXIST ($anchors) but parseEpisodeBlocks matched none -> selectors in parseEpisodeBlocks are outdated!")
                else WvLog.e("load", "the details page contains NO download1.php anchors at all (page may be bot-walled or the post has no downloads)")
            }
        }

        // Details-page pre-solve: the post page just gave us the download1.php urls.
        // Take ANY ONE of them and fetch it once now - if the download host is
        // bot-walled, the CfBypass WebView opens right HERE (at load time), solves
        // the wall once, and loadLinks later reuses the fresh cookies for every
        // quality page instead of failing silently.
        val firstLink = blocks.flatMap { it.links }.firstOrNull()
        if (firstLink != null) {
            if (CfStore.capturedPageFor(firstLink) != null) {
                WvLog.i("load", "PRE-SOLVE skipped - a verified page capture already exists for this download url")
            } else {
                WvLog.i("load", "PRE-SOLVE: fetching the first download link NOW so the WebView opens here -> $firstLink")
                runCatching {
                    val r = cfGet(firstLink, referer = "$mainUrl/")
                    WvLog.i("load", "pre-solve done -> code=${r.code}")
                }.onFailure { WvLog.e("load", "pre-solve request failed: ${it.message}") }
            }
        } else {
            WvLog.e("load", "NO download link available for pre-solve (no links parsed above)")
        }

        val isSeries = blocks.any { it.title != null }

        val tmdbDetails = fetchTmdbDetails(clean, isSeries, year)

        val posterOut = poster?.takeIf { it.startsWith("http") } ?: tmdbDetails.poster
        val backdrop = tmdbDetails.backdrop ?: posterOut
        poster = posterOut

        val recommendations = parseCards(document).take(24)

        if (!isSeries) {
            val data = blocks.flatMap { it.links }.distinct().joinToString("\n")
            return newMovieLoadResponse(display, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.logoUrl = tmdbDetails.logo
                this.recommendations = recommendations
            }
        }

        val season = seasonFromTitle(rawTitle)

        val entries = blocks.filter { it.title != null }.map { block ->
            val number = Regex("""(?i)episode\s*(\d{1,4})""").find(block.title ?: "")
                ?.groupValues?.get(1)?.toIntOrNull()
            EpisodeEntry(
                number = number,
                language = block.language,
                data = block.links.distinct().joinToString("\n")
            )
        }

        applyTmdbEpisodeMetadata(entries, tmdbDetails, season)

        val episodes = entries.mapIndexed { index, entry ->
            newEpisode(entry.data) {
                this.name = entry.finalName
                this.season = season
                this.episode = entry.number ?: (index + 1)
                this.posterUrl = entry.finalPoster
            }
        }

        return newTvSeriesLoadResponse(display, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.logoUrl = tmdbDetails.logo
            this.recommendations = recommendations
        }
    }

    // =========================================================================
    // loadLinks
    // =========================================================================

    /**
     * data = download1.php urls (one per quality) joined with newlines.
     * Each page is bot-walled; the WebView opens automatically on the first one
     * (parallel page fetches wait on the same mutex and reuse its cookies).
     * Each page lists a.server-btn download servers dispatched to the extractors.
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val urls = data.split("\n").map { it.trim() }
            .map { it.removePrefix("$mainUrl/") }
            .filter { it.startsWith("http") }
            .distinct()
        WvLog.i("loadLinks", "received data='${data.take(180)}' -> ${urls.size} download page(s): ${urls.joinToString(" | ")}")
        if (urls.isEmpty()) WvLog.e("loadLinks", "NO download urls arrived -> nothing will be played (check the load() structure lines above)")

        // one parallel chain per quality page (a movie usually has 3-4)
        val results = coroutineScope {
            urls.map { u ->
                async {
                    runCatching { processDownloadPage(u, subtitleCallback, callback) }
                        .getOrElse {
                            WvLog.e("loadLinks", "download page failed $u: ${it.message}")
                            false
                        }
                }
            }.awaitAll()
        }
        return results.any { it }
    }

    /** Fetches one download page and dispatches every server button on it. */
    private suspend fun processDownloadPage(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // a page the WebView really verified is parsed from the captured html -
        // one request less, and it works even when okhttp + cookies still get blocked
        val captured = CfStore.capturedPageFor(pageUrl)
        val doc = if (captured != null) {
            Jsoup.parse(captured, pageUrl)
        } else {
            cfGet(pageUrl, referer = "$mainUrl/").document
        }
        val buttons = doc.select("a.server-btn[href]")
        val labels = buttons.map { b -> b.attr("data-label").trim().ifBlank { b.text().trim() } }
        WvLog.i("downloadPage", "$pageUrl -> ${buttons.size} server button(s): ${labels.joinToString(", ").ifBlank { "NONE" }}")
        if (buttons.isEmpty()) WvLog.e("downloadPage", "$pageUrl has NO a.server-btn elements (page still bot-walled, cookies useless, or markup changed)")
        var found = false
        for (btn in buttons) {
            val link = btn.attr("href").trim()
            if (link.isBlank()) continue
            val server = btn.attr("data-label").trim().ifBlank { btn.text().trim() }
            if (server.isBlank()) continue
            val ok = runCatching {
                invokeServerExtractor(server, link, pageUrl, subtitleCallback, callback)
            }.getOrDefault(false)
            found = found || ok
        }
        return found
    }

    /** Dispatches one download server button to the matching extractor. */
    private suspend fun invokeServerExtractor(
        server: String,
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // count what the extractor actually emits so empty results report failure
        var emitted = 0
        val counting: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }
        WvLog.i("server", "dispatch '$server' -> $url")
        when {
            server.contains("gdflix", true) || url.contains("gdflix", true) -> {
                gdflix.getUrl(url, referer, subtitleCallback, counting)
            }

            server.contains("filepress", true) || url.contains("filepress", true) ||
                url.contains("filebee", true) -> {
                filepress.getUrl(url, referer, subtitleCallback, counting)
            }

            server.contains("gdshare", true) || url.contains("gdshare", true) -> {
                gdshare.getUrl(url, referer, subtitleCallback, counting)
            }

            server.contains("pixeldrain", true) || url.contains("pixeldra", true) -> {
                pixeldrain.getUrl(url, referer, subtitleCallback, counting)
            }

            // MEGA and other non-streamable hosts are skipped silently
            server.contains("mega", true) -> {
                WvLog.i("server", "'$server' skipped (mega / non-streamable host)")
                return false
            }

            else -> {
                val ok = runCatching { loadExtractor(url, referer, subtitleCallback, counting) }
                    .onFailure { WvLog.e("server", "loadExtractor($url) failed: ${it.message}") }
                    .isSuccess
                WvLog.i("server", "generic loadExtractor '$server' -> emitted=$emitted ok=$ok")
                return ok
            }
        }
        WvLog.i("server", "'$server' finished -> emitted=$emitted")
        return emitted > 0
    }
}

// =========================================================================
// TMDB Data Classes
// =========================================================================

data class TmdbImages(
    @JsonProperty("logos") val logos: List<TmdbImage>? = null,
    @JsonProperty("backdrops") val backdrops: List<TmdbImage>? = null,
    @JsonProperty("posters") val posters: List<TmdbImage>? = null
)

data class TmdbImage(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val lang: String? = null
)

data class TmdbResult(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("media_type") val mediaType: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null
)

data class TmdbSearch(
    @JsonProperty("results") val results: List<TmdbResult>? = null
)

data class TmdbSeason(
    @JsonProperty("episodes") val episodes: List<TmdbEpisode>? = null
)

data class TmdbEpisode(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null
)

data class TmdbDetails(
    val id: Int?,
    val type: String?,
    val logo: String?,
    val backdrop: String?,
    val poster: String?
)
