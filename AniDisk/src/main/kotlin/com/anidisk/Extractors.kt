package com.anidisk

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

// ===========================================================================
// Label helper
// ===========================================================================
// The provider tags every embed url with its server name as a fragment:
//   https://morencius.com/embed/xxx#EarnVids
// Fragments are never sent to the server, so playback is not affected.
internal fun splitLabel(url: String): Pair<String, String?> {
    val idx = url.indexOf('#')
    if (idx < 0) return url to null
    val label = url.substring(idx + 1).ifBlank { null }
    return url.substring(0, idx) to label
}

// ===========================================================================
// Shared jwplayer / packer family (morencius.com + hanerix.com)
// ===========================================================================
// Both servers ship the same jwplayer setup inside an eval(p,a,c,k,e,d)
// packer. After unpacking the page contains:
//
//   var links={"hls4":"/stream/.../master.m3u8",           (relative!)
//              "hls2":"https://HOST.cdn.com/hls2/.../master.m3u8?t=.."};
//   jwplayer("vplayer").setup({
//     sources:[{file:links.hls4||links.hls3||links.hls2,type:"hls"}],
//     tracks:[
//       {file:"/dl?op=get_slides&...",kind:"thumbnails"},          (sprite - skip)
//       {file:"https://HOST/vtt/01/123/xxx_eng.vtt",label:"English",kind:"captions"}
//     ]
//   });
//
// The absolute hls2/hls3 entries are picked (the hls4 relative one only
// works from the embed host itself), and every captions track is forwarded.
//
// Subtitle notes (bug fix): the caption url extension varies between
// uploads - ".vtt" on most files but ".get" on others - and the label can
// sit before or after the file. Any absolute track url ending in .vtt /
// .srt / .get is accepted; thumbnail (seekbar sprite) tracks are skipped.
internal suspend fun jwPackedUrl(
    api: ExtractorApi,
    url: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val (embedUrl, label) = splitLabel(url)
    val serverName = label ?: api.name

    val page = app.get(embedUrl, referer = referer ?: api.mainUrl)
    val host = Regex("""^https?://[^/]+""").find(page.url)?.value ?: return

    val packed = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?\.split\('\|'\)\)\)""")
        .find(page.text)?.value ?: return
    val unpacked = JsUnpacker(packed).unpack() ?: return

    // ------------------------------------------------------------- video
    // Absolute master playlists first: hls2 / hls3 are absolute urls, hls4 is
    // usually a relative path that only resolves on the embed host itself.
    val hlsLinks = Regex(""""(hls\d)"\s*:\s*"(https?://[^"]+)"""")
        .findAll(unpacked).associate { it.groupValues[1] to it.groupValues[2] }
    val m3u8 = hlsLinks["hls2"]
        ?: hlsLinks["hls3"]
        ?: Regex("""(https?://[^"'\s\\]+\.m3u8[^"'\s\\]*)""").find(unpacked)?.groupValues?.get(1)
        ?: return

    callback.invoke(
        newExtractorLink(
            source = api.name,
            name = serverName,
            url = m3u8,
            type = ExtractorLinkType.M3U8
        ) {
            this.referer = "$host/"
            this.quality = Qualities.Unknown.value   // master m3u8 -> all qualities
        }
    )

    // ---------------------------------------------------------- subtitles
    for (m in Regex("""\{[^{}]*file\s*:\s*"(https?://[^"]+?\.(?:vtt|srt|get)(?:\?[^"]*)?)"[^{}]*}""")
        .findAll(unpacked)) {
        val track = m.groupValues[0]
        // Seekbar sprite / preview tracks must be skipped, only captions pass.
        if (track.contains("kind") && !track.contains("captions")) continue
        val subUrl = m.groupValues[1]
        val trackLabel = Regex("""label\s*:\s*"([^"]*)"""").find(track)?.groupValues?.get(1)
            ?: subUrl.substringAfterLast('_').substringBefore('.').uppercase()
        @Suppress("DEPRECATION")
        subtitleCallback.invoke(SubtitleFile(trackLabel.ifBlank { "English" }, subUrl))
    }
}

// ===========================================================================
// EarnVids (morencius.com) - packed jwplayer
// ===========================================================================
class EarnVids : ExtractorApi() {
    override var name = "EarnVids"
    override var mainUrl = "https://morencius.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = jwPackedUrl(this, url, referer, subtitleCallback, callback)
}

// ===========================================================================
// StreamHG (hgcloud.to -> hanerix.com) - packed jwplayer
// ===========================================================================
// anidisk resolves StreamHG to hgcloud.to/e/{id}, but hgcloud serves a
// client-side js loader, while the exact same id plays on hanerix.com/e/{id}
// with the identical packed jwplayer, so the host is swapped to the stable
// one.
class StreamHg : ExtractorApi() {
    override var name = "StreamHG"
    override var mainUrl = "https://hanerix.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val (embedUrl, label) = splitLabel(url)
        // hgcloud.to/e/{id}  ->  hanerix.com/e/{id}
        val swapped = embedUrl.replace(Regex("""^https?://hgcloud\.to"""), mainUrl)
        jwPackedUrl(this, "$swapped#${label ?: name}", referer, subtitleCallback, callback)
    }
}

// ===========================================================================
// Hydrax (player.abyssplayer.com)
// ===========================================================================
// 1. The embed page carries  const datas = "<base64 blob>"
// 2. The blob decrypts through the public enc-dec.app API (the exact token
//    it builds is not reproducible locally)
// 3. result.sources[] -> one mp4 per quality (360p/720p/1080p, status=true)
// The mp4 urls answer 403 without a hydrax referer, so the referer header
// rides along on every link. enc-dec.app is slow at times (5-30s, occasional
// 504), therefore the call is retried and the provider extracts servers in
// parallel so a slow Hydrax never blocks the other servers.
// The decrypted payload only carries mp4 sources - this server has no
// subtitle tracks of its own.
class Abyss : ExtractorApi() {
    override var name = "Hydrax"
    override var mainUrl = "https://player.abyssplayer.com"
    override val requiresReferer = true

    private val headers = mapOf(
        "User-Agent" to USER_AGENT,
        "Origin" to "https://playhydrax.com",
        "Referer" to "https://playhydrax.com/"
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val (embedUrl, label) = splitLabel(url)
        val serverName = label ?: name

        val document = app.get(embedUrl, headers = headers).document
        val scripts = document.select("script").joinToString("\n") { it.data() }

        val encrypted = Regex("""const\s+datas\s*=\s*"([^"]*)"""")
            .find(scripts)?.groupValues?.getOrNull(1) ?: return

        // enc-dec.app is intermittently overloaded (504) - retry a few times.
        val decrypted = decryptWithRetry(encrypted) ?: return

        val validSources = decrypted.sources.filter { it.status }
        for (source in validSources) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$serverName [${source.codec.uppercase()}]",
                    url = source.url,
                    type = INFER_TYPE
                ) {
                    this.quality = getQualityFromName(source.type)
                    this.headers = mapOf("Referer" to "https://playhydrax.com/")
                }
            )
        }
    }

    private suspend fun decryptWithRetry(encrypted: String, attempts: Int = 3): AbyssResponse.Result? {
        repeat(attempts) {
            val result = runCatching {
                app.post(
                    url = "https://enc-dec.app/api/dec-abyss",
                    headers = headers,
                    requestBody = """{"text":"$encrypted"}""".toRequestBody("application/json".toMediaType())
                ).parsedSafe<AbyssResponse>()?.result
            }.getOrNull()
            if (result?.sources?.isNotEmpty() == true) return result
        }
        return null
    }

    data class AbyssResponse(val status: Long, val result: Result) {
        data class Result(val sources: List<AbyssSource>)
    }

    data class AbyssSource(
        val url: String,
        val size: Long,
        val type: String,
        val codec: String,
        val status: Boolean,
    )
}
