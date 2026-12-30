package org.koitharu.kotatsu.parsers.site.id

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("DOKIBL", "DokiBL", "id")
internal class DokiBL(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.DOKIBL, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("dokibl.com")

	override val sourceLocale: Locale = Locale("id")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
	)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = listOf(
			"bl", "yaoi", "drama", "adult", "romance", "smut", "mature",
			"fantasy", "comedy", "supernatural", "psychological", "josei", "action",
		).mapTo(LinkedHashSet()) {
			MangaTag(
				key = it,
				title = it.replaceFirstChar { c -> c.uppercase() },
				source = source,
			)
		},
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		val tag = filter.tags.firstOrNull()?.key
		val url = buildString {
			append("https://")
			append(domain)
			append("/id")
			when {
				query.isNotEmpty() -> {
					append("?s=")
					append(query.urlEncoded())
					if (page > 1) append("&page=").append(page)
				}
				tag != null -> {
					append("/genre/").append(tag)
					if (page > 1) append("?page=").append(page)
				}
				order == SortOrder.POPULARITY -> {
					append("/hot")
					if (page > 1) append("?page=").append(page)
				}
				else -> {
					if (page > 1) append("?page=").append(page)
				}
			}
		}
		val doc = webClient.httpGet(url).parseHtml()
		return doc.select("a[href*=/komik-]").mapNotNull { a ->
			val href = a.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
			// series only: /id/komik-slug  (not /chapter-)
			if (!href.contains("/komik-") || href.contains("/chapter")) return@mapNotNull null
			val seriesPath = href.substringBefore("/chapter").trimEnd('/')
			if (seriesPath.count { it == '/' } < 2) return@mapNotNull null
			val img = a.selectFirst("img")
			val title = img?.attr("alt")?.trim()?.ifBlank { null }
				?: a.text().trim().ifBlank { null }
				?: return@mapNotNull null
			val cover = img?.attr("src")?.takeIf { it.startsWith("http") }
			Manga(
				id = generateUid(seriesPath),
				url = seriesPath,
				publicUrl = seriesPath.toAbsoluteUrl(domain),
				title = title,
				altTitles = emptySet(),
				coverUrl = cover,
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
				rating = RATING_UNKNOWN,
				contentRating = ContentRating.ADULT, // BL/adult-oriented catalog
			)
		}.distinctBy { it.id }
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("h1")?.text()?.trim() ?: manga.title
		val cover = doc.selectFirst("img[src*=covers], img[src*=bacabl]")
			?.attr("src")
			?: manga.coverUrl
		val description = doc.selectFirst("p, .synopsis, [class*=sinopsis], [class*=desc]")
			?.text()

		val chapters = doc.select("a[href*=/chapter-]").mapNotNull { a ->
			val href = a.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
			if (!href.contains("/chapter-")) return@mapNotNull null
			val text = a.text().trim()
			val number = Regex("""(?i)chapter\s*(\d+(?:\.\d+)?)""")
				.find(text)?.groupValues?.get(1)?.toFloatOrNull()
				?: Regex("""chapter-(\d+(?:-\d+)?)""")
					.find(href)?.groupValues?.get(1)
					?.replace('-', '.')
					?.toFloatOrNull()
				?: 0f
			MangaChapter(
				id = generateUid(href),
				title = text.lineSequence().firstOrNull()?.trim()?.ifBlank { null }
					?: "Chapter $number",
				url = href,
				number = number,
				volume = 0,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			)
		}.distinctBy { it.id }.sortedBy { it.number }

		val tags = doc.select("a[href*=/genre/]").mapNotNullToSet { a ->
			val key = a.attr("href").substringAfterLast('/').ifBlank { return@mapNotNullToSet null }
			val name = a.text().trim().ifBlank { return@mapNotNullToSet null }
			MangaTag(key = key, title = name, source = source)
		}

		return manga.copy(
			title = title,
			coverUrl = cover,
			description = description ?: manga.description,
			tags = tags.ifEmpty { manga.tags },
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("img[src*=bacabl.com], img[src*=/chapter-], img.is-in").mapNotNull { img ->
			val url = img.attr("data-src").ifBlank { img.attr("src") }
				.takeIf { it.startsWith("http") }
				?: return@mapNotNull null
			if (url.contains("logo") || url.contains("intro") || url.contains("icon") || url.contains("/covers/")) {
				return@mapNotNull null
			}
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}
}