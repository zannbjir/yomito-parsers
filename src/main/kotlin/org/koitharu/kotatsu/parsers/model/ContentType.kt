package org.koitharu.kotatsu.parsers.model

public enum class ContentType {

	/**
	 * Standard manga, manhua, webtoons, etc
	 */
	MANGA,

	MANHWA,

	MANHUA,

	/**
	 * Use this if the source provides mostly nsfw content.
	 */
	HENTAI,

	/**
	 * Western comics
	 */
	COMICS,

	NOVEL,

	/**
	 * Use this type if no other suits your needs. For example, for an indie manga
	 */

	ONE_SHOT,
	DOUJINSHI,
	IMAGE_SET,
	ARTIST_CG,
	GAME_CG,
	OTHER,

	/**
	 * A text source: books. Chapters are text, not images, and are delivered exactly as for [NOVEL]: one page whose
	 * `url` is the chapter's own url, and a `data:text/html;charset=utf-8;base64,...` url from `getPageUrl`.
	 */
	BOOK,
}
