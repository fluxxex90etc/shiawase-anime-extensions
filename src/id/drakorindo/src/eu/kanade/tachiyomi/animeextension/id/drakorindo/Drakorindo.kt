package eu.kanade.tachiyomi.animeextension.id.drakorindo

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.luluextractor.LuluExtractor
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * Drakorindo — drakor/dracin/variety show sub Indo dari drakorindo.autos.
 * Ditulis 2026-12-01; klaim di bawah diverifikasi live dari situs hari
 * itu (detail "Iron Girls Season 3", homepage).
 *
 * SITE (WordPress):
 * - Detail drama: /download-...-subtitle-indonesia/ (mis.
 *   /download-iron-girls-season-3-subtitle-indonesia/). Judul halaman
 *   "Download <Judul> Subtitle Indonesia"; blok "Details" (Title,
 *   Format, Country, Episodes, Aired, Original Network, Duration);
 *   seksi download per episode: "Episode N" lalu baris kualitas
 *   "360p (Hardsub Indo): Upfiles | Usersdrive | ... | Streaming".
 * - Link "Streaming" (teks persis itu, satu-satunya link streaming)
 *   mengarah LANGSUNG ke https://lplaygo.com/<id> (LuluStream,
 *   keluarga DoodStream/FileMoon). Video di embed itu TERBUKTI jalan
 *   di browser sungguhan 2026-12-01 (Iron Girls S03E01 720p, hardsub
 *   Indo, tanpa login/captcha).
 * - TIDAK semua episode punya link Streaming: Iron Girls S3 hanya
 *   Episode 1 yang punya (Ep 2-10 download-only); di judul lain
 *   tulisan "Stream" kadang hanya TEKS, bukan link. Episode tanpa
 *   link Streaming tetap terdaftar, tapi videoList-nya kosong.
 * - Search WordPress: /?s=<query>. Homepage = daftar terbaru.
 *
 * VIDEO (LuluStream, via lib LuluExtractor):
 * - Embed page -> packed eval -> sources:[{file:"<m3u8>?t&s&e&f"}]
 *   (pola Dood/Lulu standar; lib juga menangani varian tanpa eval).
 *   m3u8 dirapikan urutan paramnya (t,s,e,f + i=0.3, sp=0) oleh lib.
 * - Referer Video = URL embed (pelajaran bug MyAsianTV v14.1:
 *   Referer halaman episode ditolak host segmen).
 * - Subtitle hardsub Indo — TIDAK perlu subtitle track.
 *
 * KNOWN LIMITS (v1):
 * - Hanya episode ber-link "Streaming" yang bisa diputar; sisanya
 *   tidak menampilkan server (katalog bolong, bukan bug).
 * - Parser episode memakai pemindaian berbasis teks ("Episode N" +
 *   link "Streaming"); kalau tema berubah, episode bisa salah petak.
 * - Pola m3u8 LuluStream untuk lplaygo.com mengikuti kode lib yang
 *   terbukti di yuzono; uji putar di HP yang menentukan.
 */
@Source
abstract class Drakorindo :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val luluExtractor by lazy { LuluExtractor(client, headers) }

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trimEnd('/')

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        val rawTitle = document.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { document.title().trim() }
        title = cleanTitle(rawTitle)
        thumbnail_url = document.selectFirst("img[src*=\"wp-content/uploads\"]")?.let { imgSrc(it) }
            ?: document.selectFirst("img[src*=\"cumapemula\"]")?.let { imgSrc(it) }
        description = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
        genre = listOf(detailsValue(document, "Format"), detailsValue(document, "Country"))
            .filterNotNull().filter { it.isNotBlank() }.joinToString(", ").takeIf { it.isNotBlank() }
        status = parseStatus(detailsValue(document, "Aired"))
    }

    private fun parseStatus(aired: String?): Int {
        val s = aired?.lowercase() ?: return SAnime.UNKNOWN
        return when {
            "ongoing" in s -> SAnime.ONGOING
            s.trim().endsWith("?") -> SAnime.ONGOING
            "–" in s -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // Reads "Label: value" out of the Details block, whose text is flat
    // ("Details Title: ... Format: ... Country: ... Aired: ...").
    private fun detailsValue(document: Document, label: String): String? {
        val text = document.body().text()
        val next = DETAIL_LABELS.filter { it != label }.joinToString("|") { Regex.escape(it) }
        val regex = Regex("$label:\\s*(.+?)(?=\\s*(?:$next):|$)", RegexOption.IGNORE_CASE)
        return regex.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun imgSrc(img: Element): String? {
        val lazy = img.absUrl("data-src").takeIf { it.isNotBlank() }
        return lazy ?: img.absUrl("src").takeIf { it.isNotBlank() }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(TITLE_PREFIX_REGEX, "")
        .replace(TITLE_SUFFIX_REGEX, "")
        .replace(TITLE_SITE_REGEX, "")
        .trim()

    // ============================== Episodes ==============================
    // Every episode on the detail page is listed, even download-only
    // ones (their videoList is empty). The episode URL carries ?ep=N so
    // videoListParse knows which episode's Streaming links to take.
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        val detailPath = response.request.url.encodedPath
        val (numbers, _) = scanPage(document)
        val all = numbers.ifEmpty { setOf(1) }
        return all.map { number ->
            SEpisode.create().apply {
                name = "Episode $number"
                episode_number = number.toFloat()
                date_upload = 0L
                setUrlWithoutDomain("$detailPath?ep=$number")
            }
        }.sortedBy { it.episode_number }
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    // One document-order scan collects both the episode numbers (from
    // "Episode N" headings) and the Streaming links under each of them.
    // A "Stream" plain text (not a link) is never collected, and neither
    // are the download-host links (Upfiles/Gofile/...).
    private fun scanPage(document: Document): Pair<Set<Int>, Map<Int, List<StreamLink>>> {
        val numbers = mutableSetOf<Int>()
        val links = linkedMapOf<Int, MutableList<StreamLink>>()
        var current = 0
        document.select("*").forEach { el ->
            val own = el.ownText().trim()
            episodeNumberOf(own)?.let { number ->
                current = number
                numbers.add(number)
                return@forEach
            }
            if (el.tagName() == "a" && own.equals("Streaming", ignoreCase = true)) {
                val href = el.absUrl("href").ifBlank { return@forEach }
                if (current <= 0) current = 1
                numbers.add(current)
                links.getOrPut(current) { mutableListOf() }.add(StreamLink(qualityFor(el), href))
            }
        }
        return numbers to links
    }

    // Only a short element whose whole own text starts with "Episode N"
    // counts as a heading; long paragraphs that merely mention an
    // episode (e.g. in the synopsis) are ignored.
    private fun episodeNumberOf(ownText: String): Int? {
        if (ownText.length > 40) return null
        return EPISODE_HEADING_REGEX.find(ownText)?.groupValues?.get(1)?.toIntOrNull()
    }

    // The quality label ("360p (Hardsub Indo):") is the nearest text
    // node before the anchor in its row; fall back to the closest
    // ancestor whose text holds exactly one quality marker.
    private fun qualityFor(link: Element): String {
        var node: Node? = link.previousSibling()
        while (node != null) {
            if (node is TextNode) {
                QUALITY_REGEX.find(node.text())?.let { return "${it.groupValues[1]}p" }
            }
            node = node.previousSibling()
        }
        var parent: Element? = link.parent()
        while (parent != null) {
            val matches = QUALITY_REGEX.findAll(parent.text()).map { it.groupValues[1] }.toList()
            if (matches.size == 1) return "${matches[0]}p"
            parent = parent.parent()
        }
        return "LuluStream"
    }

    // =============================== Latest ===============================
    // Homepage = latest dramas; WordPress /page/N/ for older pages.
    override fun latestUpdatesRequest(page: Int): Request = GET(if (page <= 1) baseUrl else "$baseUrl/page/$page/")

    override fun latestUpdatesParse(response: Response): AnimesPage = listParse(response.useAsJsoup())

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    // No separate popular page is known; same list as Latest.
    override fun popularAnimeRequest(page: Int): Request = latestUpdatesRequest(page)

    override fun popularAnimeParse(response: Response): AnimesPage = listParse(response.useAsJsoup())

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    private fun listParse(document: Document): AnimesPage {
        val anime = homeSeries(document)
        val hasNext = document.selectFirst("a.next, a[rel=next]") != null
        return AnimesPage(anime, hasNext)
    }

    private fun homeSeries(document: Document): List<SAnime> {
        val out = linkedMapOf<String, SAnime>()
        document.select("a[href*=\"/download-\"]").forEach { el ->
            val href = el.attr("href").ifBlank { return@forEach }
            val path = href.replace(Regex("^https?://[^/]+"), "")
            if (!isDetailPath(path)) return@forEach
            val title = cleanTitle(el.text().trim())
                .ifBlank { cleanTitle(el.attr("title").trim()) }
                .ifBlank { cleanTitle(el.selectFirst("img")?.attr("alt")?.trim().orEmpty()) }
            if (title.isBlank()) return@forEach
            val thumb = el.selectFirst("img")?.let { imgSrc(it) }
                ?: el.parent()?.selectFirst("img")?.let { imgSrc(it) }
            out[path] = SAnime.create().apply {
                setUrlWithoutDomain(path)
                this.title = title
                thumbnail_url = thumb
            }
        }
        return out.values.toList()
    }

    private fun isDetailPath(path: String): Boolean {
        if (!path.startsWith("/download-")) return false
        if ("-subtitle-indonesia" !in path) return false
        return path.trim('/').split("/").size == 1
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

    override fun searchAnimeParse(response: Response): AnimesPage = listParse(response.useAsJsoup())

    override fun searchAnimeSelector() = throw UnsupportedOperationException()

    override fun searchAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    // ============================ Video Links =============================
    // Detail page (?ep=N) -> Streaming links of that episode ->
    // LuluStream embed -> lib LuluExtractor (packed eval -> m3u8).
    // Episodes without a Streaming link return an empty list.
    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}")

    override fun videoListParse(response: Response): List<Video> {
        val episodeNumber = response.request.url.queryParameter("ep")?.toIntOrNull() ?: 1
        val document = response.useAsJsoup()
        val (_, links) = scanPage(document)
        return links[episodeNumber].orEmpty().flatMap { (quality, embedUrl) ->
            val videoHeaders = headers.newBuilder().add("Referer", embedUrl).build()
            runCatching {
                luluExtractor.videosFromUrl(embedUrl, "")
                    .map { video ->
                        video.copy(videoTitle = "LuluStream $quality", headers = videoHeaders)
                    }
            }.getOrNull().orEmpty()
        }
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    // ============================== Filters ===============================
    // The site has no genre list worth hardcoding in v1.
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

    private data class StreamLink(val quality: String, val url: String)

    companion object {
        private const val DEFAULT_BASE_URL = "https://drakorindo.autos"
        private const val BASE_URL_KEY = "base_url"

        private val EPISODE_HEADING_REGEX = Regex("^(?:episode|eps\\.?)\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val QUALITY_REGEX = Regex("(\\d{3,4})p")
        private val TITLE_PREFIX_REGEX = Regex("^Download\\s+", RegexOption.IGNORE_CASE)
        private val TITLE_SUFFIX_REGEX = Regex("\\s+Subtitle Indonesia\\s*$", RegexOption.IGNORE_CASE)
        private val TITLE_SITE_REGEX = Regex("\\s+-\\s+DRAKORINDO\\s*$", RegexOption.IGNORE_CASE)

        private val DETAIL_LABELS = listOf(
            "Title",
            "Format",
            "Country",
            "Episodes",
            "Aired On",
            "Aired",
            "Original Network",
            "Duration",
        )
    }
}
