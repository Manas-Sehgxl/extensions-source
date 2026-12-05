package eu.kanade.tachiyomi.novelextension.all.libgen

import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Book lists LibGen doesn't have, from Z-Library's app API: what's popular, and books similar to
 * one the user read. These calls need no Z-Library account. Z-Library is unreliable and changes
 * domains, so every failure just gives an empty list.
 */
class ZLibraryLists(private val client: OkHttpClient, headers: Headers) {
    // Without this header the app API refuses searches
    private val headers = headers.newBuilder().set("source", "android").build()

    suspend fun popular(): List<ZBook> = request { domain -> get("$domain/eapi/book/most-popular", headers, Fetch.XHR) }

    suspend fun similarTo(title: String): List<ZBook> {
        val body = FormBody.Builder().add("message", title).add("limit", "1").build()
        val match = request { domain -> post("$domain/eapi/book/search", headers, Fetch.XHR, body) }.firstOrNull() ?: return emptyList()
        return request { domain -> get("$domain/eapi/book/${match.id}/${match.hash}/similar", headers, Fetch.XHR) }
    }

    private suspend fun request(call: suspend OkHttpClient.(domain: String) -> Response): List<ZBook> {
        for (domain in DOMAINS) {
            try {
                val result = client.call(domain).parseAs<ZBooks>()
                if (result.success == 1) return result.books
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // try the next domain
            }
        }
        return emptyList()
    }

    @Serializable
    private class ZBooks(val success: Int = 0, val books: List<ZBook> = emptyList())

    @Serializable
    class ZBook(val id: Long, val hash: String, val title: String, val author: String? = null, val cover: String? = null)

    private companion object {
        // Domains that answered the app API without DiamWall in December 2026
        val DOMAINS = listOf("https://z-library.ec", "https://zlib.bz", "https://z-lib.gl")
    }
}
