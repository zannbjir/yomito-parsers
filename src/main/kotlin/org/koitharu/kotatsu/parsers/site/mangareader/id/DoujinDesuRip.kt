package org.koitharu.kotatsu.parsers.site.mangareader.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("DOUJINDESURIP", "DoujinDesu.click", "id", ContentType.HENTAI)
internal class DoujinDesuRip(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.DOUJINDESURIP, 24) {

    override val configKeyDomain = ConfigKey.Domain("doujindesu.run", "doujindesuid.cfd")
    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC, SortOrder.POPULARITY,
    )
    override val filterCapabilities get() = MangaListFilterCapabilities(
        isSearchSupported = true, isSearchWithFiltersSupported = true, isMultipleTagsSupported = true,
    )
    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val doc = webClient.httpGet("https://$domain/explore").parseHtml()
        val tags = doc.select("form.filter input[name=genre]").mapNotNullTo(LinkedHashSet()) { input ->
            val key = input.attr("value").takeIf { it.isNotBlank() } ?: return@mapNotNullTo null
            val title = input.parent()?.text()?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNullTo null
            MangaTag(title = title, key = key, source = source)
        }
        return MangaListFilterOptions(availableTags = tags)
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val sort = when (order) {
            SortOrder.NEWEST -> "new"
            SortOrder.ALPHABETICAL -> "title"
            SortOrder.ALPHABETICAL_DESC -> "za"
            SortOrder.POPULARITY -> "views"
            else -> "update"
        }
        val url = "https://$domain/explore".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("sort", sort)
            .apply {
                filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("q", it) }
                filter.tags.forEach { addQueryParameter("genre", it.key) }
            }.build()
        return webClient.httpGet(url).parseHtml().select("article.card").mapNotNull { card ->
            val a = card.selectFirst("h3 a[href]") ?: return@mapNotNull null
            val path = a.attrAsRelativeUrl("href")
            val title = a.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val cover = card.selectFirst("a.cover img")?.absUrl("src")?.takeIf { it.isNotEmpty() }
            Manga(
                id = generateUid(path), url = path, publicUrl = "https://$domain$path", title = title,
                altTitles = emptySet(), coverUrl = cover, tags = emptySet(), state = null,
                authors = emptySet(), rating = RATING_UNKNOWN, contentRating = null, source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet("https://$domain${manga.url}").parseHtml()
        val rows = doc.select(".info dl.rows > div")
        fun row(label: String): Element? = rows.firstOrNull { it.selectFirst("dt")?.text()?.trim()?.equals(label, true) == true }
        val tags = row("Genre")?.select("a[href]")?.mapTo(LinkedHashSet()) {
            MangaTag(title = it.text(), key = it.attr("href").substringAfterLast('/'), source = source)
        }.orEmpty()
        val authors = row("Penulis")?.select("a")?.map { it.text().trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val cover = doc.selectFirst("main img")?.absUrl("src")?.takeIf { it.isNotEmpty() } ?: manga.coverUrl
        val state = when (row("Status")?.selectFirst("dd")?.text()?.trim()?.lowercase(Locale.ROOT)) {
            "ongoing" -> MangaState.ONGOING
            "completed" -> MangaState.FINISHED
            "hiatus" -> MangaState.PAUSED
            else -> null
        }
        val chapters = doc.select(".chapter-list a[data-chapter][href]").map { a ->
            val path = a.attrAsRelativeUrl("href")
            val raw = a.attr("data-chapter")
            MangaChapter(
                id = generateUid(path), title = a.selectFirst(".what b")?.text() ?: "Chapter $raw",
                number = Regex("[0-9]+(?:\\.[0-9]+)?").find(raw)?.value?.toFloatOrNull() ?: 0f,
                volume = 0, url = path, scanlator = null, uploadDate = 0L, branch = null, source = source,
            )
        }.distinctBy { it.url }.sortedBy { it.number }
        return manga.copy(
            title = doc.selectFirst("main h1")?.text()?.takeIf { it.isNotEmpty() } ?: manga.title,
            altTitles = doc.selectFirst(".side-body .alt")?.text()?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty(),
            coverUrl = cover, largeCoverUrl = cover, authors = authors.ifEmpty { manga.authors },
            description = doc.selectFirst("p.synopsis")?.text()?.takeIf { it.isNotEmpty() } ?: manga.description,
            tags = tags.ifEmpty { manga.tags }, state = state ?: manga.state, chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet("https://$domain${chapter.url}").parseHtml()
        return doc.select("main img[data-page][src]").mapIndexedNotNull { index, img ->
            val url = img.absUrl("src").takeIf { it.isNotEmpty() } ?: return@mapIndexedNotNull null
            MangaPage(id = generateUid("${chapter.url}#$index"), url = url, preview = null, source = source)
        }
    }
}
