package org.koitharu.kotatsu.parsers.site.id

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONObject
import org.json.JSONTokener
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.getStringOrNull
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec


@MangaSourceParser("COSMIC_SCANS", "CosmicScans.id", "id")
internal class CosmicScans(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.COSMIC_SCANS, pageSize = 24) {

	override val configKeyDomain = ConfigKey.Domain("04.cosmicscans.to", "02.cosmicscans.to", "03.cosmicscans.to")

	/** Public JSON API. Returns *placeholder* ("trap") page URLs for chapters. */
	private val apiUrl = "https://cdncid.csmcscns.id/v1/manga"

	override val sourceLocale: Locale = Locale.ENGLISH

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isMultipleTagsSupported = true,
			// The search endpoint matches creator names as well as titles, so
			// tapping an author resolves through the very same query.
			isAuthorSearchSupported = true,
		)

	// The listing endpoint ignores every genre parameter spelling it was probed
	// with, so genres can only be matched against what each entry reports.
	// [getListPage] keeps pulling further api pages to make up for the ones
	// filtered away.
	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = GENRES.mapTo(LinkedHashSet(GENRES.size)) { title ->
			MangaTag(key = title.lowercase(Locale.ENGLISH), title = title, source = source)
		},
	)

	private val apiHeaders
		get() = getRequestHeaders().newBuilder()
			.set("Origin", "https://$domain")
			.set("Referer", "https://$domain/")
			.build()

	/**
	 * The listing endpoints page by passing back the `nextCursor` of the
	 * previous response, so the cursor for page N is only known once page N-1
	 * has been read. Kotatsu walks pages in order, so remembering each cursor
	 * as it appears is enough; an unknown cursor simply ends the list instead
	 * of silently repeating page 1.
	 */
	private val cursors = ConcurrentHashMap<String, String>()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val wantedTags = filter.tags.mapTo(HashSet(filter.tags.size)) { it.title.lowercase(Locale.ENGLISH) }
		// An author lookup goes through the same keyword search.
		val query = filter.query?.nullIfEmpty() ?: filter.author?.nullIfEmpty()

		if (query != null) {
			// The search endpoint answers with every match at once, uncursored.
			if (page > 1) {
				return emptyList()
			}
			val url = "$apiUrl/search".toHttpUrl().newBuilder()
				.addQueryParameter("limit", pageSize.toString())
				.addQueryParameter("q", query)
				.build()
			return webClient.httpGet(url, apiHeaders).parseJson()
				.optJSONArray("data")
				?.mapJSONNotNull { it.toManga() }
				.orEmpty()
				.filter { it.matches(wantedTags) }
		}

		val orderBy = when (order) {
			SortOrder.UPDATED -> "update"
			SortOrder.POPULARITY -> "popular"
			SortOrder.NEWEST -> "added"
			SortOrder.ALPHABETICAL -> "az"
			SortOrder.ALPHABETICAL_DESC -> "za"
			else -> "update"
		}
		// The cursor for a follow-on page is only known once the page before it
		// has been read; without it there is nothing sensible left to request.
		var cursor = if (page > 1) cursors["$orderBy:$page"] ?: return emptyList() else null

		val result = ArrayList<Manga>(pageSize)
		var requests = 0
		while (true) {
			val url = "$apiUrl/filter".toHttpUrl().newBuilder()
				.addQueryParameter("limit", pageSize.toString())
				.addQueryParameter("order_by", orderBy)
				.apply { cursor?.let { addQueryParameter("after", it) } }
				.build()
			val response = webClient.httpGet(url, apiHeaders).parseJson()
			response.optJSONArray("data")
				?.mapJSONNotNull { it.toManga() }
				?.filterTo(result) { it.matches(wantedTags) }
			cursor = response.optJSONObject("cursor")?.getStringOrNull("nextCursor")
			requests++

			// One api page per listing page unless genres thinned it out, in
			// which case read ahead a little rather than hand back a short or
			// empty page that would look like the end of the list.
			if (cursor == null || wantedTags.isEmpty() || result.size >= pageSize) break
			if (requests >= MAX_FILTERED_REQUESTS) break
		}
		cursor?.let { cursors["$orderBy:${page + 1}"] = it }
		return result
	}

	private fun Manga.matches(wantedTags: Set<String>): Boolean = wantedTags.isEmpty() ||
		wantedTags.all { wanted -> tags.any { it.title.lowercase(Locale.ENGLISH) == wanted } }

	private fun JSONObject.toManga(): Manga? {
		val slug = getStringOrNull("slug") ?: return null
		val title = getStringOrNull("title") ?: return null
		return Manga(
			id = generateUid(slug),
			url = "/series/$slug",
			publicUrl = "https://$domain/series/$slug",
			title = title,
			altTitles = emptySet(),
			coverUrl = getStringOrNull("cover"),
			// `big_cover` is null for every entry the api returns, so without a
			// fallback the details screen is handed nothing at all even when the
			// regular cover is perfectly good.
			largeCoverUrl = getStringOrNull("big_cover") ?: getStringOrNull("cover"),
			authors = setOfNotNull(getStringOrNull("author").realName()),
			description = getStringOrNull("sinopsis"),
			tags = optJSONArray("genres").toTags() + optJSONArray("genre").toTags(),
			state = parseState(getStringOrNull("status")),
			rating = getStringOrNull("rating")?.toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN,
			contentRating = null,
			source = source,
		)
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.removeSuffix("/").substringAfterLast('/')
		val data = webClient.httpGet("$apiUrl/mangaDetail/$slug", apiHeaders).parseJson()
			.optJSONObject("data")
			?: return manga

		val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}
		// The api repeats some rows verbatim — the same slug listed twice — so
		// only an identical slug is a real duplicate. Labels that merely look
		// alike are separate chapters with their own pages: "90" and
		// "90 s2 end" run 58 and 31 pages, and "9" and "09" were uploaded more
		// than a year apart. Collapsing those by number would delete content.
		val seenSlugs = HashSet<String>()
		// Listed newest first; Kotatsu expects the opposite.
		val chapters = data.optJSONArray("chapters")?.mapJSONNotNull { item ->
			val chapterSlug = item.getStringOrNull("slug") ?: return@mapJSONNotNull null
			// Entries pointing somewhere else are not readable through the API.
			if (item.getStringOrNull("redirect_link") != null) {
				return@mapJSONNotNull null
			}
			// A number is often decorated ("576 FIX", "530.5 HBD", "515 V2"),
			// so take the leading value rather than parsing the whole string—
			// otherwise every decorated chapter lands on 0 and they collapse
			// into one another below.
			val numberText = item.getStringOrNull("chapterNum").orEmpty()
			val number = CHAPTER_NUMBER_REGEX.find(numberText)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
			if (!seenSlugs.add(chapterSlug)) {
				return@mapJSONNotNull null
			}
			MangaChapter(
				id = generateUid(chapterSlug),
				title = numberText.nullIfEmpty()?.let { "Chapter $it" },
				number = number,
				volume = 0,
				url = "/chapter/$chapterSlug",
				scanlator = null,
				uploadDate = dateFormat.parseSafe(item.getStringOrNull("time")),
				branch = null,
				source = source,
			)
		}
			?.sortedBy { it.number }
			.orEmpty()

		return manga.copy(
			title = data.getStringOrNull("title") ?: manga.title,
			coverUrl = data.getStringOrNull("cover") ?: manga.coverUrl,
			largeCoverUrl = data.getStringOrNull("big_cover")
				?: data.getStringOrNull("cover")
				?: manga.largeCoverUrl
				?: manga.coverUrl,
			description = data.getStringOrNull("sinopsis") ?: manga.description,
			authors = setOfNotNull(
				data.getStringOrNull("author").realName(),
				data.getStringOrNull("artist").realName(),
			).ifEmpty { manga.authors },
			tags = (data.optJSONArray("genre").toTags() + data.optJSONArray("genres").toTags())
				.ifEmpty { manga.tags },
			state = parseState(data.getStringOrNull("status")) ?: manga.state,
			rating = data.getStringOrNull("rating")?.toFloatOrNull()?.div(10f) ?: manga.rating,
			chapters = chapters,
		)
	}

	// /readingPage exposes trap URLs. Real images require an image session.
	// The signed index is NOT the page number: v2 inserts trap slots and v3
	// additionally shuffles pages. Follow the reader's inverse permutation.
	// Turnstile may require interaction that a detached WebView cannot provide;
	// in that case report an error instead of returning watermark images.

	/** Tiny header added to a page's `url` so getPageUrl() recognises it. */
	private val pageUrlScheme = "cosmic://page?"

	/** Sessions are rejected and recreated on the next attempt if an image gets 403. */
	private val sessions = ConcurrentHashMap<String, ImageSession>()
	private val sessionMutex = Mutex()

	// Signed images may be rejected if the network/client context changes.
	// Reader requests use OkHttp, possibly through another parser instance, so
	// preserve the WebView headers by session ID for signed image URLs only.
	// This cannot make a separate image proxy share the WebView's network.
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val url = request.url
		if (url.host != "cdncid.csmcscns.id" || !url.encodedPath.startsWith("/v1/manga/img/r/")) {
			return chain.proceed(request)
		}
		val sessionId = url.pathSegments.lastOrNull()?.substringBefore('.')
		val headers = sessionId?.let { IMAGE_SESSION_HEADERS[it] }
		val adjusted = if (headers != null) request.newBuilder()
			.header("User-Agent", headers.userAgent)
			.header("Referer", "${headers.origin}/")
			.build() else request
		val response = chain.proceed(adjusted)
		if (response.code == 403 && sessionId != null && headers != null) {
			REJECTED_IMAGE_SESSIONS.add(sessionId)
		}
		return response
	}

	private data class ReaderHeaders(val userAgent: String, val origin: String)

	private data class ImageSession(
		val sessionId: String,
		val axisKey0: ByteArray,
		val axisKey1: ByteArray,
		val protocolV: Int,
		val signKey: PrivateKey?,     // client ECDSA private key, only for v==3
		val pageCount: Int,
	)

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val slug = chapter.url.removeSuffix("/").substringAfterLast('/')

		// The URLs are decoys and their count is only a fallback. The sealed
		// session page count, when present, is authoritative (it can differ).
		val reading = webClient.httpGet("$apiUrl/readingPage/$slug", apiHeaders).parseJson()
			.optJSONObject("data") ?: return emptyList()
		if (reading.getStringOrNull("redirect_link") != null) {
			return emptyList()
		}
		val fallbackPageCount = reading.optJSONArray("chapters")?.length() ?: 0

		// Establish (or reuse) the signed image session for this chapter.
		if (fallbackPageCount == 0) return emptyList()
		val session = getOrCreateSession(slug, fallbackPageCount)

		// Each page url carries everything getPageUrl() needs to mint a fresh
		// signed token at load time: the chapter slug and the page index.
		return (0 until session.pageCount).map { index ->
			MangaPage(
				id = generateUid("$slug#$index"),
				url = "${pageUrlScheme}slug=$slug&index=$index",
				preview = null,
				source = source,
			)
		}
	}

	override suspend fun getPageUrl(page: MangaPage): String {
		require(page.url.startsWith(pageUrlScheme)) { "Not a CosmicScans session page: ${page.url}" }
		val args = page.url.removePrefix(pageUrlScheme).split('&').associate {
			val (k, v) = it.split('=', limit = 2)
			k to v
		}
		val slug = args["slug"] ?: error("missing slug in page url")
		val index = args["index"]?.toIntOrNull() ?: error("missing index in page url")
		// A cached MangaPage can outlive its parser instance; recreate the session
		// in that case instead of failing solely because the in-memory map is empty.
		val session = getOrCreateSession(slug, null)
		require(index in 0 until session.pageCount) { "Invalid CosmicScans page index" }
		val wireIndex = imageIndex(session.axisKey0, session.protocolV, session.pageCount, index)

		val now = System.currentTimeMillis()
		val s = "$slug:$wireIndex:$now".toByteArray(Charsets.UTF_8)
		val c = xorRepeating(s, session.axisKey1)
		val u = Mac.getInstance("HmacSHA256").apply {
			init(SecretKeySpec(session.axisKey0, "HmacSHA256"))
		}.doFinal(c)
		var token = "${session.sessionId}.${b64url(u)}.${b64url(c)}"
		if (session.protocolV == 3 && session.signKey != null) {
			val derSig = Signature.getInstance("SHA256withECDSA").apply {
				initSign(session.signKey)
				update(c)
			}.sign()
			token += ".${b64url(derToRawP256(derSig))}"
		}
		return "$apiUrl/img/r/$token"
	}

	private suspend fun getOrCreateSession(slug: String, fallback: Int?): ImageSession = sessionMutex.withLock {
		sessions[slug]?.let { session ->
			if (session.sessionId !in REJECTED_IMAGE_SESSIONS) return@withLock session
			sessions.remove(slug, session)
			IMAGE_SESSION_HEADERS.remove(session.sessionId)
			REJECTED_IMAGE_SESSIONS.remove(session.sessionId)
		}
		val count = fallback ?: run {
			val data = webClient.httpGet("$apiUrl/readingPage/$slug", apiHeaders).parseJson()
				.optJSONObject("data") ?: error("CosmicScans: chapter data unavailable")
			if (data.getStringOrNull("redirect_link") != null) error("CosmicScans: chapter redirects elsewhere")
			data.optJSONArray("chapters")?.length() ?: 0
		}
		require(count > 0) { "CosmicScans: chapter has no pages" }
		establishSession(slug, count).also { sessions[slug] = it }
	}

	/** Port of the site's reader: HMAC-derived shuffle and inserted trap slots. */
	private fun imageIndex(key: ByteArray, version: Int, count: Int, page: Int): Int {
		require(count in 1..65535 && page in 0 until count)
		val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
		fun hmac(message: String) = mac.doFinal(message.toByteArray(Charsets.UTF_8))
		var index = page
		if (version == 3) {
			val random = ByteArray(count * 2)
			var offset = 0
			var block = 0
			while (offset < random.size) {
				val bytes = hmac("shuf|${block++}")
				val size = minOf(bytes.size, random.size - offset)
				System.arraycopy(bytes, 0, random, offset, size)
				offset += size
			}
			val permutation = IntArray(count) { it }
			for (i in count - 1 downTo 1) {
				val value = ((random[2 * i].toInt() and 0xff) shl 8) or (random[2 * i + 1].toInt() and 0xff)
				val j = value % (i + 1)
				val tmp = permutation[i]; permutation[i] = permutation[j]; permutation[j] = tmp
			}
			index = permutation.indexOf(page) // inverse permutation, as in the site reader
		}
		if (version >= 2 && count >= 3) {
			val bytes = hmac("trap")
			val numberOfTraps = 1 + ((bytes[0].toInt() and 0xff) % 2)
			val traps = (0 until numberOfTraps).map { i ->
				val value = ((bytes[1 + 2 * i].toInt() and 0xff) shl 8) or (bytes[2 + 2 * i].toInt() and 0xff)
				1 + value % (count - 1)
			}.distinct().sorted()
			for (trap in traps) if (trap <= index) index++
		}
		return index
	}

	/** Drive the full handshake for one chapter and store the result. */
	private suspend fun establishSession(slug: String, fallbackPageCount: Int): ImageSession {
		// 1) client keypairs
		val ecdhPair = KeyPairGeneratorCompat.ecdhP256()
		val ecdsaPair = KeyPairGeneratorCompat.ecdsaP256()
		val pub = b64url(ecdhPair.public.encodedRawPoint())
		val dev = b64url(ecdsaPair.public.encoded) // X.509/SPKI DER

		// Keep verification and session POST in the SAME WebView. The resulting
		// session may depend on browser/network context; avoid splitting the
		// token and session requests across different clients.
		val result = createSessionInWebView(slug, pub, dev)
		val data = result.data

		val sessionId = data.getString("sessionId")
		val protocolV = data.optInt("v", 1)
		require(protocolV in 1..3) { "CosmicScans: unsupported image protocol v$protocolV" }

		// 3) open the session -> axis keys (+ optional pageCount)
		val (axis0, axis1, pageCount) = openSession(data, ecdhPair.private)
		IMAGE_SESSION_HEADERS[sessionId] = result.headers

		return ImageSession(
			sessionId = sessionId,
			axisKey0 = axis0,
			axisKey1 = axis1,
			protocolV = protocolV,
			signKey = if (protocolV == 3) ecdsaPair.private else null,
			pageCount = (pageCount ?: fallbackPageCount).also { require(it in 1..65535) { "Invalid page count: $it" } },
		)
	}

	/**
	 * Decrypt the sealed axis keys. Returns (axisKey0, axisKey1, pageCount?).
	 * In older protocol versions the server returns `axisKeys` in the clear
	 * (two hex strings); sealed keys use ECDH, HKDF-SHA256, and AES-GCM.
	 */
	private fun openSession(data: JSONObject, ecdhPrivate: java.security.PrivateKey): Triple<ByteArray, ByteArray, Int?> {
		val sessionId = data.getString("sessionId")
		val sealed = data.optJSONObject("sealed")
		if (sealed == null) {
			// clear-text legacy path
			val ak = data.optJSONArray("axisKeys") ?: error("session: no sealed keys and no axisKeys")
			val a0 = hexDecode(ak.getString(0))
			val a1 = hexDecode(ak.getString(1))
			require(a0.size == 32 && a1.size == 32) { "Invalid axis keys" }
			val pc = data.optInt("pageCount", -1).takeIf { it >= 0 }
			return Triple(a0, a1, pc)
		}
		val serverPub = decodeEcPubFromRawPoint(sealed.getString("pub"))
		val shared = KeyAgreement.getInstance("ECDH").apply {
			init(ecdhPrivate); doPhase(serverPub, true)
		}.generateSecret() // 32 bytes for P-256

		val aesKey: SecretKey = hkdfSha256(
			ikm = shared,
			salt = sessionId.toByteArray(Charsets.UTF_8),
			info = "cosmic-img-axis".toByteArray(Charsets.UTF_8),
			length = 32,
		)
		val iv = b64urlDecode(sealed.getString("iv"))
		val ct = b64urlDecode(sealed.getString("ct"))
		val plain = Cipher.getInstance("AES/GCM/NoPadding").apply {
			init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
			updateAAD(sessionId.toByteArray(Charsets.UTF_8))
		}.doFinal(ct)
		require(plain.size == 64 || plain.size == 66) { "unexpected axis key length ${plain.size}" }
		val a0 = plain.copyOfRange(0, 32)
		val a1 = plain.copyOfRange(32, 64)
		val pc = if (plain.size == 66) ((plain[64].toInt() and 0xff) shl 8) or (plain[65].toInt() and 0xff) else null
		return Triple(a0, a1, pc)
	}

	private data class WebViewSession(val data: JSONObject, val headers: ReaderHeaders)

	/**
	 * The host polls evaluateJavascript, which does not await Promises. Start a
	 * single widget and POST in its callback; return null until the result is
	 * available. The WebView may be detached and cannot guarantee interactive
	 * Turnstile challenges will succeed on every device.
	 */
	private suspend fun createSessionInWebView(slug: String, pub: String, dev: String): WebViewSession {
		val cData = JSONObject.quote(slug.replace(Regex("[^A-Za-z0-9_-]"), "_").take(255))
		val siteKey = JSONObject.quote(fetchTurnstileSiteKey())
		val endpoint = JSONObject.quote("$apiUrl/img/session")
		val payload = JSONObject().put("chapter_slug", slug).put("pub", pub).put("dev", dev)
		// These mirrors currently redirect to 04; open their observed target
		// directly because the host WebView may block cross-host redirects.
		val webDomain = when (domain.lowercase(Locale.ROOT)) {
			"02.cosmicscans.to", "03.cosmicscans.to" -> "04.cosmicscans.to"
			else -> domain
		}
		val expectedHost = JSONObject.quote(webDomain)
		val stateKey = JSONObject.quote("__cosmicParserSession_" + java.util.UUID.randomUUID())
		val script = """
			(() => {
			  if (!document.body || !document.head || location.hostname !== $expectedHost) return null;
			  let state = window[$stateKey];
			  if (!state) {
			    state = window[$stateKey] = { result: null };
			    const fail = msg => { if (!state.result) state.result = 'ERR:' + msg; };
			    const render = () => {
			      try {
			        const holder = document.createElement('div');
			        holder.style.cssText = 'position:fixed;top:10px;left:10px;z-index:2147483647';
			        document.body.appendChild(holder);
			        window.turnstile.render(holder, {
			          sitekey: $siteKey,
			          cData: $cData,
			          callback: token => {
			            const body = $payload;
			            body.turnstile_token = token;
			            fetch($endpoint, {
			              method: 'POST', headers: { 'Content-Type': 'application/json' },
			              body: JSON.stringify(body)
			            }).then(async response => {
			              const text = await response.text();
			              state.result = 'OK:' + JSON.stringify({
			                status: response.status, body: text,
			                userAgent: navigator.userAgent, origin: location.origin
			              });
			            }).catch(error => fail('Image session request failed: ' + String(error)));
			          },
			          'error-callback': () => fail('Turnstile verification failed'),
			          'expired-callback': () => fail('Turnstile token expired'),
			          'timeout-callback': () => fail('Turnstile timed out')
			        });
			      } catch (e) { fail(String(e)); }
			    };
			    if (window.turnstile && window.turnstile.render) render();
			    else {
			      const script = document.createElement('script');
			      script.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit';
			      script.onload = render;
			      script.onerror = () => fail('Turnstile script failed to load');
			      document.head.appendChild(script);
			    }
			  }
			  return state.result;
			})()
		""".trimIndent()
		val raw = context.evaluateJs("https://$webDomain/", script, 65_000L)
			?: error("CosmicScans: Turnstile tidak selesai di WebView; verifikasi interaktif mungkin diperlukan")
		val result = (runCatching { JSONTokener(raw).nextValue() }.getOrNull() as? String) ?: raw
		if (result.startsWith("ERR:")) error("CosmicScans: ${result.removePrefix("ERR:")}")
		require(result.startsWith("OK:")) { "CosmicScans: respons WebView tidak valid" }
		val envelope = JSONObject(result.removePrefix("OK:"))
		val response = runCatching { JSONObject(envelope.getString("body")) }.getOrNull()
		val status = envelope.getInt("status")
		if (status !in 200..299 || response == null || !response.optBoolean("success", false)) {
			val message = response?.optString("message")?.takeIf { it.isNotBlank() }
				?: "respons server tidak valid atau akses ditolak"
			error("CosmicScans sesi gambar HTTP $status: $message")
		}
		val userAgent = envelope.getString("userAgent").trim()
		val origin = envelope.getString("origin").trim()
		require(userAgent.isNotEmpty() && origin.startsWith("https://")) { "CosmicScans: identitas WebView tidak valid" }
		return WebViewSession(
			response.optJSONObject("data") ?: error("CosmicScans: data sesi gambar kosong"),
			ReaderHeaders(userAgent, origin),
		)
	}

	@Volatile
	private var cachedTurnstileSiteKey: String? = null
	private suspend fun fetchTurnstileSiteKey(): String {
		cachedTurnstileSiteKey?.let { return it }
		val cfg = webClient.httpGet("$apiUrl/img/config", apiHeaders).parseJson()
			.optJSONObject("data") ?: error("img/config missing data")
		val key = cfg.getString("turnstileSiteKey")
		cachedTurnstileSiteKey = key
		return key
	}

	// ---- small helpers ------------------------------------------------------

	private fun xorRepeating(data: ByteArray, key: ByteArray): ByteArray {
		val out = ByteArray(data.size)
		for (i in data.indices) out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
		return out
	}

	private fun b64url(b: ByteArray): String =
		Base64.getUrlEncoder().withoutPadding().encodeToString(b)

	private fun b64urlDecode(s: String): ByteArray {
		val pad = when (s.length % 4) { 2 -> "=="; 3 -> "="; else -> "" }
		return Base64.getUrlDecoder().decode(s + pad)
	}

	private fun hexDecode(s: String): ByteArray {
		require(s.length % 2 == 0)
		return ByteArray(s.length / 2) { i ->
			val hi = Character.digit(s[i * 2], 16)
			val lo = Character.digit(s[i * 2 + 1], 16)
			require(hi >= 0 && lo >= 0) { "Invalid hex" }
			((hi shl 4) or lo).toByte()
		}
	}

	/** HKDF-SHA256 (RFC 5869). Java has no built-in; implement extract+expand. */
	private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): SecretKeySpec {
		val mac = Mac.getInstance("HmacSHA256")
		// extract
		val prk = run {
			val realSalt = if (salt.isEmpty()) ByteArray(32) else salt
			mac.init(SecretKeySpec(realSalt, "HmacSHA256"))
			mac.doFinal(ikm)
		}
		// expand
		mac.init(SecretKeySpec(prk, "HmacSHA256"))
		val okm = ByteArray(length)
		var t = ByteArray(0)
		var pos = 0
		var counter: Byte = 1
		while (pos < length) {
			mac.reset()
			mac.init(SecretKeySpec(prk, "HmacSHA256"))
			mac.update(t)
			mac.update(info)
			mac.update(counter)
			t = mac.doFinal()
			val copy = minOf(t.size, length - pos)
			System.arraycopy(t, 0, okm, pos, copy)
			pos += copy
			counter++
		}
		return SecretKeySpec(okm, "AES")
	}

	/** Decode a base64url-encoded raw P-256 public point (65 bytes, 0x04||X||Y)
	 *  into a usable ECPublicKey. */
	private fun decodeEcPubFromRawPoint(b64Raw: String): PublicKey {
		val raw = b64urlDecode(b64Raw)
		require(raw.size == 65 && raw[0] == 0x04.toByte()) { "bad EC raw point" }
		// Wrap as X.509 SubjectPublicKeyInfo for P-256. The standard DER prefix
		// for an EC P-256 public key (uncompressed point) is fixed.
		val spki = ByteArray(P256_SPKI_PREFIX.size + raw.size)
		System.arraycopy(P256_SPKI_PREFIX, 0, spki, 0, P256_SPKI_PREFIX.size)
		System.arraycopy(raw, 0, spki, P256_SPKI_PREFIX.size, raw.size)
		return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
	}

	/** Convert a DER-encoded ECDSA signature to the raw r||s (64-byte) form
	 *  that WebCrypto's ECDSA produces and the server expects for v==3. */
	private fun derToRawP256(der: ByteArray): ByteArray {
		var i = 0
		require(der[i] == 0x30.toByte()); i++
		if (der[i].toInt() and 0x80 != 0) {
			val n = der[i].toInt() and 0x7f; i += 1 + n
		} else i++
		fun readInt(): ByteArray {
			require(der[i] == 0x02.toByte()); i++
			val len = der[i].toInt() and 0xff; i++
			val v = der.copyOfRange(i, i + len); i += len
			return v
		}
		val rBytes = readInt()
		val sBytes = readInt()
		fun to32(b: ByteArray): ByteArray {
			val stripped = if (b.isNotEmpty() && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
			val out = ByteArray(32)
			System.arraycopy(stripped, 0, out, 32 - stripped.size, stripped.size)
			return out
		}
		return to32(rBytes) + to32(sBytes)
	}

	private fun org.json.JSONArray?.toTags(): Set<MangaTag> {
		if (this == null) return emptySet()
		return (0 until length()).mapNotNullTo(LinkedHashSet()) { i ->
			val title = optString(i).trim().nullIfEmpty() ?: return@mapNotNullTo null
			MangaTag(key = title.lowercase(Locale.ENGLISH), title = title, source = source)
		}
	}

	/** Creator fields carry placeholders like "-" when nobody is credited. */
	private fun String?.realName(): String? = this?.trim()
		?.takeIf { it.isNotEmpty() && it.lowercase(Locale.ENGLISH) !in CREATOR_PLACEHOLDERS }

	private fun parseState(value: String?): MangaState? = when (value?.lowercase(Locale.ENGLISH)) {
		"ongoing" -> MangaState.ONGOING
		"completed", "complete" -> MangaState.FINISHED
		"hiatus", "on hiatus", "on-hold", "on hold" -> MangaState.PAUSED
		"dropped", "cancelled", "canceled" -> MangaState.ABANDONED
		else -> null
	}

	private companion object {
		private val IMAGE_SESSION_HEADERS = ConcurrentHashMap<String, ReaderHeaders>()
		private val REJECTED_IMAGE_SESSIONS = ConcurrentHashMap.newKeySet<String>()
		private const val MAX_FILTERED_REQUESTS = 5

		/** Leading value of a chapter label such as "530.5 HBD". */
		private val CHAPTER_NUMBER_REGEX = Regex("""^\s*(\d+(?:\.\d+)?)""")

		private val CREATOR_PLACEHOLDERS = setOf("-", "--", "?", "n/a", "na", "unknown", "null")

		/** DER prefix for an EC P-256 SubjectPublicKeyInfo with an uncompressed
		 *  point payload. Appending the 65-byte 0x04||X||Y point yields a valid
		 *  X.509 public key encoding. */
		private val P256_SPKI_PREFIX = byteArrayOf(
			0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86.toByte(), 0x48.toByte(),
			0xCE.toByte(), 0x3D, 0x02, 0x01, 0x06, 0x08, 0x2A, 0x86.toByte(),
			0x48.toByte(), 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
		)

		// A curated subset: the api reports ~87 distinct genre strings, most of
		// them one-off typos, weekday names or content types rather than genres.
		private val GENRES = listOf(
			"Action", "Adventure", "Comedy", "Drama", "Ecchi", "Fantasy", "Harem",
			"Historical", "Horror", "Isekai", "Josei", "Magic", "Martial Arts",
			"Mature", "Murim", "Mystery", "Psychological", "Regression",
			"Reincarnation", "Romance", "School Life", "Sci-fi", "Seinen",
			"Shoujo", "Shounen", "Slice of Life", "Sports", "Super Power",
			"Supernatural", "Survival", "System", "Thriller", "Tragedy",
		)
	}
}

// ---------------------------------------------------------------------------
//  Small Kotlin/Java interop helpers for EC key generation
// ---------------------------------------------------------------------------
private object KeyPairGeneratorCompat {
	// "EC" keys work for both ECDH (KeyAgreement) and ECDSA (Signature) on
	// both the JVM and Android; "ECDH" is not a universally available
	// KeyPairGenerator algorithm name, so don't use it here.
	fun ecdhP256(): java.security.KeyPair = keyPair("EC", "secp256r1")
	fun ecdsaP256(): java.security.KeyPair = keyPair("EC", "secp256r1")

	private fun keyPair(algorithm: String, curve: String): java.security.KeyPair {
		// No explicit provider: lets Android use its built-in EC provider and
		// the JVM use SunEC automatically.
		val gen = java.security.KeyPairGenerator.getInstance(algorithm)
		gen.initialize(java.security.spec.ECGenParameterSpec(curve), SecureRandom())
		return gen.generateKeyPair()
	}
}

/** Return the raw 65-byte uncompressed EC point (0x04 || X || Y) of an EC
 *  public key, matching WebCrypto's `exportKey('raw', ...)` output. */
private fun PublicKey.encodedRawPoint(): ByteArray {
	val ec = this as java.security.interfaces.ECPublicKey
	val w = ec.w
	val x = w.affineX.toByteArray()
	val y = w.affineY.toByteArray()
	val xb = ByteArray(32); System.arraycopy(stripLeading(x), 0, xb, 32 - stripLeading(x).size, stripLeading(x).size)
	val yb = ByteArray(32); System.arraycopy(stripLeading(y), 0, yb, 32 - stripLeading(y).size, stripLeading(y).size)
	return byteArrayOf(0x04) + xb + yb
}

private fun stripLeading(b: ByteArray): ByteArray {
	var i = 0
	while (i < b.size - 1 && b[i] == 0.toByte()) i++
	return b.copyOfRange(i, b.size)
}
