package eu.kanade.tachiyomi.extension.en.batcavecollections

import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val text = query.trim().takeIf { it.isNotEmpty() }
        val creator = filters.firstInstanceOrNull<CreatorFilter>()?.state?.trim()?.takeIf { it.isNotEmpty() }
        return if (creator != null) fetchGuidesByCreator(text, creator) else fetchGuides(page, text)
    }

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

    // ============================ Creator filter ============================

    private suspend fun fetchGuidesByCreator(query: String?, creator: String): MangasPage {
        if (query != null && query.length < 2) {
            return MangasPage(emptyList(), false)
        }

        val all = scanGuides(query)

        val matches = all
            .filter { it.author?.contains(creator, ignoreCase = true) == true }
            .distinctBy { it.url }

        return MangasPage(matches, false)
    }

    // Walks every page using fetchGuides, a few pages at a time, until the site says there are no more
    private suspend fun scanGuides(query: String?): List<SManga> {
        val first = fetchGuides(1, query)
        val all = first.mangas.toMutableList()
        var hasNext = first.hasNextPage
        var page = 2

        while (hasNext) {
            val batch = (page until page + SCAN_CONCURRENCY).toList()
            val results = coroutineScope {
                batch.map { p -> async { runCatching { fetchGuides(p, query) }.getOrNull() } }.awaitAll()
            }
            for (result in results) {
                if (result == null) {
                    hasNext = false
                    break
                }
                all += result.mangas
                hasNext = result.hasNextPage
                if (!hasNext) break
            }
            page += SCAN_CONCURRENCY
        }
        return all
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
        val firstDoc = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()

        val totalPages = firstDoc.select("div.pagination__pages a[href]")
            .mapNotNull { it.text().toIntOrNull() }
            .maxOrNull() ?: 1

        val allItems = firstDoc.select(".folder-item > a[href]").toMutableList()

        for (page in 2..totalPages) {
            val pageUrl = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("folder")
                .addPathSegment(manga.url.substringAfter("/folder/").substringBefore("/"))
                .addPathSegment("page")
                .addPathSegment(page.toString())
                .addPathSegment("")
                .build()

            val pageDoc = client.get(pageUrl, Fetch.DOCUMENT).asJsoup()
            allItems.addAll(pageDoc.select(".folder-item > a[href]"))
        }

        val allChapters = allItems
            .distinctBy { it.attr("href") }
            .mapIndexed { index, a ->
                SChapter.create().apply {
                    url = a.attr("href").substringBefore("?")
                    name = a.selectFirst(".poster__title")?.text()?.takeIf { it.isNotBlank() }
                        ?: "Issue ${index + 1}"
                    chapter_number = (index + 1).toFloat()
                }
            }.reversed()

        return SMangaUpdate(parseGuideDetails(firstDoc), allChapters)
    }
    private fun parseGuideDetails(doc: Document): SManga = SManga.create().apply {
        setUrlWithoutDomain(doc.location())
        title = doc.selectFirst("h1.sect__title")!!.text()
        thumbnail_url = doc.selectFirst("meta[property='og:image']")?.attr("content")
        author = doc.selectFirst(".folder-static a[href^='/user/']")?.text()
        description = parseGuideDescription(doc)
        genre = "Comic, Collection"
        status = SManga.UNKNOWN
    }

    private fun parseGuideDescription(doc: Document): String? {
        val fromPage = doc.selectFirst(".folder__descr")?.text()

        val fromData = doc.selectFirst("script:containsData(window.__FOLDERDATA__)")?.data()?.let { script ->
            runCatching {
                script
                    .substringAfter("window.__FOLDERDATA__ = ")
                    .substringBeforeLast(";")
                    .trim()
                    .parseAs<JsonObject>()["folder"]
                    ?.jsonObject?.get("descr")
                    ?.jsonPrimitive?.contentOrNull
            }.getOrNull()
        }

        val fromButton = doc.selectFirst("[data-folder-descr]")?.attr("data-folder-descr")

        return listOf(fromPage, fromData, fromButton)
            .firstOrNull { !it.isNullOrBlank() }
            ?.replace("/---/", "\n")
            ?.trim()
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
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Creator scans every guide, so the first search can take up to a minute"),
        CreatorFilter(),
    )

    companion object {
        private val intRegex = Regex("""^\d+""")
        private const val SCAN_CONCURRENCY = 3
    }
}
