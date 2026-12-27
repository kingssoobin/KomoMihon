package eu.kanade.tachiyomi.extension.es.komascanses

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class KomaScans : KeiSource() {
    override val supportsLatest = true

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        parseMangaList(client.get("$baseUrl/es/browse?page=$page", Fetch.DOCUMENT).asJsoup())

    override suspend fun getLatestMangaList(page: Int): MangasPage =
        parseMangaList(client.get("$baseUrl/es/latest?page=$page", Fetch.DOCUMENT).asJsoup())

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val url = "$baseUrl/es/browse".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("page", page.toString())
            .build()
        return parseMangaList(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        val updatedManga = if (fetchDetails) parseMangaDetails(document, manga.url) else manga
        val updatedChapters = if (fetchChapters) {
            val seriesUrl = getMangaUrl(manga).toHttpUrl()
            val seriesSlug = Regex("/es/series/([^/?#]+)")
                .find(seriesUrl.encodedPath)?.groupValues?.get(1)
                ?: seriesUrl.pathSegments.lastOrNull { it.isNotBlank() }.orEmpty()
            val paginationUrls = document.select("a[href*='chapters=']")
                .map { it.absUrl("href") }
                .filter { it.isNotBlank() && it.toHttpUrl().encodedPath == seriesUrl.encodedPath }
                .distinct()
            val pageCount = Regex("(?i)page\\s+\\d+\\s+of\\s+(\\d+)")
                .find(document.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 1
            val pageUrls = if (paginationUrls.isNotEmpty()) {
                paginationUrls
            } else {
                (2..pageCount).map { page ->
                    seriesUrl.newBuilder().setQueryParameter("chapters", page.toString()).build().toString()
                }
            }
            val chapterDocuments = pageUrls.map { url ->
                client.get(url, Fetch.DOCUMENT).asJsoup()
            }
            (listOf(document) + chapterDocuments)
                .flatMap { page -> parseChapters(page, seriesSlug) }
                .distinctBy { it.url }
                .sortedByDescending { it.number ?: Double.NEGATIVE_INFINITY }
        } else {
            chapters
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val requestedUrl = getChapterUrl(chapter)
        val requestedPath = requestedUrl.toHttpUrl().encodedPath
        // Never let a chapter from another locale silently reach the reader.
        val chapterUrl = when {
            requestedPath.startsWith("/es/read/") -> requestedUrl
            Regex("^/(en|ar|de|fr|id|pt|tr)/read/").containsMatchIn(requestedPath) ->
                requestedUrl.replaceFirst(Regex("^/(en|ar|de|fr|id|pt|tr)/read/"), "/es/read/")
            else -> return emptyList()
        }

        val document = client.get(chapterUrl, Fetch.DOCUMENT).asJsoup()
        val chapterPath = chapterUrl.toHttpUrl().encodedPath
        if (!chapterPath.startsWith("/es/read/")) return emptyList()

        // KOMA lazy-loads reader images. Prefer the real lazy URL over a
        // possible placeholder in src, and keep only chapter-page assets.
        val images = document.select(
            "main img, article img, img[src*='/chapters/'], img[data-src*='/chapters/'], img[data-original*='/chapters/'], img[data-lazy-src*='/chapters/']",
        ).distinct()

        val pageUrls = images.mapNotNull { image ->
            val candidates = listOf(
                image.attr("data-src"),
                image.attr("data-original"),
                image.attr("data-lazy-src"),
                image.attr("src"),
                image.attr("data-srcset").substringBefore(',').substringBefore(' '),
                image.attr("srcset").substringBefore(',').substringBefore(' '),
            )
            candidates.firstNotNullOfOrNull { candidate ->
                candidate.trim().takeIf { it.startsWith("http") || it.startsWith("/") }
                    ?.let { image.absUrl(if (it == image.attr("src")) "src" else "data-src").takeIf(String::isNotBlank) ?: it }
            }?.let { url ->
                when {
                    url.startsWith("http") -> url
                    else -> image.baseUri().toHttpUrl().resolve(url)?.toString()
                }
            }?.takeIf { it.contains("/chapters/") }
        }.distinct()

        return pageUrls.mapIndexed { index, url -> Page(index, chapterUrl, url) }
    }

    private fun parseMangaList(document: Document): MangasPage {
        val mangas = document.select("a[href*='/es/series/']")
            .mapNotNull(::parseMangaCard)
            .distinctBy { it.url }
        val hasNext = document.selectFirst(
            "a[rel=next], a[aria-label*=Siguiente], a[href*='page=']",
        ) != null
        return MangasPage(mangas, hasNext)
    }

    private fun parseMangaCard(link: Element): SManga? {
        val href = link.attr("href").takeIf { it.contains("/es/series/") } ?: return null
        val image = link.selectFirst("img")
        val title = link.selectFirst("h1, h2, h3, h4, [class*=title]")?.text()
            ?.takeIf { it.isNotBlank() }
            ?: image?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: link.attr("title").takeIf { it.isNotBlank() }
            ?: link.text().takeIf { it.isNotBlank() }
            ?: return null

        return SManga.create().apply {
            setUrlWithoutDomain(href)
            this.title = title.trim()
            thumbnailUrl = image?.let {
                it.attr("abs:src").ifBlank { it.attr("abs:data-src") }
            }?.takeIf { it.startsWith("http") }
        }
    }

    private fun parseMangaDetails(document: Document, path: String): SManga {
        val title = document.selectFirst("main h1, article h1, h1")?.text()
            ?.takeIf { it.isNotBlank() }
            ?: document.title().substringBefore("|").substringBefore("–").trim()
        val description = document.selectFirst("meta[name=description]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: document.select("main p, article p").joinToString("\n") { it.text() }
        val cover = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst("main img, article img")?.attr("abs:src")
        val genres = document.select("a[href*='genre'], a[href*='genero']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val statusText = document.text()
        return SManga.create().apply {
            setUrlWithoutDomain(path)
            this.title = title
            this.description = description
            thumbnailUrl = cover?.takeIf { it.startsWith("http") }
            this.genres = genres
            status = when {
                statusText.contains("finalizado", true) || statusText.contains("completado", true) -> SManga.Status.COMPLETED
                statusText.contains("en emisión", true) || statusText.contains("en curso", true) -> SManga.Status.ONGOING
                else -> SManga.Status.UNKNOWN
            }
        }
    }

    private fun parseChapters(document: Document, seriesSlug: String): List<SChapter> =
        document.select("a[href*='/es/read/']")
            .filter { link ->
                val pathAfterRead = link.attr("href").substringAfter("/es/read/", "")
                    .substringBefore('?').substringBefore('#')
                pathAfterRead.startsWith("$seriesSlug/")
            }
            .mapNotNull { link ->
                val href = link.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = link.text().trim().ifBlank { link.attr("title").trim() }
                if (name.isBlank()) return@mapNotNull null
                SChapter.create().apply {
                    setUrlWithoutDomain(href)
                    this.name = name
                    number = Regex(
                        "(?i)(?:cap[ií]tulo|cap|ch\\.?)[^0-9]*(\\d+(?:\\.\\d+)?)",
                    ).find(name)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                }
            }.distinctBy { it.url }.sortedByDescending { it.number ?: Double.NEGATIVE_INFINITY }
}
