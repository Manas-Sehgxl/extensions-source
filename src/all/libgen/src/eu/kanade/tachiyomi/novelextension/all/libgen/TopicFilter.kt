package eu.kanade.tachiyomi.novelextension.all.libgen

import eu.kanade.tachiyomi.source.model.Filter

class TopicFilter :
    Filter.Select<String>(
        "Collection",
        arrayOf("Fiction and non-fiction", "Fiction", "Non-fiction"),
    ) {
    // LibGen's "topics": f = fiction, l = the main (non-fiction) collection
    val topics get() = when (state) {
        1 -> listOf("f")
        2 -> listOf("l")
        else -> listOf("l", "f")
    }
}
