package eu.kanade.tachiyomi.novelextension.all.libgen

import keiyoushi.lib.epub.Epub
import keiyoushi.lib.epub.EpubSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import okhttp3.Response
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Downloads books into [dir] as `<md5>.epub`.
 *
 * LibGen's file servers can be very slow, so downloads run outside the request that started them
 * and every caller asking for the same book shares one. While a book streams in, its zip entries
 * are also unpacked into `<md5>.parts/`, so chapters can be listed and read before it finishes.
 */
class BookDownloads(
    private val dir: File,
    private val open: suspend (md5: String, link: String?) -> Response,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = ConcurrentHashMap<String, Download>()

    val activeCount get() = running.size

    fun file(md5: String): File? = File(dir, "$md5.epub").takeIf { it.exists() }

    /** Starts downloading [md5], or joins the download already running for it. */
    fun start(md5: String, link: String? = null): Download = running.computeIfAbsent(md5) { Download(md5, link) }.also { it.job.start() }

    fun cancelAll() = running.values.forEach { it.job.cancel() }

    fun deleteAll() {
        cancelAll()
        dir.listFiles()?.forEach { it.deleteRecursively() }
    }

    fun size(): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    inner class Download(private val md5: String, private val link: String?) {
        private val parts = File(dir, "$md5.parts")
        private val partial = File(dir, "$md5.part")

        // Entries that are fully unpacked into [parts]
        private val arrived = MutableStateFlow(emptySet<String>())

        // Lazy, so it can't finish (and remove itself) before it is in the map
        val job: Deferred<File> = scope.async(start = CoroutineStart.LAZY) {
            try {
                file(md5) ?: download()
            } finally {
                running.remove(md5)
                partial.delete()
                parts.deleteRecursively()
            }
        }

        suspend fun await(): File = try {
            job.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw Exception("The download was cancelled")
        }

        /** The zip entries unpacked so far. */
        val arrivedFiles: Set<String> get() = arrived.value

        /** The book as far as it has arrived (see [Epub.hasIndex]), or the whole file once it is in. */
        fun partialEpub(): Epub = file(md5)?.let(::Epub)
            ?: Epub(EpubSource { path -> if (path in arrived.value) runCatching { File(parts, path).readBytes() }.getOrNull() else null })

        /** Waits until [paths] have arrived, or returns false if the download ends first. */
        suspend fun awaitFiles(paths: Collection<String>): Boolean = awaitUntil { arrived.value.containsAll(paths) }

        /** Waits until some chapters can be listed, or returns false if the download ends first. */
        suspend fun awaitChapters(): Boolean = awaitUntil {
            arrived.value.any { it.substringAfterLast('.').lowercase() in setOf("xhtml", "html", "htm") } ||
                partialEpub().use { it.hasIndex }
        }

        private suspend fun awaitUntil(ready: () -> Boolean): Boolean {
            if (job.isCompleted) return false
            return coroutineScope {
                val arrival = async { arrived.first { ready() } }
                select {
                    arrival.onAwait { true }
                    job.onJoin { false }
                }.also { coroutineContext.cancelChildren() }
            }
        }

        private suspend fun download(): File {
            parts.deleteRecursively()
            parts.mkdirs()
            val context = currentCoroutineContext()
            open(md5, link).use { response ->
                partial.outputStream().buffered().use { out ->
                    // Everything read from the network goes to the .part file, whoever reads it
                    val input = object : FilterInputStream(response.body.byteStream()) {
                        override fun read(): Int {
                            context.ensureActive()
                            return super.read().also { if (it >= 0) out.write(it) }
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            context.ensureActive()
                            return super.read(b, off, len).also { if (it > 0) out.write(b, off, it) }
                        }
                    }
                    unpack(input)
                    // The central directory after the last entry
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (input.read(buffer) >= 0) Unit
                }
            }

            val magic = ByteArray(2).also { bytes -> partial.inputStream().use { it.read(bytes) } }
            if (!magic.contentEquals(byteArrayOf(0x50, 0x4B))) {
                throw Exception("LibGen didn't send an EPUB for this book. Try another mirror in extension settings.")
            }
            val file = File(dir, "$md5.epub")
            partial.renameTo(file)
            return file
        }

        private fun unpack(input: InputStream) {
            val root = parts.canonicalPath + File.separator
            // Not closed: that would close the network stream before the rest is copied
            val zip = ZipInputStream(input)
            try {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val target = File(parts, entry.name).canonicalFile
                    if (!target.path.startsWith(root)) continue // a "../" name would write outside the folder
                    target.parentFile!!.mkdirs()
                    target.outputStream().use { zip.copyTo(it) }
                    arrived.update { it + entry.name }
                }
            } catch (_: ZipException) {
                // Some zips can't be read front to back (a stored entry whose size comes after its
                // data). Those books just become readable when the whole file is in.
            }
        }
    }
}
