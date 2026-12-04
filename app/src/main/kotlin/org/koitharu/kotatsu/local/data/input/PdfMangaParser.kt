package org.koitharu.kotatsu.local.data.input

import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.koitharu.kotatsu.core.model.LocalMangaSource
import org.koitharu.kotatsu.core.util.ext.URI_SCHEME_PDF
import org.koitharu.kotatsu.core.util.ext.isHttpUrl
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.local.domain.model.LocalManga
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.util.longHashCode
import org.koitharu.kotatsu.parsers.util.toTitleCase
import java.io.File
import java.io.IOException

/**
 * Reads manga from a PDF file via [PdfRenderer]. The whole document is a single chapter;
 * pages are rendered on demand by [org.koitharu.kotatsu.core.image.PdfPageFetcher].
 *
 * A file the PDF engine cannot open (e.g. written by a bugged older build, or damaged)
 * must never crash the caller: it degrades to a manga without chapters and empty pages.
 */
class PdfMangaParser(private val file: File) {

	private fun <R> withRenderer(block: (PdfRenderer) -> R): R {
		ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
			PdfRenderer(pfd).use { renderer ->
				return block(renderer)
			}
		}
	}

	private fun pageCountOrNull(): Int? = try {
		withRenderer { it.pageCount }
	} catch (e: Exception) {
		e.printStackTraceDebug()
		null
	}

	suspend fun getManga(withDetails: Boolean): LocalManga = runInterruptible(Dispatchers.IO) {
		val count = pageCountOrNull()
		val meta = PdfMetadataReader.read(file)
		val title = meta?.title?.takeIf { it.isNotBlank() }
			?: file.name.removeSuffix(".pdf").removeSuffix(".PDF").replace('_', ' ').toTitleCase()
		val publicUrl = meta?.sourceUrl?.takeIf { it.isHttpUrl() } ?: file.toUri().toString()
		val tags = meta?.tags?.mapTo(LinkedHashSet()) { tagTitle ->
			MangaTag(
				title = tagTitle.toTitleCase(),
				key = tagTitle.lowercase(),
				source = LocalMangaSource,
			)
		}.orEmpty()
		val manga = Manga(
			id = file.absolutePath.longHashCode(),
			title = title,
			url = file.toUri().toString(),
			publicUrl = publicUrl,
			source = LocalMangaSource,
			coverUrl = if (count != null && count > 0) buildPageUri(0).toString() else null,
			chapters = if (withDetails && count != null && count > 0) {
				listOf(
					MangaChapter(
						id = "0:all_pages".longHashCode(),
						title = "All pages",
						number = 1f,
						volume = 0,
						source = LocalMangaSource,
						uploadDate = 0L,
						url = buildChapterUri().toString(),
						scanlator = null,
						branch = null,
					),
				)
			} else {
				null
			},
			altTitles = emptySet(),
			rating = -1f,
			contentRating = null,
			tags = tags,
			state = null,
			authors = meta?.authors.orEmpty(),
			largeCoverUrl = null,
			description = meta?.description,
		)
		LocalManga(manga, file)
	}

	suspend fun getMangaInfo(): Manga? = getManga(withDetails = false).manga

	suspend fun getPages(chapter: MangaChapter): List<MangaPage> = runInterruptible(Dispatchers.IO) {
		val count = pageCountOrNull() ?: return@runInterruptible emptyList()
		(0 until count).map { index ->
			val url = buildPageUri(index).toString()
			MangaPage(
				id = url.longHashCode(),
				url = url,
				preview = null,
				source = LocalMangaSource,
			)
		}
	}

	private fun buildChapterUri(): Uri = file.toUri().buildUpon()
		.fragment(PDF_FRAGMENT_ALL)
		.build()

	private fun buildPageUri(index: Int): Uri = file.toUri().buildUpon()
		.scheme(URI_SCHEME_PDF)
		.fragment(index.toString())
		.build()

	private companion object {

		const val PDF_FRAGMENT_ALL = "all"
	}
}
