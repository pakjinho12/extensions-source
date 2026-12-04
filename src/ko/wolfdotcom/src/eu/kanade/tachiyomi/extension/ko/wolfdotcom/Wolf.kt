package eu.kanade.tachiyomi.extension.ko.wolfdotcomwfwf

import android.content.SharedPreferences
import android.util.Log
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.asObservableSuccess
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import rx.Observable
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

open class Wolf(
    name: String,
    private val browsePath: String,
    private val entryPath: String,
    private val readerPath: String,
) : HttpSource(),
    ConfigurableSource {

    override val name = "늑대닷컴 - $name"

    override val lang = "ko"

    override val baseUrl: String
        get() = "https://wfwf$domainNumber.com"

    override val supportsLatest = true

    override val client = network.client.newBuilder()
        .addInterceptor(::domainNumberInterceptor)
        .addNetworkInterceptor(::refererInterceptor)
        .build()

    private val preference: SharedPreferences by getPreferencesLazy()

    @Volatile
    private var nextDomainRefreshAt = 0L

    override fun fetchPopularManga(page: Int): Observable<MangasPage> = fetchConfiguredTab(page, PREF_POPULAR_URL, POPULAR, "인기")

    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> = fetchConfiguredTab(page, PREF_LATEST_URL, LATEST, "최신")

    private var searchFilters: List<SearchFilter> = emptyList()
    private var filterParseError = false

    override fun getFilterList(): FilterList {
        val filters: MutableList<Filter<*>> = mutableListOf(
            SortFilter(),
        )

        if (browsePath == WEBTOON_BROWSE_PATH) {
            filters.add(ListTypeFilter())
        }

        if (searchFilters.isNotEmpty()) {
            filters.addAll(searchFilters)
        } else if (filterParseError) {
            filters.add(
                Filter.Header("unable to parse filters"),
            )
        } else {
            filters.add(
                Filter.Header("press 'reset' to attempt to load more filters"),
            )
        }

        return FilterList(filters)
    }

    protected open fun parseSearchFilters(document: Document) {
        if (searchFilters.isNotEmpty() || filterParseError) return

        try {
            searchFilters = document.select(".filter-sec .f-row")
                .mapNotNull rowLoop@{ row ->
                    val options = row.select("a.ftag[href]").mapNotNull linkLoop@{ link ->
                        val url = link.absUrl("href").toHttpUrlOrNull() ?: return@linkLoop null
                        link to url
                    }

                    val parameter = options
                        .flatMap { (_, url) ->
                            listOf("t1", "t2", "t3").filter { !url.queryParameter(it).isNullOrBlank() }
                        }
                        .groupingBy { it }
                        .eachCount()
                        .maxByOrNull { it.value }
                        ?.key
                        ?: return@rowLoop null

                    val filterOptions = options.mapNotNull optionLoop@{ (link, url) ->
                        val value = url.queryParameter(parameter) ?: return@optionLoop null
                        FilterData(value, link.ownText())
                    }

                    if (filterOptions.isEmpty()) return@rowLoop null

                    val displayName = when (parameter) {
                        "t1" -> "요일"
                        "t2" -> "분류"
                        "t3" -> "장르"
                        else -> "필터"
                    }
                    SearchFilter(parameter, displayName, filterOptions)
                }
        } catch (e: Throwable) {
            Log.e(name, "error parsing filters", e)
            filterParseError = true
        }
    }

    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> {
        if (query.isNotBlank()) {
            return querySearch(query)
        }

        return client.newCall(searchMangaRequest(page, query, filters))
            .asObservableSuccess()
            .map(::parseBrowsePage)
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val completedListSelected = browsePath == WEBTOON_BROWSE_PATH &&
            filters.filterIsInstance<ListTypeFilter>().any { it.state == COMPLETED_LIST_INDEX }
        val url = if (completedListSelected) {
            val configuredUrl = preference.getString(PREF_COMPLETE_URL, "").orEmpty().trim()
            buildCompletedListUrl(baseUrl, configuredUrl, page)
        } else {
            "$baseUrl/$browsePath".toHttpUrl().newBuilder().apply {
                filters.filterIsInstance<UrlPartFilter>().forEach { filter ->
                    filter.addToUrl(this)
                }
                setQueryParameter("pg", page.toString())
            }.build()
        }

        return GET(url, headers)
    }

    private fun fetchConfiguredTab(
        page: Int,
        preferenceKey: String,
        fallbackFilters: FilterList,
        tabName: String,
    ): Observable<MangasPage> {
        val configuredUrl = preference.getString(preferenceKey, "").orEmpty().trim()
        if (configuredUrl.isEmpty()) {
            return fetchSearchManga(page, "", fallbackFilters)
        }

        val url = configuredUrl.toHttpUrlOrNull()
        if (url == null || !isValidTabUrl(configuredUrl)) {
            throw IOException("설정한 $tabName 탭 주소를 확인해주세요.")
        }

        val request = GET(
            url.newBuilder()
                .setQueryParameter("pg", page.toString())
                .build(),
            headers,
        )

        return client.newCall(request)
            .asObservableSuccess()
            .map(::parseBrowsePage)
    }

    private fun parseBrowsePage(response: Response): MangasPage {
        val document = Jsoup.parse(response.body.byteStream(), "x-windows-949", baseUrl)

        parseSearchFilters(document)

        val entries = document.select(".thumb-grid > a.t-card[href]").mapNotNull entryLoop@{ element ->
            val mangaUrl = element.absUrl("href").toHttpUrlOrNull() ?: return@entryLoop null
            val id = mangaUrl.queryParameter("toon")?.takeIf { it.isNotBlank() } ?: return@entryLoop null
            val title = element.selectFirst(".t-title")?.text()?.takeIf { it.isNotBlank() }
                ?: element.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: return@entryLoop null

            SManga.create().apply {
                url = id
                this.title = title
                thumbnail_url = element.selectFirst("img")?.let { image ->
                    image.absUrl("data-src").ifBlank { image.absUrl("src") }.takeIf { it.isNotBlank() }
                }
            }
        }

        val currentPage = response.request.url.queryParameter("pg")?.toIntOrNull() ?: 1
        val hasNextPage = document.select(".pagi a.pg-btn[href]").any { link ->
            link.absUrl("href").toHttpUrlOrNull()?.queryParameter("pg")?.toIntOrNull()?.let { it > currentPage } == true
        }

        return MangasPage(entries, hasNextPage)
    }

    private val specialChars = Regex("""[^\p{InHangul_Syllables}0-9a-z ]""", RegexOption.IGNORE_CASE)
    private fun querySearch(query: String): Observable<MangasPage> {
        if (query.length < 2) {
            throw Exception("두 글자 이상 입력 해주세요.")
        }
        val stdQuery = query.replace(specialChars, "")
        val searchUrl = "$baseUrl/sh?q=${URLEncoder.encode(stdQuery, "EUC-KR")}"

        return client.newCall(GET(searchUrl, headers))
            .asObservableSuccess()
            .map { response ->
                val document = Jsoup.parse(response.body.byteStream(), "x-windows-949", searchUrl)
                val entries = document.select(".thumb-grid > a.t-card[href]").mapNotNull entryLoop@{ element ->
                    val mangaUrl = element.absUrl("href").toHttpUrlOrNull() ?: return@entryLoop null
                    if (!mangaUrl.encodedPath.endsWith("/$entryPath")) return@entryLoop null

                    val id = mangaUrl.queryParameter("toon")?.takeIf { it.isNotBlank() } ?: return@entryLoop null
                    val title = element.selectFirst(".t-title")?.text()?.takeIf { it.isNotBlank() }
                        ?: element.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
                        ?: return@entryLoop null

                    SManga.create().apply {
                        url = id
                        this.title = title
                        thumbnail_url = element.selectFirst("img")?.let { image ->
                            image.absUrl("data-src").ifBlank { image.absUrl("src") }.takeIf { it.isNotBlank() }
                        }
                    }
                }

                MangasPage(entries, false)
            }
    }

    override fun getMangaUrl(manga: SManga): String = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment(entryPath)
        .addQueryParameter("toon", manga.url)
        .toString()

    override fun mangaDetailsRequest(manga: SManga): Request = GET(getMangaUrl(manga), headers)

    override fun mangaDetailsParse(response: Response): SManga {
        val document = Jsoup.parse(response.body.byteStream(), "x-windows-949", baseUrl)

        val title = document.selectFirst(".w-title")?.text()
            ?: document.selectFirst(".text-box h1")?.text()
            ?: throw IOException("Unable to find manga title")

        return SManga.create().apply {
            this.title = title
            thumbnail_url = document.selectFirst(".thumb-wrap img")?.absUrl("src")
                ?: document.selectFirst(".img-box img")?.absUrl("src")
            description = document.selectFirst("#summary")?.text()
                ?: document.selectFirst(".text-box .txt")?.text()
            genre = document.select(".genre-tags .gtag").eachText()
                .map { it.removePrefix("#") }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(", ")
                ?: document.selectFirst(".text-box .sub:has(> strong:contains(장르))")?.ownText()?.replace("/", ", ")
            author = document.selectFirst(".text-box .sub:has(> strong:contains(작가))")?.ownText()?.replace("/", ", ")
        }
    }

    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    @Serializable
    class ChapterUrl(
        val toon: String,
        val num: String,
    )

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = Jsoup.parse(response.body.byteStream(), "x-windows-949", baseUrl)

        return document.select(".ep-item[href], .webtoon-bbs-list a.view_open").mapNotNull chapterLoop@{ el ->
            val chapUrl = el.absUrl("href").toHttpUrlOrNull() ?: return@chapterLoop null
            val toon = chapUrl.queryParameter("toon") ?: return@chapterLoop null
            val num = chapUrl.queryParameter("num") ?: return@chapterLoop null
            val chapterName = el.selectFirst(".ep-title")?.ownText()
                ?: el.selectFirst(".subject")?.ownText()
                ?: return@chapterLoop null

            SChapter.create().apply {
                url = ChapterUrl(
                    toon,
                    num,
                ).toJsonString()
                name = chapterName
                date_upload = dateFormat.tryParse(el.selectFirst(".ep-date")?.text() ?: el.selectFirst(".date")?.text())
            }
        }
    }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH)

    override fun getChapterUrl(chapter: SChapter): String {
        val chapUrl = chapter.url.parseAs<ChapterUrl>()

        return baseUrl.toHttpUrl().newBuilder()
            .addPathSegment(readerPath)
            .addQueryParameter("toon", chapUrl.toon)
            .addQueryParameter("num", chapUrl.num)
            .toString()
    }

    override fun pageListRequest(chapter: SChapter): Request = GET(getChapterUrl(chapter), headers)

    override fun pageListParse(response: Response): List<Page> {
        val document = Jsoup.parse(response.body.byteStream(), "x-windows-949", baseUrl)

        return document.select(".vimg-area img[data-src], .image-view img").mapIndexedNotNull { idx, img ->
            val imageUrl = img.absUrl("data-src").ifBlank { img.absUrl("src") }
            if (imageUrl.isBlank() || imageUrl.endsWith("/assets/img/sprite.png")) {
                null
            } else {
                Page(idx, imageUrl = imageUrl)
            }
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        addTabUrlPreference(
            screen,
            PREF_POPULAR_URL,
            "인기 탭 주소",
            "웹브라우저에서 인기 목록을 선택한 전체 주소를 입력하세요. 비워두면 기본 인기 목록을 사용합니다.",
        )
        addTabUrlPreference(
            screen,
            PREF_LATEST_URL,
            "최신 탭 주소",
            "웹브라우저에서 최신 목록을 선택한 전체 주소를 입력하세요. 비워두면 기본 최신 목록을 사용합니다.",
        )
        if (browsePath == WEBTOON_BROWSE_PATH) {
            addTabUrlPreference(
                screen,
                PREF_COMPLETE_URL,
                "완결 탭 주소",
                "웹브라우저에서 완결 목록을 선택한 전체 주소를 입력하세요. 비워두면 기본 완결 목록을 사용합니다.",
                COMPLETED_BROWSE_PATH,
            )
        }

        EditTextPreference(screen.context).apply {
            key = PREF_DOMAIN_NUM
            title = "도메인 번호"
            setOnPreferenceChangeListener { _, newValue ->
                val value = newValue as String
                if (value.isEmpty() || value.toIntOrNull() == null) {
                    false
                } else {
                    domainNumber = value.trim()
                    false
                }
            }
        }.also(screen::addPreference)
    }

    private fun addTabUrlPreference(
        screen: PreferenceScreen,
        key: String,
        title: String,
        summaryText: String,
        expectedPath: String = browsePath,
    ) {
        EditTextPreference(screen.context).apply {
            this.key = key
            this.title = title
            summary = summaryText
            setOnPreferenceChangeListener { _, newValue ->
                val value = (newValue as String).trim()
                value.isEmpty() || isValidTabUrl(value, expectedPath)
            }
        }.also(screen::addPreference)
    }

    private fun isValidTabUrl(value: String, expectedPath: String = browsePath): Boolean = isValidWfwfTabUrl(value, expectedPath)

    private var domainNumber = ""
        get() {
            val currentValue = field
            if (currentValue.isNotEmpty()) return currentValue

            val prefValue = preference.getString(PREF_DOMAIN_NUM, "")!!
            val prefDefaultValue = preference.getString(PREF_DOMAIN_NUM_DEFAULT, "")!!

            if (prefDefaultValue != DEFAULT_DOMAIN_NUMBER) {
                preference.edit()
                    .putString(PREF_DOMAIN_NUM_DEFAULT, DEFAULT_DOMAIN_NUMBER)
                    .putString(PREF_DOMAIN_NUM, DEFAULT_DOMAIN_NUMBER)
                    .apply()

                field = DEFAULT_DOMAIN_NUMBER
                return DEFAULT_DOMAIN_NUMBER
            }

            if (prefValue.isNotEmpty()) {
                field = prefValue
                return prefValue
            }

            return DEFAULT_DOMAIN_NUMBER
        }
        set(value) {
            preference.edit().putString(PREF_DOMAIN_NUM, value).apply()

            field = value
            updateSavedTabUrls(value)
        }

    private fun updateSavedTabUrls(number: String) {
        val currentHost = "wfwf$number.com"
        val editor = preference.edit()
        var changed = false

        listOf(PREF_POPULAR_URL, PREF_LATEST_URL, PREF_COMPLETE_URL).forEach { key ->
            val savedUrl = preference.getString(key, "").orEmpty().toHttpUrlOrNull() ?: return@forEach
            if (savedUrl.host.matches(WFWF_HOST_REGEX) && savedUrl.host != currentHost) {
                editor.putString(key, savedUrl.newBuilder().host(currentHost).build().toString())
                changed = true
            }
        }

        if (changed) editor.apply()
    }

    private fun domainNumberInterceptor(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val isWfwfRequest = domainRegex.containsMatchIn(originalRequest.url.toString())
        if (isWfwfRequest && System.currentTimeMillis() >= nextDomainRefreshAt) {
            synchronized(this) {
                val refreshStartedAt = System.currentTimeMillis()
                if (refreshStartedAt >= nextDomainRefreshAt) {
                    val refreshed = refreshDomainNumberFromChannel()
                    val delay = if (refreshed) DOMAIN_REFRESH_INTERVAL_MS else DOMAIN_REFRESH_FAILURE_RETRY_MS
                    nextDomainRefreshAt = refreshStartedAt + delay
                }
            }
        }

        val request = if (isWfwfRequest) {
            originalRequest.newBuilder()
                .url(originalRequest.url.newBuilder().host(baseUrl.toHttpUrl().host).build())
                .build()
        } else {
            originalRequest
        }
        val response = chain.proceed(request)

        val url = request.url.toString()

        if (url.contains(domainRegex)) {
            val document = Jsoup.parse(response.peekBody(Long.MAX_VALUE).byteStream(), "x-windows-949", "")
            val newUrl = document.selectFirst("""#pop-content a[href~=^https?://wfwf\d+\.com]""")
                ?: return response

            response.close()

            val newDomainNum = domainRegex.find(newUrl.attr("href"))?.groupValues?.get(1)
                ?: throw IOException("Failed to update domain number")

            domainNumber = newDomainNum.trim()

            return chain.proceed(
                request.newBuilder()
                    .url(
                        request.url.newBuilder()
                            .host(baseUrl.toHttpUrl().host)
                            .build(),
                    )
                    .build(),
            )
        }

        return response
    }

    private fun refreshDomainNumberFromChannel(): Boolean {
        try {
            val request = GET(TELEGRAM_CHANNEL_URL).newBuilder()
                .header("Cache-Control", "no-cache, no-store")
                .header("Pragma", "no-cache")
                .build()
            network.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Telegram returned HTTP ${response.code}")

                val document = Jsoup.parse(response.body.string())
                val currentNumber = document.select(".tgme_widget_message_text")
                    .asReversed()
                    .firstNotNullOfOrNull { message ->
                        message.select("a[href]")
                            .asReversed()
                            .firstNotNullOfOrNull { link ->
                                domainRegex.find(link.attr("href"))?.groupValues?.get(1)
                            }
                            ?: domainNumberTextRegex.find(message.text())?.groupValues?.get(1)
                    }
                    ?: throw IOException("No WFWF domain found in Telegram channel")

                if (domainNumber != currentNumber) {
                    domainNumber = currentNumber
                }
                Log.i(name, "Refreshed domain number from Telegram: $currentNumber")
                return true
            }
        } catch (e: Exception) {
            Log.w(name, "Unable to refresh domain from Telegram; keeping the saved domain", e)
            return false
        }
    }

    private val domainRegex = Regex("""^https?://wfwf(\d+)\.com""")

    private fun refererInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder()
            .header("Referer", "$baseUrl/")
            .build()

        return chain.proceed(request)
    }

    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
    override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
    override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()
    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
    override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
}

private const val PREF_DOMAIN_NUM = "domain_number"
private const val PREF_DOMAIN_NUM_DEFAULT = "domain_number_default"
private const val PREF_POPULAR_URL = "popular_tab_url"
private const val PREF_LATEST_URL = "latest_tab_url"
private const val PREF_COMPLETE_URL = "complete_tab_url"
private const val WEBTOON_BROWSE_PATH = "ing"
private const val COMPLETED_BROWSE_PATH = "end"
private const val COMPLETED_LIST_INDEX = 1
private const val TELEGRAM_CHANNEL_URL = "https://t.me/s/wfwf_999"
private const val DOMAIN_REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L
private const val DOMAIN_REFRESH_FAILURE_RETRY_MS = 5 * 60 * 1000L
private val WFWF_HOST_REGEX = Regex("""^wfwf\d+\.com$""")
private val domainNumberTextRegex = Regex("""(?:https?://)?wfwf(\d+)\.com(?:/|\b|$)""", RegexOption.IGNORE_CASE)

internal fun isValidWfwfTabUrl(value: String, expectedPath: String): Boolean {
    val url = value.toHttpUrlOrNull() ?: return false
    return url.isHttps &&
        url.host.matches(WFWF_HOST_REGEX) &&
        url.encodedPath.trimEnd('/') == "/$expectedPath"
}

internal fun buildCompletedListUrl(baseUrl: String, configuredUrl: String, page: Int): HttpUrl {
    val url = configuredUrl.ifBlank { "$baseUrl/$COMPLETED_BROWSE_PATH" }
        .toHttpUrlOrNull()
        ?.takeIf { isValidWfwfTabUrl(it.toString(), COMPLETED_BROWSE_PATH) }
        ?: throw IOException("설정한 완결 탭 주소를 확인해주세요.")

    return url.newBuilder()
        .setQueryParameter("pg", page.toString())
        .build()
}
