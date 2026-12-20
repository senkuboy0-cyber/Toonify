package com.haz

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import com.haz.settings.CfBypass
import com.haz.settings.CfSilentFetch
import com.haz.settings.CfStore
import com.haz.settings.WvLog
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
 *             are the ONLY Cloudflare-walled pages of this site.
 *             loadLinks is the ONLY place where the WebView may ever open, and
 *             only for a REALLY bot-walled download page: stale cookies -> one
 *             visible solve (auto-pass, auto-close); fresh cookies that okhttp
 *             cannot use -> an INVISIBLE offscreen WebView fetch (CfSilentFetch).
 *             Mainpage, search and load NEVER open the WebView - and neither does
 *             anything else.
 *             The page lists download-server buttons (a.server-btn historically;
 *             see serverButtons() for the full fallback chain - class-based and
 *             host-based - and dumpStructure() for the ground-truth log) which
 *             are resolved by the extractors in Extractor.kt, plus DIRECT
 *             .mkv/.mp4 links that are emitted as-is.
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

    /** Headers with the WebView cookies saved for the url's host (main site or download host).
     *  The User-Agent is the SAME one the WebView uses (clearance cookies are UA-bound). */
    private fun headersFor(url: String, referer: String? = null): Map<String, String> {
        val h = mutableMapOf(
            "User-Agent" to CfStore.userAgent.ifBlank { CfStore.DEFAULT_UA },
            "Referer" to (referer ?: "$mainUrl/")
        )
        val c = CfStore.cookiesFor(url)
        if (c.isNotBlank()) h["Cookie"] = c
        return h
    }

    /**
     * GET with the saved cookies. NEVER opens the WebView - not on the mainpage,
     * not on search, not on load, and not on download pages either. On a block it
     * retries ONCE when a parallel request refreshed the cookies meanwhile;
     * everything else (deciding whether a wall must be solved) lives in
     * [processDownloadPage], the ONLY place a WebView may ever open.
     */
    private suspend fun cfGet(url: String, referer: String? = null): NiceResponse {
        val sentCookies = CfStore.cookiesFor(url)
        WvLog.i("cfGet", "GET $url | sentCookies=[${WvLog.cookieNames(sentCookies)}]")
        val r = app.get(url, headers = headersFor(url, referer), timeout = 60)
        if (!CfBypass.isBlocked(r)) return r

        WvLog.e("cfGet", "BLOCKED (code=${r.code}) -> the WebView NEVER opens from cfGet; one retry if cookies changed meanwhile")
        val now = CfStore.cookiesFor(url)
        if (now.isNotBlank() && now != sentCookies) {
            val r2 = app.get(url, headers = headersFor(url, referer), timeout = 60)
            if (CfBypass.isBlocked(r2)) {
                WvLog.e("cfGet", "RETRY $url with refreshed cookies -> code=${r2.code} STILL BLOCKED")
            } else {
                WvLog.i("cfGet", "RETRY $url with refreshed cookies -> code=${r2.code} OK")
            }
            return r2
        }
        WvLog.e("cfGet", "no refreshed cookies -> returning the BLOCKED page (code=${r.code})")
        return r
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

        // NOTE: the old "PRE-SOLVE" (fetching a download page here so the WebView
        // opened at load time) is GONE on purpose. The WebView now opens ONLY
        // inside loadLinks, and only when a download page is REALLY bot-walled.
        WvLog.i("load", "${blocks.sumOf { it.links.size }} download link(s) parsed - the WebView (if ever needed) opens ONLY later in loadLinks")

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
     * Pages are processed ONE AFTER ANOTHER (not in parallel): the first page may
     * trigger the single WebView solve, later pages reuse its cookies and captures.
     * Parallel chains each hitting the wall was one reason the WebView seemed to
     * open "in a loop".
     * Each page lists download-server buttons (see serverButtons) dispatched to the extractors.
     *
     * Every decision point that can stop a video url from reaching the player
     * appends a reason to [why]; the final "RESULT:" lines list ALL reasons -
     * that is the log that answers "why did loadLinks not send a video url".
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val why = mutableListOf<String>()

        val raw = data.split("\n").map { it.trim() }.filter { it.isNotBlank() }
        if (raw.isEmpty()) why.add("loadLinks data is BLANK - load() stored no download urls in this episode/movie")
        val urls = raw.map { it.removePrefix("$mainUrl/") }
            .filter { it.startsWith("http") }
            .distinct()
        if (raw.isNotEmpty() && urls.isEmpty()) {
            why.add("loadLinks had ${raw.size} non-blank line(s) but NONE started with http: data='${data.take(120)}'")
        }
        WvLog.i("loadLinks", "received data='${data.take(180)}' -> ${urls.size} download page(s): ${urls.joinToString(" | ")}")
        if (urls.isEmpty()) WvLog.e("loadLinks", "NO download urls arrived -> nothing will be played (check the load() structure lines above)")

        var any = false
        for (u in urls) {
            val ok = runCatching { processDownloadPage(u, subtitleCallback, callback, why) }
                .getOrElse {
                    why.add("$u: processDownloadPage CRASHED: ${it.javaClass.simpleName}: ${it.message}")
                    WvLog.e("loadLinks", "download page failed $u: ${it.message}")
                    false
                }
            if (ok) WvLog.i("loadLinks", "download page $u -> links dispatched to extractors")
            any = any || ok
        }

        // THE verdict: one place that says exactly why (or why not) a video url was sent
        if (any) {
            WvLog.i("loadLinks", "RESULT: video url(s) WERE sent to the player (see the 'server' lines above for counts)")
        } else {
            WvLog.e("loadLinks", "RESULT: NO video url was sent to the player. ${why.size} reason(s):")
            why.forEachIndexed { idx, r -> WvLog.e("loadLinks", "  reason ${idx + 1}: $r") }
        }
        return any
    }

    /**
     * Fetches one download page and dispatches every server button on it.
     *
     * Order (cheapest first, visible WebView LAST):
     *  1. html captured by an earlier WebView verify of THIS url -> parse it.
     *  2. plain request with the saved cookies -> parse when it is not blocked
     *     and really contains a.server-btn. A fine page WITHOUT buttons is a
     *     markup problem, NOT a wall -> NO WebView for it (that nagging was the
     *     "WebView opens even when Cloudflare is not blocking" bug).
     *  3. the page IS walled:
     *     a. cookies stale/missing -> ONE visible WebView solve (auto-pass,
     *        auto-close), then parse the captured page or retry the request
     *     b. otherwise / still blocked -> SILENT offscreen WebView fetch
     *        (CfSilentFetch) - passes the wall invisibly, returns the html
     *     c. last resort -> a visible WebView solve again (budget-limited)
     */
    private suspend fun processDownloadPage(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        why: MutableList<String>
    ): Boolean {
        // 1) a page the WebView really verified earlier is parsed from the capture
        val captured = CfStore.capturedPageFor(pageUrl)
        if (captured != null) {
            val buttons = serverButtons(Jsoup.parse(captured, pageUrl))
            if (buttons.isNotEmpty()) {
                WvLog.i("downloadPage", "$pageUrl -> ${buttons.size} server button(s) FROM CAPTURE")
                return dispatchButtons(buttons, pageUrl, subtitleCallback, callback, why)
            }
            why.add("$pageUrl: saved WebView capture (${captured.length} chars) has NO server buttons -> cannot dispatch anything from it")
            WvLog.i("downloadPage", "capture for $pageUrl has no server-btn -> falling back to a live fetch")
        } else {
            WvLog.i("downloadPage", "$pageUrl -> no saved capture, trying a live HTTP fetch")
        }

        // 2) plain request with the saved cookies (cfGet never opens a WebView)
        val r = runCatching { cfGet(pageUrl, referer = "$mainUrl/") }.getOrNull()
        if (r == null) {
            why.add("$pageUrl: cfGet CRASHED (network error / timeout) -> no html at all, nothing to parse")
        } else if (!CfBypass.isBlocked(r)) {
            val buttons = serverButtons(r.document)
            if (buttons.isNotEmpty()) {
                WvLog.i("downloadPage", "$pageUrl -> ${buttons.size} server button(s) FROM HTTP (code=${r.code})")
                return dispatchButtons(buttons, pageUrl, subtitleCallback, callback, why)
            }
            // fine page but NO recognizable buttons: dump the REAL markup (ground
            // truth for the selectors), then try ONE invisible offscreen fetch -
            // the buttons may be built by JavaScript. No visible dialog ever.
            WvLog.e("downloadPage", "$pageUrl is NOT blocked (code=${r.code}, title='${r.document.title().take(80).ifBlank { "(no title)" }}') but has NO server buttons -> structure DUMP follows")
            dumpStructure(r.document, "static")
            WvLog.i("downloadPage", "$pageUrl: trying ONE invisible offscreen fetch (buttons may be JS-rendered)")
            val html2 = runCatching { CfSilentFetch.fetchHtml(pageUrl) }.getOrNull()
            if (html2 != null) {
                CfStore.saveCapturedPage(pageUrl, html2)
                val b2 = serverButtons(Jsoup.parse(html2, pageUrl))
                if (b2.isNotEmpty()) {
                    WvLog.i("downloadPage", "$pageUrl -> ${b2.size} server button(s) FROM RENDERED PAGE (invisible fetch)")
                    return dispatchButtons(b2, pageUrl, subtitleCallback, callback, why)
                }
                WvLog.e("downloadPage", "$pageUrl: the RENDERED page also has no server buttons -> its structure DUMP follows")
                dumpStructure(Jsoup.parse(html2, pageUrl), "rendered")
            } else {
                why.add("$pageUrl: invisible offscreen fetch returned NULL (no activity or WebView engine failed)")
            }
            why.add(
                "$pageUrl: HTTP OK (code=${r.code}, ${r.document.html().length} chars) but NO recognizable download-server button " +
                    "(checked a.server-btn, btn/button classes, known file-host hrefs, direct .mkv/.mp4) - the structure DUMP above shows the real markup"
            )
            WvLog.e("downloadPage", "$pageUrl: giving up on this page - no visible WebView was opened")
            return false
        } else {
            why.add("$pageUrl: HTTP request BLOCKED by Cloudflare (code=${r.code}) -> waiting for the WebView engine")
        }

        // 3) the page really is walled -> the WebView engine is needed
        if (!CfStore.autoWebView) {
            why.add("$pageUrl: page IS Cloudflare-walled but the Auto WebView switch is OFF in Settings -> cannot pass the wall")
            WvLog.e("downloadPage", "$pageUrl is blocked but the Auto WebView switch is OFF in Settings -> giving up")
            return false
        }
        val age = CfStore.cookieAgeMs(pageUrl)
        val cookiesStale = age == null || age >= CfBypass.FRESH_COOKIE_MS

        if (cookiesStale) {
            // 3a) ONE proper, visible solve: the dialog auto-passes the wall and
            // auto-closes, saving cookies AND the page html capture.
            WvLog.i("downloadPage", "$pageUrl is walled, cookies ${age?.let { "${it / 60000}m old" } ?: "missing"} -> ONE visible WebView solve (this is the only place it can open)")
            val solved = CfBypass.solveOnce(pageUrl, CfStore.cookiesFor(pageUrl), hardWall = r?.let { CfBypass.isHardWall(it) } ?: false)
            if (solved) {
                val c = CfStore.capturedPageFor(pageUrl)
                if (c != null) {
                    val buttons = serverButtons(Jsoup.parse(c, pageUrl))
                    if (buttons.isNotEmpty()) {
                        WvLog.i("downloadPage", "$pageUrl -> ${buttons.size} server button(s) FROM CAPTURE (after solve)")
                        return dispatchButtons(buttons, pageUrl, subtitleCallback, callback, why)
                    }
                }
                val r2 = runCatching { cfGet(pageUrl, referer = "$mainUrl/") }.getOrNull()
                if (r2 != null && !CfBypass.isBlocked(r2)) {
                    val buttons = serverButtons(r2.document)
                    if (buttons.isNotEmpty()) {
                        WvLog.i("downloadPage", "$pageUrl -> ${buttons.size} server button(s) FROM HTTP after solve")
                        return dispatchButtons(buttons, pageUrl, subtitleCallback, callback, why)
                    }
                }
                why.add("$pageUrl: visible WebView solve SUCCEEDED but neither the capture${if (c != null) " (${c.length} chars)" else " (none)"} nor the http response contained server buttons")
                WvLog.e("downloadPage", "solve succeeded but okhttp still cannot read the page -> trying the silent fetch")
            } else {
                why.add("$pageUrl: visible WebView solve declined or FAILED (cookies stayed stale) - see the solveOnce lines above")
                WvLog.e("downloadPage", "visible solve declined or failed -> trying the silent fetch")
            }
        } else {
            WvLog.i("downloadPage", "$pageUrl is walled but cookies are fresh (${age!! / 60000}m) -> going straight to the SILENT fetch (no visible dialog)")
        }

        // 3b) SILENT offscreen WebView fetch: no dialog, passes the wall inside
        // the WebView engine and returns the finished page html.
        val html = CfSilentFetch.fetchHtml(pageUrl)
        if (html != null) {
            CfStore.saveCapturedPage(pageUrl, html)
            val buttons = serverButtons(Jsoup.parse(html, pageUrl))
            if (buttons.isNotEmpty()) {
                WvLog.i("downloadPage", "$pageUrl -> ${buttons.size} server button(s) FROM SILENT FETCH")
                return dispatchButtons(buttons, pageUrl, subtitleCallback, callback, why)
            }
            dumpStructure(Jsoup.parse(html, pageUrl), "silent")
            why.add("$pageUrl: silent WebView fetch returned html (${html.length} chars) but it has NO server buttons -> wall passed yet no buttons (structure dumped)")
        } else {
            why.add("$pageUrl: silent WebView fetch returned NULL (offscreen engine produced no html - activity may be gone or engine failed)")
        }

        // 3c) last resort: a visible solve even though the cookies were fresh
        if (!cookiesStale) {
            WvLog.i("downloadPage", "$pageUrl still walled after the silent fetch -> last-resort visible WebView")
            val solved = CfBypass.showAndWait(pageUrl, countAutoTry = true)
            if (solved) {
                val c = CfStore.capturedPageFor(pageUrl)
                if (c != null) {
                    val buttons = serverButtons(Jsoup.parse(c, pageUrl))
                    if (buttons.isNotEmpty()) {
                        WvLog.i("downloadPage", "$pageUrl -> ${buttons.size} server button(s) FROM CAPTURE (last resort)")
                        return dispatchButtons(buttons, pageUrl, subtitleCallback, callback, why)
                    }
                }
                why.add("$pageUrl: last-resort visible WebView solved but the capture has NO server buttons")
            } else {
                why.add("$pageUrl: last-resort visible WebView did NOT solve the wall (user closed / budget spent / still challenged)")
            }
        }

        why.add("$pageUrl: GAVE UP - every source (capture / http / solve / silent fetch) produced no usable server buttons (structure dumped where available)")
        WvLog.e("downloadPage", "giving up on $pageUrl - no server buttons could be obtained")
        return false
    }

    /**
     * The download-server buttons of a download1.php page - with a FALLBACK
     * chain, because the theme can change its markup at any time. The primary
     * selector stays a.server-btn; class-based and host-based fallbacks catch
     * renamed buttons, and dumpStructure() logs the real markup when nothing
     * matches. NEVER throws - a bad selector only yields an empty Elements.
     */
    private fun serverButtons(doc: Document): org.jsoup.select.Elements {
        doc.select("a.server-btn[href]").takeIf { it.isNotEmpty() }?.let { return it }
        doc.select(
            "a.btn[href], a.button[href], .btn-group a[href], .button-group a[href], " +
                "a.download-btn[href], a.dl-btn[href], a[class*=server][href]"
        ).takeIf { it.isNotEmpty() }?.let { return it }
        return doc.select(
            "a[href*=gdflix], a[href*=filepress], a[href*=filebee], a[href*=gdshare], " +
                "a[href*=pixeldrain], a[href*=drive.google], a[href*=mega.nz], a[href*=terabox], " +
                "a[href*=gofile], a[href*=.mkv], a[href*=.mp4]"
        )
    }

    /**
     * Logs the REAL markup of a download page that yielded no buttons: every
     * anchor, every button-ish element, iframes, forms and urls from inline
     * scripts. This is the ground truth used to fix the selectors.
     */
    private fun dumpStructure(doc: Document, variant: String) {
        WvLog.e("structure", "DUMP [$variant] ground truth of the page markup:")
        val anchors = doc.select("a[href]")
        WvLog.i("structure", "  a[href] total=${anchors.size}")
        anchors.take(25).forEach { a ->
            WvLog.i("structure", "    <a> class='${a.className().take(60)}' text='${a.text().trim().take(40)}' href=${a.attr("href").take(110)}")
        }
        doc.select("[class*=btn], [class*=server], [id*=btn], [id*=server], button").take(15).forEach { el ->
            WvLog.i("structure", "    <${el.tagName()}> class='${el.className().take(60)}' id='${el.id().take(30)}' text='${el.text().trim().take(40)}' data-href='${el.attr("data-href").take(80)}'")
        }
        doc.select("iframe[src]").take(5).forEach { WvLog.i("structure", "    <iframe> src=${it.attr("src").take(110)}") }
        doc.select("form[action]").take(5).forEach { WvLog.i("structure", "    <form> action=${it.attr("action").take(110)}") }
        val inline = doc.select("script").joinToString("\n") { it.data() }
        Regex("""https?://[^"'\\\s<>]{8,120}""").findAll(inline).map { it.value }.distinct().take(12)
            .forEach { WvLog.i("structure", "    script url: $it") }
    }

    /**
     * Sends every download-server button of a page to its matching extractor.
     * Every skipped / failed button is recorded in [why] so the final RESULT
     * lines can say exactly why no video url reached the player.
     */
    private suspend fun dispatchButtons(
        buttons: org.jsoup.select.Elements,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        why: MutableList<String>
    ): Boolean {
        var found = false
        var attempted = 0
        for ((idx, btn) in buttons.withIndex()) {
            val raw = btn.attr("href").trim()
            if (raw.isBlank()) {
                why.add("$pageUrl: server button #${idx + 1} ('${btn.text().trim().take(40)}') has a BLANK href - skipped, nothing to send to an extractor")
                continue
            }
            val link = if (raw.startsWith("http")) raw else btn.absUrl("href").ifBlank { raw }
            val low = link.lowercase()
            if (low.startsWith("javascript:") || low.startsWith("#")) {
                why.add("$pageUrl: server button #${idx + 1} '${btn.text().trim().take(30)}' links to javascript/anchor only - not a real url, skipped")
                continue
            }
            if (low.contains("download1.php")) {
                why.add("$pageUrl: server button #${idx + 1} '${btn.text().trim().take(30)}' points back to a download1.php page - skipped")
                continue
            }
            val server = btn.attr("data-label").trim().ifBlank { btn.text().trim() }
            if (server.isBlank()) {
                why.add("$pageUrl: server button #${idx + 1} at '${link.take(70)}' has NEITHER data-label NOR text -> cannot pick an extractor, skipped")
                continue
            }
            attempted++
            val ok = runCatching { invokeServerExtractor(server, link, pageUrl, subtitleCallback, callback, why) }
                .getOrElse {
                    why.add("$pageUrl: extractor for '$server' ('${link.take(70)}') CRASHED: ${it.javaClass.simpleName}: ${it.message}")
                    false
                }
            if (ok) {
                WvLog.i("server", "button #$idx '$server' produced video link(s)")
            }
            found = found || ok
        }
        if (!found && attempted > 0) {
            why.add("$pageUrl: $attempted server button(s) were dispatched to extractors but EVERY one returned 0 video links - see the 'server' reasons below")
        }
        return found
    }

    /**
     * Dispatches one download server button to the matching extractor.
     * Records in [why] WHY it emitted 0 links (skipped host, missing extractor,
     * extractor crash, or extractor ran but produced nothing).
     */
    private suspend fun invokeServerExtractor(
        server: String,
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        why: MutableList<String>
    ): Boolean {
        // count what the extractor actually emits so empty results report failure
        var emitted = 0
        val counting: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }
        WvLog.i("server", "dispatch '$server' -> $url")

        /** shared verdict for a named extractor that has finished running */
        suspend fun finish(host: String): Boolean {
            if (emitted == 0) {
                why.add("'$server' ($url): the $host extractor RAN but emitted 0 video links - host layout changed or the url was rejected (see its own log lines)")
                WvLog.e("server", "'$server' -> $host extractor finished with emitted=0 -> no video url from this button")
            } else {
                WvLog.i("server", "'$server' -> $host emitted=$emitted video link(s)")
            }
            return emitted > 0
        }

        when {
            server.contains("gdflix", true) || url.contains("gdflix", true) -> {
                gdflix.getUrl(url, referer, subtitleCallback, counting)
                return finish("gdflix")
            }

            server.contains("filepress", true) || url.contains("filepress", true) ||
                url.contains("filebee", true) -> {
                filepress.getUrl(url, referer, subtitleCallback, counting)
                return finish("filepress")
            }

            server.contains("gdshare", true) || url.contains("gdshare", true) -> {
                gdshare.getUrl(url, referer, subtitleCallback, counting)
                return finish("gdshare")
            }

            server.contains("pixeldrain", true) || url.contains("pixeldra", true) -> {
                pixeldrain.getUrl(url, referer, subtitleCallback, counting)
                return finish("pixeldrain")
            }

            // MEGA and other non-streamable hosts are skipped silently
            server.contains("mega", true) -> {
                why.add("'$server' ($url): mega / non-streamable host - skipped BY DESIGN, no video url possible from this button")
                WvLog.i("server", "'$server' skipped (mega / non-streamable host)")
                return false
            }

            // a DIRECT file link (.mkv/.mp4/...): follow redirects once, emit as-is
            Regex("""\.(mkv|mp4|avi|webm|m4v)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url) -> {
                val final = runCatching { resolveFinalUrl(url, referer) }.getOrNull() ?: url
                if (final.startsWith("http")) {
                    WvLog.i("server", "'$server' is a DIRECT file link -> emitted after redirect check (final=${final.take(90)})")
                    callback(
                        newExtractorLink("Direct", "Direct [$server]", final, ExtractorLinkType.VIDEO) {
                            this.quality = qualityFromReferer(referer)
                            this.headers = mapOf("Referer" to referer)
                        }
                    )
                    emitted++
                } else {
                    why.add("'$server' ($url): direct file link but resolveFinalUrl produced nothing usable")
                }
                return finish("direct-file")
            }

            else -> {
                val ok = runCatching { loadExtractor(url, referer, subtitleCallback, counting) }
                    .onFailure {
                        WvLog.e("server", "loadExtractor($url) failed: ${it.message}")
                        why.add("'$server' ($url): no dedicated extractor matched and generic loadExtractor CRASHED: ${it.message}")
                    }
                    .isSuccess
                if (!ok) {
                    // reason already added by onFailure above
                } else if (emitted == 0) {
                    why.add("'$server' ($url): generic loadExtractor ran fine but NO CloudStream extractor accepted this url -> 0 video links")
                    WvLog.e("server", "generic loadExtractor '$server' -> ok=true but emitted=0 (no extractor handles this host)")
                } else {
                    WvLog.i("server", "generic loadExtractor '$server' -> emitted=$emitted ok=$ok")
                }
                return ok && emitted > 0
            }
        }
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
