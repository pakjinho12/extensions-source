package eu.kanade.tachiyomi.extension.ko.wolfdotcomwfwf

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import okhttp3.HttpUrl

interface UrlPartFilter {
    fun addToUrl(url: HttpUrl.Builder)
}

class FilterData(
    val value: String,
    val valueDisplayName: String,
)

class SearchFilter(
    private val parameter: String,
    displayName: String,
    private val options: List<FilterData>,
) : Filter.Select<String>(
    displayName,
    options.map { it.valueDisplayName }.toTypedArray(),
),
    UrlPartFilter {
    override fun addToUrl(url: HttpUrl.Builder) {
        val selected = options[state]
        url.setQueryParameter(parameter, selected.value)
    }
}

class SortFilter(default: Int = 0) :
    Filter.Select<String>(
        "정렬 기준",
        options.map { it.first }.toTypedArray(),
        default,
    ),
    UrlPartFilter {

    override fun addToUrl(url: HttpUrl.Builder) {
        url.addQueryParameter("o", options[state].second)
    }

    companion object {
        private val options = listOf(
            "최신순" to "n",
            "인기순" to "f",
        )
    }
}

class ListTypeFilter :
    Filter.Select<String>(
        "목록 구분",
        arrayOf("연재", "완결"),
    )

val POPULAR = FilterList(SortFilter(1))
val LATEST = FilterList(SortFilter(0))
