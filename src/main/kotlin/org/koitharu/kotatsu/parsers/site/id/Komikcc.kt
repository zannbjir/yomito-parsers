package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("KOMIKCC", "Komik.cc", "id")
internal class Komikcc(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.KOMIKCC, pageSize = 30, searchPageSize = 60) {

	override val configKeyDomain = ConfigKey.Domain("komik.cc")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isMultipleTagsSupported = false,
		)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val tags = runCatching {
			val html = webClient.httpGet("https://$domain/browse").parseRaw()
			GENRE_REGEX.findAll(html).mapNotNullTo(LinkedHashSet()) { m ->
				val slug = m.groupValues[1].trim().nullIfEmpty() ?: return@mapNotNullTo null
				val name = m.groupValues[2].trim().nullIfEmpty() ?: slug
				MangaTag(title = name, key = slug, source = source)
			}
		}.getOrDefault(emptySet())
		return MangaListFilterOptions(
			availableTags = tags,
			availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
			availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		if (query.isNotEmpty()) {
			val url = "https://$domain/api/cari".toHttpUrl().newBuilder()
				.addQueryParameter("q", query)
				.build()
			return parseListResponse(webClient.httpGet(url).parseRaw())
		}

		val url = "https://$domain/api/jelajah".toHttpUrl().newBuilder()
			.addQueryParameter(
				"sort",
				when (order) {
					SortOrder.NEWEST -> "added"
					SortOrder.POPULARITY -> "popular"
					SortOrder.ALPHABETICAL -> "title"
					else -> "latest"
				},
			)
			.apply {
				filter.tags.oneOrThrowIfMany()?.let { addQueryParameter("genre", it.key) }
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
						MangaState.ONGOING -> addQueryParameter("status", "Ongoing")
						MangaState.FINISHED -> addQueryParameter("status", "Completed")
						MangaState.PAUSED -> addQueryParameter("status", "Hiatus")
						else -> Unit
					}
				}
				addQueryParameter("offset", ((page - 1) * pageSize).toString())
			}.build()
		return parseListResponse(webClient.httpGet(url).parseRaw())
	}

	private fun parseListResponse(body: String): List<Manga> {
		val json = body.toJSONObjectOrNull() ?: return emptyList()
		val arr = json.optJSONArray("data")
			?: json.optJSONArray("results")
			?: json.optJSONArray("items")
			?: json.optJSONArray("comics")
			?: return emptyList()
		return arr.mapJSONNotNull { it.toManga() }
	}

	private fun JSONObject.toManga(): Manga? {
		val slug = optString("slug").trim().nullIfEmpty()
			?: optString("url").trim().trimEnd('/').substringAfterLast('/').nullIfEmpty()
			?: return null
		val title = optString("title").trim().nullIfEmpty()
			?: optString("name").trim().nullIfEmpty()
			?: return null
		val type = optString("type").trim().ifBlank { "manga" }.lowercase(Locale.ROOT)
		val path = "/$type/$slug"
		val cover = optString("cover").ifBlank { optString("image") }
			.ifBlank { optString("thumbnail") }
			.ifBlank { optString("cover_url") }
			.trim().nullIfEmpty()?.let { fixUrl(it) }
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
			state = parseState(optString("status")),
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("h1.detail-title")?.text()?.trim()?.nullIfEmpty() ?: manga.title
		val alt = doc.selectFirst(".detail-alt")?.text()?.trim()?.nullIfEmpty()
		val cover = doc.selectFirst(".detail-cover img[src]")?.attrAsAbsoluteUrlOrNull("src") ?: manga.coverUrl
		val author = doc.selectFirst("strong:contains(Penulis:)")?.let { el ->
			el.text().trim()
				.substringAfter("Penulis:", "")
				.substringBefore('·')
				.trim()
				.nullIfEmpty()
				?: el.parent()?.text()?.trim()?.substringAfter("Penulis:", "")?.trim()?.nullIfEmpty()
		}
		val tags = doc.select(".chips a.chip[href^=/genre/]").mapNotNullTo(LinkedHashSet()) { a ->
			val name = a.text().trim().nullIfEmpty() ?: return@mapNotNullTo null
			MangaTag(
				title = name,
				key = a.attr("href").substringAfter("/genre/", "").trim('/').substringBefore('/').nullIfEmpty() ?: name,
				source = source,
			)
		}
		val chapters = doc.select("a.ch-item[data-ch][href]").mapChapters(reversed = true) { _, a ->
			val path = a.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
			val rawTitle = a.selectFirst(".num")?.text()?.trim()?.nullIfEmpty()
				?: a.attr("title").trim().nullIfEmpty()
				?: a.text().trim().nullIfEmpty()
			val number = rawTitle?.let { CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull() }
				?: a.attr("data-ch").trim().toFloatOrNull()
				?: 0f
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
			description = doc.selectFirst("p.detail-desc")?.text()?.trim()?.nullIfEmpty() ?: manga.description,
			tags = tags.ifEmpty { manga.tags },
			state = parseState(doc.selectFirst(".pill.status")?.text()) ?: manga.state,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("img.reader-page").mapNotNull { img ->
			val src = img.attrOrNull("src")?.nullIfEmpty()
				?: img.attrOrNull("data-src")?.nullIfEmpty()
				?: return@mapNotNull null
			val absolute = if (src.startsWith("http://", true) || src.startsWith("https://", true)) {
				src
			} else {
				"https://$domain/${src.removePrefix("/")}"
			}
			MangaPage(
				id = generateUid(absolute),
				url = absolute,
				preview = null,
				source = source,
			)
		}
	}

	private fun fixUrl(url: String): String = when {
		url.startsWith("http://", true) || url.startsWith("https://", true) -> url
		url.startsWith("//") -> "https:$url"
		else -> "https://$domain/${url.removePrefix("/")}"
	}

	private fun parseState(value: String?): MangaState? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing", "berjalan" -> MangaState.ONGOING
		"completed", "complete", "tamat", "end", "ended", "finished" -> MangaState.FINISHED
		"hiatus", "paused" -> MangaState.PAUSED
		"dropped", "drop", "abandoned" -> MangaState.ABANDONED
		else -> null
	}

	private companion object {
		val CHAPTER_NUMBER = Regex("""(\d+(?:\.\d+)?)""")
		val GENRE_REGEX = Regex(""""slug":"([a-z0-9-]+)","name":"([^"\\]+)","count":\d+""")
	}
}
