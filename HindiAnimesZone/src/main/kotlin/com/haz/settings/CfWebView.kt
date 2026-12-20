package com.haz.settings

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * WebView cookies + User-Agent saved per host.
 *
 * The provider needs cookies for TWO hosts:
 *   - hindianimeszone.com        (main site: "Latest releases" listing + search are bot-walled)
 *   - 002.hindianimeszone.com    (download1.php pages, "Bot Verification" invisible reCAPTCHA wall)
 *
 * Cookies are stored as a JSON map { host -> cookie header value } so one WebView session
 * can unblock both hosts at the same time. A second map stores WHEN the cookies were last
 * confirmed working, so the bypass logic can tell "fresh cookies" (page is probably fine /
 * false-positive marker) from "stale cookies" (expired -> reopen the WebView on next block).
 */
object CfStore {
    private const val P = "haz"

    /** The ONE User-Agent this extension uses everywhere - okhttp AND WebView.
     *  Clearance cookies (cf_clearance and friends) are bound to the User-Agent,
     *  so the WebView and every app.get() request MUST send the exact same one. */
    const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val gson = Gson()
    private val mapType = object : TypeToken<MutableMap<String, String>>() {}.type
    private val timeType = object : TypeToken<MutableMap<String, Long>>() {}.type

    /** Hosts this extension is known to need. Cookies for any visited host are saved anyway. */
    val knownHosts = listOf(
        "https://hindianimeszone.com/",
        "https://002.hindianimeszone.com/"
    )

    private var cookieMap: MutableMap<String, String>
        get() = runCatching {
            val raw = getKey<String>("${P}_cf_cookies") ?: return@runCatching null
            gson.fromJson<MutableMap<String, String>>(raw, mapType)
        }.getOrNull() ?: mutableMapOf()
        set(value) = setKey("${P}_cf_cookies", gson.toJson(value))

    /** host -> epoch ms of the last successful cookie save. */
    private var savedAtMap: MutableMap<String, Long>
        get() = runCatching {
            val raw = getKey<String>("${P}_cf_saved_at") ?: return@runCatching null
            gson.fromJson<MutableMap<String, Long>>(raw, timeType)
        }.getOrNull() ?: mutableMapOf()
        set(value) = setKey("${P}_cf_saved_at", gson.toJson(value))

    var userAgent: String
        get() = getKey<String>("${P}_cf_ua") ?: ""
        set(v) { setKey("${P}_cf_ua", v) }

    /** Open the WebView automatically when a page is blocked (default on). */
    var autoWebView: Boolean
        get() = getKey<Boolean>("${P}_auto_webview") ?: true
        set(v) { setKey("${P}_auto_webview", v) }

    fun hostOf(url: String): String =
        Uri.parse(url).host?.removePrefix("www.")?.lowercase() ?: ""

    /** Cookie header value previously saved for the host of [url] ("" when none). */
    fun cookiesFor(url: String): String = cookieMap[hostOf(url)].orEmpty()

    fun saveCookiesFor(url: String, cookies: String) {
        if (cookies.isBlank()) return
        val host = hostOf(url)
        if (host.isBlank()) return
        val map = cookieMap
        map[host] = cookies
        cookieMap = map
        WvLog.i("CfStore", "cookies saved for '$host' -> [${WvLog.cookieNames(cookies)}]")
    }

    /** Records "cookies for this host were confirmed working as of now". */
    fun markSavedNow(url: String) {
        val host = hostOf(url)
        if (host.isBlank()) return
        val map = savedAtMap
        map[host] = System.currentTimeMillis()
        savedAtMap = map
    }

    /** ms since the last successful cookie save for the host of [url], or null when never saved. */
    fun cookieAgeMs(url: String): Long? {
        val at = savedAtMap[hostOf(url)] ?: return null
        return (System.currentTimeMillis() - at).coerceAtLeast(0L)
    }

    /** absolute epoch ms of the last cookie save (used to order "cookies are useless" marks). */
    fun savedAtEpoch(url: String): Long? = savedAtMap[hostOf(url)]

    // ── pages captured straight out of the WebView ──────────────────────
    // When the WebView REALLY passes a wall for a url, the finished page html is
    // kept here. Download pages are then parsed from this capture, so loadLinks
    // works even when okhttp + cookies would still be blocked for that page.
    private data class CapturedPage(val at: Long, val html: String)
    private val captured = ConcurrentHashMap<String, CapturedPage>()

    /** webView.url and the request url can differ in encoding ("%20" vs "+") - normalise. */
    fun pageKey(url: String): String = url.substringBefore("#").trim().replace("%20", "+")

    fun saveCapturedPage(url: String, html: String) {
        if (html.isBlank()) return
        val key = pageKey(url)
        captured[key] = CapturedPage(System.currentTimeMillis(), html)
        WvLog.i("CfStore", "captured page '$key' -> ${html.length} chars, server-btn=${if (html.contains("server-btn")) "YES" else "no"}")
    }

    /** html captured by the WebView for this url, valid for 10 minutes. */
    fun capturedPageFor(url: String): String? {
        val key = pageKey(url)
        val c = captured[key] ?: return null
        if (System.currentTimeMillis() - c.at > 10 * 60_000L) {
            captured.remove(key)
            return null
        }
        WvLog.i("CfStore", "capture HIT for '$key' (${c.html.length} chars, ${(System.currentTimeMillis() - c.at) / 1000}s old)")
        return c.html
    }

    /** Read the live CookieManager for every known host and persist what exists. */
    fun harvestFromCookieManager(extraUrl: String? = null) {
        val urls = buildList {
            addAll(knownHosts)
            extraUrl?.let { add(it) }
        }
        for (u in urls) {
            runCatching {
                val c = CookieManager.getInstance().getCookie(u)
                WvLog.i("CfStore", "harvest $u -> [${WvLog.cookieNames(c ?: "")}]")
                c?.takeIf { it.isNotBlank() }?.let {
                    saveCookiesFor(u, it)
                    markSavedNow(u)
                }
            }
        }
        runCatching { CookieManager.getInstance().flush() }
    }

    fun clear() {
        WvLog.i("CfStore", "all cookies cleared (user request)")
        cookieMap = mutableMapOf()
        savedAtMap = mutableMapOf()
        captured.clear()
        userAgent = ""
        runCatching {
            val cm = CookieManager.getInstance()
            for (u in knownHosts) {
                val host = hostOf(u)
                cm.getCookie(u)?.split(";")?.forEach { c ->
                    val name = c.substringBefore("=").trim()
                    if (name.isNotEmpty()) {
                        cm.setCookie(u, "$name=; Max-Age=0; Path=/")
                        cm.setCookie(u, "$name=; Max-Age=0; Path=/; Domain=.$host")
                    }
                }
            }
            cm.flush()
        }
    }
}

/**
 * Automatic WebView bypass for every anti-bot wall used on the way:
 * Cloudflare ("Just a moment"), the site's own "Bot Verification" reCAPTCHA wall,
 * DDoS-Guard and friends.
 *
 * Rules:
 *  - The WebView opens at most a few times per host per session, but a SUCCESS resets
 *    the budget, so an expired cookie later in the session opens the WebView again.
 *  - A parallel request that waited on the mutex reuses the cookies another request
 *    just solved (no second WebView).
 *  - Cookies saved within the last minutes make a new "blocked" answer a suspected
 *    false-positive marker match instead of a real wall (no nagging WebView popups).
 */
object CfBypass {
    private val mutex = Mutex()
    private val autoTries = ConcurrentHashMap<String, Int>()

    /** How many automatic WebView attempts are allowed per host per session (reset on success). */
    private const val MAX_AUTO_TRIES_PER_HOST = 3

    /** Within this window a fresh "blocked" answer is treated as a false positive, not a real wall. */
    const val FRESH_COOKIE_MS = 10 * 60_000L

    // ─────────────────────────────────────────────────────────────────────
    // WALL COPY: phrases only a challenge / bot-wall page shows. Trusted ONLY
    // on a SMALL body (real walls are a few KB) and only inside the status
    // rules of [isBlocked].
    //
    // NEVER put "challenge-platform" / "cdn-cgi/challenge-platform" /
    // "challenges.cloudflare.com" / bare "lsrecap" in here: Cloudflare injects
    // its challenge-platform script tag into EVERY normal page of this site and
    // the theme loads its lsrecap helper sitewide. Matching those made isBlocked
    // declare fine content pages (mainpage, search, post pages) blocked, which
    // opened the WebView everywhere and in a loop. Wall-only technical
    // fingerprints live in [strongAlways] instead.
    // ─────────────────────────────────────────────────────────────────────
    private val smallWallCopy = listOf(
        // Cloudflare challenge pages ("Just a moment...", managed challenge, JS drip)
        "just a moment", "attention required", "checking your browser",
        "checking if the site connection is secure", "please stand by, while",
        "we are checking your browser", "one more step",
        "enable javascript and cookies to continue", "please enable javascript and cookies",
        "turn javascript on and reload", "javascript is required",
        "cf-please-wait", "cf-turnstile", "cf-captcha",
        // Cloudflare copy on block pages
        "cloudflare ray id", "performance & security by cloudflare", "protected by cloudflare",
        "ddos protection by cloudflare", "sorry, you have been blocked", "you are unable to access",
        "error 1020", "error 1015",
        // human verification copy. "Verify You're Human" is the EXACT title of this
        // site's download-page gate - the apostrophe variants matter here.
        "verify you are human", "verify you're human", "verify you\u2019re human",
        "you're human", "you\u2019re human", "verifying you are human", "confirm you are human",
        "proving you are human", "are you a robot", "verifying that you are not a robot",
        "human verification", "robot check",
        "press & hold", "press and hold", "slide to verify",
        // the site's own WordPress bot wall (invisible reCAPTCHA, "lsrecap" theme helper)
        "bot verification", "haz_browser_proof",
        "please wait while we verify", "we are verifying",
        // Google-style blocks
        "unusual traffic",
        // other anti-bot vendors / CDNs
        "ddos-guard", "ddos protection by", "perimeterx", "px-captcha",
        "datadome", "data-dome", "kasada", "incapsula incident", "sucuri website firewall",
        "generated by cloudfront", "big-ip", "akamai reference number", "queue-it",
        "making sure you're not a bot", "making sure you are not a bot",
        "javascript challenge", "browser challenge", "js challenge"
    )

    // ─────────────────────────────────────────────────────────────────────
    // BROAD markers: trusted ONLY on hard block status codes (403/429/503),
    // where a real content page can never appear. Everything above plus the
    // generic words challenge pages use.
    // ─────────────────────────────────────────────────────────────────────
    private val broadOnlyMarkers = listOf(
        "cloudflare", "cloudfront", "incapsula", "imperva", "sucuri", "akamai",
        "turnstile", "captcha", "recaptcha", "g-recaptcha", "grecaptcha",
        "hcaptcha", "h-captcha", "ray id", "access denied", "forbidden", "denied",
        "banned", "blocked", "firewall", "waf", "rate limit", "too many requests",
        "your ip address", "ip address has been", "ddos", "anubis", "waiting room",
        "challenge", "verify", "cf-", "protected by"
    )

    // ─────────────────────────────────────────────────────────────────────
    // TECHNICAL fingerprints that ONLY a challenge / bot-wall page contains.
    // Decisive on ANY status code and ANY body size. A real content page of
    // this site can never carry one of these.
    // ─────────────────────────────────────────────────────────────────────
    private val strongAlways = listOf(
        "cf_chl", "__cf_chl", "cf-chl", "cf-browser-verification",
        "lsrecaptcha-form",                // the site's own lsrecap bot-wall form
        "challenge-platform/orchestrate"   // CF's challenge orchestration script - walls only
    )

    /** Real wall pages are small (a few KB); [smallWallCopy] is trusted only
     *  below this size. A bigger body is a real content page. */
    private const val SMALL_WALL_BODY = 25_000

    /** Page COPY that only a challenge / verification page shows (lowercase).
     *  The WebView poll matches this against document.body.innerText because some
     *  gates pass WITHOUT the title changing - only the copy disappears. */
    val gateCopyMarkers = listOf(
        "verify you", "verifying you", "we are verifying", "checking your browser",
        "just a moment", "attention required", "one more step", "please stand by",
        "bot verification", "enable javascript and cookies to continue"
    )

    // markers matched against the PAGE TITLE inside the WebView (poll loop)
    private val titleMarkers = listOf(
        "just a moment", "attention required", "checking your browser",
        "checking if the site connection is secure", "please stand by",
        "one more step", "bot verification", "verifying", "verification required",
        "security check", "human verification", "browser verification",
        "ddos-guard", "ddos protection", "access denied", "denied", "blocked",
        "captcha", "are you a robot", "not a robot", "please wait", "webpage not available",
        // the "Verify You're Human" gate of the download pages - without these the
        // WebView used to declare VERIFIED while the gate was still on screen
        "verify you", "you're human", "you\u2019re human"
    )

    fun isBlocked(r: NiceResponse): Boolean {
        val t = (r.text ?: "").lowercase()
        // a challenge <title> is decisive on ANY status: "Just a Moment...",
        // "Bot Verification", "Verify You're Human" - a real content page never
        // carries one of these titles.
        val title = Regex("<title[^>]*>([^<]{0,120})</title>").find(t)?.groupValues?.get(1)?.trim()
        val chalTitle = !title.isNullOrBlank() && isChallengeTitle(title)
        val tech = strongAlways.firstOrNull { t.contains(it) }

        val blocked = when (r.code) {
            // hard block statuses: broad words + empty bodies count as well
            403, 429, 503 -> t.isBlank() || chalTitle || tech != null ||
                broadOnlyMarkers.any { t.contains(it) }
            // normal 200 answers: ONLY decisive evidence. A "cloudflare" word or
            // a challenge-platform script tag inside a real page is NOT a block.
            else -> chalTitle || tech != null ||
                (t.length < SMALL_WALL_BODY && smallWallCopy.any { t.contains(it) })
        }
        if (blocked) {
            val why = when {
                chalTitle -> "challenge title '$title'"
                tech != null -> "wall fingerprint '$tech'"
                t.isBlank() -> "status ${r.code} + empty body"
                else -> "wall copy '${smallWallCopy.firstOrNull { t.contains(it) }}' on status ${r.code}"
            }
            WvLog.i("isBlocked", "BLOCKED: $why (status=${r.code}, body ${t.length} chars)")
        }
        return blocked
    }

    /**
     * True only for pages a REAL bot-wall serves - never for a fine content page
     * that merely mentions a marker word somewhere. Detected by the challenge
     * <title> ("Just a moment...", "Bot Verification", ...) or the site's own
     * lsrecap verification form.
     *
     * When this is true, the fresh-cookie false-positive guard inside
     * [solveOnce] is overridden: a real wall means the saved cookies are
     * expired or useless, so the WebView must open again.
     */
    fun isHardWall(r: NiceResponse): Boolean {
        // hard statuses are always a real wall
        if (r.code == 403 || r.code == 429 || r.code == 503) return true
        val t = (r.text ?: "").lowercase()
        if (t.isBlank()) return false
        // the "Bot Verification" (lsrecap) wall of hindianimeszone.com
        if (t.contains("lsrecaptcha-form")) {
            WvLog.i("isHardWall", "real wall: lsrecaptcha-form found")
            return true
        }
        // technical wall fingerprints a fine content page can never carry
        strongAlways.firstOrNull { t.contains(it) }?.let {
            WvLog.i("isHardWall", "real wall: fingerprint '$it'")
            return true
        }
        // any challenge page title a fine content page can never have
        val title = Regex("<title[^>]*>([^<]{0,120})</title>").find(t)?.groupValues?.get(1)?.trim()
        val hard = !title.isNullOrBlank() && isChallengeTitle(title)
        if (hard) WvLog.i("isHardWall", "real wall: challenge title '$title'")
        return hard
    }

    fun isChallengeTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return true
        val t = title.lowercase()
        return titleMarkers.any { t.contains(it) }
    }

    /** host -> when a retry with freshly saved cookies was STILL blocked. */
    private val cookiesFailedAt = ConcurrentHashMap<String, Long>()

    /** A retry right after solving was still blocked: the saved cookies are useless
     *  for this host, so the fresh-cookie false-positive guard must never skip again
     *  (this exact deadlock was why the WebView "never" opened in loadLinks). */
    fun markCookiesFailed(url: String) {
        val h = CfStore.hostOf(url)
        cookiesFailedAt[h] = System.currentTimeMillis()
        WvLog.e("solveOnce", "$h -> cookies marked USELESS (retry after solve was still blocked) -> next real block reopens the WebView")
    }

    private fun cookiesKnownBad(url: String): Boolean {
        val failedAt = cookiesFailedAt[CfStore.hostOf(url)] ?: return false
        val savedAt = CfStore.savedAtEpoch(url) ?: return false
        return failedAt > savedAt
    }

    /** @param cookiesBefore the cookies the blocked request was sent with
     *  @param hardWall true when the response is a real wall page (challenge
     *         title / lsrecap form) - then the fresh-cookie guard is skipped,
     *         because it means the saved cookies are expired, not a false positive */
    suspend fun solveOnce(url: String, cookiesBefore: String, hardWall: Boolean = false): Boolean = mutex.withLock {
        val host = CfStore.hostOf(url)

        // another parallel request already refreshed the cookies while we waited
        // (unless those exact cookies were already proven useless by a failed retry)
        val nowCookies = CfStore.cookiesFor(url)
        if (nowCookies.isNotBlank() && nowCookies != cookiesBefore && !cookiesKnownBad(url)) {
            WvLog.i("solveOnce", "$host -> another request already refreshed the cookies, reusing them (no WebView needed)")
            return@withLock true
        }

        if (!CfStore.autoWebView) {
            WvLog.e("solveOnce", "$host -> Auto WebView switch is OFF in Settings -> WebView NOT opened")
            return@withLock false
        }

        // cookies were confirmed working very recently but the page still matches a
        // marker -> treat it as a false-positive marker match and tell the caller
        // to RETRY with those cookies instead of failing. A real wall page
        // overrides this and still opens the WebView.
        val age = CfStore.cookieAgeMs(url)
        if (!hardWall && !cookiesKnownBad(url) && age != null && age < FRESH_COOKIE_MS) {
            WvLog.i("solveOnce", "$host -> cookies fresh (${age / 60000}m old) + no real wall -> false-positive marker, caller retries (no WebView)")
            return@withLock true
        }

        val tried = autoTries[host] ?: 0
        if (tried >= MAX_AUTO_TRIES_PER_HOST) {
            WvLog.e("solveOnce", "$host -> auto-try budget exhausted ($tried/$MAX_AUTO_TRIES_PER_HOST) -> WebView NOT opened (use Settings > Open WebView)")
            return@withLock false
        }

        WvLog.i("solveOnce", "$host -> OPENING WebView automatically (attempt ${tried + 1}/$MAX_AUTO_TRIES_PER_HOST, hardWall=$hardWall)")
        val ok = showAndWait(url, countAutoTry = true)
        if (ok) {
            // success resets the budget: a LATER cookie expiry can open the WebView again
            autoTries.remove(host)
            cookiesFailedAt.remove(host)
        }
        WvLog.i("solveOnce", "$host -> WebView finished, cookies solved=$ok")
        ok
    }

    /**
     * @param countAutoTry true when called from [solveOnce]: consumes one of the
     *        per-host auto tries, but ONLY after the dialog is really shown -
     *        a missing activity must never burn the budget.
     */
    suspend fun showAndWait(url: String, countAutoTry: Boolean = false): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val activity = CommonActivity.activity
            if (activity == null || activity.isFinishing) {
                WvLog.e("showAndWait", "NO ACTIVITY (null=${activity == null}, finishing=${activity?.isFinishing}) -> WebView CANNOT be shown. This is the usual silent failure.")
                cont.resume(false); return@suspendCancellableCoroutine
            }
            if (countAutoTry) {
                val h = CfStore.hostOf(url)
                autoTries[h] = (autoTries[h] ?: 0) + 1
            }
            WvLog.i("showAndWait", "showing WebView dialog for ${CfStore.hostOf(url)}")
            var done = false
            val dialog = CfWebViewDialog(activity, url) { ok ->
                if (!done) { done = true; cont.resume(ok) }
            }
            cont.invokeOnCancellation { activity.runOnUiThread { runCatching { dialog.dismiss() } } }
            dialog.show()
        }
    }
}

/**
 * INVISIBLE offscreen WebView fetch: loads a url without any UI, waits for a bot
 * wall to pass by itself, then returns the finished page html (and harvests the
 * cookies it set).
 *
 * Used for download pages whose cookies okhttp cannot use: the wall is passed
 * INSIDE the WebView engine and the page is parsed from the captured html - all
 * without a visible dialog. The visible [CfWebViewDialog] stays reserved for
 * walls that cannot be passed silently (and for the manual Settings button).
 */
object CfSilentFetch {
    private const val TIMEOUT_MS = 45_000L   // never hang longer than this
    private const val SETTLE_MS = 2_500L     // wait after onPageFinished before grabbing
    private const val POLL_MS = 900L

    /** @return the page html, or null when the page never settled in time */
    suspend fun fetchHtml(url: String): String? = withContext(Dispatchers.Main) {
        runCatching {
            val activity = CommonActivity.activity ?: return@withContext null
            suspendCancellableCoroutine<String?> { cont ->
                val handler = Handler(Looper.getMainLooper())
                var done = false
                var loadedAt = 0L

                val wv = WebView(activity).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    // SAME User-Agent as every okhttp request (clearance cookies are UA-bound)
                    settings.userAgentString = CfStore.userAgent.ifBlank { CfStore.DEFAULT_UA }
                }

                fun finish(html: String?) {
                    if (done) return
                    done = true
                    handler.removeCallbacksAndMessages(null)
                    runCatching { wv.stopLoading(); wv.destroy() }
                    if (cont.isActive) cont.resume(html)
                }

                fun grabHtml() {
                    runCatching {
                        wv.evaluateJavascript(
                            "(document.documentElement?document.documentElement.outerHTML:'')"
                        ) { raw ->
                            val html = runCatching { Gson().fromJson(raw ?: "\"\"", String::class.java) }
                                .getOrNull().orEmpty()
                            finish(html.ifBlank { null })
                        }
                    }.onFailure { finish(null) }
                }

                fun check() {
                    if (done) return
                    val settled = loadedAt > 0 && System.currentTimeMillis() - loadedAt > SETTLE_MS
                    if (!settled) { handler.postDelayed(::check, POLL_MS); return }
                    // is the page still a gate? (title + visible copy)
                    runCatching {
                        wv.evaluateJavascript(
                            "(function(){try{return document.title+' || '+(document.body?document.body.innerText:'')}catch(e){return ''}})()"
                        ) { raw ->
                            val s = runCatching { Gson().fromJson(raw ?: "\"\"", String::class.java) }
                                .getOrNull().orEmpty().lowercase()
                            val title = s.substringBefore(" || ").trim()
                            val body = s.substringAfter(" || ")
                            val gate = (title.isNotBlank() && CfBypass.isChallengeTitle(title)) ||
                                CfBypass.gateCopyMarkers.any { body.contains(it) }
                            if (gate) handler.postDelayed(::check, POLL_MS) else grabHtml()
                        }
                    }.onFailure { grabHtml() }
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, u: String?) {
                        loadedAt = System.currentTimeMillis()
                    }
                }
                WvLog.i("CfSilentFetch", "silent fetch starting for $url")
                wv.loadUrl(url)
                handler.postDelayed(::check, POLL_MS)
                handler.postDelayed({ finish(null) }, TIMEOUT_MS)
                cont.invokeOnCancellation { finish(null) }
            }
        }.getOrNull()?.also { html ->
            // the wall may have set fresh cookies inside the shared CookieManager
            runCatching {
                CookieManager.getInstance().flush()
                CfStore.harvestFromCookieManager(url)
                if (CfStore.userAgent.isBlank()) CfStore.userAgent = CfStore.DEFAULT_UA
            }
            WvLog.i("CfSilentFetch", "silent fetch OK for $url -> ${html.length} chars, server-btn=${if (html.contains("server-btn")) "YES" else "no"}")
        } ?: run {
            WvLog.e("CfSilentFetch", "silent fetch FAILED for $url (no activity / timeout / empty page)")
            null
        }
    }
}

/**
 * Full-screen verification WebView with a modern dark UI.
 *  - Top bar: back button, live status chip ("Verifying..." / "Verified" / ...),
 *    the FULL blocked url (marquee when long), overflow menu
 *    (open in browser / copy link / reload page).
 *  - The url shown is the exact url that got blocked (mainpage, search, load or
 *    loadLinks - whichever request hit the wall).
 *  - Auto-closes once the challenge is passed and cookies are harvested; a safety
 *    timeout closes it after 5 minutes so no request can hang forever.
 *  - ANDROID TV: shows a remote-controlled mouse cursor (D-pad moves it, OK clicks,
 *    MENU toggles a scroll mode where the arrows scroll the page, BACK navigates).
 *    No XML - everything is built in code.
 */
@SuppressLint("SetJavaScriptEnabled")
class CfWebViewDialog(
    private val activity: Activity,
    private val startUrl: String,
    private val onFinished: (Boolean) -> Unit,
) : Dialog(activity, android.R.style.Theme_Black_NoTitleBar) {

    companion object {
        private const val AUTO_CLOSE_MS = 300_000L        // hard safety timeout: 5 min
        private const val STUCK_AFTER_MS = 45_000L        // when the "try Reload" hint appears
        private const val CURSOR_STEP_DP = 34f            // base D-pad cursor step
        private const val SCROLL_STEP_MULT = 4            // scroll mode moves further per press
    }

    private val handler = Handler(Looper.getMainLooper())
    private val isTv = detectTv()

    private val accentColor = Color.parseColor("#5B8CFF")
    private val okColor = Color.parseColor("#4CD964")
    private val warnColor = Color.parseColor("#FFB05C")

    private lateinit var webView: WebView
    private lateinit var urlText: TextView
    private lateinit var statusChip: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var cursor: ImageView
    private lateinit var footer: TextView

    private var scrollMode = false
    private var saved = false
    private var progressNow = 0
    private var loadedSince = 0L
    private var shownAt = 0L
    private var cursorX = 0f
    private var cursorY = 0f

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
    private fun dpF(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)

    private fun detectTv(): Boolean = try {
        val uiMode = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType
        uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
    } catch (e: Exception) {
        false
    }

    private fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    private fun iconButton(icon: Drawable, onClick: (View) -> Unit) = ImageView(context).apply {
        setImageDrawable(icon)
        background = circle(Color.parseColor("#1C1C22"))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(13), dp(13), dp(13), dp(13))
        isClickable = true
        isFocusable = true
        setOnClickListener(onClick)
    }

    private fun setChip(text: String, color: Int) {
        statusChip.text = text
        statusChip.setTextColor(color)
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#07070A"))
        }

        // ── Top bar ──────────────────────────────────────────────────────
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.parseColor("#101016"))
        }
        bar.addView(iconButton(ChevronIcon(dp(2).toFloat())) { goBackOrClose() }, LinearLayout.LayoutParams(dp(46), dp(46)))

        val centerCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        statusChip = TextView(context).apply {
            text = "Verifying"
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.08f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(30).toFloat()
                setColor(Color.parseColor("#141A26"))
            }
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        centerCol.addView(statusChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        urlText = TextView(context).apply {
            setTextColor(Color.parseColor("#F2F5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = 3
            isSelected = true
            text = startUrl
        }
        centerCol.addView(
            urlText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) }
        )
        bar.addView(centerCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(12); marginEnd = dp(12)
        })
        bar.addView(iconButton(DotsIcon()) { showMenu(it) }, LinearLayout.LayoutParams(dp(46), dp(46)))
        root.addView(bar)

        // ── Progress line ────────────────────────────────────────────────
        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressDrawable?.setTint(accentColor)
        }
        root.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        // ── WebView + TV mouse cursor layer ──────────────────────────────
        val container = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        webView = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.mediaPlaybackRequiresUserGesture = false
            // The WebView User-Agent MUST be byte-identical to the one okhttp sends
            // (headersFor -> CfStore.userAgent / CfStore.DEFAULT_UA): clearance
            // cookies are bound to the User-Agent. A mismatch made every harvested
            // cookie useless and kept the download pages blocked forever.
            settings.userAgentString = CfStore.userAgent.ifBlank { CfStore.DEFAULT_UA }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressNow = newProgress
                    progressBar.progress = newProgress
                    progressBar.visibility = if (newProgress >= 100) View.INVISIBLE else View.VISIBLE
                    if (newProgress >= 100 && loadedSince == 0L) loadedSince = System.currentTimeMillis()
                    if (newProgress < 100) loadedSince = 0L
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = false
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    url?.let {
                        urlText.text = it
                        WvLog.i("WebView", "page started: $it")
                    }
                }
                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    url?.let { urlText.text = it }
                }
                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        setChip("Load failed - check connection / Reload", warnColor)
                        WvLog.e("WebView", "main frame load error: code=${error?.errorCode} ${error?.description ?: request?.url}")
                    }
                }
            }
        }
        container.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        cursor = ImageView(context).apply {
            setImageDrawable(CursorArrowIcon())
            visibility = if (isTv) View.VISIBLE else View.GONE
            elevation = dp(10).toFloat()
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        container.addView(cursor, FrameLayout.LayoutParams(dp(30), dp(30)))
        root.addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ── TV remote help footer ────────────────────────────────────────
        footer = TextView(context).apply {
            setTextColor(Color.parseColor("#8A8A92"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(8))
            setBackgroundColor(Color.parseColor("#0D0D12"))
            visibility = if (isTv) View.VISIBLE else View.GONE
        }
        root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        setCancelable(true)
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) { goBackOrClose(); true }
            else keyCode == KeyEvent.KEYCODE_BACK
        }
        setOnDismissListener {
            handler.removeCallbacksAndMessages(null)
            runCatching { webView.stopLoading(); webView.destroy() }
            // save whatever cookies exist for every relevant host, even on manual close
            runCatching { CfStore.harvestFromCookieManager(webView.url ?: startUrl) }
            if (CfStore.userAgent.isBlank()) CfStore.userAgent = webView.settings.userAgentString ?: ""
            WvLog.i("WebView", "dialog dismissed (verified=$saved, finalUrl=${webView.url ?: startUrl})")
            onFinished(saved)
        }
        updateFooter()
    }

    override fun show() {
        super.show()
        window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
        }
        shownAt = System.currentTimeMillis()
        webView.loadUrl(startUrl)
        WvLog.i("WebView", "dialog open, loading $startUrl (tv=$isTv)")
        probeGateCopy()
        handler.postDelayed(poll, 1000)
        handler.postDelayed(autoClose, AUTO_CLOSE_MS)
        if (isTv) {
            cursor.post { placeCursorCenter() }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // auto-close polling
    // ─────────────────────────────────────────────────────────────────────

    /** Closes by itself once the challenge is passed and cookies are stored. */
    private var lastPollState: String? = null

    /** last known "gate copy on page" answer from the JS probe (null = not probed yet) */
    private var gateInBody: Boolean? = null

    /** Some gates pass WITHOUT the title changing - only the verification copy
     *  disappears. Probes the visible page text so the poll sees both cases. */
    private fun probeGateCopy() {
        runCatching {
            webView.evaluateJavascript(
                "(function(){try{return (document.body?document.body.innerText:'')}catch(e){return ''}})()"
            ) { v ->
                val body = runCatching { Gson().fromJson(v ?: "\"\"", String::class.java) }
                    .getOrNull()?.lowercase().orEmpty()
                gateInBody = CfBypass.gateCopyMarkers.any { body.contains(it) }
            }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (saved || !isShowing) return
            val cookies = runCatching { CookieManager.getInstance().getCookie(webView.url ?: startUrl) }.getOrNull() ?: ""
            probeGateCopy()
            val challenge = CfBypass.isChallengeTitle(webView.title) || gateInBody == true
            val okPage = progressNow >= 100 && !challenge
            val stable = loadedSince > 0 && System.currentTimeMillis() - loadedSince > 2500
            if (okPage && cookies.isNotBlank() && (cookies.contains("cf_clearance") || stable)) {
                save()
                return
            }
            val elapsed = System.currentTimeMillis() - shownAt
            when {
                progressNow in 1..99 -> setChip("Loading page", accentColor)
                challenge -> if (elapsed > STUCK_AFTER_MS) {
                    setChip("Still blocked - menu: Reload / browser", warnColor)
                } else {
                    setChip("Verifying - do not close", accentColor)
                }
                else -> setChip("Page loaded - checking cookies", okColor)
            }
            // log only when the situation CHANGES, not every second
            val state = "progress=$progressNow challenge=$challenge gateInBody=$gateInBody title='${webView.title}' cookies=[${WvLog.cookieNames(cookies)}]"
            if (state != lastPollState) {
                lastPollState = state
                WvLog.i("WebView", "waiting: $state")
            }
            handler.postDelayed(this, 1000)
        }
    }

    /** Safety net: never let a verification request hang forever. */
    private val autoClose = Runnable {
        if (!saved && isShowing) {
            setChip("Timed out", warnColor)
            Toast.makeText(context, "Verification did not complete", Toast.LENGTH_SHORT).show()
            runCatching { dismiss() }
        }
    }

    private fun save() {
        saved = true
        setChip("Verified - closing", okColor)
        WvLog.i("WebView", "VERIFIED - challenge passed, harvesting cookies")
        CookieManager.getInstance().flush()
        CfStore.harvestFromCookieManager(webView.url ?: startUrl)
        CfStore.userAgent = webView.settings.userAgentString ?: ""
        Toast.makeText(context, "Verified", Toast.LENGTH_SHORT).show()
        capturePageAndClose()
    }

    /** Saves the html of the page the WebView really verified: download pages are
     *  then parsed from this capture, so loadLinks works even if okhttp with the
     *  fresh cookies would still be blocked. */
    private fun capturePageAndClose() {
        val url = webView.url ?: startUrl
        runCatching {
            webView.evaluateJavascript(
                "(document.documentElement?document.documentElement.outerHTML:'')"
            ) { raw ->
                val html = runCatching { Gson().fromJson(raw ?: "\"\"", String::class.java) }
                    .getOrNull().orEmpty()
                if (html.isBlank()) {
                    WvLog.e("WebView", "page capture EMPTY for $url")
                } else {
                    CfStore.saveCapturedPage(url, html)
                    if (url != startUrl) CfStore.saveCapturedPage(startUrl, html)
                }
                handler.postDelayed({ runCatching { dismiss() } }, 150)
            }
        }.onFailure {
            WvLog.e("WebView", "page capture failed: ${it.message}")
            handler.postDelayed({ runCatching { dismiss() } }, 150)
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // navigation / menu
    // ─────────────────────────────────────────────────────────────────────

    private fun goBackOrClose() {
        if (webView.canGoBack()) webView.goBack() else dismiss()
    }

    private fun currentUrl() = webView.url ?: startUrl

    private fun showMenu(anchor: View) {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(Color.parseColor("#14141B"))
            }
            elevation = dp(12).toFloat()
        }
        lateinit var popup: PopupWindow
        fun item(icon: Drawable, label: String, action: () -> Unit) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(16), dp(28), dp(16))
                isClickable = true
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat(); setColor(Color.TRANSPARENT)
                }
                setOnClickListener { popup.dismiss(); action() }
            }
            row.addView(ImageView(context).apply { setImageDrawable(icon) }, LinearLayout.LayoutParams(dp(26), dp(26)))
            row.addView(TextView(context).apply {
                text = label
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(18) })
            box.addView(row)
        }
        item(ExternalIcon(dp(2).toFloat()), "Open in browser") {
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl()))) }
        }
        item(LinkIcon(dp(2).toFloat()), "Copy link") {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("link", currentUrl()))
            Toast.makeText(context, "Link copied", Toast.LENGTH_SHORT).show()
        }
        item(ReloadIcon(dp(2).toFloat()), "Reload page") {
            runCatching { webView.reload() }
        }
        popup = PopupWindow(box, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(12).toFloat()
            isOutsideTouchable = true
        }
        popup.showAsDropDown(anchor, 0, dp(4), Gravity.END)
    }

    // ─────────────────────────────────────────────────────────────────────
    // Android TV: remote-controlled mouse cursor
    // ─────────────────────────────────────────────────────────────────────

    private fun isTvNavKey(code: Int) = when (code) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK -> true
        else -> false
    }

    /**
     * Intercepts every remote key before the WebView can react to it.
     * Arrows move the software cursor (faster the longer the key is held),
     * OK clicks at the cursor, MENU toggles scroll mode, BACK navigates.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isTv && isTvNavKey(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> { onArrow(0f, -1f, event.repeatCount); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { onArrow(0f, 1f, event.repeatCount); return true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { onArrow(-1f, 0f, event.repeatCount); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { onArrow(1f, 0f, event.repeatCount); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (event.repeatCount == 0) onCenter()
                        return true
                    }
                    KeyEvent.KEYCODE_MENU -> {
                        if (event.repeatCount == 0) toggleScrollMode()
                        return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        if (event.repeatCount == 0) goBackOrClose()
                        return true
                    }
                }
            }
            return true   // consume the matching ACTION_UP as well
        }
        return super.dispatchKeyEvent(event)
    }

    private fun onArrow(dx: Float, dy: Float, repeatCount: Int) {
        // holding the key accelerates: up to ~4.6x the base step
        val stepPx = dpF(CURSOR_STEP_DP * (1f + minOf(repeatCount, 8) * 0.45f))
        if (scrollMode) {
            webView.flingScroll((dx * stepPx).toInt() * SCROLL_STEP_MULT, (dy * stepPx).toInt() * SCROLL_STEP_MULT)
        } else {
            moveCursor(dx * stepPx, dy * stepPx)
        }
    }

    private fun onCenter() {
        if (scrollMode) {
            toggleScrollMode()
        } else {
            clickAtCursor()
        }
    }

    private fun toggleScrollMode() {
        scrollMode = !scrollMode
        Toast.makeText(
            context,
            if (scrollMode) "Scroll mode: arrows scroll the page"
            else "Cursor mode: arrows move the pointer",
            Toast.LENGTH_SHORT
        ).show()
        updateFooter()
    }

    private fun updateFooter() {
        if (!isTv) return
        footer.text = if (scrollMode) {
            "Scroll mode   Arrows: scroll   OK / MENU: back to cursor"
        } else {
            "Arrows: move cursor   OK: click   MENU: scroll mode   BACK: back"
        }
    }

    private fun placeCursorCenter() {
        val w = webView.width.toFloat()
        val h = webView.height.toFloat()
        if (w <= 0f || h <= 0f) {
            handler.postDelayed({ placeCursorCenter() }, 100)
            return
        }
        cursorX = w * 0.5f
        cursorY = h * 0.5f
        applyCursorPos()
    }

    private fun moveCursor(dx: Float, dy: Float) {
        val w = webView.width.toFloat().coerceAtLeast(1f)
        val h = webView.height.toFloat().coerceAtLeast(1f)
        cursorX = (cursorX + dx).coerceIn(0f, w - 4f)
        cursorY = (cursorY + dy).coerceIn(0f, h - 4f)
        applyCursorPos()
    }

    private fun applyCursorPos() {
        cursor.translationX = cursorX
        cursor.translationY = cursorY
    }

    /** Click animation + a real touch (DOWN, short pause, UP) dispatched into the WebView. */
    private fun clickAtCursor() {
        cursor.animate().scaleX(0.75f).scaleY(0.75f).setDuration(70).withEndAction {
            cursor.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
        }.start()

        val x = cursorX
        val y = cursorY
        val now = SystemClock.uptimeMillis()
        runCatching {
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
            webView.dispatchTouchEvent(down)
            down.recycle()
        }
        handler.postDelayed({
            if (!isShowing) return@postDelayed
            val t = SystemClock.uptimeMillis()
            runCatching {
                val up = MotionEvent.obtain(t, t, MotionEvent.ACTION_UP, x, y, 0)
                webView.dispatchTouchEvent(up)
                up.recycle()
            }
        }, 90)
    }
}

/* ---------- Icons drawn in code (no XML) ---------- */

abstract class LineIcon(stroke: Float) : Drawable() {
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    protected fun x(f: Float) = bounds.left + bounds.width() * f
    protected fun y(f: Float) = bounds.top + bounds.height() * f
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

class ChevronIcon(stroke: Float) : LineIcon(stroke * 1.25f) {
    override fun draw(canvas: Canvas) {
        canvas.drawPath(Path().apply {
            moveTo(x(0.64f), y(0.2f))
            quadTo(x(0.58f), y(0.42f), x(0.34f), y(0.5f))
            lineTo(x(0.64f), y(0.8f))
        }, paint)
    }
}

class DotsIcon : LineIcon(0f) {
    init { paint.style = Paint.Style.FILL }
    override fun draw(canvas: Canvas) {
        val r = bounds.width() * 0.07f
        listOf(0.22f, 0.5f, 0.78f).forEach { canvas.drawCircle(x(0.5f), y(it), r, paint) }
    }
}

class ReloadIcon(stroke: Float) : LineIcon(stroke * 1.25f) {
    override fun draw(canvas: Canvas) {
        val rect = RectF(x(0.20f), y(0.20f), x(0.80f), y(0.80f))
        canvas.drawArc(rect, -30f, 300f, false, paint)
        canvas.drawPath(Path().apply {
            moveTo(x(0.84f), y(0.14f))
            lineTo(x(0.84f), y(0.42f))
            lineTo(x(0.56f), y(0.42f))
        }, paint)
    }
}

class ExternalIcon(stroke: Float) : LineIcon(stroke) {
    override fun draw(canvas: Canvas) {
        canvas.drawPath(Path().apply {
            moveTo(x(0.45f), y(0.16f)); lineTo(x(0.24f), y(0.16f))
            quadTo(x(0.14f), y(0.16f), x(0.14f), y(0.26f))
            lineTo(x(0.14f), y(0.76f)); quadTo(x(0.14f), y(0.86f), x(0.24f), y(0.86f))
            lineTo(x(0.74f), y(0.86f)); quadTo(x(0.84f), y(0.86f), x(0.84f), y(0.76f))
            lineTo(x(0.84f), y(0.55f))
            moveTo(x(0.46f), y(0.54f)); lineTo(x(0.86f), y(0.14f))
            moveTo(x(0.62f), y(0.14f)); lineTo(x(0.86f), y(0.14f)); lineTo(x(0.86f), y(0.38f))
        }, paint)
    }
}

class LinkIcon(stroke: Float) : LineIcon(stroke) {
    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.rotate(-45f, x(0.5f), y(0.5f))
        val r = bounds.height() * 0.13f
        canvas.drawRoundRect(RectF(x(0.06f), y(0.37f), x(0.54f), y(0.63f)), r, r, paint)
        canvas.drawRoundRect(RectF(x(0.46f), y(0.37f), x(0.94f), y(0.63f)), r, r, paint)
        canvas.restore()
    }
}

/**
 * Classic mouse-pointer arrow with a dark outline so it is visible on any page.
 * The tip sits at the top-left of the bounds - that tip is the click hotspot.
 */
class CursorArrowIcon : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        edge.strokeWidth = w * 0.09f
        val p = Path().apply {
            moveTo(w * 0.14f, h * 0.06f)
            lineTo(w * 0.14f, h * 0.72f)
            lineTo(w * 0.33f, h * 0.57f)
            lineTo(w * 0.45f, h * 0.88f)
            lineTo(w * 0.56f, h * 0.84f)
            lineTo(w * 0.44f, h * 0.54f)
            lineTo(w * 0.68f, h * 0.52f)
            close()
        }
        canvas.drawPath(p, edge)
        canvas.drawPath(p, fill)
    }

    override fun setAlpha(alpha: Int) { fill.alpha = alpha; edge.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter; edge.colorFilter = colorFilter
    }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
