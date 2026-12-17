package org.koitharu.kotatsu.parsers.site.komaverse.id

import org.koitharu.kotatsu.parsers.site.komaverse.KomaVerseParser
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaParserSource

@MangaSourceParser("SEKTEDOUJIN", "SekteDoujin", "id", ContentType.HENTAI)
internal class Sektedoujin(context: MangaLoaderContext) :
    KomaVerseParser(context, MangaParserSource.SEKTEDOUJIN, "sektedoujin.cc")
