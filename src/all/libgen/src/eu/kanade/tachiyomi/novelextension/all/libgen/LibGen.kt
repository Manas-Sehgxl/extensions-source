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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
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
        val url = "$baseUrl/index.php".toHttpUrl().newBuilder()
            .addQueryParameter("req", query.ifBlank { "fmode:last" })
            .apply { topics.forEach { addQueryParameter("topics[]", it) } }
            .addQueryParameter("res", "100")
            .addQueryParameter("covers", "on")
            .addQueryParameter("filesuns", "all")
            .addQueryParameter("curtab", "f")
            .addQueryParameter("page", page.toString())
            .build()
        val doc = client.get(url, Fetch.DOCUMENT).asJsoup()
        val table = doc.selectFirst("table#tablelibgen") ?: throw doc.siteError()

        // Columns with covers on: cover, title, authors, publisher, year, language, pages, size, extension, mirrors.
        // The site can't filter by format, so non-EPUB rows are dropped here.
        val books = table.select("> tbody > tr").mapNotNull { row ->
            val cells = row.select("> td")
            if (cells.size < 10 || cells[8].text() != "epub") return@mapNotNull null
            val md5 = row.selectFirst("a[href*=ads.php?md5=]")?.attr("href")?.substringAfter("md5=") ?: return@mapNotNull null
            val title = cells[1].selectFirst("a[href^=edition.php]")?.ownText()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            SManga.create().apply {
                this.url = md5
                this.title = title
                author = cells[2].text().trim(' ', ',', ';').takeIf { it.isNotEmpty() }
                thumbnail_url = cells[0].selectFirst("img")?.absUrl("src")
            }
        }

        // The page numbers are drawn by a script: new Paginator(id, totalPages, shown, currentPage, url)
        val pager = PAGINATOR.find(doc.select("script").joinToString { it.data() })
        val hasNextPage = pager != null && pager.groupValues[2].toInt() < pager.groupValues[1].toInt()
        return MangasPage(books, hasNextPage)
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
        val epub = when {
            cached != null -> Epub(cached)
            fetchChapters -> {
                val download = books.start(md5, page!!.downloadLink())
                withTimeoutOrNull(QUICK_DOWNLOAD) { download.await() }?.let(::Epub) ?: download.partialEpub()
            }
            else -> null
        }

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
                    epub != null -> epub.toChapters(md5)
                    else -> listOf(
                        SChapter.create().apply {
                            url = "$md5/$DOWNLOADING"
                            name = "Downloading book, pull down to refresh in a moment"
                            chapter_number = 0f
                        },
                    )
                },
            )
        }
    }

    /** The LibGen file for [manga]: its url, or for a Z-Library book, the best EPUB match by title. */
    private suspend fun md5Of(manga: SManga): String {
        if (!manga.url.startsWith(FIND)) return manga.url
        preferences.getString(manga.url, null)?.let { return it }

        val (title, author) = manga.url.removePrefix(FIND).split('\t')
        val results = search(1, title, listOf("l", "f")).mangas
        val surname = author.split(' ', ',').lastOrNull { it.isNotBlank() }?.lowercase()
        val match = results.firstOrNull { surname != null && it.author?.lowercase()?.contains(surname) == true }
            ?: results.firstOrNull()
            ?: throw Exception("LibGen has no EPUB of this book")
        preferences.edit().putString(manga.url, match.url).apply()
        return match.url
    }

    private fun history(): List<String> = preferences.getString(PREF_HISTORY, "")!!.lines().filter { it.isNotBlank() }

    private fun addToHistory(title: String) {
        val history = (listOf(title) + history().filterNot { it == title }).take(HISTORY_SIZE)
        preferences.edit().putString(PREF_HISTORY, history.joinToString("\n")).apply()
    }

    private suspend fun bookPage(md5: String): Document = client.get("$baseUrl/ads.php?md5=$md5", Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).asJsoup()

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
            author = fields["Author(s)"]?.takeIf { it.isNotEmpty() }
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

    private fun Epub.toChapters(md5: String): List<SChapter> = chapters().mapIndexed { i, chapter ->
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
                download.partialEpub()?.use { epub ->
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

    private fun Epub.chapterAt(path: String) = chapters().firstOrNull { it.paths.first() == path } ?: EpubChapter("", listOf(path))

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
        private val NO_STORE = CacheControl.Builder().noStore().build()
    }
}
