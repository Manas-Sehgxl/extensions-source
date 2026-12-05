package eu.kanade.tachiyomi.novelextension.all.zlibrary

import eu.kanade.tachiyomi.source.model.Filter

open class SelectFilter(name: String, private val options: Array<Pair<String, String?>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val value get() = options[state].second
}

class OrderFilter :
    SelectFilter(
        "Sort",
        arrayOf(
            "Best match" to "bestmatch",
            "Most popular" to "popular",
            "Recently added" to "date_created",
            "Recently updated" to "date_updated",
            "Title (A-Z)" to "titleA",
            "Year" to "year",
        ),
    )

class LanguageFilter :
    SelectFilter(
        "Language",
        arrayOf(
            "Any" to null,
            "English" to "english",
            "Japanese" to "japanese",
            "Chinese" to "chinese",
            "Korean" to "korean",
            "Spanish" to "spanish",
            "French" to "french",
            "German" to "german",
            "Portuguese" to "portuguese",
            "Russian" to "russian",
            "Italian" to "italian",
            "Indonesian" to "indonesian",
            "Vietnamese" to "vietnamese",
        ),
    )
