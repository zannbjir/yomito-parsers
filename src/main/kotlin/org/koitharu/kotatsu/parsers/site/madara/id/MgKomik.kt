package org.koitharu.kotatsu.parsers.site.madara.id

import okhttp3.Headers
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.madara.MadaraParser
import java.util.*
import kotlin.random.Random

@MangaSourceParser("MGKOMIK", "MgKomik", "id")
internal class Mgkomik(context: MangaLoaderContext) :
	MadaraParser(context, MangaParserSource.MGKOMIK, "id.mgkomik.cc", 20) {

	/*
	 * id.mgkomik.cc is the real Madara install — mgkomik.id / mgkomik.my.id are
	 * just Tailwind landing pages that link out to it (and to web1.mgkomik.cc,
	 * web.mgnime.com, web.mgnovel.id, komentar.mgkomik.cc, all of which are the
	 * same origin behind Cloudflare).
	 *
	 * As of Dec 2025 the whole *.mgkomik.cc / mgnime / mgnovel cluster sits
	 * behind a Cloudflare *managed* challenge: every endpoint returns the
	 * "Just a moment..." interstitial with HTTP 403 to a plain HTTP client.
	 * This is NOT beatable by headers — verified by hand against
	 * id.mgkomik.cc/komik/ with a real Chrome UA plus every combination of
	 * X-Requested-With, Sec-Fetch-*, random UA and Referer; all still 403.
	 * Only JavaScript execution can clear it, which in Kotatsu means the
	 * Cloudflare interceptor (the WebView solves the challenge and the
	 * resulting cf_clearance cookie is replayed on the OkHttp client).
	 *
	 * Therefore InterceptCloudflare MUST stay on. The header set below is the
	 * belt-and-braces part: once cf_clearance is held, Madara's own WAF still
	 * sniffs the request, and a browser-faithful header set plus a random
	 * X-Requested-With is what the upstream parser uses to keep it happy.
	 *
	 * The headers are layered on top of super.getRequestHeaders() rather than
	 * built from scratch so the User-Agent stays the userAgentKey value — the
	 * same UA the WebView used to obtain cf_clearance. Mismatching the UA would
	 * invalidate the cookie and the 403 would come back immediately.
	 *
	 * If the source still 403s after this, the bottleneck is the app's CF
	 * solver, not the parser: update Kotatsu, then in the source settings
	 * clear the site's cookies so the interceptor is forced to re-run against
	 * the current Cloudflare fingerprint.
	 */

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override val tagPrefix = "genres/"
	override val listUrl = "komik/"
	override val datePattern = "dd MMM yy"
	override val stylePage = ""
	override val sourceLocale: Locale = Locale.ENGLISH

	// One random token per parser instance is enough — Madara's WAF accepts any
	// non-empty alphanumeric string, it just rejects the well-known ones
	// ("XMLHttpRequest", "") that scrapers send by default.
	private val xRequestedWith = generateRandomString(Random.Default.nextInt(13, 21))

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,image/apng,*/*;q=0.8")
		.set("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
		.add("Sec-Fetch-Dest", "document")
		.add("Sec-Fetch-Mode", "navigate")
		.add("Sec-Fetch-Site", "same-origin")
		.add("Sec-Fetch-User", "?1")
		.add("Upgrade-Insecure-Requests", "1")
		.add("X-Requested-With", xRequestedWith)
		.set("Referer", "https://$domain/")
		.build()

	private fun generateRandomString(length: Int): String {
		val charset = "HALOGaES.BCDFHIJKMNPQRTUVWXYZbcdefghijklmnopqrstuvwxyz0123456789"
		return (1..length)
			.map { charset.random() }
			.joinToString("")
	}
}
