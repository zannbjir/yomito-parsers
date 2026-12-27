package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.LinkedHashSet
import java.util.Locale

@MangaSourceParser("WATTPAD", "Wattpad", "en", ContentType.NOVEL)
internal class Wattpad(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.WATTPAD, pageSize = 30) {

	override val configKeyDomain = ConfigKey.Domain("www.wattpad.com")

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

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override suspend fun getFilterOptions(): MangaListFilterOptions {
		val tags = runCatching {
			val json = webClient.httpGet("https://www.wattpad.com/api/v3/categories").parseJson()
			val arr = json.optJSONArray("categories")
				?: json.optJSONArray("data")
				?: json.optJSONArray("items")
				?: return@runCatching emptySet()
			arr.mapJSONNotNull { item ->
				val id = item.optInt("id", 0)
				if (id <= 0) return@mapJSONNotNull null
				val name = item.optString("name").ifBlank { item.optString("title") }
					.trim().nullIfEmpty() ?: return@mapJSONNotNull null
				MangaTag(title = name, key = id.toString(), source = source)
			}.toCollection(LinkedHashSet())
		}.getOrDefault(emptySet())
		return MangaListFilterOptions(
			availableTags = tags,
			availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
		)
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val categoryId = filter.tags.oneOrThrowIfMany()?.key?.toIntOrNull()?.takeIf { it > 0 }
		val wantsNew = order == SortOrder.NEWEST
		val url = "https://www.wattpad.com/api/v3/stories".toHttpUrl().newBuilder()
			.apply {
				addQueryParameter("limit", pageSize.toString())
				addQueryParameter("offset", ((page - 1) * pageSize).toString())
				if (categoryId != null) {
					addQueryParameter("category", categoryId.toString())
				}
				// With a category selected and NEWEST requested, `filter=new` is ignored and
				// the category alone decides the listing.
				when {
					wantsNew && categoryId == null -> addQueryParameter("filter", "new")
					!wantsNew -> addQueryParameter("filter", "hot")
				}
				if (query.isNotEmpty()) {
					addQueryParameter("query", query)
				}
			}.build()
		return parseStoryList(webClient.httpGet(url).parseJson())
	}

	private fun parseStoryList(json: JSONObject): List<Manga> {
		val arr = json.optJSONArray("stories")
			?: json.optJSONArray("data")
			?: json.optJSONArray("items")
			?: return emptyList()
		return arr.mapJSONNotNull { story -> story.toManga() }
	}

	private fun JSONObject.toManga(): Manga? {
		val storyId = opt("id")?.toString()?.trim()?.nullIfEmpty() ?: return null
		val title = optString("title").trim().nullIfEmpty()
			?: optString("name").trim().nullIfEmpty()
			?: return null
		val path = "/story/$storyId"
		val completed = optBoolean("completed", false)
		val mature = optBoolean("mature", false)
		return Manga(
			id = generateUid(path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			coverUrl = coverUrlOf(),
			rating = parseRating(opt("rating")),
			contentRating = if (mature) ContentRating.ADULT else ContentRating.SUGGESTIVE,
			tags = parseTags(opt("tags"), opt("categories"), opt("category")),
			state = if (completed) MangaState.FINISHED else MangaState.ONGOING,
			authors = parseAuthors(this),
			description = optString("description").ifBlank { optString("summary") }
				.trim().nullIfEmpty(),
			source = source,
		)
	}

	private fun JSONObject.coverUrlOf(): String? {
		val raw = optString("cover").ifBlank { optString("cover_url") }
			.ifBlank { optString("coverUrl") }
			.trim().nullIfEmpty() ?: return null
		return when {
			raw.startsWith("http://", true) || raw.startsWith("https://", true) -> raw
			raw.startsWith("//") -> "https:$raw"
			else -> "https://$domain/${raw.removePrefix("/")}"
		}
	}

	private fun parseAuthors(story: JSONObject): Set<String> {
		val result = LinkedHashSet<String>()
		val user = story.opt("user") ?: story.opt("author")
		when (user) {
			is JSONObject -> {
				user.optString("name").ifBlank { user.optString("username") }
					.trim().nullIfEmpty()?.let { result.add(it) }
			}
			is String -> user.trim().nullIfEmpty()?.let { result.add(it) }
		}
		story.optString("authorName").trim().nullIfEmpty()?.let { result.add(it) }
		return result
	}

	private fun parseTags(vararg values: Any?): Set<MangaTag> {
		val tags = LinkedHashSet<MangaTag>()
		for (value in values) {
			when (value) {
				null, JSONObject.NULL -> Unit
				is JSONArray -> for (i in 0 until value.length()) {
					when (val item = value.opt(i)) {
						is JSONObject -> addTag(tags, item)
						is Number -> {
							val id = item.toInt()
							if (id > 0) {
								val name = item.toString()
								tags.add(MangaTag(title = name, key = id.toString(), source = source))
							}
						}
						is String -> item.trim().nullIfEmpty()?.let { name ->
							tags.add(MangaTag(title = name, key = name, source = source))
						}
					}
				}
				is JSONObject -> addTag(tags, value)
				is Number -> {
					val id = value.toInt()
					if (id > 0) {
						tags.add(MangaTag(title = id.toString(), key = id.toString(), source = source))
					}
				}
				is String -> value.split(',').forEach { raw ->
					raw.trim().nullIfEmpty()?.let { name ->
						tags.add(MangaTag(title = name, key = name, source = source))
					}
				}
			}
		}
		return tags
	}

	private fun addTag(destination: MutableSet<MangaTag>, item: JSONObject) {
		val id = item.optInt("id", 0)
		val name = item.optString("name").ifBlank { item.optString("title") }
			.ifBlank { item.optString("tag") }.trim().nullIfEmpty()
		if (id > 0) {
			val title = name ?: id.toString()
			destination.add(MangaTag(title = title, key = id.toString(), source = source))
		} else if (name != null) {
			destination.add(MangaTag(title = name, key = name, source = source))
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val storyId = manga.url.trimEnd('/').substringAfterLast('/')
		if (storyId.isBlank()) return manga
		val json = webClient.httpGet("https://www.wattpad.com/api/v3/stories/$storyId").parseJson()
		val title = json.optString("title").trim().nullIfEmpty() ?: manga.title
		val completed = json.optBoolean("completed", false)
		val mature = json.optBoolean("mature", false)
		val tags = parseTags(json.opt("tags"), json.opt("categories"), json.opt("category"))
		val chapters = json.optJSONArray("parts")?.let { parts ->
			val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
				isLenient = false
			}
			parts.mapJSONNotNull { part ->
				val partId = part.opt("id")?.toString()?.trim()?.nullIfEmpty()
					?: return@mapJSONNotNull null
				val number = part.getIntOrDefault("part", 0).toFloat().takeIf { it > 0f } ?: 0f
				val chapterPath = "/apiv2/storytext?id=$partId"
				MangaChapter(
					id = generateUid(chapterPath),
					title = part.optString("title").trim().nullIfEmpty(),
					number = number,
					volume = 0,
					url = chapterPath,
					scanlator = null,
					uploadDate = dateFormat.parseSafe(
						part.optString("dateUpdated").ifBlank { part.optString("dateAdded") }.trim(),
					),
					branch = null,
					source = source,
				)
			}.sortedWith(compareBy({ it.number }, { it.id }))
		}.orEmpty()
		return manga.copy(
			title = title,
			coverUrl = json.coverUrlOf() ?: manga.coverUrl,
			authors = parseAuthors(json).ifEmpty { manga.authors },
			description = json.optString("description").ifBlank { json.optString("summary") }
				.trim().nullIfEmpty() ?: manga.description,
			contentRating = if (mature) ContentRating.ADULT else ContentRating.SUGGESTIVE,
			state = if (completed) MangaState.FINISHED else MangaState.ONGOING,
			rating = parseRating(json.opt("rating")).takeIf { it != RATING_UNKNOWN } ?: manga.rating,
			tags = tags.ifEmpty { manga.tags },
			chapters = chapters,
		)
	}

	private fun parseRating(value: Any?): Float {
		val raw = when (value) {
			is Number -> value.toFloat()
			is String -> RATING_NUMBER.find(value)?.value?.toFloatOrNull()
			else -> null
		} ?: return RATING_UNKNOWN
		return when {
			raw <= 0f -> RATING_UNKNOWN
			raw <= 1f -> raw
			raw <= 5f -> (raw / 5f).coerceIn(0f, 1f)
			else -> (raw / 10f).coerceIn(0f, 1f)
		}
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = textPages(chapter, source)

	override suspend fun getPageUrl(page: MangaPage): String {
		val url = page.url.toAbsoluteUrl(domain)
		val raw = webClient.httpGet(url).parseRaw()
		if (raw.contains("Paid Stories program") && raw.contains("my.w.tt")) {
			throw AuthRequiredException(source)
		}
		val body = Jsoup.parseBodyFragment(raw, url).body()
		return context.htmlPageUrl(body.toChapterHtml(url))
	}

	private companion object {
		val RATING_NUMBER = Regex("""\d+(?:[.,]\d+)?""")
	}
}
