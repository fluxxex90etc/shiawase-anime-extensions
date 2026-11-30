package eu.kanade.tachiyomi.animeextension.en.kisskh

import aniyomi.lib.streamtapeextractor.StreamTapeExtractor
import aniyomi.lib.vidmolyextractor.VidMolyExtractor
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
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.ParsedAnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * KissKh — drama Asia (Thai/Chinese/Korean BL dan lainnya) sub Inggris
 * dari kisskhweb.org. Ditulis 2026-11-30; setiap klaim di bawah
 * diverifikasi live dari situs hari itu (Good Boy BL Series 2026).
 *
 * VERIFIED:
 * - GET /dramas/ → 24 kartu per halaman, pagination WordPress
 *   (/dramas/page/2/ + link a[rel=next]); kartu: li.card >
 *   a.card-link[href=/drama/<slug>/] berisi img.card-art (src URL
 *   asli di hasil search; data-src lazy di homepage), h2.card-title,
 *   p.card-meta, span.card-badge. Homepage section#row-drama
 *   ("Latest dramas", View all → /dramas/) memakai kartu yang sama.
 * - GET /?s=<query> → ul.card-grid (7 hasil untuk "good boy");
 *   ?page=2 mengembalikan 7 hasil yang SAMA — search tidak
 *   ber-paginasi, hasNextPage selalu false.
 * - GET /drama/<slug>/ → h1.hero-title ("Watch <Judul> with
 *   English Sub"), img.hero-art[data-src] poster, ul.meta-row
 *   (badge status, "N episodes", "N min", genre), section.synopsis >
 *   p, tabel info dt/dd (Country, Year, Status, Episodes, Runtime,
 *   Network), ol.episode-list[reversed] > li.episode-row[value=N] >
 *   a.episode-row-link[href=...-episode-N/] berisi
 *   span.episode-row-title + time.episode-row-date[datetime].
 * - Halaman episode → ul.player-servers > a.player-server[data-src]
 *   (ZumiVids embed; server 1/2/3 menunjuk embed yang sama).
 * - Embed ZumiVids → ul.server-list > li.server-item[data-video,
 *   data-server] (urutan: vidmoly, streamtape, mixdrop). Fetch SATU
 *   embed tanpa ?server= sudah cukup (daftar server identik dengan
 *   ?server=2, diverifikasi dari file tersimpan).
 * - VidMoly embed berisi sources:[{file:'...master.m3u8?...'}] —
 *   regex VidMolyExtractor menemukannya (disimulasikan dari file
 *   tersimpan 2026-11-30).
 * - Streamtape embed berisi pola robotlink get_video?id=...&expires
 *   ...&token=... — logika StreamTapeExtractor mengembalikan URL
 *   mp4 langsung (disimulasikan dari file tersimpan).
 * - MixDrop embed memakai packed eval radix 10 — lib Unpacker
 *   (parseRadix62) SALAH mengurai token radix 10, dan
 *   MixDropExtractor mengembalikan URL rusak ("https:MDCore.39=");
 *   karena itu MixDrop diurai inline dengan unpacker radix-aware
 *   (algoritma yang sama dengan unpacker di Sanka) → wurl mp4
 *   langsung + remotesub (kosong di judul ini). Disimulasikan dari
 *   file tersimpan: wurl
 *   https://81bfqpx79.mxcontent.net/v2/q117g11rfm480v.mp4?s=...&e=...
 *
 * KNOWN LIMITS (v1):
 * - Subtitle TIDAK terbawa sebagai Video track: remotesub MixDrop
 *   kosong di episode ini, dan extractor VidMoly/Streamtape tidak
 *   mengembalikan subtitle dari halaman embed. Video diputar tanpa
 *   subtitle di Aniyomi (kecuali subtitle sudah menempel di video).
 *   Badge "Sub" di situs merujuk ke player web-nya, bukan ke stream.
 * - Popular adalah proxy: situs tidak punya daftar "paling populer",
 *   jadi Popular menampilkan /dramas/ yang sama dengan Latest.
 * - Sub Indo ada di beberapa judul tapi TIDAK dijanjikan.
 */
@Source
abstract class KissKh :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }

    private val mixDropHeaders: Headers = Headers.headersOf(
        "Referer",
        "https://mixdrop.co/",
        "User-Agent",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36",
    )

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trimEnd('/')

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.hero-title")?.text()
            ?.removePrefix("Watch ")?.removeSuffix(" with English Sub")?.trim()
            ?: document.selectFirst("h1")?.text().orEmpty()
        thumbnail_url = document.selectFirst("img.hero-art")?.absUrl("data-src")
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("img[data-src*=\"/uploads/\"]")?.absUrl("data-src")
        description = buildString {
            document.selectFirst("section.synopsis > p")?.text()
                ?.takeIf { it.isNotBlank() }?.let { append(it) }
            val info = listOf("Country", "Year", "Status", "Network", "Runtime")
                .mapNotNull { label -> infoValue(document, label)?.let { label to it } }
            if (info.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(info.joinToString("\n") { (label, value) -> "$label: $value" })
            }
        }.trim().takeIf { it.isNotEmpty() }
        genre = document.select("ul.meta-row > li")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .filter { "episode" !in it.lowercase() }
            .filter { !DURATION_REGEX.matches(it) }
            .filter { it.lowercase() !in STATUS_WORDS }
            .joinToString(", ")
            .takeIf { it.isNotBlank() }
        status = parseStatus(infoValue(document, "Status"))
    }

    private fun infoValue(document: Document, label: String): String? {
        return document.selectFirst("dt:containsOwn($label)")
            ?.nextElementSibling()?.text()?.trim()?.takeIf { it.isNotBlank() }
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
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        return document.select("ol.episode-list li.episode-row").mapNotNull { row ->
            val number = row.attr("value").toIntOrNull() ?: return@mapNotNull null
            val link = row.selectFirst("a.episode-row-link") ?: return@mapNotNull null
            val href = link.attr("href").ifBlank { return@mapNotNull null }
            val path = href.replace(Regex("^https?://[^/]+"), "")
            val title = link.selectFirst("span.episode-row-title")?.text()?.trim().orEmpty()
            val date = link.selectFirst("time.episode-row-date")?.attr("datetime").orEmpty()
            SEpisode.create().apply {
                name = "Episode $number" + (title.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                episode_number = number.toFloat()
                date_upload = parseDate(date)
                setUrlWithoutDomain(path)
            }
        }.sortedBy { it.episode_number }
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    // Episode dates are ISO dates ("2026-11-28"); only the date part
    // is used.
    private fun parseDate(dateString: String): Long {
        if (dateString.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateString)?.time ?: 0L
        }.getOrNull() ?: 0L
    }

    // =============================== Latest ===============================
    // /dramas/ is the site's latest list (the homepage "Latest dramas"
    // section links its View all button here); 24 cards per page with
    // a rel=next pagination link.
    override fun latestUpdatesRequest(page: Int): Request = dramasRequest(page)

    override fun latestUpdatesParse(response: Response): AnimesPage = dramasParse(response)

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    // No "most popular" list exists on the site; Popular shows the
    // same /dramas/ list as Latest.
    override fun popularAnimeRequest(page: Int): Request = dramasRequest(page)

    override fun popularAnimeParse(response: Response): AnimesPage = dramasParse(response)

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    private fun dramasRequest(page: Int): Request {
        return if (page <= 1) {
            GET("$baseUrl/dramas/")
        } else {
            GET("$baseUrl/dramas/page/$page/")
        }
    }

    private fun dramasParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val anime = document.select("li.card").mapNotNull { cardToSAnime(it) }
        return AnimesPage(anime, document.selectFirst("a[rel=next]") != null)
    }

    private fun cardToSAnime(element: Element): SAnime? {
        val link = element.selectFirst("a.card-link") ?: return null
        val href = link.attr("href").ifBlank { return null }
        val path = href.replace(Regex("^https?://[^/]+"), "")
            .takeIf { it.startsWith("/drama/") } ?: return null
        val title = link.selectFirst("h2.card-title")?.text()?.trim()
            ?: path.trimEnd('/').substringAfterLast("/").replace('-', ' ').trim()
        if (title.isBlank()) return null
        return SAnime.create().apply {
            setUrlWithoutDomain(path)
            this.title = title
            thumbnail_url = link.selectFirst("img.card-art")?.let {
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
        val anime = response.useAsJsoup().select("li.card").mapNotNull { cardToSAnime(it) }
        return AnimesPage(anime, false)
    }

    override fun searchAnimeSelector() = throw UnsupportedOperationException()

    override fun searchAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    // ============================ Video Links =============================
    // Episode page → first a.player-server[data-src] (ZumiVids embed;
    // server 1/2/3 all point at the same embed) → li.server-item
    // [data-video, data-server] in page order (vidmoly, streamtape,
    // mixdrop) → dispatched by host. Servers are resolved in order,
    // so the first video listed is the site's default (VidMoly).
    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}")

    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val embedUrl = document.select("a.player-server[data-src]")
            .map { it.attr("data-src").trim() }
            .firstOrNull { it.isNotBlank() }.orEmpty()
        if (embedUrl.isBlank()) return emptyList()
        val episodeUrl = response.request.url.toString()
        val servers = runCatching {
            val embedHeaders = headers.newBuilder().add("Referer", episodeUrl).build()
            client.newCall(GET(embedUrl, embedHeaders)).execute().use { it.asJsoup() }
                .select("li.server-item[data-video]")
                .map { it.attr("data-video").trim() to it.attr("data-server").trim() }
                .filter { it.first.isNotBlank() }
        }.getOrNull().orEmpty()
        return servers.flatMap { (url, server) ->
            runCatching { runBlocking { resolveServer(url, server) } }.getOrNull().orEmpty()
        }
    }

    private suspend fun resolveServer(url: String, server: String): List<Video> = when {
        "vidmoly" in url || server.equals("vidmoly", ignoreCase = true) ->
            vidMolyExtractor.videosFromUrl(url)
        "streamtape" in url || server.equals("streamtape", ignoreCase = true) ->
            streamTapeExtractor.videosFromUrl(url, "Streamtape")
        "mixdrop" in url || server.equals("mixdrop", ignoreCase = true) ->
            getMixDropVideos(url)
        url.endsWith(".mp4") || url.endsWith(".m3u8") ->
            listOf(Video(videoUrl = url, videoTitle = server.ifBlank { "Server" }, headers = headers))
        else -> emptyList()
    }

    // The repo's MixDropExtractor is NOT used here: its Unpacker
    // parses tokens as base 62, but this site's packed eval uses
    // radix 10, so it returns a broken URL ("https:MDCore.39=").
    // Unpack the eval ourselves with a radix-aware unpacker and read
    // MDCore.wurl / MDCore.remotesub out of the unpacked setup.
    private fun getMixDropVideos(url: String): List<Video> {
        val html = runCatching {
            client.newCall(GET(url, mixDropHeaders)).execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()
        val unpacked = unpackPackedEval(html) ?: return emptyList()
        if ("Core.wurl=\"" !in unpacked) return emptyList()
        val videoUrl = "https:" + unpacked.substringAfter("Core.wurl=\"").substringBefore("\"")
        if (!videoUrl.startsWith("https://") || ".mp4" !in videoUrl) return emptyList()
        val subUrl = unpacked.substringAfter("Core.remotesub=\"").substringBefore("\"")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { URLDecoder.decode(it, "utf-8") }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
        val subs = subUrl?.let { listOf(Track(it, "sub")) }.orEmpty()
        return listOf(
            Video(videoUrl = videoUrl, videoTitle = "MixDrop", headers = mixDropHeaders, subtitleTracks = subs),
        )
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    // Unpacks one Dean Edwards packed eval:
    // eval(function(p,a,c,k,e,d){...}('PAYLOAD',RADIX,COUNT,'W1|W2|...'.split('|'),0,{}))
    // Returns the unpacked source, or null when there is no packed eval.
    private fun unpackPackedEval(html: String): String? {
        val start = html.indexOf("eval(function(p,a,c,k,e,d)")
        if (start < 0) return null
        val argsStart = html.indexOf("}('", start)
        if (argsStart < 0) return null
        var pos = argsStart + 2 // at the opening quote of the payload
        val (payload, afterPayload) = readJsString(html, pos) ?: return null
        pos = afterPayload
        if (pos >= html.length || html[pos] != ',') return null
        pos++
        val radixEnd = html.indexOf(',', pos)
        if (radixEnd < 0) return null
        val radix = html.substring(pos, radixEnd).trim().toIntOrNull() ?: return null
        if (radix < 2 || radix > 62) return null
        pos = radixEnd + 1
        val countEnd = html.indexOf(',', pos)
        if (countEnd < 0) return null
        val count = html.substring(pos, countEnd).trim().toIntOrNull() ?: return null
        pos = countEnd + 1
        val (wordsStr, _) = readJsString(html, pos) ?: return null
        val words = wordsStr.split('|')
        // The packer substitutes from the last word down (while(c--)).
        var unpacked = payload
        for (c in count - 1 downTo 0) {
            val word = words.getOrNull(c).orEmpty()
            if (word.isEmpty()) continue
            val token = c.toBaseString(radix)
            unpacked = Regex("\\b$token\\b").replace(unpacked) { word }
        }
        return unpacked
    }

    // Reads one single-quoted JS string literal starting at pos (which
    // must be the opening quote); backslash escapes are resolved to
    // the escaped character. Returns the value and the position just
    // past the closing quote, or null when the string is unterminated.
    private fun readJsString(s: String, pos: Int): Pair<String, Int>? {
        if (pos >= s.length || s[pos] != '\'') return null
        val out = StringBuilder()
        var i = pos + 1
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                out.append(s[i + 1])
                i += 2
                continue
            }
            if (ch == '\'') return out.toString() to (i + 1)
            out.append(ch)
            i++
        }
        return null
    }

    // Int.toString(radix) only supports 2..36; the packer can use up
    // to 62 (digits 0-9a-zA-Z).
    private fun Int.toBaseString(radix: Int): String {
        if (radix <= 36) return toString(radix)
        val digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        var n = this
        if (n == 0) return "0"
        val out = StringBuilder()
        while (n > 0) {
            out.append(digits[n % radix])
            n /= radix
        }
        return out.reverse().toString()
    }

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
        private const val DEFAULT_BASE_URL = "https://www.kisskhweb.org"
        private const val BASE_URL_KEY = "base_url"

        private val DURATION_REGEX = "\\d+\\s*min".toRegex()
        private val STATUS_WORDS = setOf("ongoing", "completed", "upcoming", "hiatus", "cancelled")
    }
}
