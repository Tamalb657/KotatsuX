package org.koitharu.kotatsu.local.data.output

import org.koitharu.kotatsu.core.model.isLocal
import org.koitharu.kotatsu.core.model.isNsfw
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.InputStream
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Standard ComicRack / Anansi ComicInfo.xml writer & reader so external CBZ/CBR readers
 * (Komga, Kavita, Mihon, CDisplayEx, Panels, Chunky, etc.) detect author, tags, description,
 * and source URL automatically, and KotatsuX can read external ComicInfo.xml files back.
 */
object ComicInfoMetadata {

	const val ENTRY_NAME = "ComicInfo.xml"

	data class Data(
		val title: String? = null,
		val series: String? = null,
		val altTitles: Set<String> = emptySet(),
		val summary: String? = null,
		val authors: Set<String> = emptySet(),
		val tags: Set<String> = emptySet(),
		val publisher: String? = null,
		val webUrl: String? = null,
		val pageCount: Int? = null,
		val contentRating: ContentRating? = null,
	)

	fun buildXml(
		manga: Manga,
		chapter: MangaChapter? = null,
		pageCount: Int? = null,
	): String {
		val sb = StringBuilder(512)
		sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
		sb.append("<ComicInfo xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">\n")

		val displayTitle = chapter?.title?.takeIf { it.isNotBlank() } ?: manga.title
		appendTag(sb, "Title", displayTitle)
		appendTag(sb, "Series", manga.title)

		if (manga.altTitles.isNotEmpty()) {
			appendTag(sb, "AlternateSeries", manga.altTitles.joinToString(", "))
		}
		if (chapter != null && chapter.number > 0f) {
			val numStr = if (chapter.number % 1f == 0f) {
				chapter.number.toInt().toString()
			} else {
				chapter.number.toString()
			}
			appendTag(sb, "Number", numStr)
		}
		if (chapter != null && chapter.volume > 0) {
			appendTag(sb, "Volume", chapter.volume.toString())
		}
		val summary = manga.description?.let(::stripHtml)?.takeIf { it.isNotBlank() }
		if (summary != null) {
			appendTag(sb, "Summary", summary)
		}
		val authors = manga.authors.filter { it.isNotBlank() }
		if (authors.isNotEmpty()) {
			appendTag(sb, "Writer", authors.joinToString(", "))
		}
		if (!manga.isLocal && manga.source.name.isNotBlank()) {
			appendTag(sb, "Publisher", manga.source.name)
		}
		val tagNames = manga.tags.mapNotNull { it.title.trim().takeIf { t -> t.isNotEmpty() } }.distinct()
		if (tagNames.isNotEmpty()) {
			val joined = tagNames.joinToString(", ")
			appendTag(sb, "Genre", joined)
			appendTag(sb, "Tags", joined)
		}
		val webUrl = manga.publicUrl.trim().takeIf { it.isNotEmpty() && !it.startsWith("file:") }
		if (webUrl != null) {
			appendTag(sb, "Web", webUrl)
		}
		if (pageCount != null && pageCount > 0) {
			appendTag(sb, "PageCount", pageCount.toString())
		}
		val ageRating = when {
			manga.contentRating == ContentRating.ADULT || manga.isNsfw -> "Adults Only 18+"
			manga.contentRating == ContentRating.SUGGESTIVE -> "Teen"
			else -> null
		}
		if (ageRating != null) {
			appendTag(sb, "AgeRating", ageRating)
		}
		appendTag(sb, "Manga", "Yes")
		val notes = buildString {
			append("Downloaded with KotatsuX")
			if (!manga.isLocal && manga.source.name.isNotBlank()) {
				append(" from ").append(manga.source.name)
			}
			if (webUrl != null) {
				append(" (").append(webUrl).append(')')
			}
		}
		appendTag(sb, "Notes", notes)
		sb.append("</ComicInfo>\n")
		return sb.toString()
	}

	fun parse(input: InputStream): Data? = runCatching {
		val text = input.bufferedReader(Charsets.UTF_8).readText()
		parse(text)
	}.getOrNull()

	fun parse(xml: String): Data? = runCatching {
		val factory = DocumentBuilderFactory.newInstance().apply {
			isNamespaceAware = false
		}
		val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
		val root = doc.documentElement ?: return@runCatching null

		var title: String? = null
		var series: String? = null
		val altTitles = LinkedHashSet<String>()
		var summary: String? = null
		val authors = LinkedHashSet<String>()
		val tags = LinkedHashSet<String>()
		var publisher: String? = null
		var webUrl: String? = null
		var pageCount: Int? = null
		var contentRating: ContentRating? = null

		val children = root.childNodes
		for (i in 0 until children.length) {
			val node = children.item(i) as? Element ?: continue
			val tagName = node.tagName.substringAfter(':').lowercase()
			val value = node.textContent?.trim().orEmpty()
			if (value.isEmpty()) continue
			when (tagName) {
				"title" -> title = value
				"series" -> series = value
				"alternateseries" -> splitCommaList(value, altTitles)
				"summary" -> summary = value
				"writer", "penciller", "inker", "author" -> splitCommaList(value, authors)
				"genre", "tags" -> splitCommaList(value, tags)
				"publisher" -> publisher = value
				"web" -> {
					val firstUrl = value.split(Regex("\\s+")).firstOrNull {
						it.startsWith("http://", ignoreCase = true) ||
							it.startsWith("https://", ignoreCase = true)
					} ?: value
					webUrl = firstUrl
				}

				"pagecount" -> pageCount = value.toIntOrNull()
				"agerating" -> {
					val lower = value.lowercase()
					contentRating = when {
						"18+" in lower || "adult" in lower || "x18" in lower -> ContentRating.ADULT
						"mature" in lower || "teen" in lower || "17+" in lower -> ContentRating.SUGGESTIVE
						else -> contentRating
					}
				}
			}
		}

		if (title == null && series == null && authors.isEmpty() && tags.isEmpty() && summary == null && webUrl == null) {
			null
		} else {
			Data(
				title = title,
				series = series,
				altTitles = altTitles,
				summary = summary,
				authors = authors,
				tags = tags,
				publisher = publisher,
				webUrl = webUrl,
				pageCount = pageCount,
				contentRating = contentRating,
			)
		}
	}.getOrNull()

	private fun splitCommaList(raw: String, dest: MutableCollection<String>) {
		for (part in raw.split(',', ';')) {
			val clean = part.trim()
			if (clean.isNotEmpty()) {
				dest += clean
			}
		}
	}

	private fun appendTag(sb: StringBuilder, name: String, value: String) {
		sb.append("  <").append(name).append('>')
		appendEscapedXml(sb, value)
		sb.append("</").append(name).append(">\n")
	}

	private fun appendEscapedXml(sb: StringBuilder, value: String) {
		for (ch in value) {
			when (ch) {
				'&' -> sb.append("&amp;")
				'<' -> sb.append("&lt;")
				'>' -> sb.append("&gt;")
				'"' -> sb.append("&quot;")
				'\'' -> sb.append("&apos;")
				else -> if (ch.code >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') {
					sb.append(ch)
				}
			}
		}
	}

	private fun stripHtml(text: String): String {
		if ('<' !in text) return text.trim()
		return text
			.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
			.replace(Regex("</p\\s*>", RegexOption.IGNORE_CASE), "\n")
			.replace(Regex("<[^>]+>"), "")
			.replace("&amp;", "&")
			.replace("&lt;", "<")
			.replace("&gt;", ">")
			.replace("&quot;", "\"")
			.replace("&#39;", "'")
			.replace("&nbsp;", " ")
			.replace(Regex("\n{3,}"), "\n\n")
			.trim()
	}
}
