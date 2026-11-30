package eu.kanade.tachiyomi.animeextension.id.drakorid

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.utils.ParsedAnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * DrakorID — drakor/dracin/dorama & film sub Indo dari klon WordPress
 * kr.drakor-id.top (BUKAN drakorid.cc yang berbasis login/poin).
 * Ditulis 2026-12-01; rantai video dideobfuscate dari inline script
 * halaman embed FireStream (frstream.life/e/<id>) dan diverifikasi
 * live 1 Des 2026 (Love in Disguise Ep 12).
 *
 * VERIFIED:
 * - Homepage "/" → kartu series (poster wp-content/uploads, judul,
 *   rating, "Eps: N") di seksi "Baru Diunggah", "Drama Korea",
 *   "Other Asian series", "Western TV Series", "Latest Movie".
 *   Kartu menaut ke halaman series /nonton/<slug>/.
 * - Halaman episode /eps/<slug-episode>/?player=2 → iframe
 *   https://firestream.to/e/<id> → redirect
 *   https://frstream.life/e/<id>.
 * - Halaman embed (HTTP 200) berisi <script id="video-data"
 *   type="application/json"> (objek "video": title, encodedPath,
 *   posterUrl, subtitles incl. Indonesian .vtt) dan
 *   <script id="token-blob" type="text/plain"> (token base64 88
 *   karakter, masa berlaku pendek).
 * - Token exchange: POST {embedHost}/api/videos/<id>/resolve,
 *   header Content-Type application/json, body {"blob": "<token>"}.
 *   Response JSON berisi playbackFormat, signedVideoUrl (HD),
 *   signedVideoSdUrl (SD), signedVideoMp4Url (MP4) dan
 *   signedVideoSdMp4Url (MP4 SD) — field-field ini didecode dari
 *   inline script (array string dirotasi), lalu di-map ke
 *   hd/sd/mp4/sdMp4 oleh callback resolve.
 * - Poster dan subtitle Indonesia .vtt terverifikasi HTTP 200.
 *   Direct video.mp4/video.m3u8 tanpa token → 404 semua.
 * - Video TERBUKTI jalan di browser sungguhan (FireStream
 *   00:00 → 02:08 dari 1:02:55, tanpa login).
 *
 * KNOWN LIMITS (v1):
 * - Hanya Server 2 (FireStream). Server 1 JustPlay = SPA React
 *   tanpa endpoint video yang bisa diekstrak; Server 3 VOE kena
 *   reCAPTCHA — keduanya tidak dibangun.
 * - Token resolve terikat IP: dari VM (IP berputar) selalu 403
 *   "Token bound to different IP". Di HP (IP stabil) alur ini
 *   seharusnya jalan, karena video yang sama terbukti jalan di
 *   browser. Uji putar di HP adalah bukti final v1.
 * - Struktur halaman series/episode tidak terlihat dari text
 *   fetch (Cloudflare 403 untuk curl); parser memakai selector
 *   generik WordPress dengan fallback. Kalau tema berubah,
 *   Popular/Search/Detail bisa kosong.
 */
@Source
abstract class DrakorId :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val json = Json { ignoreUnknownKeys = true }

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trimEnd('/')

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        thumbnail_url = document.select("img[src*=\"wp-content/uploads\"]")
            .firstOrNull { it.absUrl("src").isNotBlank() }?.let { imgSrc(it) }
        description = document.selectFirst(".entry-content")?.text()?.trim()
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        genre = document.select("a[href*=\"/genre/\"], a[href*=\"/category/\"]")
            .map { it.text().trim() }.filter { it.isNotBlank() }
            .distinct().joinToString(", ").takeIf { it.isNotBlank() }
        status = parseStatus(document.body().text())
    }

    private fun parseStatus(pageText: String): Int {
        val s = pageText.lowercase()
        return when {
            "ongoing" in s -> SAnime.ONGOING
            "completed" in s || "tamat" in s || "selesai" in s -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    private fun imgSrc(img: Element): String? {
        val raw = img.absUrl("data-src").takeIf { it.isNotBlank() }
            ?: img.absUrl("src").takeIf { it.isNotBlank() } ?: return null
        // WordPress thumbnails carry a -WxH suffix; strip it to get the
        // original poster when it exists.
        return raw.replace(Regex("-\\d+x\\d+(?=\\.)"), "")
    }

    // ============================== Episodes ==============================
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        return document.select("a[href*=\"/eps/\"]").mapNotNull { link ->
            val href = link.attr("href").ifBlank { return@mapNotNull null }
            val path = href.replace(Regex("^https?://[^/]+"), "").substringBefore("?")
            if (path.isBlank() || !path.startsWith("/eps/")) return@mapNotNull null
            val text = link.text().trim()
            val number = EPISODE_TEXT_REGEX.find(text)?.groupValues?.get(1)?.toFloatOrNull()
                ?: EPISODE_SLUG_REGEX.find(path)?.groupValues?.get(1)?.toFloatOrNull()
                ?: 0f
            SEpisode.create().apply {
                name = text.ifBlank { if (number > 0f) "Episode ${number.toInt()}" else "Episode" }
                episode_number = number
                setUrlWithoutDomain(path)
            }
        }.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    // =============================== Latest ===============================
    // Homepage sections ("Baru Diunggah", "Drama Korea", ...) all hold
    // the same card shape: a link to /nonton/<slug>/ with a poster img.
    override fun latestUpdatesRequest(page: Int): Request = GET(baseUrl)

    override fun latestUpdatesParse(response: Response): AnimesPage =
        cardParse(response.useAsJsoup())

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    override fun popularAnimeRequest(page: Int): Request = GET(baseUrl)

    override fun popularAnimeParse(response: Response): AnimesPage =
        cardParse(response.useAsJsoup())

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    private fun cardParse(document: Document): AnimesPage {
        val anime = document.select("a[href*=\"/nonton/\"]").mapNotNull { link ->
            val href = link.attr("href").ifBlank { return@mapNotNull null }
            val path = href.replace(Regex("^https?://[^/]+"), "").substringBefore("?")
            if (!path.startsWith("/nonton/") || path.trim('/') == "nonton") return@mapNotNull null
            val title = link.attr("title").trim()
                .ifBlank { link.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
                .ifBlank { link.text().trim() }
            if (title.isBlank()) return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(path)
                this.title = title
                thumbnail_url = link.selectFirst("img")?.let { imgSrc(it) }
                    ?: link.parent()?.selectFirst("img")?.let { imgSrc(it) }
            }
        }.distinctBy { it.url }
        return AnimesPage(anime, false)
    }

    // =============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isBlank()) return latestUpdatesRequest(page)
        val url = "$baseUrl/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query.trim())
            .apply { if (page > 1) addQueryParameter("paged", page.toString()) }
            .build()
        return GET(url)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val parsed = cardParse(document)
        if (parsed.animes.isNotEmpty()) return parsed
        val anime = document.select("h2 a[href*=\"/nonton/\"], .entry-title a[href*=\"/nonton/\"]")
            .mapNotNull { link ->
                val href = link.attr("href").ifBlank { return@mapNotNull null }
                val path = href.replace(Regex("^https?://[^/]+"), "").substringBefore("?")
                if (!path.startsWith("/nonton/")) return@mapNotNull null
                val title = link.text().trim()
                if (title.isBlank()) return@mapNotNull null
                SAnime.create().apply {
                    setUrlWithoutDomain(path)
                    this.title = title
                }
            }.distinctBy { it.url }
        return AnimesPage(anime, false)
    }

    override fun searchAnimeSelector() = throw UnsupportedOperationException()

    override fun searchAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    // ============================ Video Links =============================
    // Episode page (?player=2) -> FireStream iframe -> embed page ->
    // video-data JSON + token-blob -> POST /api/videos/<id>/resolve ->
    // signed URLs. Referer on every Video is the embed URL (the
    // MyAsianTV lesson: Referer must be the embed, not the episode
    // page). The resolve token is IP-bound, so this whole chain only
    // works from a stable IP (a phone), never from a rotating proxy.
    override fun videoListRequest(episode: SEpisode): Request {
        val path = episode.url.substringBefore("?")
        return GET("$baseUrl$path?player=2")
    }

    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val embedUrl = findFireStreamEmbed(document) ?: return emptyList()
        val episodeUrl = response.request.url.toString()
        val embedHtml = runCatching {
            client.newCall(
                Request.Builder().url(embedUrl).header("Referer", episodeUrl).build(),
            ).execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()
        val embedDoc = Jsoup.parse(embedHtml, embedUrl)
        val videoDataText = embedDoc.selectFirst("script#video-data")?.data()?.trim().orEmpty()
        val videoObj = parseJsonObject(videoDataText)?.get("video")?.jsonObject
            ?: return emptyList()
        val blob = embedDoc.selectFirst("script#token-blob")?.data()?.trim().orEmpty()
        if (blob.isBlank()) return emptyList()
        val embedHttpUrl = embedUrl.toHttpUrl()
        val videoId = embedHttpUrl.pathSegments.lastOrNull { it.isNotBlank() }
            ?: return emptyList()
        val embedOrigin = "${embedHttpUrl.scheme}://${embedHttpUrl.host}"
        val resolveUrl = "$embedOrigin/api/videos/$videoId/resolve"
        val resolveText = runCatching {
            val body = buildJsonObject { put("blob", blob) }.toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder().url(resolveUrl).post(body)
                .header("Referer", embedUrl).build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body.string()
            }
        }.getOrNull() ?: return emptyList()
        val tracks = subtitleTracks(videoObj, embedOrigin)
        val videoHeaders = headers.newBuilder().add("Referer", embedUrl).build()
        return resolveUrls(resolveText).map { (label, url) ->
            Video(
                videoUrl = url,
                videoTitle = label,
                headers = videoHeaders,
                subtitleTracks = tracks,
            )
        }
    }

    private fun findFireStreamEmbed(document: Document): String? {
        document.select("iframe[src]").forEach { iframe ->
            val src = iframe.absUrl("src")
            if ("firestream" in src || "frstream" in src) return src
        }
        return FIRESTREAM_EMBED_REGEX.find(document.html())?.value?.let {
            if (it.startsWith("//")) "https:$it" else it
        }
    }

    private fun resolveUrls(text: String): List<Pair<String, String>> {
        val obj = parseJsonObject(text) ?: return emptyList()
        if (obj.containsKey("error")) return emptyList()
        val hd = obj["signedVideoUrl"]?.jsonPrimitive?.contentOrNull
            ?: obj["hd"]?.jsonPrimitive?.contentOrNull
        val sd = obj["signedVideoSdUrl"]?.jsonPrimitive?.contentOrNull
            ?: obj["sd"]?.jsonPrimitive?.contentOrNull
        val mp4 = obj["signedVideoMp4Url"]?.jsonPrimitive?.contentOrNull
            ?: obj["mp4"]?.jsonPrimitive?.contentOrNull
        val sdMp4 = obj["signedVideoSdMp4Url"]?.jsonPrimitive?.contentOrNull
            ?: obj["sdMp4"]?.jsonPrimitive?.contentOrNull
        return listOfNotNull(
            hd?.takeIf { it.isNotBlank() }?.let { "FireStream HD" to it },
            sd?.takeIf { it.isNotBlank() }?.let { "FireStream SD" to it },
            mp4?.takeIf { it.isNotBlank() }?.let { "FireStream MP4" to it },
            sdMp4?.takeIf { it.isNotBlank() }?.let { "FireStream MP4 SD" to it },
        )
    }

    private fun subtitleTracks(videoObj: JsonObject, embedOrigin: String): List<Track> {
        val subs = videoObj["subtitles"]?.jsonArray ?: return emptyList()
        val tracks = subs.mapNotNull { element ->
            val obj = element.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = obj["label"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["language"]?.jsonPrimitive?.contentOrNull ?: "Subtitle"
            val absUrl = if (url.startsWith("http")) url else "$embedOrigin$url"
            Track(absUrl, label)
        }
        return tracks.sortedBy { if (it.lang.equals("Indonesian", ignoreCase = true)) 0 else 1 }
    }

    private fun parseJsonObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    // ============================== Filters ===============================
    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters"),
    )

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = BASE_URL_KEY
            title = "Base URL"
            setDefaultValue(DEFAULT_BASE_URL)
            summary = "%s"
            dialogTitle = "Base URL"
        }.also { screen.addPreference(it) }
    }

    companion object {
        private const val DEFAULT_BASE_URL = "https://kr.drakor-id.top"
        private const val BASE_URL_KEY = "base_url"

        private val EPISODE_TEXT_REGEX = """(?i)(?:episode|eps?\.?)\s*(\d+)""".toRegex()
        private val EPISODE_SLUG_REGEX = """-episode-(\d+)""".toRegex()
        private val FIRESTREAM_EMBED_REGEX =
            """https?://(?:firestream\.to|frstream\.life)/e/[A-Za-z0-9]+""".toRegex()
    }
}
