package org.koitharu.kotatsu.local.data.input

import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.koitharu.kotatsu.core.model.LocalMangaSource
import org.koitharu.kotatsu.core.util.AlphanumComparator
import org.koitharu.kotatsu.core.util.ext.isHttpUrl
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.core.util.ext.toRarUri
import org.koitharu.kotatsu.local.domain.model.LocalManga
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.util.longHashCode
import org.koitharu.kotatsu.parsers.util.toTitleCase
import java.io.File

/**
 * Reads manga from a `.cbr` / `.rar` archive (both RAR4 and RAR5 via [CbrArchive]).
 * Supports `ComicInfo.xml` metadata and groups subdirectories inside the archive as chapters.
 */
class CbrMangaParser(private val file: File) {

	suspend fun getManga(withDetails: Boolean): LocalManga = runInterruptible(Dispatchers.IO) {
		val listing = runCatching { CbrArchive.listEntries(file) }
			.onFailure { it.printStackTraceDebug() }
			.getOrElse { CbrArchive.Listing(emptyList(), null) }

		val meta = listing.comicInfo
		val fallbackTitle = file.name.substringBeforeLast('.').replace('_', ' ').toTitleCase()
		val title = meta?.series?.takeIf { it.isNotBlank() }
			?: meta?.title?.takeIf { it.isNotBlank() }
			?: fallbackTitle
		val publicUrl = meta?.webUrl?.takeIf { it.isHttpUrl() } ?: file.toUri().toString()
		val tags = meta?.tags?.mapTo(LinkedHashSet()) { tagTitle ->
			MangaTag(
				title = tagTitle.toTitleCase(),
				key = tagTitle.lowercase(),
				source = LocalMangaSource,
			)
		}.orEmpty()
		val coverEntry = listing.imageEntries.firstOrNull()

		val chapters = if (withDetails && listing.imageEntries.isNotEmpty()) {
			groupChapters(listing.imageEntries).entries.mapIndexed { i, (folder, _) ->
				val chapterTitle = if (folder.isEmpty()) {
					meta?.title?.takeIf { it.isNotBlank() && it != title } ?: "All pages"
				} else {
					folder.substringAfterLast('/').replace('_', ' ').toTitleCase()
				}
				MangaChapter(
					id = "$i:$folder".longHashCode(),
					title = chapterTitle,
					number = (i + 1).toFloat(),
					volume = 0,
					source = LocalMangaSource,
					uploadDate = 0L,
					url = file.toUri().buildUpon().fragment(folder).build().toString(),
					scanlator = null,
					branch = null,
				)
			}
		} else {
			null
		}

		val manga = Manga(
			id = file.absolutePath.longHashCode(),
			title = title,
			url = file.toUri().toString(),
			publicUrl = publicUrl,
			source = LocalMangaSource,
			coverUrl = coverEntry?.let { file.toRarUri(it).toString() },
			chapters = chapters,
			altTitles = meta?.altTitles.orEmpty(),
			rating = -1f,
			contentRating = meta?.contentRating,
			tags = tags,
			state = null,
			authors = meta?.authors.orEmpty(),
			largeCoverUrl = null,
			description = meta?.summary,
		)
		LocalManga(manga, file)
	}

	suspend fun getMangaInfo(): Manga? = getManga(withDetails = false).manga

	suspend fun getPages(chapter: MangaChapter): List<MangaPage> = runInterruptible(Dispatchers.IO) {
		val targetFolder = chapter.url.toUri().fragment.orEmpty()
		val listing = runCatching { CbrArchive.listEntries(file) }
			.onFailure { it.printStackTraceDebug() }
			.getOrElse { return@runInterruptible emptyList() }
		val grouped = groupChapters(listing.imageEntries)
		val entries = grouped[targetFolder]
			?: if (grouped.size == 1) grouped.values.first() else emptyList()
		entries.map { entryName ->
			val pageUrl = file.toRarUri(entryName).toString()
			MangaPage(
				id = pageUrl.longHashCode(),
				url = pageUrl,
				preview = null,
				source = LocalMangaSource,
			)
		}
	}

	companion object {

		internal fun groupChapters(entries: List<String>): LinkedHashMap<String, List<String>> {
			val byDir = HashMap<String, MutableList<String>>()
			for (entry in entries) {
				val dir = entry.substringBeforeLast('/', "")
				byDir.getOrPut(dir) { ArrayList() }.add(entry)
			}
			val comparator = AlphanumComparator()
			val sortedKeys = byDir.keys.sortedWith(comparator)
			val result = LinkedHashMap<String, List<String>>(sortedKeys.size)
			for (key in sortedKeys) {
				result[key] = byDir.getValue(key).sortedWith(comparator)
			}
			return result
		}
	}
}
