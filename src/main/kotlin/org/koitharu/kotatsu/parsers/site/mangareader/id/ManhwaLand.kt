package org.koitharu.kotatsu.parsers.site.mangareader.id

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.network.CloudFlareHelper
import org.koitharu.kotatsu.parsers.site.mangareader.MangaReaderParser

@MangaSourceParser("MANHWALAND", "ManhwaLand", "id", ContentType.HENTAI)
internal class ManhwaLand(context: MangaLoaderContext) :
	MangaReaderParser(
		context,
		MangaParserSource.MANHWALAND,
		"www.manhwaland.baby",
		pageSize = 20,
		searchPageSize = 10,
	) {

	override val configKeyDomain = ConfigKey.Domain(
		"www.manhwaland.baby",
		"manhwaland.baby",
		"manhwaland.mom",
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override val filterCapabilities: MangaListFilterCapabilities
		get() = super.filterCapabilities.copy(
			isTagsExclusionSupported = false,
		)

	override val datePattern = "MMM d, yyyy"

	override fun getRequestHeaders(): Headers = Headers.Builder()
		.add("Referer", "https://$domain/")
		.add("Origin", "https://$domain")
		.build()

	override fun intercept(chain: Interceptor.Chain): Response {
		val req = chain.request()
		val host = req.url.host
		val isImageHost = host.contains("manhwaland", ignoreCase = true) ||
			host.contains("wp.com", ignoreCase = true) ||
			host.contains("cdn", ignoreCase = true) ||
			req.url.encodedPath.endsWith(".jpg") ||
			req.url.encodedPath.endsWith(".jpeg") ||
			req.url.encodedPath.endsWith(".png") ||
			req.url.encodedPath.endsWith(".webp")

		val newReq = if (isImageHost) {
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
		return response
	}
}