package eu.kanade.tachiyomi.animeextension.en.myasiantv

import android.util.Base64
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * MyAsianTV — Asian drama (incl. BL) with English subtitles.
 * Written 2026-11-30; every claim below was probed live from the site
 * that day (The Chemistry BL Series 2026, The Story Untold 2026).
 *
 * SITE (two themes, same WordPress backend):
 * - myasiantv.vc — series at /<slug>/, episodes at /<slug>-episode-<n>/,
 *   episode pages carry <button class="server-btn" data-src="...vidbasic...">
 *   ("Fast Server"). THIS is the theme v14.1 targets: VidBasic is the
 *   only player whose stream is extractable (AES, see below).
 * - myasiantv.com.bz — series at /series/<slug>/, episodes at
 *   /<slug>-ep-<n>-eng-sub/, episode pages embed ZumiVids only.
 *   Browse/search/details/episodes are parsed for this theme too, but
 *   videoList returns nothing there: ZumiVids fans out to
 *   VidMoly/Streamtape/MixDrop, whose extraction is separate work
 *   (KissKh chain) and is NOT implemented here.
 *
 * VIDEO (VidBasic, proven live 2026-11-30):
 * - Episode page -> <button class="server-btn" data-src="https://vidbasic.top/embed/<id>">
 *   (or the <iframe src> of the active server).
 * - Embed page -> <li class="linkserver" data-provider="standard Server"
 *   data-video="/3rdplayer.html?key=<KEY>&id=<ID>&sub=<SUB>">.
 * - The key/sub params are CryptoJS AES ciphertexts (Base64). Decryption,
 *   verified in Node against the live page (crypto-js 4.x):
 *   AES-256-CBC, PKCS7, key = UTF-8 "94588293375053432799222445521289"
 *   (32 bytes), IV = UTF-8 "5259228356829423" (16 bytes) — both are
 *   literals in the 3rdplayer inline script, identical on every episode
 *   checked. key decrypts to the HLS URL
 *   (https://stream.vidbasic.top/<uuid>/index.m3u8?<token>), sub decrypts
 *   to the English subtitle track URL (https://kk.vidbasic.top/track/...).
 *   The same key/sub (and the same m3u8 URL) were still valid hours after
 *   first capture (m3u8 + subtitle both HTTP 200 on re-check), so the
 *   decrypted URLs are stable per episode — but the extension still
 *   decrypts fresh on every play, never hardcoding a stream URL.
 * - No login, no DRM: VidBasic is a self-hosted HLS player.
 *
 * KNOWN LIMITS (v1):
 * - ZumiVids embeds (default on myasiantv.com.bz) are skipped, not listed.
 *   Switch Base URL to https://myasiantv.vc in the extension settings for
 *   playback. (The .bz theme's browse/search/details/episodes still work.)
 * - Episode air dates are relative ("2 weeks ago") — date_upload is 0.
 * - The site holds BL + adult titles, so the extension is flagged MIXED —
 *   the app's NSFW setting must be ON or the browse stays empty.
 */
@Source
abstract class MyAsianTV :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild. Default is the VidBasic
    // domain — see the class doc for why .bz is not the default.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trimEnd('/')

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1")?.text()
            ?.removeSuffix(" - Myasiantv")?.trim().orEmpty()
        thumbnail_url = document.select("img[src*=\"wp-content/uploads\"]")
            .firstOrNull()?.absUrl("src")
        description = document.selectFirst("meta[name=description]")?.attr("content")
        genre = document.select("p.genres a").eachText().joinToString(", ")
            .ifBlank {
                document.selectFirst("p:has(strong:containsOwn(Genre)) span")?.text().orEmpty()
            }
        status = parseStatus(
            document.selectFirst("p:has(strong:containsOwn(Status)) span")?.text(),
        )
    }

    private fun parseStatus(statusString: String?): Int {
        val s = statusString?.lowercase() ?: return SAnime.UNKNOWN
        return when {
            "ongoing" in s -> SAnime.ONGOING
            "completed" in s -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        val slug = response.request.url.encodedPath.trim('/').substringAfterLast('/')
        if (slug.isBlank()) return emptyList()
        val links = document.select("#all-episodes a[href]")
            .ifEmpty { document.select("a[href*=$slug]") }
            .filter { EPISODE_NUMBER_REGEX.containsMatchIn(it.attr("href")) }
        return links.mapNotNull { episodeFromLink(it, slug) }
            .sortedBy { it.episode_number }
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    private fun episodeFromLink(element: Element, slug: String): SEpisode? {
        val href = element.attr("href").ifBlank { return null }
        val number = EPISODE_NUMBER_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val path = href.replace(Regex("^https?://[^/]+"), "")
            .takeIf { slug in it } ?: return null
        return SEpisode.create().apply {
            name = "Episode $number"
            episode_number = number.toFloat()
            setUrlWithoutDomain(path)
        }
    }

    // =============================== Latest ===============================
    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/")

    override fun latestUpdatesParse(response: Response): AnimesPage = AnimesPage(homeSeries(response.useAsJsoup()), false)

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/")

    override fun popularAnimeParse(response: Response): AnimesPage = AnimesPage(homeSeries(response.useAsJsoup()), false)

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    // Homepage series, both themes:
    // - .bz: direct /series/<slug>/ links.
    // - .vc: ul.box cards link episodes; the series URL is the episode
    //   URL with the -episode-<n> suffix stripped.
    private fun homeSeries(document: Document): List<SAnime> {
        val out = linkedMapOf<String, SAnime>()
        document.select("a[href*=\"/series/\"]").forEach { el ->
            seriesFromLink(el)?.let { out[it.url] = it }
        }
        document.select("ul.box a.mask[href]").forEach { el ->
            val epHref = el.attr("href")
            if (!EPISODE_NUMBER_REGEX.containsMatchIn(epHref)) return@forEach
            val seriesHref = epHref.replace(EPISODE_SUFFIX_REGEX, "/")
            val title = (el.attr("title").ifBlank { el.selectFirst("h3")?.text().orEmpty() })
                .replace(Regex(" Episode \\d+\\s*$"), "").trim()
            val thumb = el.selectFirst("img")?.let {
                it.absUrl("data-original").ifBlank { it.absUrl("src") }
            }
            seriesFromParts(seriesHref, title, thumb)?.let { out[it.url] = it }
        }
        return out.values.toList()
    }

    private fun seriesFromLink(element: Element): SAnime? {
        val href = element.attr("href").ifBlank { return null }
        val title = element.text().trim()
            .ifBlank { element.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
        val thumb = element.selectFirst("img")?.absUrl("src")
        return seriesFromParts(href, title, thumb)
    }

    private fun seriesFromParts(href: String, title: String, thumbnail: String?): SAnime? {
        val path = href.replace(Regex("^https?://[^/]+"), "")
        if (title.isBlank() || !path.startsWith("/")) return null
        return SAnime.create().apply {
            setUrlWithoutDomain(path)
            this.title = title
            thumbnail_url = thumbnail
        }
    }

    // =============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isBlank()) return latestUpdatesRequest(page)
        val url = "$baseUrl/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query.trim())
            .build()
        return GET(url)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val out = linkedMapOf<String, SAnime>()
        // .bz theme: /series/<slug>/ cards.
        document.select("a[href*=\"/series/\"]").forEach { el ->
            seriesFromLink(el)?.let { out[it.url] = it }
        }
        // .vc theme: ul.box cards link the series page directly.
        document.select("ul.box a.mask[href]").forEach { el ->
            val href = el.attr("href")
            if (EPISODE_NUMBER_REGEX.containsMatchIn(href)) return@forEach
            val title = el.attr("title").ifBlank { el.selectFirst("h3")?.text().orEmpty() }.trim()
            val thumb = el.selectFirst("img")?.let {
                it.absUrl("data-original").ifBlank { it.absUrl("src") }
            }
            seriesFromParts(href, title, thumb)?.let { out[it.url] = it }
        }
        return AnimesPage(out.values.toList(), false)
    }

    override fun searchAnimeSelector() = throw UnsupportedOperationException()

    override fun searchAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    // ============================ Video Links =============================
    // Episode page -> VidBasic embed page(s) -> linkserver list ->
    // AES-decrypt key (m3u8) + sub (English track) per server.
    // ZumiVids embeds are skipped: their servers (VidMoly/Streamtape/
    // MixDrop) need separate extractors, out of scope for v14.1.
    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}")

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val document = response.useAsJsoup()
        val embeds = document.select("button.server-btn[data-src]").map { it.attr("data-src") } +
            document.select("iframe[src*=\"vidbasic\"], iframe[data-src*=\"vidbasic\"]")
                .map { it.attr("src").ifBlank { it.attr("data-src") } }
        return embeds.map { it.trim() }
            .filter { it.isNotBlank() && "vidbasic" in it }
            .distinct()
            .flatMap { embedUrl -> videosFromEmbed(embedUrl, episodeUrl) }
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    private fun videosFromEmbed(embedUrl: String, referer: String): List<Video> {
        val embedHeaders = headers.newBuilder().add("Referer", referer).build()
        // The segment host (jungkookido.top) rejects the episode-page
        // Referer (302 to example.com -> black screen); the VidBasic
        // embed URL is accepted (206). Video requests use it instead.
        val videoHeaders = headers.newBuilder().add("Referer", embedUrl).build()
        val html = runCatching {
            client.newCall(GET(embedUrl, embedHeaders)).execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()
        val doc = Jsoup.parse(html, embedUrl)
        return doc.select("li.linkserver[data-video]").mapNotNull { li ->
            val provider = li.attr("data-provider").trim().ifBlank { "VidBasic" }
            val playerUrl = "https://vidbasic.top" + li.attr("data-video").trim()
            val params = runCatching { playerUrl.toHttpUrl() }.getOrNull() ?: return@mapNotNull null
            val streamUrl = params.queryParameter("key")?.let { aesDecrypt(it) }
                ?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val subtitleUrl = params.queryParameter("sub")?.let { aesDecrypt(it) }
                ?.takeIf { it.startsWith("http") }
            Video(
                videoUrl = streamUrl,
                videoTitle = provider,
                headers = videoHeaders,
                subtitleTracks = subtitleUrl?.let { listOf(Track(it, "English")) }.orEmpty(),
            )
        }
    }

    // CryptoJS AES with a WordArray key = raw AES-CBC/PKCS7, ciphertext =
    // plain Base64. Verified against the live 3rdplayer page in Node.
    private fun aesDecrypt(base64Ciphertext: String): String? = runCatching {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(AES_IV.toByteArray(Charsets.UTF_8)),
        )
        val decoded = Base64.decode(base64Ciphertext, Base64.DEFAULT)
        String(cipher.doFinal(decoded), Charsets.UTF_8)
    }.getOrNull()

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
        private const val DEFAULT_BASE_URL = "https://myasiantv.vc"
        private const val BASE_URL_KEY = "base_url"

        // VidBasic 3rdplayer AES constants (literals in its inline script).
        private const val AES_KEY = "94588293375053432799222445521289"
        private const val AES_IV = "5259228356829423"

        private val EPISODE_NUMBER_REGEX = "(?:-episode-|-ep-)(\\d+)".toRegex()
        private val EPISODE_SUFFIX_REGEX = "-episode-\\d+/?$".toRegex()
    }
}
