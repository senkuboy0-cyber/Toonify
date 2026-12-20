package com.anikage

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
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

class Lyra : ExtractorApi() {
    override var name = "Lyra"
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

class Kage : ExtractorApi() {
    override var name = "Kage"
    override var mainUrl = "https://vidcloud.se"
    override val requiresReferer = false

    private val gateway = "https://s.vidcloud.se"
    private val aadMessage = "vhost/runtime/v2:POST:/i/1448x"
    private val random = SecureRandom()

    private data class Boot(
        val epoch: Long,
        val expires: Long,
        val publicKey: ByteArray,
        val challenge: ByteArray
    )

    private data class KageTrack(
        val url: String?,
        val vttUrl: String?,
        val label: String?
    )

    private data class KageData(
        val sources: List<String>,
        val tracks: List<KageTrack>
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val (cleanUrl, label) = splitLabel(url)
        val lang = langOf(cleanUrl, label)
        // The site only renders the real player page for iframe contexts; without the
        // Sec-Fetch headers it returns a "File not found" page without episodeId.
        val pageHeaders = mediaHeaders("$mainUrl/") + mapOf(
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "cross-site"
        )
        val html = app.get(cleanUrl, headers = pageHeaders).text
        val episodeId = Regex("\"episodeId\"\\s*:\\s*(\\d+)").find(html)
            ?.groupValues?.get(1)?.toLongOrNull() ?: return

        val data = runCatching { playback(episodeId) }.getOrNull() ?: return
        val src = data.sources.firstOrNull()?.ifBlank { null } ?: return

        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/"
        )
        callback.invoke(
            newExtractorLink(
                source = name,
                name = withLabel(name, lang),
                url = src,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.P1080.value
                this.headers = headers
            }
        )

        data.tracks.forEach { track ->
            if (track.label.equals("chapter", true)) return@forEach
            val subUrl = track.vttUrl?.ifBlank { null } ?: track.url?.ifBlank { null } ?: return@forEach
            subtitleCallback.invoke(
                newSubtitleFile(track.label ?: "English", subUrl) {
                    this.headers = mapOf("User-Agent" to USER_AGENT)
                }
            )
        }
    }

    private suspend fun playback(episodeId: Long): KageData? {
        val bootRaw = app.get(
            "$gateway/i/1448b",
            headers = mapOf("User-Agent" to USER_AGENT, "Origin" to mainUrl, "Referer" to "$mainUrl/")
        ).body.bytes()
        val boot = pngChunk(bootRaw, "pbCf")?.let {
            runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull()
        } ?: return null
        if (boot.optInt("v") != 2) return null

        val serverPubBytes = Base64.getUrlDecoder().decode(padBase64Url(boot.optString("publicKey")))
        val challenge = Base64.getUrlDecoder().decode(padBase64Url(boot.optString("challenge")))

        val clientKeyPair = runCatching {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            kpg.generateKeyPair()
        }.getOrNull() ?: return null

        val spec = runCatching {
            AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec("secp256r1"))
            }.getParameterSpec(ECParameterSpec::class.java)
        }.getOrNull() ?: return null

        val shared = runCatching {
            val serverPoint = ECPoint(
                BigInteger(1, serverPubBytes.copyOfRange(1, 33)),
                BigInteger(1, serverPubBytes.copyOfRange(33, 65))
            )
            val serverPub = KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(serverPoint, spec)) as ECPublicKey
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(clientKeyPair.private)
            agreement.doPhase(serverPub, true)
            agreement.generateSecret()
        }.getOrNull() ?: return null

        val h1 = hmacSha256(challenge, shared)
        val aesKey = hmacSha256(h1, aadMessage.toByteArray(Charsets.UTF_8) + byteArrayOf(0x01))

        val clientPub = clientKeyPair.public.let { pub ->
            val w = (pub as ECPublicKey).w
            val x = pad32(w.affineX)
            val y = pad32(w.affineY)
            byteArrayOf(0x04) + x + y
        }

        val epoch = boot.optLong("epoch")
        val nowSec = System.currentTimeMillis() / 1000
        // vendor.js derives the clock offset from the server time in the boot payload,
        // not from the expiry — using expiry here made the timestamp wildly wrong and the
        // playback request was rejected.
        val offset = boot.optLong("time") - nowSec

        val origin = mainUrl
        val k = "VHR2".toByteArray(Charsets.UTF_8) + byteArrayOf(2, 0, 0, 0) +
            u64(epoch) + u16(clientPub.size) + clientPub + u16(0)
        val m = byteArrayOf(0x01) + u64(episodeId) + u64(nowSec + offset) +
            randomBytes(16) + u16(origin.length) + origin.toByteArray(Charsets.UTF_8) + challenge
        val iv = randomBytes(12)

        val requestCipher = Cipher.getInstance("AES/GCM/NoPadding")
        requestCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        requestCipher.updateAAD(k)
        val body = k + iv + requestCipher.doFinal(m)

        val respRaw = app.post(
            "$gateway/i/1448x",
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/",
                "Content-Type" to "application/octet-stream"
            ),
            requestBody = body.toRequestBody("application/octet-stream".toMediaType())
        ).body.bytes()

        val chunk = pngChunk(respRaw, "vpAg") ?: return null
        if (chunk.size < 0x21 || String(chunk, 0, 4, Charsets.UTF_8) != "VHS2" || chunk[4].toInt() != 2) return null
        val iv2 = chunk.copyOfRange(5, 17)
        val aad = chunk.copyOfRange(0, 5)

        val plain = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv2))
            cipher.updateAAD(aad)
            cipher.doFinal(chunk.copyOfRange(17, chunk.size))
        }.getOrNull() ?: return null

        val json = deobfuscateXorshift(plain) ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null

        val sources = mutableListOf<String>()
        val tracks = mutableListOf<KageTrack>()
        val pArr = obj.optJSONArray("p") ?: return null
        for (i in 0 until pArr.length()) {
            val entry = pArr.optJSONObject(i) ?: continue
            val srcArr = entry.optJSONArray("source")
            if (srcArr != null) {
                for (j in 0 until srcArr.length()) {
                    val s = srcArr.optJSONObject(j)?.optString("src") ?: continue
                    if (s.isNotBlank()) sources.add(s)
                }
            }
            val trackArr = entry.optJSONArray("tracks") ?: continue
            for (j in 0 until trackArr.length()) {
                val t = trackArr.optJSONObject(j) ?: continue
                val label = t.optString("label").ifBlank { null }
                if (label?.startsWith("chapter", true) == true) continue
                val tUrl = t.optString("url").ifBlank { null }
                val vttUrl = t.optString("vtt_url").ifBlank { null }
                if (tUrl != null || vttUrl != null) tracks.add(KageTrack(tUrl, vttUrl, label))
            }
        }
        return KageData(sources, tracks)
    }

    private fun pngChunk(data: ByteArray, tag: String): ByteArray? {
        if (data.size < 8 || data[0] != 0x89.toByte() || data[1] != 'P'.code.toByte()) return null
        var pos = 8
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        while (pos + 12 <= data.size) {
            val len = ((data[pos].toInt() and 0xFF) shl 24) or ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            val chunkTag = data.copyOfRange(pos + 4, pos + 8)
            if (len < 0 || pos + 12 + len > data.size) return null
            if (chunkTag.contentEquals(tagBytes)) {
                return data.copyOfRange(pos + 8, pos + 8 + len)
            }
            pos += len + 12
        }
        return null
    }

    private fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private fun pad32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        val src = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        System.arraycopy(src, 0, out, 32 - src.size, src.size)
        return out
    }

    private fun u64(v: Long): ByteArray = ByteArray(8).also {
        for (i in 0 until 8) it[i] = (v ushr ((7 - i) * 8)).toByte()
    }

    private fun u16(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    private fun padBase64Url(s: String): String =
        s.trim().replace('-', '+').replace('_', '/') + "=".repeat((4 - s.length % 4) % 4)

    private fun deobfuscateXorshift(data: ByteArray): String? = runCatching {
        var seed = 0
        for (i in 0 until 4) seed = (seed shl 8) or (data[i].toInt() and 0xFF)
        var j = if (seed != 0) seed else 0x9E3779B9.toInt()
        val out = data.copyOf()
        for (k in 4 until out.size) {
            j = j xor (j shl 13)
            j = j xor (j ushr 17)
            j = j xor (j shl 5)
            out[k] = (out[k].toInt() xor ((j ushr 24) and 0xFF)).toByte()
        }
        String(out, 4, out.size - 4, Charsets.UTF_8)
    }.getOrNull()
}

class Nova : ExtractorApi() {
    override var name = "Nova"
    override var mainUrl = "https://ani.pm"
    override val requiresReferer = true

    private val settlarOrigin = "https://embed.settlar.io"

    private data class NovaSession(
        val token: String? = null,
        val embedUrl: String? = null
    )

    private data class SettlarSub(
        val url: String? = null,
        val label: String? = null,
        val language: String? = null,
        val lang: String? = null
    )

    private data class SettlarSession(
        val source: String? = null,
        val kind: String? = null,
        val subtitles: List<SettlarSub> = emptyList()
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val (embedUrl, label) = splitLabel(url)
        val lang = langOf(embedUrl, label)
        val path = Regex("""/embed/ani/(\d+)/(\d+)/(\w+)""").find(embedUrl)
            ?: return
        val anilistId = path.groupValues[1]
        val episode = path.groupValues[2]
        val audioLang = path.groupValues[3]

        val page = app.get(embedUrl, headers = mediaHeaders("$mainUrl/")).text
        val config = Regex("""<script type="application/json" id="anipm-embed-config">(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(page)?.groupValues?.get(1)?.let {
                runCatching { JSONObject(it) }.getOrNull()
            } ?: return
        val nonce = config.optString("nonce").ifBlank { null } ?: return

        val session = runCatching {
            app.get(
                "$mainUrl/api/partner/v1/session?n=$nonce&id=$anilistId&adult=1&ep=$episode&lang=$audioLang&hardsub=0",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to embedUrl,
                    "Accept" to "application/json"
                )
            ).parsedSafe<NovaSession>()
        }.getOrNull() ?: return
        val token = session?.token?.ifBlank { null } ?: return

        val settlar = runCatching {
            app.get(
                "$settlarOrigin/api/embed/session?t=$token",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$settlarOrigin/",
                    "Origin" to settlarOrigin,
                    "Accept" to "application/json"
                )
            ).parsedSafe<SettlarSession>()
        }.getOrNull() ?: return

        val source = settlar?.source?.ifBlank { null } ?: return
        val settlarHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Origin" to settlarOrigin,
            "Referer" to "$settlarOrigin/"
        )
        callback.invoke(
            newExtractorLink(
                source = name,
                name = withLabel(name, lang),
                url = source,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "$settlarOrigin/"
                this.quality = Qualities.P1080.value
                this.headers = settlarHeaders
            }
        )

        settlar.subtitles.forEachIndexed { i, sub ->
            val subUrl = sub.url?.ifBlank { null } ?: return@forEachIndexed
            val subLang = sub.label?.ifBlank { null }
                ?: sub.language?.ifBlank { null }
                ?: sub.lang?.ifBlank { null }
                ?: "Subtitle ${i + 1}"
            subtitleCallback.invoke(
                newSubtitleFile(subLang, subUrl) { this.headers = settlarHeaders }
            )
        }
    }
}

class Vega : ExtractorApi() {
    override var name = "Vega"
    override var mainUrl = "https://flixcloud.cc"
    override val requiresReferer = false

    // Mirror of the site player's own playback flow (pure HTTP, no WebView):
    // page data -> obfuscated field names -> token API -> combine -> PBKDF2 -> AES-CBC.
    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val (embedUrl, label) = splitLabel(url)
        val lang = langOf(embedUrl, label)
        val pageHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to (referer ?: "https://anikage.cc/"),
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "cross-site"
        )
        val html = runCatching { app.get(embedUrl, headers = pageHeaders).text }.getOrNull().orEmpty()
        if (html.isBlank()) return

        val data = parsePageData(html) ?: return
        val seed = data.optString("obfuscation_seed").ifBlank { null } ?: return
        val cryptoData = data.optJSONObject("obfuscated_crypto_data") ?: return

        val fields = fieldNames(seed)
        val container = cryptoData.optJSONObject(fields["container"] ?: return) ?: return
        val array = container.optJSONArray(fields["array"] ?: return) ?: return
        val entry = array.optJSONObject(0)?.optJSONObject(fields["object"] ?: return) ?: return
        val frag1 = b64Decode(entry.optString(fields["key"] ?: return)) ?: return
        val iv = b64Decode(entry.optString(fields["iv"] ?: return)) ?: return
        val frag2 = b64Decode(data.optString(fields["keyFrag2"] ?: return)) ?: return
        val tokenRef = data.optString(fields["token"] ?: return).ifBlank { null } ?: return

        // The playback token is single-use; the request must use same-origin headers.
        val tokenJson = runCatching {
            JSONObject(
                app.get(
                    "$mainUrl/api/m3u8/$tokenRef",
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to embedUrl,
                        "Origin" to mainUrl,
                        "Accept" to "application/json",
                        "Sec-Fetch-Dest" to "empty",
                        "Sec-Fetch-Mode" to "cors",
                        "Sec-Fetch-Site" to "same-origin"
                    )
                ).text
            )
        }.getOrNull() ?: return
        val vidField = sha256Hex(tokenRef + "vid").substring(0, 10)
        val keyField2 = sha256Hex(tokenRef + "key").substring(0, 10)
        val encUrl = b64Decode(tokenJson.optString(vidField)) ?: return
        val keyPart = b64Decode(tokenJson.optString(keyField2)) ?: return

        val seedInt = seed.substring(0, 8).toLong(16)
        val combined = combine(frag1, frag2, keyPart, seedInt)
        val derived = pbkdf2Sha256(combined, seed.toByteArray(Charsets.UTF_8), 1000, 32)
        for (i in derived.indices) {
            derived[i] = (derived[i].toInt() xor seed[i % seed.length].code).toByte()
        }
        val aesKey = sha256Bytes(derived)

        val videoUrl = runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(encUrl), Charsets.UTF_8)
        }.getOrNull()?.trim().takeUnless { it.isNullOrBlank() } ?: return

        callback.invoke(
            newExtractorLink(
                source = name,
                name = withLabel(name, lang),
                url = videoUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.P1080.value
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl
                )
            }
        )

        // Subtitles ship as plain URLs inside the page data.
        val pageSubs = data.optJSONArray("subtitles") ?: return
        val subHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")
        for (i in 0 until pageSubs.length()) {
            val sub = pageSubs.optJSONObject(i) ?: continue
            val subUrl = sub.optString("url").ifBlank { null } ?: continue
            if (!subUrl.startsWith("http")) continue
            val subLang = sub.optString("language").ifBlank { "Subtitle ${i + 1}" }
            subtitleCallback.invoke(newSubtitleFile(subLang, subUrl) { this.headers = subHeaders })
        }
    }

    /** SvelteKit embeds the resolved route data as a JS object literal; find it and fix bare keys. */
    private fun parsePageData(html: String): JSONObject? = runCatching {
        val anchor = "data: [null,null,{type:\"data\",data:"
        val start = html.indexOf(anchor)
        if (start < 0) return@runCatching null
        var i = start + anchor.length
        var depth = 0
        var inString = false
        while (i < html.length) {
            val ch = html[i]
            if (inString) {
                when (ch) {
                    '\\' -> i++
                    '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
            }
            i++
        }
        val literal = html.substring(start + anchor.length, i + 1)
        val json = literal.replace(Regex("([{,])([A-Za-z_$][\\w$]*):"), "$1\"$2\":")
        JSONObject(json)
    }.getOrNull()

    /** Obfuscated JSON field names, derived by a sha256 chain over the page seed. */
    private fun fieldNames(seed: String): Map<String, String> {
        var e = seed
        repeat(3) { a -> e = sha256Hex(e + a) }
        var r = e
        repeat(3) { a -> r = sha256Hex(r + a) }
        return mapOf(
            "key" to "kf_${e.substring(8, 16)}",
            "iv" to "ivf_${e.substring(16, 24)}",
            "container" to "cd_${e.substring(24, 32)}",
            "array" to "ad_${e.substring(32, 40)}",
            "object" to "od_${e.substring(40, 48)}",
            "token" to "${e.substring(48, 64)}_${e.substring(56, 64)}",
            "keyFrag2" to "${r.substring(0, 16)}_${r.substring(16, 24)}"
        )
    }

    /** Byte-exact port of the page's WASM combiner. */
    private fun combine(frag1: ByteArray, frag2: ByteArray, keyPart: ByteArray, seedInt: Long): ByteArray {
        val out = ByteArray(frag1.size)
        for (i in frag1.indices) {
            var v = (frag1[i].toInt() xor frag2[i].toInt() xor keyPart[i].toInt()) and 0xFF
            v = (v - 67) and 0xFF
            v = ((v shl 6) and 0xFF) or (v ushr 2)
            v = (v + 169) and 0xFF
            v = v xor 190
            v = (v - 170) and 0xFF
            val ks = ((i.toLong() * 39 + seedInt) and 0xFF).toInt()
            out[i] = (v xor ks).toByte()
        }
        return out
    }

    /** RFC 2898 PBKDF2-HmacSHA256 over raw bytes (javax's PBEKeySpec would re-encode them). */
    private fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val blocks = (dkLen + 31) / 32
        val out = ByteArray(dkLen)
        var filled = 0
        for (block in 1..blocks) {
            var u = mac.doFinal(salt + byteArrayOf(0, 0, 0, block.toByte()))
            val acc = u.copyOf()
            for (iter in 2..iterations) {
                u = mac.doFinal(u)
                for (i in acc.indices) acc[i] = (acc[i].toInt() xor u[i].toInt()).toByte()
            }
            val take = minOf(32, dkLen - filled)
            System.arraycopy(acc, 0, out, filled, take)
            filled += take
        }
        return out
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun sha256Bytes(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun b64Decode(text: String): ByteArray? = runCatching {
        Base64.getDecoder().decode(text)
    }.getOrNull()
}

class Orion : ExtractorApi() {
    override var name = "Orion"
    override var mainUrl = "https://gotakuplay.nl"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val (embedUrl, label) = splitLabel(url)
        val lang = langOf(embedUrl, label)
        val pageHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        )

        val collected = collectMedia(embedUrl)
        val media = collected.filterNot { it.matches(Regex(""".*\.(vtt|ass|srt)(\?.*)?$""")) }
        val mediaSubs = collected.filter { it.matches(Regex(""".*\.(vtt|ass|srt)(\?.*)?$""")) }
        emitPlainPlaylists(media, name, lang, "$mainUrl/", callback)

        mediaSubs.forEachIndexed { i, subUrl ->
            subtitleCallback.invoke(
                newSubtitleFile(if (i == 0) "English" else "Subtitle ${i + 1}", subUrl) {
                    this.headers = pageHeaders
                }
            )
        }
    }

    private suspend fun collectMedia(embedUrl: String): List<String> = runCatching {
        val media = mutableListOf<String>()
        WebViewResolver(
            interceptUrl = Regex("""\.^"""),
            additionalUrls = listOf(
                // gotaku serves the playlist via a token-refreshed CDN url; the manifest
                // route itself is encrypted, so catch both plus any plain media file.
                Regex("""\.m3u8(\?|$)|\.mp4(\?|$)|/manifest/"""),
                Regex("""\.vtt(\?|$)|\.ass(\?|$)""")
            ),
            useOkhttp = false,
            timeout = 35_000L
        ).resolveUsingWebView(embedUrl, referer = "$mainUrl/") { request ->
            val u = request.url.toString()
            if (media.none { it == u }) media.add(u)
            val videos = media.count { it.contains(".m3u8") || it.contains(".mp4") }
            videos >= 4 || (videos >= 2 && media.any { it.contains(".vtt") || it.contains(".ass") })
        }
        media
    }.getOrNull().orEmpty()
}

private suspend fun emitPlainPlaylists(
    urls: List<String>,
    sourceName: String,
    lang: String,
    pageReferer: String,
    callback: (ExtractorLink) -> Unit
) {
    val headers = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to pageReferer,
        "Origin" to pageReferer.trimEnd('/')
    )
    val seen = HashSet<String>()
    urls.forEach { mediaUrl ->
        val text = runCatching {
            app.get(mediaUrl, headers = headers).text
        }.getOrNull() ?: return@forEach
        if (!text.trimStart().startsWith("#EXTM3U")) return@forEach
        if (text.contains("#EXT-X-STREAM-INF")) {
            var pendingRes: Int? = null
            text.lines().forEach { raw ->
                val line = raw.trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    pendingRes = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues?.get(1)?.toIntOrNull()
                } else if (line.isNotBlank() && !line.startsWith("#") && pendingRes != null) {
                    val height = pendingRes ?: Qualities.P1080.value
                    if (seen.add("$sourceName|$line")) {
                        callback.invoke(
                            newExtractorLink(
                                source = sourceName,
                                name = withLabel(sourceName, lang),
                                url = line,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = pageReferer
                                this.quality = getQualityFromName("${height}p")
                                this.headers = headers
                            }
                        )
                    }
                    pendingRes = null
                }
            }
        } else if (seen.add("$sourceName|$mediaUrl")) {
            callback.invoke(
                newExtractorLink(
                    source = sourceName,
                    name = withLabel(sourceName, lang),
                    url = mediaUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = pageReferer
                    this.quality = Qualities.P1080.value
                    this.headers = headers
                }
            )
        }
    }
}
