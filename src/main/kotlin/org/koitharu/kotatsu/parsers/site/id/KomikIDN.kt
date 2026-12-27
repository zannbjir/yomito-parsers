package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("KOMIKIDN", "KomikIDN", "id")
internal class KomikIDN(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.KOMIKIDN, pageSize = 40, searchPageSize = 30) {

	override val configKeyDomain = ConfigKey.Domain("komikidn.com")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.ADDED,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isMultipleTagsSupported = false,
		)

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val tags = runCatching {
			val json = webClient.httpGet(apiUrl("/api/genres")).parseJson()
			parseGenres(arrayOf(json, json.opt("data")))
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
			val url = apiUrl("/api/search").toHttpUrl().newBuilder()
				.addQueryParameter("q", query)
				.addQueryParameter("page", page.toString())
				.build()
			return parseMangaList(webClient.httpGet(url).parseJson())
		}

		val url = apiUrl("/api/list").toHttpUrl().newBuilder()
			.addQueryParameter(
				"sort",
				when (order) {
					SortOrder.NEWEST -> "new"
					SortOrder.POPULARITY -> "popular"
					SortOrder.ADDED -> "latest"
					else -> "update"
				},
			)
			.addQueryParameter("page", page.toString())
			.apply {
				filter.types.oneOrThrowIfMany()?.let { type ->
					when (type) {
						ContentType.MANGA -> addQueryParameter("type", "manga")
						ContentType.MANHWA -> addQueryParameter("type", "manhwa")
						ContentType.MANHUA -> addQueryParameter("type", "manhua")
						else -> Unit
					}
				}
				filter.tags.oneOrThrowIfMany()?.let { tag ->
					addQueryParameter("genre", tag.key)
				}
			}.build()
		return parseMangaList(webClient.httpGet(url).parseJson())
	}

	private fun parseMangaList(json: JSONObject): List<Manga> {
		val arr = findArray(json, "items", "results", "manga", "list") ?: return emptyList()
		return arr.mapJSONNotNull { item -> item.toManga() }
	}

	private fun JSONObject.toManga(): Manga? {
		val type = optString("type").trim()
		if (type.equals("Chapter", ignoreCase = true)) {
			return null
		}
		val slug = optString("slug").trim().nullIfEmpty()
			?: optString("url").trim().trimEnd('/').substringAfterLast('/').nullIfEmpty()
			?: return null
		val title = optString("title").trim().nullIfEmpty()
			?: optString("judul").trim().nullIfEmpty()
			?: return null
		val path = "/manga/$slug"
		val cover = optString("cover").ifBlank { optString("thumbnail") }
			.ifBlank { optString("image") }
			.ifBlank { optString("cover_url") }
			.ifBlank { optString("image_url") }
			.ifBlank { optString("thumbnail_url") }
		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = setOfNotNull(optString("alternative_title").trim().nullIfEmpty()),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			coverUrl = cover.trim().nullIfEmpty()?.toAbsoluteCdnUrl(),
			rating = parseRating(opt("rating") ?: opt("score")),
			contentRating = null,
			tags = parseItemGenres(opt("genres") ?: opt("genre")),
			state = parseState(optString("status")),
			authors = parseAuthors(opt("author")),
			description = optString("description").ifBlank { optString("sinopsis") }
				.ifBlank { optString("synopsis") }.trim().nullIfEmpty(),
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.trimEnd('/').substringAfterLast('/')
		val detailJson = webClient.httpGet(apiUrl("/api/manga/$slug")).parseJson()
		val data = findObject(detailJson, "manga", "detail") ?: detailJson
		val title = data.optString("title").trim().nullIfEmpty()
			?: data.optString("judul").trim().nullIfEmpty()
			?: manga.title
		val chaptersJson = runCatching {
			webClient.httpGet(apiUrl("/api/manga/$slug/chapters")).parseJson()
		}.getOrNull()
		val chaptersArr = chaptersJson?.let { findArray(it, "chapters", "items", "list") }
		val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale.ROOT).apply { isLenient = false }
		val chapters = chaptersArr?.mapJSONNotNull { item ->
			val chapterId = item.optString("id").trim().nullIfEmpty()
				?: item.opt("chapter_id")?.toString()?.trim()?.nullIfEmpty()
				?: return@mapJSONNotNull null
			val rawTitle = item.optString("chapter").trim().nullIfEmpty()
				?: item.optString("title").trim().nullIfEmpty()
			val number = rawTitle?.let { CHAPTER_NUMBER.find(it)?.groupValues?.get(1)?.toFloatOrNull() }
				?: item.getFloatOrDefault("number", 0f).takeIf { it > 0f }
				?: 0f
			val path = "/api/chapter/$chapterId/pages"
			MangaChapter(
				id = generateUid(path),
				title = rawTitle,
				number = number,
				volume = item.optInt("volume", 0),
				url = path,
				scanlator = null,
				uploadDate = dateFormat.parseSafe(
					item.optString("date").ifBlank { item.optString("created_at") }.trim(),
				),
				branch = null,
				source = source,
			)
		}.orEmpty().sortedBy { it.number }

		val alt = data.optString("alternative_title").ifBlank { data.optString("alternative") }
			.ifBlank { data.optString("alt_title") }.trim().nullIfEmpty()
		val cover = data.optString("cover").ifBlank { data.optString("thumbnail") }
			.ifBlank { data.optString("image") }
			.ifBlank { data.optString("cover_url") }
			.ifBlank { data.optString("image_url") }
			.trim().nullIfEmpty()?.toAbsoluteCdnUrl()
		val description = data.optString("description").ifBlank { data.optString("sinopsis") }
			.ifBlank { data.optString("synopsis") }.trim().nullIfEmpty()
		val authors = parseAuthors(data.opt("author"))
		val tags = parseItemGenres(data.opt("genres") ?: data.opt("genre"))
		val type = data.optString("type").trim().nullIfEmpty()
		return manga.copy(
			title = title,
			altTitles = setOfNotNull(alt?.takeUnless { it.equals(title, ignoreCase = true) }),
			coverUrl = cover ?: manga.coverUrl,
			authors = authors.ifEmpty { manga.authors },
			description = description ?: manga.description,
			tags = tags.ifEmpty { manga.tags },
			state = parseState(data.optString("status")) ?: manga.state,
			rating = parseRating(data.opt("rating") ?: data.opt("score")).takeIf { it != RATING_UNKNOWN } ?: manga.rating,
			contentRating = null,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val json = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseJson()
		val data = json.optJSONObject("data")
		val pagesArr = data?.optJSONArray("pages")
			?: json.optJSONArray("pages")
			?: (json.opt("data") as? JSONArray)
			?: return emptyList()
		val pages = ArrayList<MangaPage>(pagesArr.length())
		for (i in 0 until pagesArr.length()) {
			val url = when (val item = pagesArr.opt(i)) {
				is String -> item.trim()
				is JSONObject -> item.optString("url").ifBlank { item.optString("image") }
					.ifBlank { item.optString("src") }
					.ifBlank { item.optString("link") }.trim()
				else -> ""
			}.nullIfEmpty() ?: continue
			val absolute = url.toAbsoluteCdnUrl()
			pages += MangaPage(
				id = generateUid(absolute),
				url = absolute,
				preview = null,
				source = source,
			)
		}
		return pages
	}

	private fun apiUrl(path: String): String = "https://$domain$path"

	private fun String.toAbsoluteCdnUrl(): String = when {
		startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true) -> this
		startsWith("//") -> "https:$this"
		else -> "https://$domain/${removePrefix("/")}"
	}

	private fun parseItemGenres(value: Any?): Set<MangaTag> {
		if (value == null || value == JSONObject.NULL) return emptySet()
		val tags = LinkedHashSet<MangaTag>()
		when (value) {
			is JSONArray -> for (i in 0 until value.length()) {
				when (val item = value.opt(i)) {
					is JSONObject -> {
						val name = item.optString("name").ifBlank { item.optString("title") }
							.ifBlank { item.optString("label") }.trim().nullIfEmpty() ?: continue
						val slug = item.optString("slug").ifBlank { item.optString("id") }
							.trim().nullIfEmpty() ?: name.lowercase(Locale.ROOT).replace(' ', '-')
						tags.add(MangaTag(title = name, key = slug, source = source))
					}
					is String -> item.trim().nullIfEmpty()?.let { name ->
						val slug = GENRE_SLUG.find(name)?.value
						if (slug != null) {
							tags.add(MangaTag(title = name, key = slug, source = source))
						} else {
							tags.add(MangaTag(title = name, key = name.lowercase(Locale.ROOT).replace(' ', '-'), source = source))
						}
					}
				}
			}
			is String -> value.split(',').forEach { raw ->
				val name = raw.trim().nullIfEmpty() ?: return@forEach
				tags.add(MangaTag(title = name, key = name.lowercase(Locale.ROOT).replace(' ', '-'), source = source))
			}
		}
		return tags
	}

	private fun parseGenres(sources: Array<Any?>): Set<MangaTag> {
		val tags = LinkedHashSet<MangaTag>()
		for (sourceValue in sources) {
			val arr = when (sourceValue) {
				is JSONArray -> sourceValue
				is JSONObject -> sourceValue.optJSONArray("genres") ?: sourceValue.optJSONArray("items")
					?: sourceValue.optJSONArray("list")
				else -> null
			} ?: continue
			for (i in 0 until arr.length()) {
				val item = arr.optJSONObject(i) ?: continue
				val slug = item.optString("slug").trim().nullIfEmpty() ?: continue
				val name = item.getStringOrNull("name")?.trim() ?: continue
				tags.add(MangaTag(title = name, key = slug, source = source))
			}
		}
		return tags
	}

	private fun parseAuthors(value: Any?): Set<String> = when (value) {
		is JSONArray -> {
			val result = LinkedHashSet<String>()
			for (i in 0 until value.length()) {
				val item = value.opt(i)
				val name = when (item) {
					is JSONObject -> item.optString("name").trim()
					is String -> item.trim()
					else -> ""
				}.nullIfEmpty()
				if (name != null) result.add(name)
			}
			result
		}
		is String -> value.split(',').mapNotNullTo(LinkedHashSet()) { it.trim().nullIfEmpty() }
		else -> emptySet()
	}

	private fun findArray(json: JSONObject, vararg keys: String): JSONArray? {
		json.optJSONArray("data")?.let { return it }
		for (key in keys) {
			json.optJSONArray(key)?.let { return it }
		}
		val data = json.optJSONObject("data") ?: return null
		if (data.has("data")) {
			val nested = data.optJSONArray("data")
			if (nested != null) return nested
		}
		for (key in keys) {
			data.optJSONArray(key)?.let { return it }
		}
		val single = data.optJSONObject("items")
			?: data.optJSONObject("results")
		if (single != null) {
			for (key in keys) {
				single.optJSONArray(key)?.let { return it }
			}
		}
		return null
	}

	private fun findObject(json: JSONObject, vararg keys: String): JSONObject? {
		for (key in keys) {
			json.optJSONObject(key)?.let { return it }
		}
		val data = json.optJSONObject("data") ?: return null
		for (key in keys) {
			data.optJSONObject(key)?.let { return it }
		}
		// `data` may wrap the manga fields directly; prefer it over the envelope.
		return data.takeIf { it.has("title") || it.has("judul") || it.has("slug") } ?: data
	}

	private fun parseState(value: String?): MangaState? = when (value?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing", "berjalan" -> MangaState.ONGOING
		"completed", "complete", "tamat", "end", "ended", "finished" -> MangaState.FINISHED
		"hiatus", "paused" -> MangaState.PAUSED
		"dropped", "drop", "abandoned", "canceled", "cancelled" -> MangaState.ABANDONED
		else -> null
	}

	private fun parseRating(value: Any?): Float {
		val raw = when (value) {
			is Number -> value.toFloat()
			is String -> RATING_NUMBER.find(value)?.value?.replace(',', '.')?.toFloatOrNull()
			else -> null
		} ?: return RATING_UNKNOWN
		return when {
			raw <= 0f -> RATING_UNKNOWN
			raw <= 1f -> raw
			raw <= 5f -> (raw / 5f).coerceIn(0f, 1f)
			else -> (raw / 10f).coerceIn(0f, 1f)
		}
	}

	private companion object {
		val CHAPTER_NUMBER = Regex("""(\d+(?:\.\d+)?)""")
		val RATING_NUMBER = Regex("""\d+(?:[.,]\d+)?""")
		val GENRE_SLUG = Regex("""[a-z0-9-]+(?=\s|$)""")
	}
}
