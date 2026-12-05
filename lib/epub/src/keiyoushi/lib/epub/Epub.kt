package keiyoushi.lib.epub

import android.net.Uri
import android.util.Base64
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile

/**
 * One reader chapter: its [title] and the spine files ([paths], zip entry names) it is made of.
 * The first path identifies the chapter.
 */
class EpubChapter(val title: String, val paths: List<String>)

/** Where an [Epub] reads its files from: returns an entry's bytes, or null if it isn't there (yet). */
fun interface EpubSource {
    fun read(path: String): ByteArray?
}

/**
 * Reads an EPUB, for sources that serve whole books instead of chapter pages.
 *
 * Built from a [File], entries are pulled out of the zip on demand. Built from an [EpubSource],
 * it can also read a book that is still downloading: whatever needs a missing file either skips
 * it (titles, images, the metadata) or throws ([chapters] without the OPF, a chapter's own text).
 * Zips put their entries in any order, so the OPF can arrive last; [hasIndex] says whether it is
 * readable yet, and [looseChapters] lists chapters without it.
 *
 * ```kotlin
 * Epub(file).use { epub ->
 *     val chapters = epub.chapters()
 *     val html = epub.chapterHtml(chapters.first().paths)
 * }
 * ```
 */
class Epub(private val source: EpubSource, private val onClose: () -> Unit = {}) : Closeable {

    constructor(file: File) : this(ZipFile(file))

    private constructor(zip: ZipFile) : this(
        { path -> zip.getEntry(path)?.let { entry -> zip.getInputStream(entry).use { it.readBytes() } } },
        zip::close,
    )

    private val opfPath: String? by lazy {
        source.read("META-INF/container.xml")?.let { xml(it).selectFirst("*|rootfile[full-path]")?.attr("full-path") }
    }

    private val opf: Document? by lazy { opfPath?.let { source.read(it) }?.let(::xml) }

    private val manifest by lazy { opf?.select("*|manifest > *|item")?.associateBy { it.attr("id") }.orEmpty() }

    /** Whether the OPF (the file list and reading order) can be read, which [chapters] needs. */
    val hasIndex: Boolean get() = opf != null

    /** The book's `dc:description`, usually HTML that was escaped into the OPF. */
    val description: String? get() = opf?.selectFirst("*|metadata > *|description")?.text()?.takeIf { it.isNotBlank() }

    /** The book's `dc:subject` entries, which publishers use for genres and tags. */
    val subjects: List<String> get() = opf?.select("*|metadata > *|subject")?.map { it.text().trim() }?.filter { it.isNotEmpty() }.orEmpty()

    /**
     * Groups the spine into chapters. A spine file that the table of contents doesn't name is
     * treated as a continuation of the chapter before it, since converters like Calibre split
     * long chapters into several files.
     *
     * Without a table of contents (none in the book, or not downloaded yet), every spine file is
     * a chapter named after its first heading, or "Part N" when that file can't be read.
     */
    fun chapters(): List<EpubChapter> {
        val opf = opf ?: throw Exception("EPUB has no readable OPF")
        val opfPath = opfPath!!
        val spine = opf.select("*|spine > *|itemref")
            .filter { it.attr("linear") != "no" }
            .mapNotNull { manifest[it.attr("idref")]?.attr("href") }
            .map { resolve(opfPath, it) }
            .distinct()
        val titles = tocTitles()

        if (titles.isEmpty()) {
            return spine.mapIndexed { i, path -> EpubChapter(heading(path) ?: "Part ${i + 1}", listOf(path)) }
        }

        val chapters = mutableListOf<Pair<String, MutableList<String>>>()
        for (path in spine) {
            val title = titles[path]
            if (title != null || chapters.isEmpty()) {
                chapters += (title ?: "Front matter") to mutableListOf(path)
            } else {
                chapters.last().second += path
            }
        }
        return chapters.map { (title, paths) -> EpubChapter(title, paths) }
    }

    /**
     * Chapters for a book whose OPF isn't readable yet: one per page file in [paths] (others are
     * ignored), in file-name order with numbers compared by value, each named after its first
     * heading. Publishers number their files in reading order, so this is usually close.
     */
    fun looseChapters(paths: Collection<String>): List<EpubChapter> = paths
        .filter { it.substringAfterLast('.').lowercase() in PAGE_EXTENSIONS }
        .sortedBy { path -> DIGITS.replace(path) { it.value.padStart(12, '0') } }
        .mapIndexed { i, path -> EpubChapter(heading(path) ?: "Part ${i + 1}", listOf(path)) }

    /** The chapter's HTML, with its pictures inlined as `data:` URIs so the reader can show them. */
    fun chapterHtml(paths: List<String>): String = paths.joinToString("\n") { path ->
        val doc = page(path)
        doc.select("script, style, link").remove()
        doc.select("img[src]").forEach { img ->
            dataUri(resolve(path, img.attr("src")))?.let { img.attr("src", it) }
        }
        // Cover and illustration pages often wrap the picture in an <svg><image>, which the reader can't show
        doc.select("svg").forEach { svg ->
            val image = svg.selectFirst("image") ?: return@forEach
            val uri = dataUri(resolve(path, image.svgHref())) ?: return@forEach
            svg.replaceWith(doc.createElement("img").attr("src", uri))
        }
        doc.body().html()
    }

    /** The pictures [chapterHtml] would inline for these chapter files, as zip entry names. */
    fun imagePaths(paths: List<String>): List<String> = paths.flatMap { path ->
        val doc = page(path)
        (doc.select("img[src]").map { it.attr("src") } + doc.select("svg image").map { it.svgHref() })
            .filterNot { it.startsWith("data:") || "://" in it }
            .map { resolve(path, it) }
    }

    private fun org.jsoup.nodes.Element.svgHref() = attr("xlink:href").ifEmpty { attr("href") }

    private fun heading(path: String): String? {
        val doc = source.read(path)?.let { Jsoup.parse(it.decodeToString()) } ?: return null
        return (doc.selectFirst("h1, h2, h3")?.text() ?: doc.title()).trim().takeIf { it.isNotEmpty() }
    }

    private fun tocTitles(): Map<String, String> {
        val titles = mutableMapOf<String, String>()
        fun add(base: String, href: String, title: String) {
            if (title.isNotBlank()) titles.putIfAbsent(resolve(base, href), title.trim())
        }

        val opf = opf ?: return titles
        val opfPath = opfPath!!
        val nav = manifest.values.firstOrNull { "nav" in it.attr("properties").split(' ') }
        if (nav != null) {
            val navPath = resolve(opfPath, nav.attr("href"))
            source.read(navPath)?.let { bytes ->
                val doc = Jsoup.parse(bytes.decodeToString())
                val toc = doc.select("nav").firstOrNull { "toc" in it.attr("epub:type") } ?: doc.selectFirst("nav")
                toc?.select("a[href]")?.forEach { add(navPath, it.attr("href"), it.text()) }
            }
            if (titles.isNotEmpty()) return titles
        }

        val ncx = manifest[opf.selectFirst("*|spine")?.attr("toc")]
            ?: manifest.values.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }
            ?: return titles
        val ncxPath = resolve(opfPath, ncx.attr("href"))
        val ncxBytes = source.read(ncxPath) ?: return titles
        xml(ncxBytes).select("*|navPoint").forEach { point ->
            val src = point.selectFirst("> *|content")?.attr("src") ?: return@forEach
            add(ncxPath, src, point.selectFirst("> *|navLabel")?.text().orEmpty())
        }
        return titles
    }

    private fun dataUri(path: String): String? {
        val mime = when (path.substringAfterLast('.').lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            else -> return null
        }
        val bytes = source.read(path) ?: return null
        return "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun read(path: String): ByteArray = source.read(path) ?: throw Exception("EPUB is missing $path")

    private fun page(path: String): Document = Jsoup.parse(read(path).decodeToString())

    private fun xml(bytes: ByteArray): Document = Jsoup.parse(bytes.decodeToString(), "", Parser.xmlParser())

    override fun close() = onClose()

    private companion object {
        val PAGE_EXTENSIONS = setOf("xhtml", "html", "htm")
        val DIGITS = Regex("[0-9]+")

        /** Resolves an EPUB href (URL-encoded, relative to [from]) to a zip entry name. */
        fun resolve(from: String, href: String): String {
            val target = Uri.decode(href.substringBefore('#'))
            val segments = if (target.startsWith("/")) mutableListOf() else from.split('/').dropLast(1).toMutableList()
            for (segment in target.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> segments.removeLastOrNull()
                    else -> segments += segment
                }
            }
            return segments.joinToString("/")
        }
    }
}
