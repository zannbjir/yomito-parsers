package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.toJSONObjectOrNull
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("MANHWADESU", "ManhwaDesu", "id", ContentType.HENTAI)
internal class Manhwadesu(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MANHWADESU, pageSize = 10, searchPageSize = 10) {

	override val configKeyDomain = ConfigKey.Domain("manhwadesu.email")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.POPULARITY,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isMultipleTagsSupported = false,
		)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val doc = webClient.httpGet("https://$domain/").parseHtml()
		val tags = doc.select("a.md-tag.md-tag-ghost[href]").mapNotNullTo(LinkedHashSet()) { a ->
			val slug = a.genreSlug() ?: return@mapNotNullTo null
			val title = a.text().trim().nullIfEmpty() ?: return@mapNotNullTo null
			MangaTag(title = title, key = slug, source = source)
		}
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
			availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		if (query.isNotEmpty()) {
			return loadSearch(page, query)
		}
		// The site lists 20 cards per page; the parser exposes half of them per page.
		val sitePage = (page + 1) / 2
		val slug = filter.tags.oneOrThrowIfMany()?.key
		val doc = if (slug != null) {
			loadGenre(slug, sitePage)
		} else {
			loadList(sitePage, order, filter)
		}
		val items = doc.select("article.md-card[data-id]").mapNotNull { it.toManga() }
		val half = (page - 1) % 2
		return items.chunked(pageSize).getOrNull(half).orEmpty()
	}

	private suspend fun loadList(sitePage: Int, order: SortOrder, filter: MangaListFilter): Document {
		val url = "https://$domain/komik/".toHttpUrl().newBuilder()
			.addQueryParameter("page", sitePage.toString())
			.addQueryParameter(
				"order",
				when (order) {
					SortOrder.NEWEST -> "latest"
					SortOrder.ALPHABETICAL -> "title"
					SortOrder.POPULARITY -> "popular"
					else -> "update"
				},
			)
			.apply {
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
						MangaState.FINISHED -> addQueryParameter("status", "completed")
						else -> Unit
					}
				}
			}.build()
		return webClient.httpGet(url).parseHtml()
	}

	private suspend fun loadSearch(page: Int, query: String): List<Manga> {
		val path = if (page > 1) "/page/$page/" else "/"
		val url = "https://$domain$path".toHttpUrl().newBuilder()
			.addQueryParameter("s", query)
			.build()
		return webClient.httpGet(url).parseHtml()
			.select("article.md-card[data-id]")
			.mapNotNull { it.toManga() }
	}

	private suspend fun loadGenre(slug: String, sitePage: Int): Document {
		val path = if (sitePage > 1) {
			"/genres/$slug/page/$sitePage/"
		} else {
			"/genres/$slug/"
		}
		return webClient.httpGet("https://$domain$path").parseHtml()
	}

	private fun Element.toManga(): Manga? {
		val link = selectFirst("a.md-card-title[href]") ?: selectFirst("a[href]") ?: return null
		val path = link.attrAsRelativeUrlOrNull("href") ?: return null
		val title = link.text().trim().nullIfEmpty()
			?: selectFirst("a.md-card-cover img")?.attr("alt")?.trim()?.nullIfEmpty()
			?: return null
		val cover = selectFirst("a.md-card-cover img")?.let { img ->
			img.attrAsAbsoluteUrlOrNull("src")
				?: img.attrAsAbsoluteUrlOrNull("data-src")
				?: img.attrAsAbsoluteUrlOrNull("data-lazy-src")
		} ?: selectFirst("img")?.src()
		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			coverUrl = cover,
			rating = parseRating(selectFirst(".md-rate")?.text()),
			contentRating = sourceContentRating,
			tags = emptySet(),
			state = parseState(selectFirst(".md-badge")?.text()),
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("h1.md-sh-title")?.text()?.trim()?.nullIfEmpty() ?: manga.title
		val cover = doc.selectFirst(".md-sh-cover img")?.let { img ->
			img.attrAsAbsoluteUrlOrNull("data-lazy-src")
				?: img.attrAsAbsoluteUrlOrNull("data-src")
				?: img.attrAsAbsoluteUrlOrNull("src")
		} ?: manga.coverUrl
		val authors = doc.select(".md-sh-by strong").mapNotNullTo(LinkedHashSet()) {
			it.text().trim().nullIfEmpty()
		}
		val tags = doc.select(".md-sh-genres a.md-chip[href]").mapNotNullTo(LinkedHashSet()) { a ->
			val slug = a.genreSlug() ?: return@mapNotNullTo null
			val name = a.text().trim().nullIfEmpty() ?: slug
			MangaTag(title = name, key = slug, source = source)
		}
		val rating = parseRating(doc.selectFirst(".md-pill-rate")?.text())
			.takeIf { it != RATING_UNKNOWN } ?: manga.rating
		val chapters = doc.select(".eplister.md-chbox ul.md-chlist li a[href]").mapChapters(reversed = true) { _, a ->
			val path = a.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
			val rawTitle = a.selectFirst(".chapternum")?.text()?.trim()?.nullIfEmpty()
				?: a.text().trim().nullIfEmpty()
			val number = rawTitle?.let { CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull() } ?: 0f
			MangaChapter(
				id = generateUid(path),
				title = rawTitle,
				number = number,
				volume = 0,
				url = path,
				scanlator = null,
				uploadDate = parseIsoDate(a.selectFirst("time.chapterdate")?.attr("datetime")),
				branch = null,
				source = source,
			)
		}
		return manga.copy(
			title = title,
			coverUrl = cover,
			authors = authors.ifEmpty { manga.authors },
			description = doc.selectFirst(".md-sh-syn")?.text()?.trim()?.nullIfEmpty() ?: manga.description,
			tags = tags.ifEmpty { manga.tags },
			state = parseState(doc.selectFirst(".md-pill-st")?.text()) ?: manga.state,
			rating = rating,
			contentRating = sourceContentRating,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val chapterUrl = chapter.url.toAbsoluteUrl(domain)
		val doc = webClient.httpGet(chapterUrl).parseHtml()
		val raw = doc.selectFirst("script#md-reader-json")?.data()?.trim()?.nullIfEmpty() ?: return emptyList()
		val json = raw.toJSONObjectOrNull() ?: return emptyList()
		val images = json.optJSONArray("sources")?.optJSONObject(0)?.optJSONArray("images")
			?: return emptyList()
		val pages = ArrayList<MangaPage>(images.length())
		for (i in 0 until images.length()) {
			val value = when (val item = images.opt(i)) {
				is String -> item
				is JSONObject -> item.optString("url")
					.ifBlank { item.optString("src") }
					.ifBlank { item.optString("link") }
				else -> null
			}?.trim()?.nullIfEmpty() ?: continue
			val url = resolveUrl(chapterUrl, value)
			pages += MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
		return pages
	}

	private fun Element.genreSlug(): String? {
		val href = attr("href").trim()
		return href.substringAfter("/genres/", "").trim('/').substringBefore('/').nullIfEmpty()
			?: href.substringBefore('?').trimEnd('/').substringAfterLast('/').nullIfEmpty()
	}

	private fun resolveUrl(baseUrl: String, value: String): String {
		if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) {
			return value
		}
		return baseUrl.toHttpUrlOrNull()?.resolve(value)?.toString() ?: value.toAbsoluteUrl(domain)
	}

	private fun parseState(value: String?): MangaState? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete", "tamat", "end", "ended", "finished" -> MangaState.FINISHED
		"hiatus", "paused" -> MangaState.PAUSED
		"dropped", "drop", "abandoned", "canceled", "cancelled" -> MangaState.ABANDONED
		else -> null
	}

	private fun parseRating(text: String?): Float {
		val value = text?.let { RATING_NUMBER.find(it)?.value?.replace(',', '.')?.toFloatOrNull() }
			?: return RATING_UNKNOWN
		return when {
			value <= 0f -> RATING_UNKNOWN
			value <= 1f -> value
			value <= 5f -> (value / 5f).coerceIn(0f, 1f)
			else -> (value / 10f).coerceIn(0f, 1f)
		}
	}

	private fun parseIsoDate(value: String?): Long {
		val raw = value?.trim()?.nullIfEmpty() ?: return 0L
		for (pattern in ISO_DATE_PATTERNS) {
			val millis = SimpleDateFormat(pattern, Locale.ROOT).apply { isLenient = false }.parseSafe(raw)
			if (millis > 0L) return millis
		}
		return 0L
	}

	private companion object {
		val CHAPTER_NUMBER = Regex("""(?i)\b(?:chapter|chap|ch|episode)\s*[-:#]?\s*(\d+(?:\.\d+)?)""")
		val RATING_NUMBER = Regex("""\d+(?:[.,]\d+)?""")
		val ISO_DATE_PATTERNS = arrayOf(
			"yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
			"yyyy-MM-dd'T'HH:mm:ssXXX",
			"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
			"yyyy-MM-dd'T'HH:mm:ss'Z'",
			"yyyy-MM-dd'T'HH:mm:ss",
			"yyyy-MM-dd",
		)
	}
}
