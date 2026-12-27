package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("WURMZ", "Wurmz", "id")
internal class Wurmz(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.WURMZ, pageSize = 30) {

	override val configKeyDomain = ConfigKey.Domain("wurmz.net")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = false,
		)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val tags = runCatching {
			val xml = webClient.httpGet("https://$domain/sitemap.xml").parseRaw()
			val genres = LinkedHashMap<String, MangaTag>()
			for (m in SITEMAP_GENRE.findAll(xml)) {
				val raw = m.groupValues[1].trim().trimEnd('/').substringAfterLast('/')
				val name = raw.urlDecode().trim().nullIfEmpty() ?: continue
				val key = name.lowercase(Locale.ROOT)
				if (!genres.containsKey(key)) {
					genres[key] = MangaTag(title = name, key = name, source = source)
				}
			}
			genres.values.toCollection(LinkedHashSet())
		}.getOrDefault(emptySet())
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED, MangaState.ABANDONED),
			availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val tag = filter.tags.oneOrThrowIfMany()
		val doc = if (query.isEmpty() && tag != null) {
			loadGenre(tag.key, page)
		} else {
			loadList(page, order, filter, query)
		}
		return doc.select("article.comic-card").mapNotNull { it.toManga() }
	}

	private suspend fun loadList(page: Int, order: SortOrder, filter: MangaListFilter, query: String): Document {
		val url = "https://$domain/semua-komik".toHttpUrl().newBuilder()
			.apply {
				if (query.isNotEmpty()) addQueryParameter("q", query)
				filter.types.oneOrThrowIfMany()?.let { type ->
					when (type) {
						ContentType.MANGA -> addQueryParameter("type", "manga")
						ContentType.MANHWA -> addQueryParameter("type", "manhwa")
						ContentType.MANHUA -> addQueryParameter("type", "manhua")
						else -> Unit
					}
				}
				filter.states.oneOrThrowIfMany()?.let { state ->
					when (state) {
						MangaState.ONGOING -> addQueryParameter("status", "ongoing")
						MangaState.FINISHED -> addQueryParameter("status", "tamat")
						MangaState.PAUSED -> addQueryParameter("status", "hiatus")
						MangaState.ABANDONED -> addQueryParameter("status", "drop")
						else -> Unit
					}
				}
				addQueryParameter(
					"sort",
					when (order) {
						SortOrder.NEWEST -> "new"
						SortOrder.POPULARITY -> "popular_all"
						else -> "update"
					},
				)
				addQueryParameter("page", page.toString())
			}.build()
		return webClient.httpGet(url).parseHtml()
	}

	private suspend fun loadGenre(name: String, page: Int): Document {
		val url = "https://$domain".toHttpUrl().newBuilder()
			.addPathSegment("genre")
			.addPathSegment(name)
			.addQueryParameter("page", page.toString())
			.build()
		return webClient.httpGet(url).parseHtml()
	}

	private fun Element.toManga(): Manga? {
		val link = selectFirst("a[href^=/detail/][aria-label]")
			?: selectFirst("a[href^=/detail/]")
			?: return null
		val path = link.attrAsRelativeUrlOrNull("href")?.substringBefore('?') ?: return null
		val title = selectFirst("h2.comic-title")?.text()?.trim()?.nullIfEmpty()
			?: link.attr("aria-label").trim().nullIfEmpty()
			?: return null
		val cover = selectFirst("img[src^=/covers/]")?.attrAsAbsoluteUrlOrNull("src")
			?: selectFirst("img")?.attrAsAbsoluteUrlOrNull("src")
		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			coverUrl = cover,
			rating = RATING_UNKNOWN,
			contentRating = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("h1")?.text()?.trim()?.removeSuffix(" Bahasa Indonesia")?.trim()?.nullIfEmpty()
			?: manga.title
		val alt = doc.selectFirst("p.text-sm.text-faint.mt-1")?.text()?.trim()?.nullIfEmpty()
		val authorText = doc.selectFirst("p.text-xs.text-muted.mt-2.5")?.text()?.trim().orEmpty()
		val author = authorText
			.substringAfter("Oleh", "")
			.substringBefore('·')
			.trim()
			.nullIfEmpty()
		val cover = doc.selectFirst(".cover-frame img[src]")?.attrAsAbsoluteUrlOrNull("src") ?: manga.coverUrl
		val tags = doc.select("a.chip[href^=/genre/]").mapNotNullTo(LinkedHashSet()) { a ->
			val name = a.text().trim().nullIfEmpty() ?: return@mapNotNullTo null
			MangaTag(title = name, key = name, source = source)
		}
		val synopsis = doc.select("h3:contains(Sinopsis) + p").joinToString("\n") { it.text().trim() }
			.trim().nullIfEmpty() ?: manga.description
		val chapters = doc.select("a.chap-cell[href*=/chapter/]").mapChapters(reversed = true) { _, a ->
			val path = a.attrAsRelativeUrlOrNull("href")?.substringBefore('?') ?: return@mapChapters null
			val rawTitle = a.attr("title").trim().nullIfEmpty()
				?: a.text().trim().nullIfEmpty()
			val number = rawTitle?.let { CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull() } ?: 0f
			MangaChapter(
				id = generateUid(path),
				title = rawTitle,
				number = number,
				volume = 0,
				url = path,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			)
		}
		return manga.copy(
			title = title,
			altTitles = setOfNotNull(alt?.takeUnless { it.equals(title, ignoreCase = true) }),
			coverUrl = cover,
			authors = setOfNotNull(author).ifEmpty { manga.authors },
			description = synopsis,
			tags = tags.ifEmpty { manga.tags },
			state = parseState(doc.selectFirst(".status-badge")?.text()) ?: manga.state,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val chapterUrl = chapter.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(chapterUrl).parseHtml()
		return doc.select("img.reader-image").mapNotNull { img ->
			val src = img.attrAsAbsoluteUrlOrNull("src")
				?: img.attrAsAbsoluteUrlOrNull("data-src")
				?: return@mapNotNull null
			MangaPage(
				id = generateUid(src),
				url = src,
				preview = null,
				source = source,
			)
		}
	}

	private fun parseState(value: String?): MangaState? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing", "berjalan" -> MangaState.ONGOING
		"tamat", "completed", "complete", "end", "ended", "finished" -> MangaState.FINISHED
		"hiatus", "paused" -> MangaState.PAUSED
		"drop", "dropped", "abandoned", "canceled", "cancelled" -> MangaState.ABANDONED
		else -> null
	}

	private companion object {
		val CHAPTER_NUMBER = Regex("""(\d+(?:\.\d+)?)""")
		val SITEMAP_GENRE = Regex("""<loc>\s*(https?://[^<\s]+/genre/[^<\s]+)\s*</loc>""")
	}
}
