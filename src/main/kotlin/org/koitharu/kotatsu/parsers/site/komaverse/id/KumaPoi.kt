package org.koitharu.kotatsu.parsers.site.komaverse.id

import org.koitharu.kotatsu.parsers.site.komaverse.KomaVerseParser
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource

@MangaSourceParser("KUMAPOI", "KumaPoi", "id", ContentType.HENTAI)
internal class KumaPoi(context: MangaLoaderContext) :
    KomaVerseParser(context, MangaParserSource.KUMAPOI, "kumapoi.cc", "kombatch.cc")
