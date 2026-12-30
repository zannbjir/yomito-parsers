package org.koitharu.kotatsu.parsers.site.id

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("POJOKMANGA", "PojokManga", "id")
internal class PojokManga(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.POJOKMANGA, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("pojokmanga.fun")

	override val sourceLocale: Locale = Locale("id")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
	)

	override suspend fun getFilterOptions() = MangaListFilterOptions()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildString {
			append("https://")
			append(domain)
			val query = filter.query?.trim().orEmpty()
			if (query.isNotEmpty()) {
				append("/?s=")
				append(query.urlEncoded())
				if (page > 1) {
					append("&page=")
					append(page)
				}
			} else {
				append("/")
				if (page > 1) {
					append("?page=")
					append(page)
				}
			}
		}
		val doc = webClient.httpGet(url).parseHtml()
		return doc.select("a[href*=/manga/]").mapNotNull { a ->
			val href = a.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
			if (!href.startsWith("/manga/") || href.count { it == '/' } > 2) return@mapNotNull null
			val img = a.selectFirst("img") ?: return@mapNotNull null
			val title = img.attr("alt").ifBlank { a.text() }.trim()
			if (title.isEmpty()) return@mapNotNull null
			val cover = img.attr("data-src").ifBlank { img.attr("src") }.substringBefore("?")
			Manga(
				id = generateUid(href),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				title = title,
				altTitles = emptySet(),
				coverUrl = cover,
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
				rating = RATING_UNKNOWN,
				contentRating = null,
			)
		}.distinctBy { it.id }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("h1")?.text()?.trim() ?: manga.title
		val cover = doc.selectFirst("img[src*=covers], img[alt]")
			?.let { it.attr("data-src").ifBlank { it.attr("src") } }
			?.substringBefore("?")
			?: manga.coverUrl
		val description = doc.selectFirst("p, .synopsis, [class*=sinopsis], [class*=desc]")?.text()

		val chapters = doc.select("a[href*=/read/]")
			.mapNotNull { a ->
				val href = a.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
				if (!href.contains("/read/")) return@mapNotNull null
				val text = a.text().trim()
				val number = Regex("""(?i)(?:chapter|ch\.?)\s*(\d+(?:\.\d+)?)""")
					.find(text)?.groupValues?.get(1)?.toFloatOrNull()
					?: Regex("""(\d+(?:\.\d+)?)\s*$""").find(href)?.groupValues?.get(1)?.toFloatOrNull()
					?: 0f
				MangaChapter(
					id = generateUid(href),
					title = text.ifBlank { "Chapter $number" },
					number = number,
					volume = 0,
					url = href,
					scanlator = null,
					uploadDate = 0L,
					branch = null,
					source = source,
				)
			}
			.distinctBy { it.id }
			.sortedBy { it.number }

		return manga.copy(
			title = title,
			coverUrl = cover,
			description = description ?: manga.description,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("img.w-full.h-auto.block, img[src*=uqni.net], img[src*=cdn-]").mapNotNull { img ->
			val url = img.attr("data-src").ifBlank { img.attr("src") }
				.takeIf { it.startsWith("http") }
				?: return@mapNotNull null
			if (url.contains("logo") || url.contains("ads") || url.contains("icon")) return@mapNotNull null
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}
}