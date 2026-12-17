package com.anilight

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun splitLabel(url: String): Pair<String, String?> {
    val idx = url.indexOf('#')
    if (idx < 0) return url to null
    val label = url.substring(idx + 1).ifBlank { null }
    return url.substring(0, idx) to label
}

internal fun withLabel(name: String, label: String?): String =
    if (label.isNullOrBlank()) name else "$name [$label]"

internal fun langFromUrl(url: String): String =
    if (url.substringBefore("?").trimEnd('/').endsWith("/dub", true)) "Dub" else "Sub"

internal fun langOf(url: String, label: String?): String =
    label ?: langFromUrl(url)

private fun mediaHeaders(referer: String): Map<String, String> = mapOf(
    "User-Agent" to USER_AGENT,
    "Referer" to referer
)

class Megaplay : ExtractorApi() {
    override var name = "Megaplay"
    override var mainUrl = "https://megaplay.buzz"
    override val requiresReferer = true

    private val aesKey = "i?LMTAx0Q6,:}50U"
    private val aesIv = "W0;27ToaUpl_P%'c"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val (embedUrl, label) = splitLabel(url)
        val isVideoJs = embedUrl.contains("/videojs/")
        val lang = langOf(embedUrl, label)
        val cdn = Regex("""[?&]s=([a-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(embedUrl)?.groupValues?.get(1)

        val host = Regex("""^https?://[^/]+""").find(embedUrl)?.value ?: mainUrl
        val apiBase = if (isVideoJs) "$host/videojs/" else "$host/"
        val cdnReferer = "$host/"

        val html = app.get(
            embedUrl,
            headers = mediaHeaders(referer ?: "$mainUrl/")
        ).text
        val fileId = Regex("""data-id=["'](\d+)["']""").find(html)?.groupValues?.get(1) ?: return

        val sourcesUrl = apiBase + "stream/getSources?id=$fileId" + (cdn?.let { "&s=$it" } ?: "")
        val json = runCatching {
            JSONObject(
                app.get(
                    sourcesUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to embedUrl,
                        "X-Requested-With" to "XMLHttpRequest",
                        "Accept" to "application/json, text/plain, */*"
                    )
                ).text
            )
        }.getOrNull() ?: return

        val mediaHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to cdnReferer)

        val masterUrl = json.optString("enc").ifBlank { null }
            ?.let { decryptEnc(it) }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.let { it.optString("file").ifBlank { it.optString("url") } }
            ?.ifBlank { null }
            ?: json.optJSONArray("sources")?.optJSONObject(0)?.optString("file")?.ifBlank { null }
            ?: return

        callback.invoke(
            newExtractorLink(
                source = name,
                name = withLabel(name, lang),
                url = masterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = cdnReferer
                this.quality = Qualities.P1080.value
                this.headers = mediaHeaders
            }
        )

        val tracks = json.optJSONArray("tracks") ?: return
        for (i in 0 until tracks.length()) {
            val track = tracks.optJSONObject(i) ?: continue
            val kind = track.optString("kind")
            if (kind.isNotBlank() && !kind.equals("captions", true) && !kind.equals("subtitles", true)) continue
            val file = track.optString("file").ifBlank { null } ?: continue
            if (file.contains("thumbnails", true) || file.endsWith(".jpg", true)) continue
            val subLang = track.optString("label").ifBlank { "Unknown" }
            val ext = file.substringBefore('?').substringAfterLast('.', "vtt")
            subtitleCallback.invoke(
                newSubtitleFile(subLang, "$file#$name.$ext") {
                    this.headers = mediaHeaders
                }
            )
        }
    }

    private fun decryptEnc(enc: String): String? = runCatching {
        val keyBytes = aesKey.toByteArray(Charsets.UTF_8).copyOf(32)
        val ivBytes = aesIv.toByteArray(Charsets.UTF_8).copyOf(16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val data = Base64.getUrlDecoder().decode(enc.trim().trimEnd('='))
        String(cipher.doFinal(data), Charsets.UTF_8)
    }.getOrNull()
}
