package org.koitharu.kotatsu.parsers.site.mangareader.id

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.network.CloudFlareHelper
import org.koitharu.kotatsu.parsers.site.mangareader.MangaReaderParser

@MangaSourceParser("KOMIKINDO_LIVE", "Komikindo", "id", ContentType.HENTAI)
internal class KomikindoLive(context: MangaLoaderContext) :
	MangaReaderParser(
		context,
		MangaParserSource.KOMIKINDO_LIVE,
		"komikindo.blog",
		pageSize = 20,
		searchPageSize = 10,
	) {

	override val configKeyDomain = ConfigKey.Domain(
		"komikindo.blog",
		"komikindo.art",
		"komikindo.live",
	)

	override val datePattern = "MMMM d, yyyy"

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("Referer", "https://$domain/")
		.add("Origin", "https://$domain")
		.build()

	override fun intercept(chain: Interceptor.Chain): Response {
		val req = chain.request()
		val host = req.url.host
		val needsReferer = host.contains("linksaya", ignoreCase = true) ||
			host.contains("komikindo", ignoreCase = true) ||
			req.url.encodedPath.contains("/storage/")

		val newReq = if (needsReferer) {
			req.newBuilder()
				.header("Referer", "https://$domain/")
				.header("Origin", "https://$domain")
				.build()
		} else {
			req
		}

		val response = chain.proceed(newReq)
		if (CloudFlareHelper.checkResponseForProtection(response) != CloudFlareHelper.PROTECTION_NOT_DETECTED) {
			response.close()
			context.requestBrowserAction(this, "https://$domain/")
		}
		
		if (response.code == 403 && needsReferer) {
			response.close()
			return chain.proceed(
				req.newBuilder()
					.header("Referer", "https://$domain/")
					.header("Origin", "https://$domain")
					.header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
					.build(),
			)
		}
		return response
	}
}