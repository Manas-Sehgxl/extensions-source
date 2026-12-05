package eu.kanade.tachiyomi.novelextension.all.libgen

import android.app.Application
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.lib.epub.Epub
import keiyoushi.lib.epub.EpubChapter
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.CacheControl.Companion.FORCE_NETWORK
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

@Source
abstract class LibGen :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val zlib by lazy { ZLibraryLists(client, headers) }

    // Downloads are free and unlimited, so books live in the cache and are fetched again if Android clears it.
    private val books by lazy {
        BookDownloads(File(Injekt.get<Application>().cacheDir, "libgen")) { md5, link ->
            client.get(link ?: bookPage(md5).downloadLink(), Fetch.DOCUMENT, NO_STORE)
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 2, period = 1.seconds)

    // ============================== Browse ==============================

    /**
     * LibGen has no popularity ranking, so this is borrowed from Z-Library: books similar to the
     * last few opened here, then Z-Library's most popular. Those books aren't LibGen files yet;
     * opening one looks it up on LibGen by title (see [md5Of]).
     */
    override suspend fun getPopularManga(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), false)
        val history = history()
        val lists = coroutineScope {
            (history.take(RECOMMEND_FROM).map { async { zlib.similarTo(it) } } + async { zlib.popular() }).awaitAll()
        }
        val opened = history.map { it.lowercase() }.toSet()
        val books = lists.flatten()
            .distinctBy { it.title.lowercase() }
            .filterNot { it.title.lowercase() in opened }
            .map { book ->
                SManga.create().apply {
                    url = FIND + book.title + "\t" + book.author.orEmpty()
                    title = book.title
                    author = book.author
                    thumbnail_url = book.cover
                }
            }
        // Z-Library unreachable
        if (books.isEmpty()) return getLatestUpdates(page)
        return MangasPage(books, false)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = search(page, "", listOf("f"))

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = search(page, query, filters.firstInstanceOrNull<TopicFilter>()?.topics ?: listOf("l", "f"))

    private suspend fun search(page: Int, query: String, topics: List<String>): MangasPage {
        val (results, hasNextPage) = searchResults(page, query, topics)
        return MangasPage(results.map { it.manga }, hasNextPage)
    }

    private class SearchResult(val manga: SManga, val bytes: Long)

    private suspend fun searchResults(page: Int, query: String, topics: List<String>): Pair<List<SearchResult>, Boolean> {
        val url = "$baseUrl/index.php".toHttpUrl().newBuilder()
            .addQueryParameter("req", query.ifBlank { "fmode:last" })
            .apply { topics.forEach { addQueryParameter("topics[]", it) } }
            .addQueryParameter("res", "100")
            .addQueryParameter("covers", "on")
            .addQueryParameter("filesuns", "all")
            .addQueryParameter("curtab", "f")
            .addQueryParameter("page", page.toString())
            .build()
        val doc = page(url)
        val table = doc.selectFirst("table#tablelibgen") ?: throw doc.siteError()

        // Columns with covers on: cover, title, authors, publisher, year, language, pages, size, extension, mirrors.
        // The site can't filter by format, so non-EPUB rows are dropped here.
        val books = table.select("> tbody > tr").mapNotNull { row ->
            val cells = row.select("> td")
            if (cells.size < 10 || cells[8].text() != "epub") return@mapNotNull null
            val md5 = row.selectFirst("a[href*=ads.php?md5=]")?.attr("href")?.substringAfter("md5=") ?: return@mapNotNull null
            val title = cells[1].selectFirst("a[href^=edition.php]")?.ownText()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val manga = SManga.create().apply {
                this.url = md5
                this.title = title
                author = cells[2].text().trim(' ', ',', ';').takeIf { it.isNotEmpty() }
                thumbnail_url = cells[0].selectFirst("img")?.absUrl("src")
            }
            SearchResult(manga, parseSize(cells[7].text()))
        }

        // The page numbers are drawn by a script: new Paginator(id, totalPages, shown, currentPage, url)
        val pager = PAGINATOR.find(doc.select("script").joinToString { it.data() })
        val hasNextPage = pager != null && pager.groupValues[2].toInt() < pager.groupValues[1].toInt()
        return books to hasNextPage
    }

    // "514 kB", "9 MB"
    private fun parseSize(text: String): Long {
        val (number, unit) = text.trim().split(' ').let { it.first() to it.getOrElse(1) { "" } }
        val factor = when (unit.lowercase()) {
            "kb" -> 1_000L
            "mb" -> 1_000_000L
            "gb" -> 1_000_000_000L
            else -> 1L
        }
        return ((number.toDoubleOrNull() ?: return Long.MAX_VALUE) * factor).toLong()
    }

    override fun getFilterList(data: JsonElement?) = FilterList(TopicFilter())

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        // ads.php, file.php and get.php links all carry the file's md5
        val md5 = url.queryParameter("md5")?.lowercase()?.takeIf { MD5.matches(it) } ?: return null
        return bookPage(md5).toSManga(md5, null)
    }

    // ============================== Details ==============================

    /**
     * The chapters come from the EPUB itself, so asking for them starts the download. A small
     * book arrives within a few seconds; for a bigger one, the list is built from what has arrived
     * so far (the OPF comes first in the file, the table of contents often last), and a refresh
     * after the download finishes gives the proper chapter titles.
     */
    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val md5 = md5Of(manga)
        val cached = books.file(md5)
        val page = if (fetchDetails || (fetchChapters && cached == null)) bookPage(md5) else null
        var download: BookDownloads.Download? = null
        val epub = when {
            cached != null -> Epub(cached)
            fetchChapters -> {
                download = books.start(md5, page!!.downloadLink())
                withTimeoutOrNull(QUICK_DOWNLOAD) { download.await() }?.let(::Epub) ?: download.partialEpub()
            }
            else -> null
        }
        val bookChapters = epub?.let {
            // Without the OPF yet, list the chapter files that have arrived, in file-name order
            if (it.hasIndex) it.chapters() else it.looseChapters(download?.arrivedFiles.orEmpty())
        }.orEmpty()

        return epub.use {
            SMangaUpdate(
                if (fetchDetails) {
                    page!!.toSManga(md5, epub).apply {
                        addToHistory(title)
                        // A book found through Z-Library keeps its url, and its cover, since LibGen's are often missing
                        url = manga.url
                        if (manga.url.startsWith(FIND)) thumbnail_url = manga.thumbnail_url ?: thumbnail_url
                    }
                } else {
                    manga
                },
                when {
                    !fetchChapters -> chapters
                    bookChapters.isNotEmpty() -> bookChapters.toSChapters(md5)
                    else -> listOf(
                        SChapter.create().apply {
                            url = "$md5/$DOWNLOADING"
                            name = "Downloading book, pull down to refresh in a moment"
                            chapter_number = -1f
                        },
                    )
                },
            )
        }
    }

    /**
     * The LibGen file for [manga]: its url, or for a Z-Library book, a match by title and author.
     * LibGen often has many EPUBs of a book. Full retail editions get uploaded again and again,
     * while samples, excerpts and broken files are mostly one-offs, so this takes the size that
     * most copies share (within 10%), and the smaller one of a tie since downloads are slow.
     */
    private suspend fun md5Of(manga: SManga): String {
        if (!manga.url.startsWith(FIND)) return manga.url
        val key = MATCH_PREFIX + manga.url
        preferences.getString(key, null)?.let { return it }

        val (title, author) = manga.url.removePrefix(FIND).split('\t')
        val results = searchResults(1, title, listOf("l", "f")).first
        val surname = author.split(' ', ',').lastOrNull { it.isNotBlank() }?.lowercase()
        val byAuthor = results.filter { surname != null && it.manga.author?.lowercase()?.contains(surname) == true }
        // Below this an EPUB is likely a sample or a broken upload
        val candidates = byAuthor.ifEmpty { results }.filter { it.bytes >= MIN_BOOK_BYTES }
        val match = candidates.maxWithOrNull(
            compareBy<SearchResult> { c -> candidates.count { abs(it.bytes - c.bytes) <= c.bytes / 10 } }
                .thenByDescending { it.bytes },
        )
            ?: results.firstOrNull()
            ?: throw Exception("LibGen has no EPUB of this book")
        preferences.edit().putString(key, match.manga.url).apply()
        return match.manga.url
    }

    private fun history(): List<String> = preferences.getString(PREF_HISTORY, "")!!.lines().filter { it.isNotBlank() }

    private fun addToHistory(title: String) {
        val history = (listOf(title) + history().filterNot { it == title }).take(HISTORY_SIZE)
        preferences.edit().putString(PREF_HISTORY, history.joinToString("\n")).apply()
    }

    private suspend fun bookPage(md5: String): Document = page("$baseUrl/ads.php?md5=$md5".toHttpUrl(), FORCE_NETWORK)

    /**
     * Fetches a LibGen page. When LibGen's database is out of connections (a 500, or an error in
     * the page, often for under a minute), it tries the other mirrors after a short pause.
     */
    private suspend fun page(url: HttpUrl, cacheControl: CacheControl = CacheControl.Builder().build()): Document {
        val hosts = (listOf(url.host) + MIRRORS).distinct()
        hosts.forEachIndexed { attempt, host ->
            if (attempt > 0) delay(attempt.seconds)
            val response = client.get(url.newBuilder().host(host).build(), Fetch.DOCUMENT, cacheControl, ensureSuccess = false)
            if (response.code >= 500) {
                response.close()
                return@forEachIndexed
            }
            val doc = response.asJsoup()
            if (!doc.text().contains("max_user_connections")) return doc
        }
        throw Exception("LibGen's database is overloaded right now. Try again in a minute.")
    }

    // The book info is one cell of "Label: value" lines separated by <br>.
    private fun Document.toSManga(md5: String, epub: Epub?): SManga {
        val info = selectFirst("td:containsOwn(Title:)") ?: throw siteError()
        val fields = info.html().split("<br>").associate { line ->
            val text = Jsoup.parseBodyFragment(line).text()
            text.substringBefore(':').trim() to text.substringAfter(':', "").trim()
        }
        return SManga.create().apply {
            url = md5
            title = fields["Title"].orEmpty().ifEmpty { "Untitled" }
            author = fields["Author(s)"]?.trim(' ', ',', ';')?.takeIf { it.isNotEmpty() }
            thumbnail_url = selectFirst("img[src*=covers/]")?.absUrl("src")
            genre = epub?.subjects?.joinToString()
            status = SManga.COMPLETED
            description = MarkdownDescription.Builder()
                .info(fields["Year"], fields["Publisher"])
                .separator()
                .description(epub?.description?.let { Jsoup.parseBodyFragment(it).body() })
                .field("Series", fields["Series"])
                .build()
        }
    }

    private fun Document.downloadLink(): String = selectFirst("a[href^=get.php]")?.absUrl("href") ?: throw siteError()

    // LibGen reports database overloads and similar trouble in a Bootstrap alert.
    private fun Document.siteError() = Exception("LibGen: " + (selectFirst(".alert")?.text() ?: "unexpected page, try another mirror in extension settings"))

    override fun getMangaUrl(manga: SManga) = when {
        manga.url.startsWith(FIND) -> "$baseUrl/index.php?req=" + android.net.Uri.encode(manga.title)
        else -> "$baseUrl/ads.php?md5=${manga.url}"
    }

    // ============================== Chapters ==============================

    private fun List<EpubChapter>.toSChapters(md5: String): List<SChapter> = mapIndexed { i, chapter ->
        SChapter.create().apply {
            url = "$md5/${chapter.paths.first()}"
            name = chapter.title
            chapter_number = i + 1f
        }
    }.reversed()

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl/ads.php?md5=${chapter.url.substringBefore('/')}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val md5 = page.url.substringBefore('/')
        val path = page.url.substringAfter('/')
        books.file(md5)?.let { return Epub(it).use { epub -> epub.chapterHtml(epub.chapterAt(path).paths) } }

        val download = books.start(md5)
        if (path == DOWNLOADING) {
            download.awaitChapters()
            return "<p>The chapter list is ready. Go back and pull down on the book page to load it.</p>"
        }

        // Read from the unpacked files once this chapter's text and pictures are in, or from the
        // whole file if the download finishes first.
        try {
            if (download.awaitFiles(listOf(path))) {
                download.partialEpub().use { epub ->
                    val chapter = epub.chapterAt(path)
                    if (download.awaitFiles(chapter.paths) && download.awaitFiles(epub.imagePaths(chapter.paths))) {
                        return epub.chapterHtml(chapter.paths)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The unpacked files went away because the download just finished
        }
        return Epub(download.await()).use { epub -> epub.chapterHtml(epub.chapterAt(path).paths) }
    }

    private fun Epub.chapterAt(path: String) = (if (hasIndex) chapters() else emptyList()).firstOrNull { it.paths.first() == path } ?: EpubChapter("", listOf(path))

    // There is no plain clickable Preference in the extension API, so these are switches that
    // run their action and refuse to turn on.
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = "cancel_downloads"
            title = "Cancel downloads"
            summary = "${books.activeCount} running"
            setOnPreferenceChangeListener { _, _ ->
                books.cancelAll()
                summary = "Cancelled"
                false
            }
        }.also(screen::addPreference)
        SwitchPreferenceCompat(screen.context).apply {
            key = "delete_books"
            title = "Delete downloaded books"
            summary = "%.1f MB in the app cache. Books download again when opened".format(books.size() / 1_048_576.0)
            setOnPreferenceChangeListener { _, _ ->
                books.deleteAll()
                summary = "Deleted"
                false
            }
        }.also(screen::addPreference)
    }

    companion object {
        private val PAGINATOR = Regex("""Paginator\("[^"]*",\s*(\d+),\s*\d+,\s*(\d+)""")
        private val MD5 = Regex("[0-9a-f]{32}")
        private val QUICK_DOWNLOAD = 5.seconds
        private const val DOWNLOADING = "downloading"
        private const val FIND = "find:"
        private const val PREF_HISTORY = "history"
        private const val HISTORY_SIZE = 10
        private const val RECOMMEND_FROM = 3
        private const val MIN_BOOK_BYTES = 100_000L

        // Bumped when the matching rule changes, so books are matched again
        private const val MATCH_PREFIX = "match2:"

        // Hosts from build.gradle.kts, for retrying when one mirror's database is overloaded
        private val MIRRORS = listOf("libgen.li", "libgen.gl", "libgen.vg", "libgen.bz")
        private val NO_STORE = CacheControl.Builder().noStore().build()
    }
}
