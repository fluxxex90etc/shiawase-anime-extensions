package eu.kanade.tachiyomi.animeextension.id.anichin

import android.util.Base64
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.rumbleextractor.RumbleExtractor
import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.utils.ParsedAnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Anichin — donghua sub Indo dari anichin.moe. Ditulis 2026-12-01;
 * setiap klaim di bawah diverifikasi live dari situs hari itu
 * (BTTH Season 5 Ep 218).
 *
 * VERIFIED:
 * - GET /ongoing/ → daftar "Ongoing Series" (link episode),
 *   "Donghua Paling Populer" (poster series, 3 tab Mingguan/Bulanan/
 *   Semua) dan "Donghua Baru" (poster series). Kartu series memakai
 *   pola tema Samehadaku (.listupd .bs / .bsx: a[href][title],
 *   img poster, .tt).
 * - GET / → jadwal harian (mis. "Rabu"): tiap entri punya link
 *   "Tonton" (ke halaman episode) dan judul h2 yang menaut ke
 *   halaman series.
 * - GET /?s=<query> → hasil pencarian WordPress (kartu series).
 * - GET /<slug>/ → h1.entry-title, info ".info-content .spe span"
 *   ("Status: Completed", "Tipe: Donghua", "Episode: 209", ...),
 *   genre ".genxed a", sinopsis ".entry-content", daftar episode
 *   ".eplister ul li" (.epl-num, .epl-title, .epl-date
 *   "November 14, 2026").
 * - Halaman episode → "select.mirror option": value Base64 yang
 *   di-decode menjadi <iframe src>. Server: OK.ru (1080p/720p/360p,
 *   rekomendasi), Dailymotion (1080p/720p/360p, rekomendasi),
 *   Rumble (1080p/720p/480p, perlu setting DNS di Indonesia),
 *   server lain bertag [ADS] = dilewati. Halaman episode sendiri
 *   menulis rekomendasi yang sama.
 * - Subtitle hardsub Indo — TIDAK perlu subtitle track.
 * - Tidak ada login, DRM, AES, atau packed eval.
 *
 * KNOWN LIMITS (v1):
 * - Parser kartu memakai beberapa selector fallback; kalau tema
 *   berubah, Popular/Search bisa kosong — detail & episode tetap
 *   jalan selama selector halamannya tidak berubah.
 * - Cloudflare kadang muncul; v1 memakai client default seperti
 *   modul lain (tidak ada modul di repo ini yang override client).
 */
@Source
abstract class Anichin :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val okruExtractor by lazy { OkruExtractor(client, headers) }
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val rumbleExtractor by lazy { RumbleExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trimEnd('/')

    // Covers are hotlink-protected: /wp-content/uploads/* answers
    // Cloudflare 403 without a Referer from the site itself (verified
    // live 2026-12-01: no Referer -> 403; Referer anichin.moe -> 200
    // image/jpeg). The app loads covers with the source headers, so
    // the Referer must ride along on them. (Note: `headers` itself is
    // final in this lib — the open hook is headersBuilder().)
    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.entry-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnail_url = document.selectFirst(".thumb img")?.let { imgSrc(it) }
            ?: document.selectFirst(".info-content img")?.let { imgSrc(it) }
            ?: document.selectFirst("img[src*=\"/uploads/\"]")?.let { imgSrc(it) }
        description = buildString {
            document.selectFirst(".entry-content")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }?.let { append(it) }
            val info = listOf("Status", "Tipe", "Episode", "Durasi", "Negara", "Studio", "Tanggal rilis")
                .mapNotNull { label -> infoValue(document, label)?.let { label to it } }
            if (info.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(info.joinToString("\n") { (label, value) -> "$label: $value" })
            }
        }.trim().takeIf { it.isNotEmpty() }
        genre = document.select(".genxed a").map { it.text().trim() }
            .filter { it.isNotBlank() }.joinToString(", ").takeIf { it.isNotBlank() }
        status = parseStatus(infoValue(document, "Status"))
    }

    private fun infoValue(document: Document, label: String): String? {
        val span = document.select(".info-content .spe span")
            .firstOrNull { it.text().trim().startsWith("$label:") } ?: return null
        return span.text().substringAfter(":").trim().takeIf { it.isNotBlank() }
    }

    private fun parseStatus(statusString: String?): Int {
        val s = statusString?.lowercase() ?: return SAnime.UNKNOWN
        return when {
            "ongoing" in s -> SAnime.ONGOING
            "completed" in s || "tamat" in s || "selesai" in s -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    private fun imgSrc(img: Element): String? {
        val lazy = img.absUrl("data-src").takeIf { it.isNotBlank() }
        return lazy ?: img.absUrl("src").takeIf { it.isNotBlank() }
    }

    // ============================== Episodes ==============================
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        return document.select(".eplister ul li").mapNotNull { row ->
            val link = row.selectFirst("a[href]") ?: return@mapNotNull null
            val href = link.attr("href").ifBlank { return@mapNotNull null }
            val path = href.replace(Regex("^https?://[^/]+"), "")
            val number = row.selectFirst(".epl-num")?.text()
                ?.let { NUMBER_REGEX.find(it)?.value?.toFloatOrNull() } ?: 0f
            val title = row.selectFirst(".epl-title")?.text()?.trim().orEmpty()
            val date = row.selectFirst(".epl-date")?.text()?.trim().orEmpty()
            SEpisode.create().apply {
                name = if (number > 0f) {
                    "Episode ${number.toInt()}" +
                        (title.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                } else {
                    title.ifBlank { "Episode" }
                }
                episode_number = number
                date_upload = parseDate(date)
                setUrlWithoutDomain(path)
            }
        }.sortedBy { it.episode_number }
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    // Episode dates are like "November 14, 2026".
    private fun parseDate(dateString: String): Long {
        if (dateString.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("MMMM d, yyyy", Locale.US).parse(dateString)?.time ?: 0L
        }.getOrNull() ?: 0L
    }

    // =============================== Latest ===============================
    // Homepage is a daily schedule: each entry has a "Tonton" link (to
    // the episode page) and an h2 title link (to the series page).
    // Keep only single-segment links that look like series pages.
    override fun latestUpdatesRequest(page: Int): Request = GET(baseUrl)

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val anime = document.select("a[href]").mapNotNull { link ->
            val href = link.attr("href").ifBlank { return@mapNotNull null }
            val path = href.replace(Regex("^https?://[^/]+"), "")
            if (!isSeriesPath(path)) return@mapNotNull null
            val title = link.attr("title").trim().ifBlank { link.text().trim() }
            if (title.isBlank() || title.equals("Tonton", ignoreCase = true)) return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(path)
                this.title = title
                thumbnail_url = link.parents()
                    .firstOrNull { parent -> parent.selectFirst("img") != null }
                    ?.selectFirst("img")?.let { imgSrc(it) }
            }
        }.distinctBy { it.url }
        return AnimesPage(anime, false)
    }

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    // /ongoing/ holds "Donghua Paling Populer" (series posters, 3 tabs)
    // and "Donghua Baru" (series posters) next to the "Ongoing Series"
    // episode list; episode links are filtered out by isSeriesPath.
    override fun popularAnimeRequest(page: Int): Request = if (page <= 1) {
        GET("$baseUrl/ongoing/")
    } else {
        GET("$baseUrl/ongoing/page/$page/")
    }

    override fun popularAnimeParse(response: Response): AnimesPage = listParse(response.useAsJsoup())

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    private fun listParse(document: Document): AnimesPage {
        val anime = document.select(".listupd .bs, .listupd article, .bsx")
            .mapNotNull { cardToSAnime(it) }.distinctBy { it.url }
        return AnimesPage(anime, document.selectFirst("a.next, a[rel=next]") != null)
    }

    private fun cardToSAnime(element: Element): SAnime? {
        val link = element.selectFirst("a[href]") ?: return null
        val href = link.attr("href").ifBlank { return null }
        val path = href.replace(Regex("^https?://[^/]+"), "")
        if (!isSeriesPath(path)) return null
        val title = link.attr("title").trim()
            .ifBlank { link.selectFirst(".tt")?.text()?.trim().orEmpty() }
            .ifBlank { element.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            .ifBlank { link.text().trim() }
        if (title.isBlank()) return null
        return SAnime.create().apply {
            setUrlWithoutDomain(path)
            this.title = title
            thumbnail_url = element.selectFirst("img")?.let { imgSrc(it) }
        }
    }

    // Series pages are single-segment slugs; episode pages contain
    // "-episode-"; nav/utility pages are blocklisted.
    private fun isSeriesPath(path: String): Boolean {
        if (!path.startsWith("/")) return false
        if ("-episode-" in path.lowercase()) return false
        val slug = path.trim('/').substringBefore("/").lowercase()
        if (slug.isBlank() || slug in NON_SERIES_SLUGS) return false
        return true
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
        val parsed = listParse(document)
        if (parsed.animes.isNotEmpty()) return parsed
        val anime = document.select("h2 a[href], .entry-title a[href]").mapNotNull { link ->
            val href = link.attr("href").ifBlank { return@mapNotNull null }
            val path = href.replace(Regex("^https?://[^/]+"), "")
            if (!isSeriesPath(path)) return@mapNotNull null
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
    // Episode page → select.mirror option: Base64 value decodes to an
    // <iframe src>. [ADS] servers are skipped. OK.ru and Dailymotion
    // come first (site's own recommendation), then Rumble, then the
    // rest. Videos without headers get Referer = the embed URL (the
    // MyAsianTV lesson: Referer must be the embed, not the episode
    // page); extractor-set headers are left alone.
    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}")

    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val mirrors = document.select("select.mirror option").mapNotNull { option ->
            val label = option.text().trim()
            if ("[ads]" in label.lowercase()) return@mapNotNull null
            val raw = option.attr("value").ifBlank { option.attr("data-src") }.trim()
            val decoded = decodeBase64(raw) ?: raw
            val iframeSrc = extractIframeSrc(decoded) ?: return@mapNotNull null
            label to iframeSrc
        }
        val servers = if (mirrors.isNotEmpty()) {
            mirrors
        } else {
            document.select("iframe[src]").map { "" to it.absUrl("src") }
                .filter { it.second.isNotBlank() }
        }
        return servers.sortedBy { (label, url) -> serverPriority(label, url) }
            .flatMap { (label, url) ->
                runCatching { runBlocking { resolveServer(url, label) } }.getOrNull().orEmpty()
            }
    }

    private suspend fun resolveServer(url: String, server: String): List<Video> {
        val videos = when {
            "ok.ru" in url || "okru" in url -> okruExtractor.videosFromUrl(url, "OK.ru")
            "dailymotion" in url -> dailymotionExtractor.videosFromUrl(url, "Dailymotion")
            "rumble.com" in url -> rumbleExtractor.videosFromUrl(url, "Rumble")
            "streamtape" in url -> streamTapeExtractor.videosFromUrl(url, "Streamtape")
            url.endsWith(".mp4") || url.endsWith(".m3u8") ->
                listOf(Video(videoUrl = url, videoTitle = server.ifBlank { "Server" }))
            else -> emptyList()
        }
        val embedHeaders = headers.newBuilder().set("Referer", url).build()
        return videos.map { video ->
            if (video.headers == null) video.copy(headers = embedHeaders) else video
        }
    }

    private fun serverPriority(label: String, url: String): Int {
        val haystack = "$label $url".lowercase()
        return when {
            "ok.ru" in haystack || "okru" in haystack -> 0
            "dailymotion" in haystack -> 1
            "rumble" in haystack -> 2
            "streamtape" in haystack -> 3
            else -> 4
        }
    }

    private fun decodeBase64(input: String): String? {
        val cleaned = input.trim()
        if (cleaned.isEmpty() || " " in cleaned || "<" in cleaned) return null
        return runCatching {
            val bytes = try {
                Base64.decode(cleaned, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                Base64.decode(cleaned, Base64.URL_SAFE)
            }
            String(bytes, Charsets.UTF_8)
        }.getOrNull()
            ?.takeIf { "<iframe" in it || it.trimStart().startsWith("http") || it.trimStart().startsWith("//") }
    }

    private fun extractIframeSrc(decoded: String): String? {
        val trimmed = decoded.trim()
        if (trimmed.startsWith("//")) return "https:$trimmed"
        if (trimmed.startsWith("http")) return trimmed.substringBefore("\"").substringBefore("'").trim()
        if ("<iframe" in trimmed) {
            return Jsoup.parse(trimmed).selectFirst("iframe[src]")?.attr("src")
                ?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("//")) "https:$it" else it }
        }
        return Regex("""src\s*=\s*["']([^"']+)""").find(trimmed)?.groupValues?.get(1)
            ?.takeIf { it.startsWith("http") || it.startsWith("//") }
            ?.let { if (it.startsWith("//")) "https:$it" else it }
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    // ============================== Filters ===============================
    // The site has genre pages, but no genre list was probed — no
    // hardcoded genre filter in v1.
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
        private const val DEFAULT_BASE_URL = "https://anichin.moe"
        private const val BASE_URL_KEY = "base_url"

        private val NUMBER_REGEX = "\\d+".toRegex()

        private val NON_SERIES_SLUGS = setOf(
            "ongoing", "search", "blog", "dmca", "privacy-policy", "contact",
            "disclaimer", "sitemap", "login", "register", "genre", "tag",
            "category", "author", "page", "feed", "wp-admin", "wp-content",
            "wp-login", "schedule", "jadwal", "request", "donasi", "trakteer",
            "vip", "list", "bookmark", "history", "riwayat",
        )
    }
}
