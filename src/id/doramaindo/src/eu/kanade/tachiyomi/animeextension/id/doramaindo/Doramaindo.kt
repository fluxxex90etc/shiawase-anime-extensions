package eu.kanade.tachiyomi.animeextension.id.doramaindo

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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Doramaindo — drama Korea & Jepang sub Indo dari doramaindo.id.
 * Ditulis 2026-12-02. Situsnya tidak bisa dibuka dari Yumi (DNS VM
 * tidak resolve, cloud browser policy_denied), jadi semua selector
 * di bawah dibaca dari arsip Wayback Machine: homepage snapshot
 * 2026-03-09 dan halaman detail Alice in Borderland snapshot
 * 2025-12-11. Tes di HP adalah bukti final — struktur situs live
 * bisa saja sudah berubah sejak arsip itu.
 *
 * VERIFIED (dari arsip):
 * - GET / → kartu ".polarpost": poster ".polargambar img" (alt
 *   kosong — judul BUKAN dari alt), judul ".polarjdl a h2", link
 *   detail "/<slug>-subtitle-indonesia.html". 7 kartu per halaman,
 *   pagination "/page/2/" ... "/page/195".
 * - GET /drama-ongoing → kartu yang sama, 7 item, tanpa pagination.
 * - Search: GET "/?s=<query>&post_type=series" (form di homepage).
 * - Detail: h1.jdl ("Alice in Borderland (2020) Episode 1-8 END
 *   Subtitle Indonesia"), poster og:image, deskripsi og:description,
 *   info "<p><b>Status </b>: Finished", "<b>Type </b>: J-Drama",
 *   "<b>Seasons </b>: 2020", "<b>Genre </b>: Action, ...".
 * - Episode: tab ".ep-stream span#episode" (class episodeN, teks
 *   "EP N") + "<div id=\"episodeN\" class=\"linkstream\"><h4>
 *   Streaming Episode N Subtitle Indonesia</h4><ul><li id=\"link\">
 *   <strong>Server</strong> <a link=\"https://bit.ly/...\">
 *   Muvix</a></li></ul></div>". JS situs memasukkan link itu ke
 *   iframe — satu server per episode, namanya Muvix.
 * - bit.ly → 302 ke "https://hxfile.co/embed-<id>.html".
 *   Hxfile adalah video host yang ekstraksinya sudah dikenal:
 *   embed page berisi Dean Edwards packed eval → JW Player setup
 *   dengan sources file mp4 (pola yang dipakai extractor Hxfile
 *   CloudStream & Mangayomi NimeGami). File-file lama di arsip
 *   sudah terhapus ("File was deleted", hapus setelah 180 hari
 *   tidak aktif) — episode 2026 harusnya masih hidup.
 * - Download di halaman detail memakai AceFile (file host, bukan
 *   streaming) — TIDAK dipakai extension ini.
 *
 * KNOWN LIMITS (v1):
 * - Semua selector dari arsip, bukan situs live — kalau situs live
 *   sudah ganti tema, browse/detail/episode bisa kosong.
 * - Hanya server Muvix/Hxfile yang diekstrak; kalau episode live
 *   memakai server lain, videoList kosong.
 * - Subtitle: track captions dari JW setup kalau ada; kalau tidak
 *   ada, video kemungkinan hardsub Indo.
 * - Tidak ada login, DRM, atau AES di rantai ini.
 */
@Source
abstract class Doramaindo :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // Base URL is a preference (Floppa's requirement): a domain move must
    // only need a link change, not a rebuild.
    override val baseUrl: String
        get() = (preferences.getString(BASE_URL_KEY, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL)
            .trimEnd('/')

    // Covers live in /wp-content/uploads/* — same hotlink-protection
    // risk as Anichin (verified there: no Referer -> Cloudflare 403),
    // so the site Referer rides along on the source headers. (Note:
    // `headers` itself is final in this lib — the open hook is
    // headersBuilder().)
    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document): SAnime = SAnime.create().apply {
        title = document.selectFirst("h1.jdl")?.text()?.trim()
            ?.substringBefore(" Episode ").trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
        description = document.selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.takeIf { it.isNotBlank() }
        genre = infoBlock(document, "Genre")?.select("a")
            ?.map { it.text().trim() }
            ?.filter { it.isNotBlank() }
            ?.joinToString(", ")?.takeIf { it.isNotBlank() }
        status = parseStatus(infoBlock(document, "Status")?.text())
    }

    // Info blocks look like: <p><b>Status </b>: <a ...>Finished</a>
    // (the <p> tags are sometimes unclosed, so Jsoup nesting is not
    // trusted — match on the <b> label instead).
    private fun infoBlock(document: Document, label: String): Element? {
        return document.select("p").firstOrNull { p ->
            p.selectFirst("b")?.text()?.trim()?.startsWith(label) == true
        }
    }

    private fun parseStatus(statusString: String?): Int {
        val s = statusString?.lowercase() ?: return SAnime.UNKNOWN
        return when {
            "ongoing" in s -> SAnime.ONGOING
            "finished" in s || "completed" in s || "tamat" in s || "selesai" in s -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()
        val detailPath = response.request.url.encodedPath
        return document.select(".ep-stream span#episode").mapNotNull { tab ->
            val key = tab.classNames().firstOrNull { it.startsWith("episode") }
                ?: return@mapNotNull null
            val number = NUMBER_REGEX.find(key)?.value?.toFloatOrNull()
                ?: return@mapNotNull null
            val name = document.selectFirst("#$key h4")?.text()?.trim()
                ?.substringAfter("Streaming ").trim().orEmpty()
            SEpisode.create().apply {
                this.name = name.ifBlank { "Episode ${number.toInt()}" }
                episode_number = number
                setUrlWithoutDomain("$detailPath#$key")
            }
        }.sortedBy { it.episode_number }
    }

    override fun episodeListSelector() = throw UnsupportedOperationException()

    override fun episodeFromElement(element: Element) = throw UnsupportedOperationException()

    // =============================== Latest ===============================
    override fun latestUpdatesRequest(page: Int): Request = if (page <= 1) {
        GET(baseUrl)
    } else {
        GET("$baseUrl/page/$page/")
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val page = response.request.url.pathSegments.lastOrNull { it.toIntOrNull() != null }
            ?.toIntOrNull() ?: 1
        return listParse(document, page)
    }

    override fun latestUpdatesSelector() = throw UnsupportedOperationException()

    override fun latestUpdatesFromElement(element: Element) = throw UnsupportedOperationException()

    override fun latestUpdatesNextPageSelector() = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    // /drama-ongoing holds the ongoing dramas (7 cards, no pagination
    // in the archive — hasNextPage is always false here).
    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/drama-ongoing")

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val anime = document.select(".polarpost").mapNotNull { cardToSAnime(it) }
            .distinctBy { it.url }
        return AnimesPage(anime, false)
    }

    override fun popularAnimeSelector() = throw UnsupportedOperationException()

    override fun popularAnimeFromElement(element: Element) = throw UnsupportedOperationException()

    override fun popularAnimeNextPageSelector() = throw UnsupportedOperationException()

    private fun listParse(document: Document, page: Int): AnimesPage {
        val anime = document.select(".polarpost").mapNotNull { cardToSAnime(it) }
            .distinctBy { it.url }
        val hasNext = document.select("a[href]").any { link ->
            link.attr("href").contains("/page/${page + 1}")
        }
        return AnimesPage(anime, hasNext)
    }

    private fun cardToSAnime(element: Element): SAnime? {
        val link = element.selectFirst(".polarjdl a[href]") ?: element.selectFirst("a[href]")
            ?: return null
        val href = link.attr("href").ifBlank { return null }
        val path = href.replace(Regex("^https?://[^/]+"), "")
        if (!isSeriesPath(path)) return null
        // The poster img alt is empty on this site — title comes from
        // the h2 inside the link, then the link title attribute.
        val title = link.selectFirst("h2")?.text()?.trim().orEmpty()
            .ifBlank { link.attr("title").trim() }
            .ifBlank { link.text().trim() }
        if (title.isBlank()) return null
        return SAnime.create().apply {
            setUrlWithoutDomain(path)
            this.title = title
            thumbnail_url = element.selectFirst(".polargambar img")?.let { imgSrc(it) }
                ?: element.selectFirst("img")?.let { imgSrc(it) }
        }
    }

    private fun imgSrc(img: Element): String? {
        val lazy = img.absUrl("data-src").takeIf { it.isNotBlank() }
        return lazy ?: img.absUrl("src").takeIf { it.isNotBlank() }
    }

    // Detail pages are "/<slug>-subtitle-indonesia.html"; some series
    // also link as "/series/<slug>". Nav/utility pages are blocklisted.
    private fun isSeriesPath(path: String): Boolean {
        if (!path.startsWith("/")) return false
        val clean = path.substringBefore("?").substringBefore("#").trimEnd('/')
        val slug = clean.trim('/').substringBefore("/").lowercase()
        if (slug.isBlank() || slug in NON_SERIES_SLUGS) return false
        return clean.endsWith(".html") || clean.startsWith("/series/")
    }

    // =============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isBlank()) return latestUpdatesRequest(page)
        val url = "$baseUrl/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query.trim())
            .addQueryParameter("post_type", "series")
            .apply { if (page > 1) addPathSegment("page").addPathSegment(page.toString()) }
            .build()
        return GET(url)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val page = response.request.url.pathSegments.lastOrNull { it.toIntOrNull() != null }
            ?.toIntOrNull() ?: 1
        val parsed = listParse(document, page)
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
    // Episode tab "#episodeN" holds one server link: <li id="link">
    // <a link="https://bit.ly/...">Muvix</a>. The short link 302s to
    // an Hxfile embed page, whose packed eval unpacks to a JW Player
    // setup with mp4 sources. The video Referer is the embed URL —
    // the MyAsianTV lesson: Referer must be the embed, not the
    // episode page.
    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}")

    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val key = response.request.url.fragment?.takeIf { it.isNotBlank() } ?: return emptyList()
        val shortLink = document.selectFirst("#$key #link a")?.attr("link")?.trim()
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        val embedResponse = runCatching {
            client.newCall(GET(shortLink)).execute()
        }.getOrNull() ?: return emptyList()
        val embedUrl = embedResponse.request.url.toString()
        val embedHtml = embedResponse.use { it.body.string() }
        if ("File was deleted" in embedHtml || "File Not Found" in embedHtml) return emptyList()
        return extractHxFileVideos(embedHtml, embedUrl)
    }

    private fun extractHxFileVideos(html: String, embedUrl: String): List<Video> {
        val source = unpackPackedEval(html) ?: html
        val files = FILE_REGEX.findAll(source)
            .map { it.groupValues[1] }
            .filter { ".mp4" in it || ".m3u8" in it }
            .distinct()
            .toList()
        if (files.isEmpty()) return emptyList()
        val labels = LABEL_REGEX.findAll(source).map { it.groupValues[1] }.toList()
        val subs = subtitleTracks(source)
        val videoHeaders = headers.newBuilder().set("Referer", embedUrl).build()
        return files.mapIndexed { index, url ->
            val label = labels.getOrNull(index)?.trim().orEmpty()
            val quality = when {
                QUALITY_REGEX.matches(label) -> label
                ".m3u8" in url -> "HLS"
                else -> "Hxfile"
            }
            Video(
                videoUrl = url,
                videoTitle = "Hxfile $quality",
                headers = videoHeaders,
                subtitleTracks = subs,
            )
        }
    }

    private fun subtitleTracks(source: String): List<Track> {
        val block = TRACKS_REGEX.find(source)?.groupValues?.get(1) ?: return emptyList()
        val files = FILE_REGEX.findAll(block).map { it.groupValues[1] }.toList()
        val labels = LABEL_REGEX.findAll(block).map { it.groupValues[1] }.toList()
        return files.mapIndexed { index, url ->
            Track(url, labels.getOrNull(index)?.trim()?.ifBlank { "Subtitle" } ?: "Subtitle")
        }
    }

    override fun videoFromElement(element: Element) = throw UnsupportedOperationException()

    // Unpacks one Dean Edwards packed eval:
    // eval(function(p,a,c,k,e,d){...}('PAYLOAD',RADIX,COUNT,'W1|W2|...'.split('|'),0,{}))
    // Returns the unpacked source, or null when there is no packed eval.
    // (Same radix-aware unpacker as KissKh — the repo's Unpacker parses
    // tokens as base 62, but packed evals on these hosts use radix 10.)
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
        private const val DEFAULT_BASE_URL = "https://doramaindo.id"
        private const val BASE_URL_KEY = "base_url"

        private val NUMBER_REGEX = "\\d+".toRegex()
        private val FILE_REGEX = """file\s*:\s*["']([^"']+)["']""".toRegex()
        private val LABEL_REGEX = """label\s*:\s*["']([^"']+)["']""".toRegex()
        private val TRACKS_REGEX = """tracks\s*:\s*\[(.*?)]""".toRegex(RegexOption.DOT_MATCHES_ALL)
        private val QUALITY_REGEX = """\d{3,4}p""".toRegex()

        private val NON_SERIES_SLUGS = setOf(
            "drama-list", "drama-ongoing", "genre", "category", "status",
            "type", "seasons", "tag", "author", "page", "feed",
            "cara-downlaod-di-doramaindo", "cara-mengatasi-limit-google-drive",
            "frequently-asked-questions", "search", "blog", "dmca",
            "privacy-policy", "contact", "disclaimer", "sitemap", "login",
            "register", "wp-admin", "wp-content", "wp-login", "series",
        )
    }
}
