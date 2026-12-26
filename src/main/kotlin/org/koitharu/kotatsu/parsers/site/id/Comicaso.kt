package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("COMICASO", "Comicaso", "id")
internal class Comicaso(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.COMICASO, pageSize = 24, searchPageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("comicaso.co", "comicaso.one", "comicaso.cc")

	override val sourceLocale: Locale = Locale("id")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = false,
			isTagsExclusionSupported = false,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
		.set("Referer", "https://$domain/")
		.build()

	private var genresCache: Set<MangaTag>? = null
	private val genresMutex = Mutex()

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	private suspend fun fetchAvailableTags(): Set<MangaTag> = genresMutex.withLock {
		genresCache?.let { return@withLock it }
		val doc = webClient.httpGet("https://$domain/genres?scope=all").parseHtml()
		val tags = doc.select("a.genre-chip[href*=genre=]").mapNotNullTo(LinkedHashSet()) { a ->
			val key = a.attr("href")
				.substringAfter("genre=", "")
				.substringBefore('&')
				.trim()
				.takeIf { it.isNotEmpty() }
				?: return@mapNotNullTo null
			val title = a.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNullTo null
			MangaTag(key = key, title = title.toTitleCase(sourceLocale), source = source)
		}
		genresCache = tags
		tags
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = "https://$domain/browse".toHttpUrl().newBuilder()
			.addQueryParameter("scope", "all")
			.apply {
				filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("q", it) }
				filter.types.oneOrThrowIfMany()?.let { type ->
					when (type) {
						ContentType.MANGA -> addQueryParameter("type", "Manga")
						ContentType.MANHWA -> addQueryParameter("type", "Manhwa")
						ContentType.MANHUA -> addQueryParameter("type", "Manhua")
						else -> Unit
					}
				}
				filter.states.oneOrThrowIfMany()?.let { state ->
					when (state) {
						MangaState.ONGOING -> addQueryParameter("status", "Berjalan")
						MangaState.FINISHED -> addQueryParameter("status", "Tamat")
						MangaState.PAUSED -> addQueryParameter("status", "Hiatus")
						else -> Unit
					}
				}
				filter.tags.oneOrThrowIfMany()?.let { addQueryParameter("genre", it.key) }
				addQueryParameter("sort", if (order == SortOrder.NEWEST) "new" else "updated")
				if (page > 1) addQueryParameter("page", page.toString())
			}.build()
		val doc = webClient.httpGet(url).parseHtml()
		return doc.select("div.home-grid div.home-grid-item").mapNotNull { it.toManga() }
	}

	private fun Element.toManga(): Manga? {
		val card = selectFirst("a.card[href*=/manga/]") ?: return null
		val path = card.attrAsRelativeUrlOrNull("href") ?: return null
		val title = card.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
			?: card.selectFirst("img")?.attr("alt")?.removeSuffix(" sampul")?.trim()?.takeIf { it.isNotEmpty() }
			?: return null
		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			coverUrl = card.selectFirst("img")?.attrAsAbsoluteUrlOrNull("src"),
			rating = RATING_UNKNOWN,
			contentRating = null,
			tags = emptySet(),
			state = parseState(card.selectFirst("span.type")?.text()),
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val url = manga.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(url).parseHtml()
		val info = doc.selectFirst("div.detail-copy") ?: doc
		val title = info.selectFirst("h1#manga-title")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: manga.title
		val alt = info.selectFirst("p.detail-alternative")?.text()?.trim()?.takeIf { it.isNotEmpty() }
		val capsules = info.select(".detail-capsules span").map { it.text().trim() }
		val state = capsules.firstNotNullOfOrNull { parseState(it) }
			?: parseState(info.selectFirst(".detail-capsules span:last-child")?.text())
		val authors = info.select("div.detail-facts dl > div").firstOrNull { row ->
			row.selectFirst("dt")?.text()?.trim()?.equals("Author", ignoreCase = true) == true
		}?.select("dd a.detail-credit-link")?.mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }?.toSet().orEmpty()
		val tags = doc.select("div.tags.detail-genres a[href*=genre=]").mapNotNullTo(LinkedHashSet()) { a ->
			val name = a.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNullTo null
			MangaTag(
				key = a.attr("href").substringAfter("genre=", name).substringBefore('&').trim(),
				title = name.toTitleCase(sourceLocale),
				source = source,
			)
		}
		val description = doc.select("section.detail-synopsis p.synopsis, section.detail-synopsis p")
			.mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
			.joinToString("\n\n")
			.takeIf { it.isNotEmpty() }
			?: manga.description
		val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply { isLenient = false }
		val chapters = doc.select("div.detail-chapter-list a.detail-chapter-row[href]").mapChapters(reversed = true) { index, a ->
			val path = a.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
			val label = a.selectFirst("strong")?.text()?.trim()?.takeIf { it.isNotEmpty() }
				?: a.selectFirst("span.detail-chapter-copy")?.text()?.trim()
			val number = label?.let { CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull() }
				?: (index + 1f)
			MangaChapter(
				id = generateUid(path),
				title = label,
				number = number,
				volume = 0,
				url = path,
				scanlator = null,
				uploadDate = dateFormat.parseSafe(a.selectFirst("time")?.attr("datetime")),
				branch = null,
				source = source,
			)
		}
		return manga.copy(
			title = title,
			altTitles = setOfNotNull(alt?.takeUnless { it.equals(title, ignoreCase = true) }),
			coverUrl = doc.selectFirst("div.detail-cover img")?.attrAsAbsoluteUrlOrNull("src") ?: manga.coverUrl,
			authors = authors.ifEmpty { manga.authors },
			description = description,
			tags = tags.ifEmpty { manga.tags },
			state = state ?: manga.state,
			chapters = chapters,
		)
	}

	/**
	 * The reader only serves pages to a signed in session: while logged out `/read/<slug>/<id>`
	 * redirects to `/login?adult_content=1`. There is no anonymous page source, so this reports
	 * the login requirement instead of a silent empty list.
	 */
	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val url = chapter.url.toAbsoluteUrl(domain)
		val doc = runCatching { webClient.httpGet(url).parseHtml() }.getOrNull()
		val loginWall = doc == null ||
			doc.selectFirst("meta[name=reader-authenticated][content=0]") != null ||
			doc.selectFirst("form[action=/login]") != null
		if (loginWall) {
			throw AuthRequiredException(source)
		}
		val images = doc.select("div.reader-page img, img.reader-page-image, img.mjv2-page-image")
		if (images.isEmpty()) {
			throw ParseException("Comicaso: halaman chapter tidak ditemukan", url)
		}
		return images.mapNotNull { img ->
			val src = img.src() ?: return@mapNotNull null
			MangaPage(id = generateUid(src), url = src, preview = null, source = source)
		}
	}

	private fun parseState(value: String?): MangaState? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"berjalan", "ongoing", "on-going" -> MangaState.ONGOING
		"tamat", "completed", "complete", "end", "ended" -> MangaState.FINISHED
		"hiatus" -> MangaState.PAUSED
		else -> null
	}

	private companion object {
		val CHAPTER_NUMBER = Regex("""(\d+(?:[.,]\d+)?)""")
	}
}
