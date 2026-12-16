package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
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

	override val configKeyDomain = ConfigKey.Domain("02.cosmicscans.to", "04.cosmicscans.to", "03.cosmicscans.to")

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

	// ------------------------------------------------------------------------
	//  IMAGE PROTOCOL — replaces the old "just use the trap URL" code
	// ------------------------------------------------------------------------
	//
	// IMPORTANT: the URLs that /readingPage returns in `data.chapters` are
	// *decoys*. They are all of the form
	//     https://cdncid.csmcscns.id/v1/manga/img/trap/<N>
	// and every one of them answers with the SAME watermark JPEG (the
	// `trapImageUrl` advertised by /img/config). The website never loads
	// those URLs for the real pages — it builds a signed, time-limited URL
	// per page through the protocol below (reverse-engineered from the
	// site's bundled reader, chunks/DTep9hfp.js):
	//
	//   1. Generate an ephemeral ECDH P-256 keypair (-> `pub`,
	//      base64url of the raw 65-byte point) AND an ECDSA P-256 keypair
	//      (-> `dev`, base64url of the SPKI/X.509 public key).
	//   2. POST /v1/manga/img/session
	//         { turnstile_token, chapter_slug, pub, dev }
	//      The server validates the Cloudflare Turnstile token, then seals
	//      the per-chapter "axis" keys to the client's ECDH public key:
	//         { sessionId, sealed: { pub, iv, ct }, v }
	//   3. Open the session: ECDH -> 32 shared bytes -> HKDF-SHA256
	//      (salt = sessionId, info = "cosmic-img-axis") -> AES-256-GCM key.
	//      Decrypt sealed.ct (aad = sessionId, iv = sealed.iv) -> 64 bytes
	//      = axisKeys[0] (32) || axisKeys[1] (32); if 66 bytes the trailing
	//      two are pageCount (big-endian).
	//   4. Per-page token (kt):
	//        a = axisKeys[0], o = axisKeys[1]          (raw 32-byte values)
	//        s = "$chapterSlug:$index:$timestampMs"
	//        c = s XOR o                              (o repeats)
	//        u = HMAC-SHA256(a, c)
	//        token = "$sessionId.$b64url(u).$b64url(c)"
	//        if v == 3: token += ".${b64url(ECDSA-SHA256(clientSignKey, c))}"
	//                     (ECDSA in WebCrypto raw r||s form, 64 bytes)
	//   5. Real image URL = https://cdncid.csmcscns.id/v1/manga/img/r/<token>
	//                        (optionally ?w=<width> on narrow screens)
	//
	// The token embeds the current time, so it expires: it MUST be minted
	// at load time, not in getPages(). Therefore getPages() returns
	// MangaPage objects whose `url` carries the session + page index
	// (encoded as a custom scheme), and getPageUrl() mints a fresh token
	// per request. Kotatsu calls getPageUrl() right before loading each
	// image, which is exactly when we want to mint it.
	//
	// THE TURNSTILE BLOCKER
	// ---------------------
	// Step 2 strictly requires a Cloudflare Turnstile token for site key
	// 0x4AAAAAAFrnsF7VWVgNrK9k. Such a token can only be issued for an
	// allow-listed origin (the CosmicScans site) inside a real browser;
	// headless automation is detected and the widget loops forever. So the
	// token cannot be produced by plain HTTP. Kotatsu's MangaLoaderContext
	// exposes evaluateJs(baseUrl, script) which, in the real app, runs the
	// script inside an actual WebView on the site origin — the user solves
	// the Turnstile once and we read the token back. obtainTurnstileToken()
	// below does exactly that. If evaluateJs is unavailable or the token
	// cannot be obtained, opening the chapter fails with a clear error
	// rather than silently returning the watermark images.
	// ------------------------------------------------------------------------

	/** Tiny header added to a page's `url` so getPageUrl() recognises it. */
	private val pageUrlScheme = "cosmic://page?"

	/** Cached open image sessions, keyed by chapter slug. The session itself
	 *  is server-side and lives long enough to read a chapter; we only
	 *  re-mint the per-page token (which is the time-limited part). */
	private val sessions = ConcurrentHashMap<String, ImageSession>()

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

		// `readingPage` still tells us the real page count and whether the
		// chapter redirects elsewhere — its `chapters` array length is the
		// only trustworthy signal (the URLs it holds are the trap decoys).
		val reading = webClient.httpGet("$apiUrl/readingPage/$slug", apiHeaders).parseJson()
			.optJSONObject("data") ?: return emptyList()
		if (reading.getStringOrNull("redirect_link") != null) {
			return emptyList()
		}
		val fallbackPageCount = reading.optJSONArray("chapters")?.length() ?: 0

		// Establish (or reuse) the signed image session for this chapter.
		val session = sessions[slug] ?: establishSession(slug, fallbackPageCount).also {
			sessions[slug] = it
		}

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
		val session = sessions[slug] ?: error("image session expired; reopen the chapter")

		val now = System.currentTimeMillis()
		val s = "$slug:$index:$now".toByteArray(Charsets.UTF_8)
		val c = xorRepeating(s, session.axisKey1)
		val u = Mac.getInstance("HmacSHA256").apply {
			init(SecretKeySpec(session.axisKey0, "HmacSHA256"))
		}.doFinal(c)
		var token = "${session.sessionId}.${b64url(u)}.${b64url(c)}"
		if (session.protocolV >= 3 && session.signKey != null) {
			val derSig = Signature.getInstance("SHA256withECDSA").apply {
				initSign(session.signKey)
				update(c)
			}.sign()
			token += ".${b64url(derToRawP256(derSig))}"
		}
		return "$apiUrl/img/r/$token"
	}

	/** Drive the full handshake for one chapter and store the result. */
	private suspend fun establishSession(slug: String, fallbackPageCount: Int): ImageSession {
		// 1) client keypairs
		val ecdhPair = KeyPairGeneratorCompat.ecdhP256()
		val ecdsaPair = KeyPairGeneratorCompat.ecdsaP256()
		val pub = b64url(ecdhPair.public.encodedRawPoint())
		val dev = b64url(ecdsaPair.public.encoded) // X.509/SPKI DER

		// 2) POST /img/session — needs a Cloudflare Turnstile token.
		val turnstileToken = obtainTurnstileToken()
		val body = JSONObject().apply {
			put("turnstile_token", turnstileToken)
			put("chapter_slug", slug)
			put("pub", pub)
			put("dev", dev)
		}
		val resp = webClient.httpPost(
			"$apiUrl/img/session".toHttpUrl(),
			body,
			apiHeaders,
		).parseJson()
		if (!resp.optBoolean("success", false)) {
			throw Exception("CosmicScans image session failed: ${resp.optString("message")}")
		}
		val data = resp.optJSONObject("data") ?: error("session: missing data")
		val sessionId = data.getString("sessionId")
		val protocolV = data.optInt("v", 1)

		// 3) open the session -> axis keys (+ optional pageCount)
		val (axis0, axis1, pageCount) = openSession(data, ecdhPair.private)

		return ImageSession(
			sessionId = sessionId,
			axisKey0 = axis0,
			axisKey1 = axis1,
			protocolV = protocolV,
			signKey = if (protocolV >= 3) ecdsaPair.private else null,
			pageCount = pageCount ?: fallbackPageCount,
		)
	}

	/**
	 * Decrypt the sealed axis keys. Returns (axisKey0, axisKey1, pageCount?).
	 * In older protocol versions the server returns `axisKeys` in the clear
	 * (two hex strings); in v>=2 they are AES-GCM sealed to the client ECDH
	 * key as described in the protocol note above.
	 */
	private fun openSession(data: JSONObject, ecdhPrivate: java.security.PrivateKey): Triple<ByteArray, ByteArray, Int?> {
		val sessionId = data.getString("sessionId")
		val sealed = data.optJSONObject("sealed")
		if (sealed == null) {
			// clear-text legacy path
			val ak = data.optJSONArray("axisKeys") ?: error("session: no sealed keys and no axisKeys")
			val a0 = hexDecode(ak.getString(0))
			val a1 = hexDecode(ak.getString(1))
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
		val pc = if (plain.size == 66) (plain[64].toInt() and 0xff shl 8) or (plain[65].toInt() and 0xff) else null
		return Triple(a0, a1, pc)
	}

	/**
	 * Obtain a Cloudflare Turnstile token for site key
	 * 0x4AAAAAAFrnsF7VWVgNrK9k on the CosmicScans origin. The token can only
	 * be minted by the real Turnstile widget running on an allow-listed
	 * origin, so we ask the host WebView (via MangaLoaderContext.evaluateJs)
	 * to render it on a CosmicScans page and return the callback value.
	 *
	 * If the host does not provide a capable WebView (evaluateJs unavailable
	 * or no DOM/crypto.subtle), this throws — opening the chapter fails with
	 * a clear message instead of silently serving the watermark images.
	 */
	private suspend fun obtainTurnstileToken(): String {
		// The script renders an explicit Turnstile widget on the page and
		// resolves the Promise with the token the widget hands back. It runs
		// in the CosmicScans origin so the site key is accepted.
		val siteKey = fetchTurnstileSiteKey()
		val script = """
			(async () => {
				if (typeof turnstile === 'undefined') {
					await new Promise((res, rej) => {
						const s = document.createElement('script');
						s.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit';
						s.async = true; s.onload = res; s.onerror = () => rej('turnstile-load-failed');
						document.head.appendChild(s);
					});
				}
				return await new Promise((resolve, reject) => {
					const holder = document.createElement('div');
					holder.style.position = 'fixed';
					holder.style.top = '10px'; holder.style.left = '10px';
					holder.style.zIndex = '2147483647';
					document.body.appendChild(holder);
					const t = window.turnstile.render(holder, {
						sitekey: '$siteKey',
						theme: 'light',
						callback: resolve,
						'error-callback': () => reject('turnstile-error'),
						'expired-callback': () => reject('turnstile-expired'),
						'timeout-callback': () => reject('turnstile-timeout'),
					});
					setTimeout(() => { try { window.turnstile.remove(t); } catch (e) {} reject('turnstile-timeout'); }, 60000);
				});
			})()
		""".trimIndent()
		val token = context.evaluateJs("https://$domain/", script, 60_000L)
			?: throw Exception("CosmicScans requires a Cloudflare Turnstile token that can only be obtained in a browser. Open the source in WebView once to solve it.")
		return token.trim().trim('"')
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
			((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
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