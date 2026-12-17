package org.koitharu.kotatsu.parsers.site.komaverse

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

/** Parser for the current KomaVerse API used by SekteDoujin and Kumapoi. */
internal abstract class KomaVerseParser(
    context: MangaLoaderContext,
    source: MangaParserSource,
    defaultDomain: String,
    vararg mirrors: String,
) : PagedMangaParser(context, source, 24) {
    override val configKeyDomain = ConfigKey.Domain(defaultDomain, *mirrors)
    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)
    override val filterCapabilities get() = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isMultipleTagsSupported = false,
    )
    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val json = webClient.httpGet("https://$domain/api/bootstrap").parseJson()
        val tags = json.optJSONArray("genres")?.mapJSONNotNull { item ->
            val name = item.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapJSONNotNull null
            MangaTag(key = name, title = name, source = source)
        }?.toSet().orEmpty()
        return MangaListFilterOptions(availableTags = tags)
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/api/latest".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", pageSize.toString())
            .apply {
                filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("q", it) }
                filter.tags.firstOrNull()?.let { addQueryParameter("genre", it.key) }
            }.build()
        return webClient.httpGet(url).parseJson().optJSONArray("items")
            ?.mapJSONNotNull { it.toManga() }.orEmpty()
    }

    private fun JSONObject.toManga(): Manga? {
        val slug = getStringOrNull("slug") ?: return null
        val title = getStringOrNull("title") ?: return null
        val url = "/manga/$slug"
        return Manga(
            id = generateUid(url), title = title, altTitles = names(getStringOrNull("alt_title")),
            url = url, publicUrl = "https://$domain$url",
            coverUrl = imageUrl(getStringOrNull("cover_image")),
            authors = names(getStringOrNull("author")),
            description = getStringOrNull("synopsis"),
            tags = names(getStringOrNull("genres")).mapTo(LinkedHashSet()) { MangaTag(it, it, source) },
            state = state(getStringOrNull("status")),
            rating = getStringOrNull("rating")?.toFloatOrNull()?.div(10f)?.coerceIn(0f, 1f) ?: RATING_UNKNOWN,
            contentRating = null, source = source,
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = manga.url.trimEnd('/').substringAfterLast('/')
        val api = "https://$domain/api/series".toHttpUrl().newBuilder().addPathSegment(slug).build()
        val data = webClient.httpGet(api).parseJson()
        val parsed = data.optJSONObject("series")?.toManga() ?: return manga
        val df = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val chapters = data.optJSONArray("chapters")?.mapJSONNotNull { chapter ->
            val number = chapter.getStringOrNull("chapter_number") ?: return@mapJSONNotNull null
            val path = "https://$domain/read".toHttpUrl().newBuilder()
                .addPathSegment(slug).addPathSegment("chapter-$number").build().encodedPath
            MangaChapter(
                id = generateUid(path), title = chapter.getStringOrNull("title") ?: "Chapter $number",
                number = Regex("[0-9]+(?:\\.[0-9]+)?").find(number)?.value?.toFloatOrNull() ?: 0f,
                volume = 0, url = path, scanlator = null,
                uploadDate = df.parseSafe(chapter.getStringOrNull("published_at")), branch = null, source = source,
            )
        }?.distinctBy { it.url }?.sortedBy { it.number }.orEmpty()
        return parsed.copy(id = manga.id, chapters = chapters)
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val url = "https://$domain${chapter.url}".toHttpUrl()
        val parts = url.pathSegments
        require(parts.size >= 3 && parts[0] == "read") { "Chapter lama tidak cocok. Perbarui daftar chapter dari detail komik." }
        val api = "https://$domain/api/read".toHttpUrl().newBuilder()
            .addPathSegment(parts[1]).addPathSegment(parts[2]).build()
        val json = webClient.httpGet(api).parseJson()
        val images = json.optJSONObject("chapter")?.optJSONArray("images") ?: return emptyList()
        return (0 until images.length()).mapNotNull { index ->
            val src = imageUrl(images.optString(index)) ?: return@mapNotNull null
            MangaPage(id = generateUid("${chapter.url}#$index"), url = src, preview = null, source = source)
        }
    }

    private fun imageUrl(url: String?): String? = url?.trim()?.takeIf { it.isNotEmpty() && it != "null" }?.let {
        when {
            it.startsWith("//") -> "https:$it"
            it.startsWith("http://") -> "https://" + it.removePrefix("http://")
            it.startsWith("https://") -> it
            else -> "https://$domain/" + it.trimStart('/')
        }
    }
    private fun names(s: String?): Set<String> = s?.split(',')?.mapNotNull { it.trim().takeIf { n -> n.isNotEmpty() && n != "-" && n != "N/A" } }?.toSet().orEmpty()
    private fun state(s: String?) = when (s?.lowercase(Locale.ROOT)) {
        "ongoing" -> MangaState.ONGOING
        "completed", "complete" -> MangaState.FINISHED
        "hiatus" -> MangaState.PAUSED
        else -> null
    }
}
