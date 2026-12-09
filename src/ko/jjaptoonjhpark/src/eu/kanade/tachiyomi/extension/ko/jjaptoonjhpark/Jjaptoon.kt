package eu.kanade.tachiyomi.extension.ko.jjaptoonjhpark

import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.asObservableSuccess
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.utils.getPreferencesLazy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import rx.Observable
import java.io.IOException
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class Jjaptoon :
    HttpSource(),
    ConfigurableSource {

    override val id: Long = 6837144494333473508L

    override val name = "짭툰"

    override val lang = "ko"

    override val baseUrl: String
        get() = "https://prod.jjaptoon$domainNumber.com"

    override val supportsLatest = true

    override val client = network.client.newBuilder()
        .addInterceptor(::domainInterceptor)
        .addNetworkInterceptor(::refererInterceptor)
        .build()

    private val preferences: SharedPreferences by getPreferencesLazy()

    @Volatile
    private var nextDomainRefreshAt = 0L

    override fun fetchPopularManga(page: Int): Observable<MangasPage> = fetchTabPage(
        page = page,
        preferenceKey = PREF_POPULAR_URL,
        defaultUrl = defaultTabUrl(page, popular = true),
    )

    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> = fetchTabPage(
        page = page,
        preferenceKey = PREF_LATEST_URL,
        defaultUrl = defaultTabUrl(page, popular = false),
    )

    private fun fetchTabPage(page: Int, preferenceKey: String, defaultUrl: HttpUrl): Observable<MangasPage> {
        val url = configuredTabUrl(preferenceKey, defaultUrl, page)
        return client.newCall(GET(url.toString()))
            .asObservableSuccess()
            .map(::parseBrowsePage)
    }

    override fun popularMangaRequest(page: Int): Request = GET(defaultTabUrl(page, popular = true).toString())

    override fun popularMangaParse(response: Response): MangasPage = parseBrowsePage(response)

    override fun latestUpdatesRequest(page: Int): Request = GET(defaultTabUrl(page, popular = false).toString())

    override fun latestUpdatesParse(response: Response): MangasPage = parseBrowsePage(response)

    override fun getFilterList(): FilterList = getFilters()

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        if (query.isNotBlank()) {
            val url = "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .build()
            return GET(url.toString())
        }

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            filters.filterIsInstance<UriPartFilter>().forEach { filter ->
                filter.value?.let { addQueryParameter(filter.param, it) }
            }
            if (page > 1) addQueryParameter("comicsPage", page.toString())
        }.build()
        return GET(url.toString())
    }

    override fun searchMangaParse(response: Response): MangasPage = parseBrowsePage(response, search = true)

    override fun mangaDetailsRequest(manga: SManga): Request = GET(mangaPageUrl(manga.url))

    override fun chapterListRequest(manga: SManga): Request = GET(mangaPageUrl(manga.url))

    private fun parseBrowsePage(response: Response, search: Boolean = false): MangasPage {
        val document = parseDocument(response)
        val cards = if (search) {
            document.select("a[href^=/comics/]:has(h3)")
        } else {
            document.select("section[data-pagination-scroll-target] a[href^=/comics/]")
                .ifEmpty { document.select("a[href^=/comics/]:has(h2), a[href^=/comics/]:has(h3)") }
        }
        val mangas = cards.mapNotNull(::mangaFromCard)
        val requestedPage = response.request.url.queryParameter("comicsPage")?.toIntOrNull() ?: 1
        val hasNextPage = !search && document.select("a[href*=comicsPage=]").any { link ->
            link.absUrl("href").toHttpUrlOrNull()?.queryParameter("comicsPage") == (requestedPage + 1).toString()
        }
        return MangasPage(mangas, hasNextPage)
    }

    private fun mangaFromCard(card: Element): SManga? {
        val path = card.attr("href").trimEnd('/')
        val id = path.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return null
        val title = card.selectFirst("h2, h3")?.text()?.takeIf { it.isNotBlank() } ?: return null
        return SManga.create().apply {
            url = id
            this.title = title
            thumbnail_url = card.selectFirst("img")?.let { image ->
                image.absUrl("src").ifEmpty { image.absUrl("data-src") }.takeIf { it.isNotBlank() }
            }
        }
    }

    override fun mangaDetailsParse(response: Response): SManga {
        val document = parseDocument(response)
        val heading = document.selectFirst("h1") ?: throw IOException("Manga title not found")
        val header = heading.parent() ?: heading
        val badges = header.selectFirst("> div")?.select("span")?.map { it.text() }.orEmpty()
        val facts = header.selectFirst("p:contains(작가) + div")
        val id = response.request.url.pathSegments.lastOrNull().orEmpty()
        val description = buildList {
            facts?.selectFirst("span")?.text()?.takeIf { it.isNotBlank() }?.let(::add)
            facts?.selectFirst("span:contains(출처) strong")?.text()?.takeIf { it.isNotBlank() }?.let(::add)
            document.selectFirst("h2:containsOwn(작품 소개) + p")?.text()?.takeIf { it.isNotBlank() }?.let(::add)
        }.joinToString("\n\n")

        return SManga.create().apply {
            url = id
            title = heading.text()
            author = header.selectFirst("p:contains(작가) span")?.text()
            thumbnail_url = document.selectFirst("img[src*=/covers/]")?.absUrl("src")
            this.description = description.takeIf { it.isNotBlank() }
            genre = badges.drop(1).filterNot { it in RELEASE_DAYS }.joinToString().takeIf { it.isNotBlank() }
            status = when (badges.firstOrNull()) {
                "연재" -> SManga.ONGOING
                "완결" -> SManga.COMPLETED
                "휴재" -> SManga.ON_HIATUS
                else -> SManga.UNKNOWN
            }
        }
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = parseDocument(response)
        val legacyChapters = document.select("a[data-chapter-list-id]")
            .mapNotNull { link ->
                val chapterName = link.selectFirst("p")?.text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SChapter.create().apply {
                    url = link.attr("data-chapter-list-id")
                    name = chapterName
                    date_upload = parseUploadDate(link.select("p").getOrNull(1)?.text())
                }
            }
        if (legacyChapters.isNotEmpty()) return legacyChapters

        val mangaId = response.request.url.pathSegments.lastOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: throw IOException("Manga ID not found in chapter-list URL")
        val chapters = parseNuxtChapters(document, mangaId)
            ?: throw IOException("Chapter data not found in the page response")
        if (chapters.isNotEmpty() && chapters.none { it.url.startsWith("reader/") }) {
            throw IOException("Chapter data could not be parsed from the page response")
        }
        return chapters
    }

    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> = client.newCall(pageListRequest(chapter))
        .asObservableSuccess()
        .map { response ->
            response.use {
                val document = parseDocument(it)
                val legacyPages = parseLegacyPageList(document)
                if (legacyPages.isNotEmpty()) legacyPages else parseNuxtPageList(document, chapter)
            }
        }

    override fun pageListRequest(chapter: SChapter): Request = GET(getChapterUrl(chapter))

    override fun pageListParse(response: Response): List<Page> = parseLegacyPageList(parseDocument(response))

    private fun parseLegacyPageList(document: Document): List<Page> = document
        .select("div[data-reader-image] img")
        .mapIndexedNotNull { index, image ->
            val imageUrl = image.absUrl("data-original").ifEmpty { image.absUrl("src") }
            if (imageUrl.isBlank()) null else Page(index, imageUrl = imageUrl)
        }

    override fun getMangaUrl(manga: SManga): String = mangaPageUrl(manga.url)

    private fun mangaPageUrl(mangaUrl: String): String {
        val mangaId = mangaUrl.toHttpUrlOrNull()?.pathSegments?.lastOrNull()
            ?: mangaUrl.substringBefore('?').trimEnd('/').substringAfterLast('/')
        return "$baseUrl/comics/$mangaId"
    }

    override fun getChapterUrl(chapter: SChapter): String = if (chapter.url.startsWith("reader/")) {
        "$baseUrl/${chapter.url}"
    } else {
        "$baseUrl/chapters/${chapter.url}"
    }

    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_DOMAIN_NUMBER
            title = "도메인 번호 (jjaptoon###.com)"
            summary = "현재 주소: ${baseUrl.removePrefix("https://")}\n숫자만 입력하세요. 공식 주소 안내 페이지에서 자동으로 갱신됩니다."
            setDefaultValue(DEFAULT_DOMAIN_NUMBER)
            setOnPreferenceChangeListener { _, newValue ->
                val value = newValue.toString().filter(Char::isDigit)
                if (value.isBlank() || value.length > 6) {
                    false
                } else {
                    domainNumber = value
                    false
                }
            }
        }.also(screen::addPreference)

        addTabUrlPreference(
            screen,
            PREF_POPULAR_URL,
            "인기 탭 주소",
            "웹브라우저에서 인기 목록을 선택한 전체 주소를 입력하세요. 비워두면 기본 인기 목록을 사용합니다.",
            defaultTabUrl(1, popular = true).toString(),
        )
        addTabUrlPreference(
            screen,
            PREF_LATEST_URL,
            "최신 탭 주소",
            "웹브라우저에서 최신 목록을 선택한 전체 주소를 입력하세요. 비워두면 기본 최신 목록을 사용합니다.",
            defaultTabUrl(1, popular = false).toString(),
        )
    }

    private fun addTabUrlPreference(
        screen: PreferenceScreen,
        key: String,
        title: String,
        summaryText: String,
        defaultValue: String,
    ) {
        EditTextPreference(screen.context).apply {
            this.key = key
            this.title = title
            summary = summaryText
            setDefaultValue(defaultValue)
            setOnPreferenceChangeListener { _, newValue ->
                val value = newValue.toString().trim()
                value.isEmpty() || isValidTabUrl(value)
            }
        }.also(screen::addPreference)
    }

    private fun isValidTabUrl(value: String): Boolean {
        val url = value.toHttpUrlOrNull() ?: return false
        return url.scheme == "https" && isJjaptoonHost(url.host)
    }

    private fun configuredTabUrl(key: String, defaultUrl: HttpUrl, page: Int): HttpUrl {
        val savedUrl = preferences.getString(key, "").orEmpty().trim().toHttpUrlOrNull()
            ?.takeIf { isJjaptoonHost(it.host) }
            ?: defaultUrl
        val current = baseUrl.toHttpUrl()
        return savedUrl.newBuilder()
            .scheme(current.scheme)
            .host(current.host)
            .port(current.port)
            .removeAllQueryParameters("comicsPage")
            .apply { if (page > 1) addQueryParameter("comicsPage", page.toString()) }
            .build()
    }

    private fun defaultTabUrl(page: Int, popular: Boolean): HttpUrl = baseUrl.toHttpUrl().newBuilder().apply {
        if (popular) addQueryParameter("selectedSort", "popular")
        if (page > 1) addQueryParameter("comicsPage", page.toString())
    }.build()

    private var domainNumber = ""
        get() {
            if (field.isNotBlank()) return field

            val resolverVersion = preferences.getInt(PREF_DOMAIN_RESOLVER_VERSION, 0)
            if (resolverVersion < DOMAIN_RESOLVER_VERSION) {
                field = DEFAULT_DOMAIN_NUMBER
                preferences.edit()
                    .putString(PREF_DOMAIN_NUMBER, field)
                    .putInt(PREF_DOMAIN_RESOLVER_VERSION, DOMAIN_RESOLVER_VERSION)
                    .apply()
                updateSavedTabUrls()
                return field
            }

            val saved = preferences.getString(PREF_DOMAIN_NUMBER, DEFAULT_DOMAIN_NUMBER).orEmpty()
                .filter(Char::isDigit)
            field = saved.ifBlank { DEFAULT_DOMAIN_NUMBER }
            return field
        }
        set(value) {
            val number = value.filter(Char::isDigit).ifBlank { return }
            preferences.edit()
                .putString(PREF_DOMAIN_NUMBER, number)
                .putInt(PREF_DOMAIN_RESOLVER_VERSION, DOMAIN_RESOLVER_VERSION)
                .apply()
            field = number
            updateSavedTabUrls()
        }

    private fun updateSavedTabUrls() {
        val newHost = baseUrl.toHttpUrl().host
        val editor = preferences.edit()
        var changed = false
        listOf(PREF_POPULAR_URL, PREF_LATEST_URL).forEach { key ->
            val savedUrl = preferences.getString(key, "").orEmpty().toHttpUrlOrNull() ?: return@forEach
            if (isJjaptoonHost(savedUrl.host) && savedUrl.host != newHost) {
                editor.putString(key, savedUrl.newBuilder().host(newHost).build().toString())
                changed = true
            }
        }
        if (changed) editor.apply()
    }

    private fun domainInterceptor(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (isJjaptoonHost(original.url.host) && System.currentTimeMillis() >= nextDomainRefreshAt) {
            synchronized(this) {
                val startedAt = System.currentTimeMillis()
                if (startedAt >= nextDomainRefreshAt) {
                    val refreshed = refreshDomainFromLandingPage()
                    val delay = if (refreshed) DOMAIN_REFRESH_INTERVAL_MS else DOMAIN_REFRESH_FAILURE_RETRY_MS
                    nextDomainRefreshAt = startedAt + delay
                }
            }
        }

        val current = baseUrl.toHttpUrl()
        val request = if (isJjaptoonHost(original.url.host)) {
            original.newBuilder()
                .url(original.url.newBuilder().scheme(current.scheme).host(current.host).port(current.port).build())
                .build()
        } else {
            original
        }
        return chain.proceed(request)
    }

    private fun refreshDomainFromLandingPage(): Boolean {
        try {
            val request = GET(OFFICIAL_ADDRESS_URL).newBuilder()
                .header("Cache-Control", "no-cache, no-store")
                .header("Pragma", "no-cache")
                .build()
            network.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Address page returned HTTP ${response.code}")
                val html = response.body?.string().orEmpty()
                val document = Jsoup.parse(html, OFFICIAL_ADDRESS_URL)
                val currentNumber = document.select("a[href]")
                    .asReversed()
                    .firstNotNullOfOrNull { link ->
                        val url = link.absUrl("href").toHttpUrlOrNull() ?: return@firstNotNullOfOrNull null
                        if (url.scheme != "https") return@firstNotNullOfOrNull null
                        PROD_DOMAIN_REGEX.matchEntire(url.host)?.groupValues?.getOrNull(1)
                    }
                    ?: RAW_DOMAIN_REGEX.find(html)?.groupValues?.getOrNull(1)
                    ?: throw IOException("No prod.jjaptoon<number>.com address found")

                if (currentNumber.length > 6) throw IOException("Invalid domain number")
                if (domainNumber != currentNumber) domainNumber = currentNumber
                Log.i(name, "Refreshed domain number from the official address page: $currentNumber")
                return true
            }
        } catch (e: Exception) {
            Log.w(name, "Unable to refresh domain from the official address page; keeping the saved domain", e)
            return false
        }
    }

    private fun refererInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder()
            .header("Referer", "$baseUrl/")
            .header("Origin", baseUrl)
            .build()
        return chain.proceed(request)
    }

    private fun parseDocument(response: Response): Document {
        val body = response.body ?: throw IOException("Empty response body")
        return Jsoup.parse(body.byteStream(), null, response.request.url.toString())
    }

    private fun parseUploadDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("Asia/Seoul")
        }
        return try {
            formatter.parse(value.trim())?.time ?: 0L
        } catch (_: ParseException) {
            0L
        }
    }

    private fun parseNuxtChapters(document: Document, mangaId: String): List<SChapter>? {
        val data = parseNuxtData(document) ?: return null
        val comicState = data["comic-detail:$mangaId"]?.jsonObjectOrNull() ?: return null
        val entries = comicState["chapters"]?.jsonArrayOrNull() ?: return null

        val chapters = entries.mapNotNull { entry ->
            val chapter = entry.jsonObjectOrNull() ?: return@mapNotNull null
            val ord = chapter["ord"]?.jsonPrimitiveOrNull()?.intOrNull ?: return@mapNotNull null
            val name = chapter["name"]?.jsonPrimitiveOrNull()?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val uploadTime = chapter["pubTime"]?.jsonPrimitiveOrNull()?.longOrNull
                ?: chapter["ct"]?.jsonPrimitiveOrNull()?.longOrNull
                ?: 0L

            SChapter.create().apply {
                url = "reader/$mangaId/$ord"
                this.name = name
                chapter_number = ord.toFloat()
                date_upload = if (uploadTime in 1 until UNIX_SECONDS_CUTOFF) uploadTime * 1_000 else uploadTime
            }
        }

        if (entries.isNotEmpty() && chapters.isEmpty()) {
            throw IOException("No valid chapters found in the Nuxt chapter payload")
        }
        return chapters
    }

    private fun parseNuxtData(document: Document): JsonObject? {
        val payloadText = document.selectFirst("script#__NUXT_DATA__")?.data()
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val payload = runCatching { Json.parseToJsonElement(payloadText).jsonArray }
            .getOrNull()
            ?: throw IOException("Invalid Nuxt page payload")
        val root = payload.getOrNull(1)?.jsonObjectOrNull() ?: return null
        return NuxtPayloadResolver(payload).resolveReference(root["data"])?.jsonObjectOrNull()
    }

    private fun parseNuxtPageList(document: Document, chapter: SChapter): List<Page> {
        val chapterParts = chapter.url.removePrefix("reader/").split('/')
        if (!chapter.url.startsWith("reader/") || chapterParts.size != 2) {
            throw IOException("Unsupported reader chapter URL")
        }
        val mangaId = chapterParts[0]
        val ord = chapterParts[1].toIntOrNull() ?: throw IOException("Invalid reader chapter number")
        val data = parseNuxtData(document) ?: throw IOException("Reader data not found in the page response")
        val readerState = data["reader-start:$mangaId/$ord"]?.jsonObjectOrNull()
            ?: throw IOException("Reader chapter data not found")
        val item = readerState["chapter"]?.jsonObjectOrNull()
            ?: throw IOException("Reader chapter metadata not found")
        val contentDir = item["contentDir"]?.jsonPrimitiveOrNull()?.contentOrNull
            ?.trim()?.trim('/')?.takeIf { it.isNotBlank() }
            ?: throw IOException("Chapter image directory not found")
        val pageCount = item["dirRan"]?.jsonPrimitiveOrNull()?.intOrNull
            ?.takeIf { it in 1..MAX_CHAPTER_PAGES }
            ?: throw IOException("Invalid chapter image count")
        val extensions = imageExtensions(
            item["dirPre"]?.jsonPrimitiveOrNull()?.contentOrNull,
            item["sorParams"]?.jsonPrimitiveOrNull()?.contentOrNull,
            pageCount,
        )
        val imageDirectory = if (contentDir.startsWith("cartoon/")) contentDir else "cartoon/$contentDir"
        val keys = extensions.mapIndexed { index, extension -> "$imageDirectory/${index + 1}.$extension" }
        val signedUrls = getSignedImageUrls(document, keys)
        return signedUrls.mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    private fun imageExtensions(format: String?, sorParams: String?, count: Int): List<String> {
        val normalized = format.orEmpty().trim().lowercase(Locale.ROOT).removePrefix(".")
        if (normalized == "mixed") {
            val formats = runCatching {
                sorParams?.let { Json.parseToJsonElement(it).jsonObjectOrNull() }
                    ?.get("image_formats")?.jsonArrayOrNull()
                    ?.map { it.jsonPrimitiveOrNull()?.contentOrNull.orEmpty().lowercase(Locale.ROOT) }
            }.getOrNull()
            if (formats?.size == count && formats.all { it in IMAGE_EXTENSIONS }) return formats
            throw IOException("Chapter image format list is invalid")
        }
        val extension = normalized.takeIf { it in IMAGE_EXTENSIONS } ?: "webp"
        return List(count) { extension }
    }

    private fun getSignedImageUrls(document: Document, keys: List<String>): List<String> {
        val rawHtml = document.outerHtml()
        val publicKey = configValue(rawHtml, "pubkey") ?: throw IOException("Image signing key not found")
        val aesKey = configValue(rawHtml, "aesKey")?.let { Base64.decode(it, Base64.DEFAULT) }
            ?: throw IOException("Image encryption key not found")
        val aesIv = configValue(rawHtml, "aesIv")?.let { Base64.decode(it, Base64.DEFAULT) }
            ?: throw IOException("Image encryption IV not found")

        val publicKeySpec = X509EncodedKeySpec(Base64.decode(publicKey, Base64.DEFAULT))
        val signingCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        signingCipher.init(Cipher.ENCRYPT_MODE, KeyFactory.getInstance("RSA").generatePublic(publicKeySpec))
        val sign = Base64.encodeToString(signingCipher.doFinal("cartoon".toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        val encryptionKey = SecretKeySpec(aesKey, "AES")
        val iv = IvParameterSpec(aesIv)
        val signedUrls = mutableListOf<String>()

        keys.chunked(SIGNING_BATCH_SIZE).forEach { batch ->
            val plainBody = JsonArray(batch.map(::JsonPrimitive)).toString()
            val encryptCipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                init(Cipher.ENCRYPT_MODE, encryptionKey, iv)
            }
            val encryptedBody = Base64.encodeToString(
                encryptCipher.doFinal(plainBody.toByteArray(Charsets.UTF_8)),
                Base64.NO_WRAP,
            )
            val requestBody = JsonObject(mapOf("val" to JsonPrimitive(encryptedBody)))
                .toString()
                .toRequestBody(JSON_MEDIA_TYPE)
            val request = Request.Builder()
                .url("$baseUrl/api/file/visitsign")
                .header("os", "pc")
                .header("sign", sign)
                .post(requestBody)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Image signing request returned HTTP ${response.code}")
                val envelope = runCatching { Json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject }
                    .getOrNull()
                    ?: throw IOException("Invalid image signing response")
                if (envelope["code"]?.jsonPrimitiveOrNull()?.intOrNull != 200) {
                    throw IOException("Image signing service rejected the request")
                }
                val encryptedData = envelope["data"]?.jsonPrimitiveOrNull()?.contentOrNull
                    ?: throw IOException("Image signing response has no data")
                val decryptCipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                    init(Cipher.DECRYPT_MODE, encryptionKey, iv)
                }
                val decrypted = decryptCipher.doFinal(Base64.decode(encryptedData, Base64.DEFAULT))
                val signedData = runCatching {
                    Json.parseToJsonElement(String(decrypted, Charsets.UTF_8)).jsonObject
                }.getOrNull() ?: throw IOException("Invalid signed image data")
                val urls = signedData["data"]?.jsonArrayOrNull()
                    ?.mapNotNull { it.jsonPrimitiveOrNull()?.contentOrNull }
                    ?: throw IOException("Signed image list not found")
                if (urls.size != batch.size || urls.any { it.isBlank() }) {
                    throw IOException("Image signing service returned an incomplete list")
                }
                signedUrls.addAll(urls)
            }
        }

        return signedUrls
    }

    private fun configValue(html: String, name: String): String? = Regex("""${Regex.escape(name)}\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)

    private fun JsonElement?.jsonObjectOrNull(): JsonObject? = this as? JsonObject

    private fun JsonElement?.jsonArrayOrNull(): JsonArray? = this as? JsonArray

    private fun JsonElement?.jsonPrimitiveOrNull(): JsonPrimitive? = this as? JsonPrimitive

    private fun isJjaptoonHost(host: String): Boolean = JjaptoonHostRegex.matches(host)

    companion object {
        private const val DEFAULT_DOMAIN_NUMBER = "009"
        private const val DOMAIN_RESOLVER_VERSION = 1
        private const val PREF_DOMAIN_NUMBER = "jjaptoon_domain_number"
        private const val PREF_DOMAIN_RESOLVER_VERSION = "jjaptoon_domain_resolver_version"
        private const val PREF_POPULAR_URL = "custom_popular_url"
        private const val PREF_LATEST_URL = "custom_latest_url"
        private const val OFFICIAL_ADDRESS_URL = "https://xn--kd6b44m.live/"
        private const val DOMAIN_REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L
        private const val DOMAIN_REFRESH_FAILURE_RETRY_MS = 5 * 60 * 1000L
        private const val UNIX_SECONDS_CUTOFF = 100_000_000_000L
        private const val MAX_CHAPTER_PAGES = 2_000
        private const val SIGNING_BATCH_SIZE = 20
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val IMAGE_EXTENSIONS = setOf("avif", "bmp", "gif", "jpg", "jpeg", "png", "webp")
        private val JjaptoonHostRegex = Regex("""^(?:(?:www|prod)\.)?jjaptoon\d+\.com$""", RegexOption.IGNORE_CASE)
        private val PROD_DOMAIN_REGEX = Regex("""^prod\.jjaptoon(\d+)\.com$""", RegexOption.IGNORE_CASE)
        private val RAW_DOMAIN_REGEX = Regex("""https?://prod\.jjaptoon(\d+)\.com(?:/|["'\s<]|$)""", RegexOption.IGNORE_CASE)
        private val RELEASE_DAYS = setOf("월", "화", "수", "목", "금", "토", "일")
    }
}

internal class NuxtPayloadResolver(private val nodes: JsonArray) {
    private val cache = mutableMapOf<Int, JsonElement>()
    private val resolving = mutableSetOf<Int>()

    fun resolveReference(value: JsonElement?): JsonElement? {
        val index = (value as? JsonPrimitive)?.intOrNull ?: return null
        return resolve(index)
    }

    private fun resolve(index: Int): JsonElement {
        if (index !in nodes.indices) return JsonNull
        cache[index]?.let { return it }
        if (!resolving.add(index)) return JsonNull

        val value = nodes[index]
        val resolved = when (value) {
            is JsonObject -> JsonObject(value.mapValues { (_, child) -> resolveChild(child) })
            is JsonArray -> {
                val tag = (value.firstOrNull() as? JsonPrimitive)?.contentOrNull
                if (tag != null && tag in REACTIVE_TAGS && value.size > 1) {
                    resolveChild(value[1])
                } else {
                    JsonArray(value.map(::resolveChild))
                }
            }
            else -> value
        }

        resolving.remove(index)
        cache[index] = resolved
        return resolved
    }

    private fun resolveChild(value: JsonElement): JsonElement {
        val primitive = value as? JsonPrimitive ?: return value
        if (primitive.isString || primitive.booleanOrNull != null) return primitive
        val reference = primitive.intOrNull ?: return primitive
        return if (reference in nodes.indices) resolve(reference) else primitive
    }

    private companion object {
        val REACTIVE_TAGS = setOf("ShallowReactive", "Reactive", "ShallowRef", "Ref")
    }
}
