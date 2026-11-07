package eu.kanade.tachiyomi.extension.en.batcavecollections

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

@Source
abstract class BatCaveCollections : KeiSource() {

    // Use client to sync cookies with WebView and intercept the DLE Guard redirect.
    override fun OkHttpClient.Builder.configureClient() = apply {
        addInterceptor(DleGuardResolver.interceptor(baseUrl))
    }

    // ===================== Popular / Latest / Search =====================
    // The whole source is community folders ("reading guides").
    override suspend fun getPopularManga(page: Int): MangasPage = fetchGuides(page, null)

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchGuides(page, null)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = fetchGuides(page, query.trim().takeIf { it.isNotEmpty() })

    private suspend fun fetchGuides(page: Int, query: String?): MangasPage {
        // The site's search box needs at least 2 characters
        if (query != null && query.length < 2) return MangasPage(emptyList(), false)

        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("folder")
            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
            }
            addPathSegment("")
            if (query != null) addQueryParameter("q", query)
        }.build()

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()

        val entries = document.select(".folder-static .folder-tile").mapNotNull { tile ->
            val link = tile.selectFirst("a.folder-tile__link") ?: return@mapNotNull null
            val name = tile.selectFirst(".folder-tile__title")?.text()
            if (name.isNullOrBlank()) return@mapNotNull null

            SManga.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = name
                thumbnail_url = tile.selectFirst("img.folder-tile__poster")?.absUrl("src")
                // meta looks like "1535 titles · username"
                author = tile.selectFirst(".folder-tile__meta")?.text()
                    ?.substringAfter("\u00B7", "")?.trim()?.takeIf { it.isNotEmpty() }
            }
        }

        val totalPages = document.selectFirst("[data-pages]")?.attr("data-pages")?.toIntOrNull()
        val hasNextPage = if (totalPages != null) {
            page < totalPages
        } else {
            document.selectFirst("div.pagination__pages")?.children()?.last()?.tagName() == "a"
        }

        return MangasPage(entries, hasNextPage)
    }

    // ============================== Details ==============================
    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        if (url.pathSegments.firstOrNull() != "folder") return null
        if (url.pathSegments.getOrNull(1).isNullOrBlank()) return null
        return parseGuideDetails(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val doc = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(parseGuideDetails(doc), parseGuideChapters(doc))
    }

    private fun parseGuideDetails(doc: Document): SManga = SManga.create().apply {
        setUrlWithoutDomain(doc.location())
        title = doc.selectFirst("h1.sect__title")!!.text()
        thumbnail_url = doc.selectFirst("meta[property='og:image']")?.attr("content")
        author = doc.selectFirst(".folder-static a[href^='/user/']")?.text()

        description = buildString {
            append("Reading guide with ${doc.select(".folder-item").size} issues")
            doc.selectFirst("[data-folder-descr]")?.attr("data-folder-descr")
                ?.replace("/---/", "\n")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let {
                    appendLine()
                    appendLine()
                    append(it)
                }
        }

        genre = "Comic, Reading guide"
        status = SManga.UNKNOWN
    }

    private fun parseGuideChapters(doc: Document): List<SChapter> {
        val items = doc.select(".folder-item > a[href]").distinctBy { it.attr("href") }
        return items.mapIndexed { index, a ->
            SChapter.create().apply {
                url = a.attr("href").substringBefore("?")
                name = a.selectFirst(".poster__title")?.text()?.takeIf { it.isNotBlank() }
                    ?: "Issue ${index + 1}"
                chapter_number = (index + 1).toFloat()
            }
        }.reversed() // Mihon lists newest first, so issue 1 sits at the bottom, ready to read first
    }

    // =============================== Pages ===============================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val (newsId, rawId) = chapter.url.substringAfter("reader/").split("/", limit = 2)
        val id = intRegex.find(rawId)?.value ?: rawId
        val body = ChapterRequestBody(
            newsId = newsId,
            chapterId = id,
        ).toJsonRequestBody()

        val response = client.post("$baseUrl/engine/ajax/controller.php?mod=api&action=reader/getChapterData", Fetch.XHR, body)
        val data = response.parseAs<ChapterApiResponse>().data
        return data.images.mapIndexed { idx, img ->
            val imageUrl = if (img.startsWith("http")) img.trim() else baseUrl + img.trim()
            Page(idx, imageUrl = imageUrl)
        }
    }

    // ============================== Filters ==============================
    override fun getFilterList(data: JsonElement?): FilterList = FilterList()

    companion object {
        private val intRegex = Regex("""^\d+""")
    }
}
