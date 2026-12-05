package eu.kanade.tachiyomi.novelextension.all.zlibrary

import android.app.Application
import android.text.InputType
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.lib.epub.Epub
import keiyoushi.lib.epub.EpubChapter
import keiyoushi.network.Fetch
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class ZLibrary :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val userId get() = preferences.getString(PREF_USER_ID, "")!!.trim()
    private val userKey get() = preferences.getString(PREF_USER_KEY, "")!!.trim()

    private val bookDir by lazy { File(Injekt.get<Application>().filesDir, "zlibrary") }

    private val downloadLock = Mutex()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(::eapiHeaders)
        .addCookie { if (userKey.isEmpty()) emptyList() else listOf("remix_userid" to userId, "remix_userkey" to userKey) }
        .rateLimit(permits = 2, period = 1.seconds)

    // The mobile API answers search with "Access denied" unless the request says it comes from the app.
    private fun eapiHeaders(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.encodedPath.startsWith("/eapi/")) return chain.proceed(request)
        val builder = request.newBuilder().header("source", "android")
        if (userKey.isNotEmpty()) builder.header("remix-userid", userId).header("remix-userkey", userKey)
        val response = chain.proceed(builder.build())
        // Some official domains (z-library.sk, z-lib.sk, 1lib.sk) put the API behind DiamWall's bot check.
        if (response.code == 517) {
            response.close()
            throw IOException("${request.url.host} blocks apps with DiamWall. Set the base URL to https://z-library.ec, https://zlib.bz or https://z-lib.gl in extension settings.")
        }
        return response
    }

    // ============================== Browse ==============================

    override suspend fun getPopularManga(page: Int): MangasPage = feed("/eapi/book/most-popular")

    override suspend fun getLatestUpdates(page: Int): MangasPage = feed("/eapi/book/recently")

    // These feeds mix every format and aren't paged; only EPUBs can be split into chapters.
    private suspend fun feed(path: String): MangasPage {
        val books = client.get("$baseUrl$path", Fetch.XHR, ensureSuccess = false).parseAs<BooksDto>().orThrow().books
        return MangasPage(books.filter { it.extension == "epub" }.map { it.toSManga(baseUrl) }, false)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val body = FormBody.Builder()
            .add("message", query)
            .add("page", page.toString())
            .add("limit", "25")
            .add("extensions[]", "epub")
            .add("order", filters.firstInstanceOrNull<OrderFilter>()?.value ?: "bestmatch")
            .apply { filters.firstInstanceOrNull<LanguageFilter>()?.value?.let { add("languages[]", it) } }
            .build()
        val result = client.post("$baseUrl/eapi/book/search", Fetch.XHR, body, ensureSuccess = false)
            .parseAs<BooksDto>()
            .orThrow()
        return MangasPage(result.books.map { it.toSManga(baseUrl) }, result.pagination?.hasNextPage ?: false)
    }

    override fun getFilterList(data: JsonElement?) = FilterList(OrderFilter(), LanguageFilter())

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        // https://<domain>/book/<id>/<hash>/<slug>.html
        val segments = url.pathSegments
        if (segments.getOrNull(0) != "book" || segments.size < 3) return null
        return details(segments[1], segments[2])
    }

    // ============================== Details ==============================

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val (id, hash) = manga.url.split("/")
        return SMangaUpdate(
            if (fetchDetails) details(id, hash) else manga,
            if (fetchChapters) chapterList(id, hash) else chapters,
        )
    }

    private suspend fun details(id: String, hash: String): SManga {
        val book = client.get("$baseUrl/eapi/book/$id/$hash", Fetch.XHR, ensureSuccess = false)
            .parseAs<BookDetailsDto>()
            .orThrow()
            .book ?: throw Exception("Book not found")
        return book.toSManga(baseUrl)
    }

    override fun getMangaUrl(manga: SManga) = "$baseUrl/book/${manga.url}"

    // ============================== Chapters ==============================

    /**
     * The chapter list lives inside the EPUB, and every download counts against the account's
     * daily limit. So until a book has been downloaded, it shows a single chapter that downloads
     * it when opened, instead of spending a download each time a book's page is looked at.
     */
    private fun chapterList(id: String, hash: String): List<SChapter> {
        val file = bookFile(id)
        if (!file.exists()) {
            return listOf(
                SChapter.create().apply {
                    url = "$id/$hash/$DOWNLOAD_CHAPTER"
                    name = "Download book (uses 1 daily download), then refresh"
                    chapter_number = 0f
                },
            )
        }
        return Epub(file).use { it.chapters() }.mapIndexed { i, chapter ->
            SChapter.create().apply {
                url = "$id/$hash/${chapter.paths.first()}"
                name = chapter.title
                chapter_number = i + 1f
            }
        }.reversed()
    }

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl/book/${chapter.url.split("/").take(2).joinToString("/")}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val (id, hash, path) = page.url.split("/", limit = 3)
        val file = bookFile(id).takeIf { it.exists() } ?: download(id, hash)

        return Epub(file).use { epub ->
            val chapters = epub.chapters()
            if (path == DOWNLOAD_CHAPTER) {
                "<p>Downloaded ${chapters.size} chapters. Go back and pull down on the book page to load them.</p>"
            } else {
                val chapter = chapters.firstOrNull { it.paths.first() == path } ?: EpubChapter("", listOf(path))
                epub.chapterHtml(chapter.paths)
            }
        }
    }

    private fun bookFile(id: String) = File(bookDir, "$id.epub")

    private suspend fun download(id: String, hash: String): File = downloadLock.withLock {
        val file = bookFile(id)
        if (file.exists()) return file

        login()
        val link = client.get("$baseUrl/eapi/book/$id/$hash/file", Fetch.XHR, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .parseAs<FileDto>()
            .orThrow()
            .file?.downloadLink ?: throw Exception("Z-Library gave no download link")

        bookDir.mkdirs()
        val partial = File(bookDir, "$id.part")
        client.get(link.toHttpUrl(), headers, Fetch.DOCUMENT, NO_STORE).use { response ->
            response.body.byteStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
        }
        // Over the daily limit, the link serves an HTML page instead of the file.
        val magic = ByteArray(2).also { bytes -> partial.inputStream().use { it.read(bytes) } }
        val isZip = magic.contentEquals(byteArrayOf(0x50, 0x4B))
        if (!isZip) {
            partial.delete()
            throw Exception("Z-Library didn't send the EPUB. You may have reached your daily download limit.")
        }
        partial.renameTo(file)
        file
    }

    // ============================== Login ==============================

    private suspend fun login() {
        if (userId.isNotEmpty() && userKey.isNotEmpty()) return

        val email = preferences.getString(PREF_EMAIL, "")!!.trim()
        val password = preferences.getString(PREF_PASSWORD, "")!!
        if (email.isEmpty() || password.isEmpty()) {
            throw Exception("Downloading needs a Z-Library account. Log in from the extension settings: email and password, or your remix_userid and remix_userkey cookies")
        }

        val body = FormBody.Builder().add("email", email).add("password", password).build()
        val user = client.post("$baseUrl/eapi/user/login", Fetch.XHR, body, ensureSuccess = false)
            .parseAs<LoginDto>()
            .orThrow()
            .user ?: throw Exception("Z-Library login returned no user")
        preferences.edit()
            .putString(PREF_USER_ID, user.id.toString())
            .putString(PREF_USER_KEY, user.remixUserKey)
            .apply()
    }

    private fun <T : ApiResponse> T.orThrow(): T {
        if (success == 1) return this
        when (error?.lowercase()) {
            "please login", "invalid credentials" -> {
                // A key that came from email login can be fetched again; a pasted cookie has to be replaced by hand.
                if (preferences.getString(PREF_EMAIL, "")!!.isNotBlank()) {
                    preferences.edit().remove(PREF_USER_ID).remove(PREF_USER_KEY).apply()
                }
                throw Exception("Z-Library session expired. Try again, or update the login in extension settings.")
            }
            "authorization failed" -> throw Exception(
                "Z-Library refused app login for this account. Paste your remix_userid and remix_userkey cookies from a browser in extension settings.",
            )
            else -> throw Exception("Z-Library: ${error ?: "request failed"}")
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_EMAIL
            title = "Email"
            setOnPreferenceChangeListener { _, _ -> clearSession() }
        }.also(screen::addPreference)
        EditTextPreference(screen.context).apply {
            key = PREF_PASSWORD
            title = "Password"
            summary = "Used once to get a session key, which is stored below"
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
            setOnPreferenceChangeListener { _, _ -> clearSession() }
        }.also(screen::addPreference)
        EditTextPreference(screen.context).apply {
            key = PREF_USER_ID
            title = "remix_userid"
            summary = "Filled in by login. If login is refused, copy this cookie from a logged-in browser"
        }.also(screen::addPreference)
        EditTextPreference(screen.context).apply {
            key = PREF_USER_KEY
            title = "remix_userkey"
            summary = "Filled in by login. If login is refused, copy this cookie from a logged-in browser"
        }.also(screen::addPreference)
    }

    private fun clearSession(): Boolean {
        preferences.edit().remove(PREF_USER_ID).remove(PREF_USER_KEY).apply()
        return true
    }

    companion object {
        private const val PREF_EMAIL = "email"
        private const val PREF_PASSWORD = "password"
        private const val PREF_USER_ID = "remix_userid"
        private const val PREF_USER_KEY = "remix_userkey"

        private const val DOWNLOAD_CHAPTER = "download"

        private val NO_STORE = CacheControl.Builder().noStore().build()
    }
}
