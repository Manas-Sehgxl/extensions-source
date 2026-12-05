package eu.kanade.tachiyomi.novelextension.all.zlibrary

import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup

// Every EAPI response carries `success` (1 or 0) and, on failure, `error`.
interface ApiResponse {
    val success: Int
    val error: String?
}

@Serializable
class LoginDto(
    override val success: Int,
    override val error: String? = null,
    val user: UserDto? = null,
) : ApiResponse

@Serializable
class UserDto(
    val id: Long,
    @SerialName("remix_userkey") val remixUserKey: String,
)

@Serializable
class BooksDto(
    override val success: Int,
    override val error: String? = null,
    val books: List<BookDto> = emptyList(),
    val pagination: PaginationDto? = null,
) : ApiResponse

@Serializable
class PaginationDto(
    private val current: Int,
    @SerialName("total_pages") private val totalPages: Int,
) {
    val hasNextPage get() = current < totalPages
}

@Serializable
class BookDetailsDto(
    override val success: Int,
    override val error: String? = null,
    val book: BookDto? = null,
) : ApiResponse

@Serializable
class FileDto(
    override val success: Int,
    override val error: String? = null,
    val file: FileLinkDto? = null,
) : ApiResponse

@Serializable
class FileLinkDto(val downloadLink: String? = null)

@Serializable
class BookDto(
    private val id: Long,
    private val hash: String,
    private val title: String,
    private val author: String? = null,
    private val cover: String? = null,
    val extension: String? = null,
    private val description: String? = null,
    private val publisher: String? = null,
    // year and pages come back as numbers or strings depending on the book
    private val year: JsonPrimitive? = null,
    private val pages: JsonPrimitive? = null,
    private val language: String? = null,
    private val filesizeString: String? = null,
) {
    fun toSManga(baseUrl: String) = SManga.create().apply {
        url = "$id/$hash"
        title = this@BookDto.title
        author = this@BookDto.author
        thumbnail_url = cover?.let { if (it.startsWith("/")) baseUrl + it else it }
        status = SManga.COMPLETED
        description = MarkdownDescription.Builder()
            .info(language, year?.content?.takeIf { it != "0" }, pages?.content?.takeIf { it != "0" }?.let { "$it pages" }, filesizeString)
            .separator()
            .description(this@BookDto.description?.let { Jsoup.parseBodyFragment(it).body() })
            .field("Publisher", publisher)
            .build()
    }
}
