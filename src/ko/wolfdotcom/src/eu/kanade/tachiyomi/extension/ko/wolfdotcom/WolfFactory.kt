package eu.kanade.tachiyomi.extension.ko.wolfdotcomwfwf

import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.FilterList
import org.jsoup.nodes.Document

class WolfFactory : SourceFactory {
    override fun createSources() = listOf(
        Wolf("웹툰", "ing", "list", "view", sourceId = 2575699175464295490L), // webtoon
        Wolf("만화책", "cm", "cl", "cv", sourceId = 5991363410096653120L), // comic book
        object : Wolf("포토툰", "pt", "list", "view") { // phototoon
            override fun getFilterList(): FilterList = FilterList()

            override fun parseSearchFilters(document: Document) {
                return
            }
        },
    )
}
