package eu.kanade.tachiyomi.animeextension.id.doramaindo

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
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

/**
 * Doramaindo — drama Korea, Jepang, China & Thailand sub Indo.
 *
 * Ditulis ulang v14.2, 2026-12-02. v14.1 (dari arsip Wayback,
 * tema WordPress "doramamuvi") MATI TOTAL di situs live:
 * doramaindo.id sekarang redirect ke doramaindo.ai dan situsnya
 * sudah ganti total — Next.js App Router dengan tema baru
 * "DoramaIndo" (bukan lagi WordPress; tidak ada .polarpost,
 * tidak ada /drama-ongoing, tidak ada bit.ly/Muvix/Hxfile).
 * Itu sebabnya browse di HP kosong ("Tidak ditemukan").
 *
 * VERIFIED LIVE 2026-12-02 (lewat jina.ai reader + proxy
 * Google Translate — VM tidak bisa resolve/fetch domainnya
 * langsung; DNS doramaindo.id/.ai resolve ke Cloudflare):
 * - Base: https://doramaindo.ai (doramaindo.id 302 ke sini).
 *   Homepage / = katalog, 210 halaman, /?page=N.
 * - Kartu: "div.video-grid article.drama-card": link
 *   "a.card-thumbnail[href]" -> /nonton-<slug>-<tahun>,
 *   cover "img" src /media/covers/<file>.jpg (alt = judul),
 *   judul "a.card-title", meta "div.card-info p" pertama
 *   ("China·2026·Thriller"), "p.card-availability"
 *   ("14 episode tersedia"), badge "span.episode-badge"
 *   ("EP 14" / "EP 22 END").
 * - Popular: /jelajahi (5.025 judul, "ongoing diutamakan"),
 *   pagination ?page=N terverifikasi sampai halaman 2.
 * - Search: form action /drama, input name=q ->
 *   GET /drama?q=<query> (terverifikasi: "Hasil Cari").
 * - Detail: /nonton-<slug>-<tahun>: h1 judul,
 *   "div.detail-meta" ("2026 Korea Series 1 episode tersedia"),
 *   "div.genre-tags a" genre, "div.synopsis p" deskripsi,
 *   poster meta og:image, status dari JSON payload
 *   "airingStatus":"Ongoing" (totalEpisodes juga ada di payload).
 * - Episode: "div.episode-grid a.episode-tile[href]" ->
 *   /nonton-<slug>/episode-N (label "Episode N").
 * - Video: halaman episode berisi SATU tag
 *   <video src="/api/v1/files/<id>/stream" ...> + JSON payload
 *   "files":[{"id":...,"resolution":"720p","bytes":...,
 *   "url":"/api/v1/files/<id>/stream",
 *   "downloadUrl":"/api/v1/files/<id>/download"}] —
 *   stream langsung (mp4 progresif, tanpa iframe/embed host,
 *   tanpa DRM, tanpa login). Satu file per episode di sampel
 *   yang dicek (Iron Girls S3 Ep 1 = 720p 987 MB; The Awake
 *   Ep 1 = 1 file). Tidak ada <track> subtitle — video
 *   kemungkinan hardsub Indo (badge "SUB INDO").
 * - Pagination: "nav.pagination a[href]" berisi ?page=N.
 *
 * KNOWN LIMITS (v14.2):
 * - Beberapa judul mungkin Premium (situs punya /premium) —
 *   episode premium kemungkinan videoList-nya kosong.
 * - Kalau situs memblokir OkHttp dengan Cloudflare challenge,
 *   browse bisa kosong lagi — tes di HP adalah bukti final.
 */
@Source
abstract class Doramaindo :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild. The stored value is
    // migrated on read: v14.1 stored doramaindo.id, and that domain now
    // 302s EVERY path to the .ai homepage (path dropped) — so a stale
    // .id value makes detail pages parse as the homepage (tagline title,
    // no episodes) and pagination loop on page 1. Replacing the domain
    // here fixes every v14.1 install on update, no settings visit needed.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trim()
            .trimEnd('/')
            .replace("doramaindo.id", "doramaindo.ai")
            .ifEmpty { DEFAULT_BASE_URL }

    // Covers live in /media/covers/* — same hotlink-protection risk
    // as Anichin (verified there: no Referer -> Cloudflare 403),
    // so the site Referer rides along on the source headers. (Note:
    // `headers` itself is final in this lib — the open hook is
    // headersBuilder().)
    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
        description = document.selectFirst("div.synopsis p")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
        genre = document.select("div.genre-tags a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .joinToString(", ").takeIf { it.isNotBlank() }
        status = parseStatus(document.html())
    }

    // Status lives only in the page's JSON payload / JSON-LD:
    // "airingStatus":"Ongoing" (escaped as \" in the RSC payload,
    // so backslashes are stripped before matching).
    private fun parseStatus(html: String): Int {
        val status = STATUS_REGEX.find(html.replace("\\", ""))?.groupValues?.getOrNull(1)?.lowercase()
        return when (status) {
            "ongoing" -> SAnime.ONGOING
            "completed", "ended", "finished" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        return document.select("div.episode-grid a.episode-tile[href]")
            .mapNotNull { tile ->
                val href = tile.attr("href").ifBlank { return@mapNotNull null }
                val path = href.replace(DOMAIN_REGEX, "")
                if (!path.startsWith("/nonton-")) return@mapNotNull null
                // The slug itself holds the year ("/nonton-...-2026/episode-1"),
                // so the episode number must come from "/episode-N", not the
                // first number in the path.
                val number = EPISODE_NUMBER_REGEX.find(path)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                    ?: NUMBER_REGEX.find(tile.text())?.value?.toFloatOrNull()
                    ?: return@mapNotNull null
                val name = tile.attr("aria-label").trim().ifBlank { tile.text().trim() }
                SEpisode.create().apply {
                    this.name = name.ifBlank { "Episode ${number.toInt()}" }
                    episode_number = number
                    setUrlWithoutDomain(path)
                }
            }
            .sortedBy { it.episode_number }
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    // =============================== Latest ===============================
    override fun latestUpdatesRequest(page: Int): Request = if (page <= 1) {
        GET(baseUrl)
    } else {
        GET("$baseUrl/?page=$page")
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val page = pageFromUrl(response.request.url.toString())
        return listParse(document, page)
    }

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    // /jelajahi is the full catalog (5.025 titles, ongoing first).
    override fun popularAnimeRequest(page: Int): Request = if (page <= 1) {
        GET("$baseUrl/jelajahi")
    } else {
        GET("$baseUrl/jelajahi?page=$page")
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val page = pageFromUrl(response.request.url.toString())
        return listParse(document, page)
    }

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    private fun listParse(document: Document, page: Int): AnimesPage {
        val anime = document.select("div.video-grid article.drama-card")
            .mapNotNull { cardToSAnime(it) }
            .distinctBy { it.url }
        return AnimesPage(anime, hasNextPage(document, page))
    }

    // True when the pagination nav links to page+1 (hrefs look like
    // "/?page=2", "/jelajahi?page=2" or "/drama?q=iron&page=2").
    private fun hasNextPage(document: Document, page: Int): Boolean {
        val nextPage = nextPageRegex(page)
        return document.select("nav.pagination a").any { nextPage.containsMatchIn(it.attr("href")) }
    }

    private fun cardToSAnime(element: Element): SAnime? {
        val link = element.selectFirst("a.card-title[href]")
            ?: element.selectFirst("a.card-thumbnail[href]")
            ?: return null
        val href = link.attr("href").ifBlank { return null }
        val path = href.replace(DOMAIN_REGEX, "")
        if (!path.startsWith("/nonton-")) return null
        val title = link.text().trim()
            .ifBlank { element.selectFirst("a.card-thumbnail img")?.attr("alt")?.trim().orEmpty() }
        if (title.isBlank()) return null
        return SAnime.create().apply {
            setUrlWithoutDomain(path)
            this.title = title
            thumbnail_url = element.selectFirst("a.card-thumbnail img")
                ?.absUrl("src")?.takeIf { it.isNotBlank() }
        }
    }

    // =============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isBlank()) return latestUpdatesRequest(page)
        val url = "$baseUrl/drama".toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim())
            .apply { if (page > 1) addQueryParameter("page", page.toString()) }
            .build()
        return GET(url)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val page = pageFromUrl(response.request.url.toString())
        return listParse(document, page)
    }

    override fun searchAnimeSelector() = throw UnsupportedOperationException()

    override fun searchAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    // The page number lives in the request URL (?page=N) — the
    // response body has no reliable "current page" marker.
    private fun pageFromUrl(url: String): Int = PAGE_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

    // ============================ Video Links =============================
    // The episode page carries its files in the JSON payload:
    // "files":[{"resolution":"720p",...,"url":"/api/v1/files/<id>/stream"}]
    // — one Video per file. Fallback is the <video src> tag.
    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}")

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val html = response.body.string().replace("\\", "")
        val videoHeaders = headers.newBuilder().set("Referer", episodeUrl).build()
        val videos = VIDEO_FILE_REGEX.findAll(html)
            .mapNotNull { match ->
                val quality = match.groupValues[1].trim().ifBlank { return@mapNotNull null }
                val url = match.groupValues[2].trim().ifBlank { return@mapNotNull null }
                Video(
                    videoUrl = resolveUrl(url),
                    videoTitle = "Doramaindo $quality",
                    headers = videoHeaders,
                )
            }
            .distinctBy { it.videoUrl }
            .toList()
        if (videos.isNotEmpty()) return videos
        val src = VIDEO_SRC_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (src.isBlank()) return emptyList()
        return listOf(
            Video(
                videoUrl = resolveUrl(src),
                videoTitle = "Doramaindo",
                headers = videoHeaders,
            ),
        )
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    private fun resolveUrl(url: String): String = if (url.startsWith("http")) url else "$baseUrl$url"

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
        private const val DEFAULT_BASE_URL = "https://doramaindo.ai"
        private const val BASE_URL_KEY = "base_url"

        private val NUMBER_REGEX = "\\d+".toRegex()
        private val DOMAIN_REGEX = Regex("^https?://[^/]+")
        private val EPISODE_NUMBER_REGEX = """episode-(\d+)""".toRegex()
        private val PAGE_REGEX = """[?&]page=(\d+)""".toRegex()
        private val STATUS_REGEX = """airingStatus":"(\w+)""".toRegex()
        private val VIDEO_FILE_REGEX =
            """resolution":"([^"]+)","bytes":\d+,"url":"(/api/v1/files/\d+/stream)"""".toRegex()
        private val VIDEO_SRC_REGEX = """<video[^>]+src="([^"]+)"""".toRegex()

        private fun nextPageRegex(page: Int) = """[?&]page=${page + 1}([&#]|$)""".toRegex()
    }
}
