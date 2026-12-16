package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.SourceConfigMock
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.SortOrder

internal class CosmicScansTest {

	// Trimmed from the live api: big_cover is always null, genres sit in `genres`,
	// and a decorated chapter number ("638.5") is what the leading-value regex must keep.
	private val listingJson = """
		{"success":true,"data":[
			{"title":"Lookism","slug":"lookism","cover":"https://cdn.example/lookism.webp","big_cover":null,
			 "rating":"9.7","status":"Ongoing","author":"Park Tae-jun","sinopsis":"A boy wakes up tall.",
			 "genres":["Action","Drama"],"chapters":[{"chapterNum":"638.5","slug":"lookism-chapter-638-5"}]},
			{"title":"Fusha","slug":"fusha","cover":"https://cdn.example/fusha.webp","big_cover":null,
			 "rating":null,"status":"Completed","author":"-","sinopsis":null,
			 "genres":["Drama"],"chapters":[{"chapterNum":"2","slug":"fusha-chapter-2"}]}
		],"cursor":{"hasNext":true,"nextCursor":"CURSOR_2"}}
	""".trimIndent()

	private val searchJson = """
		{"success":true,"data":[
			{"title":"Lookism","slug":"lookism","cover":"https://cdn.example/lookism.webp","big_cover":null,
			 "rating":"9.7","status":"Ongoing","genres":["Action","Drama"],
			 "chapters":[{"chapterNum":"638.5","slug":"lookism-chapter-638-5"}]}
		]}
	""".trimIndent()

	private val detailsJson = """
		{"success":true,"data":{
			"title":"Lookism","slug":"lookism","cover":"https://cdn.example/lookism.webp","big_cover":null,
			"sinopsis":"A boy wakes up tall.","author":"Park Tae-jun","artist":"Park Tae-jun",
			"status":"Ongoing","rating":"9.7","genre":["Action","Drama"],
			"chapters":[
				{"chapterNum":"638.5","slug":"lookism-chapter-638-5","time":"2026-12-14T14:42:01.195Z","redirect_link":null},
				{"chapterNum":"638","slug":"lookism-chapter-638","time":"2026-12-10T10:00:00.000Z","redirect_link":null},
				{"chapterNum":"1","slug":"lookism-chapter-01","time":"2023-01-01T00:00:00.000Z","redirect_link":null},
				{"chapterNum":"636","slug":"lookism-chapter-636","time":"2026-12-01T00:00:00.000Z","redirect_link":"https://elsewhere.example/x"},
				{"chapterNum":"638","slug":"lookism-chapter-638","time":"2026-12-10T10:00:00.000Z","redirect_link":null}
			]}}
	""".trimIndent()

	// Real URLs returned by the live /readingPage/lookism-chapter-638-5 endpoint.
	private val realPageUrls = listOf(
		"https://cdncid.csmcscns.id/v1/manga/img/trap/0",
		"https://cdncid.csmcscns.id/v1/manga/img/trap/1",
		"https://cdncid.csmcscns.id/v1/manga/img/trap/2",
	)

	private val readingJson = """
		{"success":true,"data":{"chapters":[
			${realPageUrls.joinToString { "\"$it\"" }}
		],"redirect_link":null}}
	""".trimIndent()

	// Smallest valid JPEG (1x1) used to stand in for a real chapter image on the mock client.
	private val jpeg1x1 = byteArrayOf(
		0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01,
		0x01, 0x01, 0x00, 0x48, 0x00, 0x48, 0x00, 0x00, 0xFF.toByte(), 0xD9.toByte(),
	)

	@Test
	fun listsSearchesReadsDetailsAndPages() = runTest {
		val seenUrls = ArrayList<String>()
		val context = TestContext { url ->
			seenUrls += url.toString()
			when {
				url.encodedPath.endsWith("/search") -> searchJson
				url.encodedPath.endsWith("/filter") -> listingJson
				url.encodedPath.endsWith("/mangaDetail/lookism") -> detailsJson
				url.encodedPath.endsWith("/readingPage/lookism-chapter-638-5") -> readingJson
				else -> "{}"
			}
		}
		val parser = CosmicScans(context)

		// Listing: two entries with a cover fallback, a placeholder author dropped, tags mapped.
		val listing = parser.getListPage(1, SortOrder.UPDATED, MangaListFilter.EMPTY)
		assertEquals(listOf("Lookism", "Fusha"), listing.map { it.title })
		assertEquals("https://cdn.example/lookism.webp", listing.first().largeCoverUrl)
		assertEquals(setOf("Park Tae-jun"), listing.first().authors)
		assertEquals(emptySet<String>(), listing[1].authors)
		assertEquals(setOf("Action", "Drama"), listing.first().tags.map { it.title }.toSet())
		// rating is stored as "9.7" and divided by 10  0.97 (tiny float imprecision accepted).
		assertEquals(0.969f, listing.first().rating, 0.001f)

		// Page 2 asks for the cursor remembered from page 1.
		parser.getListPage(2, SortOrder.UPDATED, MangaListFilter.EMPTY)
		assertEquals(true, seenUrls.last().contains("after=CURSOR_2"))

		// Search goes to the search endpoint with the query.
		parser.getListPage(1, SortOrder.UPDATED, MangaListFilter(query = "lookism"))
		assertEquals(true, seenUrls.last().contains("/search"))
		assertEquals(true, seenUrls.last().contains("q=lookism"))

		// Details: chapters sorted by number, redirected and duplicate slugs dropped.
		val details = parser.getDetails(listing.first())
		assertEquals(MangaState.ONGOING, details.state)
		val chapters = requireNotNull(details.chapters)
		assertEquals(listOf("lookism-chapter-01", "lookism-chapter-638", "lookism-chapter-638-5"), chapters.map { it.url.substringAfterLast('/') })
		assertEquals(listOf(1f, 638f, 638.5f), chapters.map { it.number })

		// Pages: plain url strings from `data.chapters`, handed over verbatim.
		val pages = parser.getPages(chapters.last())
		assertEquals(
			realPageUrls,
			pages.map { it.url },
		)
	}

	/**
	 * Verifies that every page URL returned by [getPages] really points at a downloadable
	 * image (HTTP 200 with an image content type), using the same mock OkHttp client the
	 * app routes chapter image requests through. This catches regressions where the parser
	 * hands back malformed URLs the reader cannot load.
	 */
	@Test
	fun pageUrlsAreDownloadableImages() = runTest {
		val context = TestContext { url ->
			val path = url.encodedPath
			when {
				path.startsWith("/v1/manga/img/") -> jpeg1x1
				path.endsWith("/readingPage/lookism-chapter-638-5") -> readingJson
				else -> "{}"
			}
		}
		val parser = CosmicScans(context)

		val chapter = MangaChapter(
			id = 0L,
			title = "Chapter 638.5",
			number = 638.5f,
			volume = 0,
			url = "/chapter/lookism-chapter-638-5",
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = MangaParserSource.COSMIC_SCANS,
		)
		val pages = parser.getPages(chapter)

		assertEquals(realPageUrls.size, pages.size)
		for (page in pages) {
			val call = context.httpClient.newCall(Request.Builder().url(page.url).get().build())
			val response = call.execute()
			assertEquals(200, response.code, "page image ${page.url}")
			val contentType = response.body?.contentType()?.toString().orEmpty()
			assertEquals(true, contentType.startsWith("image/"), "page image ${page.url} content-type=$contentType")
			response.close()
		}
	}

	private class TestContext(
		private val responder: (url: HttpUrl) -> Any?,
	) : MangaLoaderContext() {

		override val parsers: org.koitharu.kotatsu.parsers.ParsersBundle
			get() = org.koitharu.kotatsu.parsers.core.ParsersBundleImpl

		override val cookieJar: CookieJar = CookieJar.NO_COOKIES

		override val httpClient: OkHttpClient = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val request = chain.request()
				val body = when (val content = responder(request.url)) {
					is String -> content.toResponseBody("application/json; charset=utf-8".toMediaType())
					is ByteArray -> content.toResponseBody("image/jpeg".toMediaType())
					else -> throw IllegalArgumentException("unexpected responder type: ${content?.let { it::class.simpleName }}")
				}
				Response.Builder()
					.request(request)
					.protocol(Protocol.HTTP_1_1)
					.code(200)
					.message("OK")
					.body(body)
					.build()
			}
			.build()

		override fun getConfig(source: MangaSource) = SourceConfigMock()
		override fun getDefaultUserAgent(): String = "TestAgent/1.0"

		@Deprecated("Test")
		override suspend fun evaluateJs(script: String): String? = null
		override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null
		override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response
		override fun createBitmap(width: Int, height: Int): Bitmap = throw UnsupportedOperationException()
	}
}
