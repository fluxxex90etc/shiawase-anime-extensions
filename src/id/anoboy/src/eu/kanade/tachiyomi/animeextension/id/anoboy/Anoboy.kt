package eu.kanade.tachiyomi.animeextension.id.anoboy

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.bloggerextractor.BloggerExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.ParsedAnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Anoboy — anime sub Indo dari anoboy.quest (mirror anoboy.si/.by/.ac).
 * Ditulis 2026-12-01; klaim di bawah diverifikasi live hari itu
 * (homepage anoboy.si, episode Tensei Goblin Ep 9, series page-nya)
 * dan dari provider CloudStream IndoChannel (AnoboyProvider.kt) +
 * any-watch-cli (anoboy.py) yang memakai selector yang sama.
 *
 * VERIFIED:
 * - GET / → daftar "Episode Terbaru Subtitle Indonesia"; kartu:
 *   a[rel=bookmark]:has(div.amv) berisi img (src/data-src) +
 *   h3.ibox1 (judul "… Episode N") + attr title; paging
 *   /page/N/ (latest) dan /category/anime/page/N/ (popular).
 * - GET /?s=<query> → kartu yang sama; search tidak ber-paginasi.
 * - Halaman episode /<slug>-episode-N-subtitle-indonesia/:
 *   h1.entry-title ("… Episode N Subtitle Indonesia"), poster
 *   meta[property=og:image], deskripsi div.entry-content p,
 *   info Studio/Genre/Status, link "Semua Episode" ke
 *   /series/<slug>/, header "Server |" + blok Download 480p/720p.
 * - Series page /series/<slug>/ → daftar semua episode sebagai
 *   kartu yang sama (judul + "UP … Wib").
 * - Video: Server 1 = embed https://hlswish.com/e/<id> (StreamWish,
 *   HLS m3u8; StreamWishExtractor ada di lib repo ini). Iframe
 *   #mediaplayer + a[data-video] adalah sumber kandidat (pola
 *   provider CloudStream IndoChannel yang berstatus Normal).
 *
 * KNOWN LIMITS (v1):
 * - S2_CEPAT / S3_HYDRA TIDAK terpecahkan: nilainya kode, bukan URL,
 *   dan tidak terlihat di text fetch — v1 hanya memakai iframe +
 *   a[data-video] + span.server_st[data-server] yang berupa URL.
 *   Kalau server 2/3 ternyata iframe yang sama, otomatis ikut.
 * - Subtitle kemungkinan hardsub (MP4 per kualitas dengan sub Indo)
 *   — StreamWishExtractor mengembalikan track kalau embed-nya punya.
 * - Download GDrive/Zippy/Acefile TIDAK dipakai (bukan stream).
 * - Kualitas max umumnya 720p.
 */
@Source
abstract class Anoboy :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trimEnd('/')

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.entry-title")?.text()
            ?.replace("Subtitle Indonesia", "", ignoreCase = true)?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("article img")?.absUrl("src")?.takeIf { it.isNotBlank() }
        description = buildString {
            document.select("div.entry-content p").eachText().filter { it.isNotBlank() }
                .joinToString("\n").takeIf { it.isNotBlank() }?.let { append(it) }
            val info = listOf("Studio", "Genre", "Status")
                .mapNotNull { label -> infoValue(document, label)?.let { label to it } }
            if (info.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(info.joinToString("\n") { (label, value) -> "$label: $value" })
            }
        }.trim().takeIf { it.isNotEmpty() }
        genre = document.select(".entry-meta a[rel='category tag'], .tags-links a, .post-tags a")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
            .joinToString(", ").takeIf { it.isNotBlank() }
        status = parseStatus(infoValue(document, "Status") ?: document.text())
    }

    private fun infoValue(document: Document, label: String): String? {
        val cell = document.selectFirst("*:containsOwn($label)") ?: return null
        val rowText = cell.parent()?.text().orEmpty()
        return rowText.removePrefix(label).trim().removePrefix(":").trim().takeIf { it.isNotBlank() }
    }

    private fun parseStatus(statusString: String?): Int {
        val s = statusString?.lowercase() ?: return SAnime.UNKNOWN
        return when {
            "ongoing" in s -> SAnime.ONGOING
            "completed" in s || "tamat" in s || "selesai" in s -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================
    // Episode cards link to episode posts; the episode list is read from
    // the series page (/series/<slug>/, linked as "Semua Episode" on the
    // detail page) when it exists, otherwise the single episode itself.
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        val seriesUrl = document.selectFirst("a[href*=/series/]")?.absUrl("href").orEmpty()
        if (seriesUrl.isNotBlank()) {
            val fromSeries = runCatching {
                client.newCall(GET(seriesUrl, headers)).execute().use { it.asJsoup() }
                    .let { seriesDoc -> parseEpisodeLinks(seriesDoc) }
            }.getOrNull().orEmpty()
            if (fromSeries.isNotEmpty()) return fromSeries
        }
        return listOfNotNull(singleEpisode(document, response.request.url.toString()))
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    private fun parseEpisodeLinks(document: Document): List<SEpisode> {
        return document.select("a[href*=-episode-][href*=subtitle-indonesia]")
            .mapNotNull { link -> episodeFromLink(link) }
            .distinctBy { it.url }
            .sortedBy { it.episode_number }
    }

    private fun episodeFromLink(link: Element): SEpisode? {
        val href = link.attr("href").ifBlank { return null }
        val path = href.replace(Regex("^https?://[^/]+"), "").takeIf { it.isNotBlank() } ?: return null
        val number = EPISODE_NUMBER_REGEX.find(path)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: EPISODE_NUMBER_REGEX.find(link.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: return null
        val title = link.selectFirst("h3.ibox1")?.text()?.trim().takeIf { it.isNotBlank() }
            ?: link.attr("title").takeIf { it.isNotBlank() }
            ?: link.text().trim().takeIf { it.isNotBlank() }
        return SEpisode.create().apply {
            name = title ?: "Episode $number"
            episode_number = number.toFloat()
            date_upload = 0L
            setUrlWithoutDomain(path)
        }
    }

    private fun singleEpisode(document: Document, url: String): SEpisode? {
        val title = document.selectFirst("h1.entry-title")?.text()
            ?.replace("Subtitle Indonesia", "", ignoreCase = true)?.trim().orEmpty()
        val number = EPISODE_NUMBER_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val path = url.replace(Regex("^https?://[^/]+"), "").takeIf { it.isNotBlank() } ?: return null
        val dateText = DATE_REGEX.find(document.text())?.groupValues?.getOrNull(1).orEmpty()
        return SEpisode.create().apply {
            name = title.takeIf { it.isNotBlank() } ?: "Episode $number"
            episode_number = number.toFloat()
            date_upload = parseDate(dateText)
            setUrlWithoutDomain(path)
        }
    }

    // Episode pages show "Terbit: 29 November 2026".
    private fun parseDate(dateString: String): Long {
        if (dateString.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("dd MMMM yyyy", Locale("id", "ID")).parse(dateString)?.time ?: 0L
        }.getOrNull() ?: 0L
    }

    // =============================== Latest ===============================
    override fun latestUpdatesRequest(page: Int): Request = if (page <= 1) {
        GET("$baseUrl/")
    } else {
        GET("$baseUrl/page/$page/")
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = cardsParse(response)

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    override fun popularAnimeRequest(page: Int): Request = if (page <= 1) {
        GET("$baseUrl/category/anime/")
    } else {
        GET("$baseUrl/category/anime/page/$page/")
    }

    override fun popularAnimeParse(response: Response): AnimesPage = cardsParse(response)

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    private fun cardsParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val anime = document.select("a[rel=bookmark]:has(div.amv)").mapNotNull { cardToSAnime(it) }
        val hasNext = document.selectFirst("a.next.page-numbers, a[rel=next]") != null
        return AnimesPage(anime, hasNext)
    }

    private fun cardToSAnime(element: Element): SAnime? {
        val href = element.attr("href").ifBlank { return null }
        val path = href.replace(Regex("^https?://[^/]+"), "").takeIf { it.isNotBlank() } ?: return null
        val title = element.attr("title").takeIf { it.isNotBlank() }
            ?: element.selectFirst("h3.ibox1")?.text()?.trim().takeIf { it.isNotBlank() }
            ?: path.trimEnd('/').substringAfterLast('/').replace('-', ' ').trim()
        if (title.isBlank()) return null
        return SAnime.create().apply {
            setUrlWithoutDomain(path)
            this.title = title
            thumbnail_url = element.selectFirst("img")?.let {
                it.absUrl("data-src").takeIf { url -> url.isNotBlank() } ?: it.absUrl("src")
            }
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
        val anime = response.useAsJsoup().select("a[rel=bookmark]:has(div.amv)").mapNotNull { cardToSAnime(it) }
        return AnimesPage(anime, false)
    }

    override fun searchAnimeSelector() = throw UnsupportedOperationException()

    override fun searchAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    // ============================ Video Links =============================
    // Episode page → iframe srcs + a[data-video] + span.server_st
    // [data-server] (URL values only; S2_CEPAT/S3_HYDRA are codes, not
    // URLs, and are skipped) → dispatched by host. Referer on every
    // Video is the embed URL (MyAsianTV lesson: episode-page Referer
    // makes segment hosts 302 to example.com); the embed fetch itself
    // uses the episode page as Referer.
    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}")

    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val episodeUrl = response.request.url.toString()
        val candidates = linkedSetOf<String>()
        document.select("iframe").forEach { frame ->
            normalizeCandidate(frame.absUrl("src"))?.let { candidates += it }
        }
        document.select("a[data-video]").forEach { link ->
            normalizeCandidate(link.attr("data-video"))?.let { candidates += it }
        }
        document.select("span.server_st[data-server]").forEach { span ->
            normalizeCandidate(span.attr("data-server"))?.let { candidates += it }
        }
        return candidates.flatMap { url ->
            runCatching { runBlocking { resolveCandidate(url, episodeUrl) } }.getOrNull().orEmpty()
        }
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    private fun normalizeCandidate(raw: String): String? {
        val url = raw.trim()
        return when {
            url.startsWith("http://") || url.startsWith("https://") -> url
            url.startsWith("//") -> "https:$url"
            else -> null
        }
    }

    private suspend fun resolveCandidate(url: String, episodeUrl: String): List<Video> {
        val host = url.toHttpUrlOrNull()?.host.orEmpty()
        val embedHeaders = headers.newBuilder().add("Referer", episodeUrl).build()
        return when {
            "wish" in host -> StreamWishExtractor(client, embedHeaders).videosFromUrl(url, "StreamWish")
            "blogger" in host || "blogspot" in host ->
                BloggerExtractor(client).videosFromUrl(url, embedHeaders, "Blogger")
            url.endsWith(".mp4") || ".m3u8" in url ->
                listOf(Video(videoUrl = url, videoTitle = "Direct", headers = embedHeaders))
            else -> emptyList()
        }
    }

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
        private const val DEFAULT_BASE_URL = "https://anoboy.quest"
        private const val BASE_URL_KEY = "base_url"

        private val EPISODE_NUMBER_REGEX = "Episode\\s*(\\d+)".toRegex(RegexOption.IGNORE_CASE)
        private val DATE_REGEX = "Terbit:\\s*(\\d{1,2} \\w+ \\d{4})".toRegex()
    }
}
