package org.koitharu.kotatsu.local.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koitharu.kotatsu.local.data.input.CbrMangaParser
import java.io.File

class LocalDiscoveryAndCbrGroupingTest {

	@get:Rule
	val tempFolder = TemporaryFolder()

	@Test
	fun multiFolderDiscoveryScansNestedArchivesAndDeduplicates() {
		val rootA = tempFolder.newFolder("LibraryA")
		val rootB = tempFolder.newFolder("LibraryB")
		val subBooks = File(rootA, "SubBooks").apply { mkdirs() }
		val deepBooks = File(subBooks, "AuthorX").apply { mkdirs() }
		val unpackedManga = File(rootA, "UnpackedManga").apply { mkdirs() }
		val indexedManga = File(rootA, "KotatsuSeries").apply { mkdirs() }
		val skippedFolder = File(rootA, "Ignored").apply { mkdirs() }

		val cbr1 = File(rootA, "comic1.cbr").apply { writeBytes(byteArrayOf(1, 2, 3)) }
		val pdf1 = File(subBooks, "book1.pdf").apply { writeBytes(byteArrayOf(1, 2, 3)) }
		val epub1 = File(deepBooks, "novel1.epub").apply { writeBytes(byteArrayOf(1, 2, 3)) }
		val cbz2 = File(rootB, "manga2.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
		val linkedOutside = File(tempFolder.root, "loose_comic.cbr").apply { writeBytes(byteArrayOf(1, 2, 3)) }
		// Unrelated text file should be ignored
		File(rootA, "readme.txt").writeText("ignore me")
		// Unpacked folder has direct image -> yielded as a single folder
		File(unpackedManga, "01.jpg").writeBytes(byteArrayOf(1, 2, 3))
		// Indexed Kotatsu folder has index.json -> yielded as a single folder
		File(indexedManga, "index.json").writeText("{}")
		File(indexedManga, "ch1.cbz").writeBytes(byteArrayOf(1, 2, 3))
		// Skipped folder has .notamanga -> ignored entirely
		File(skippedFolder, ".notamanga").writeText("")
		File(skippedFolder, "secret.cbr").writeBytes(byteArrayOf(1, 2, 3))

		// Pass overlapping roots (rootA + subBooks) AND duplicate linkedFile (cbr1)
		val found = LocalMangaRepository.collectLocalMangaFiles(
			roots = listOf(rootA, subBooks, rootB),
			linkedFiles = listOf(cbr1, linkedOutside),
		).map { it.canonicalPath }.toList()

		assertEquals(found.size, found.toSet().size)
		assertTrue(cbr1.canonicalPath in found)
		assertTrue(pdf1.canonicalPath in found)
		assertTrue(epub1.canonicalPath in found)
		assertTrue(cbz2.canonicalPath in found)
		assertTrue(linkedOutside.canonicalPath in found)
		assertTrue(unpackedManga.canonicalPath in found)
		assertTrue(indexedManga.canonicalPath in found)
		assertEquals(7, found.size)
	}

	@Test
	fun cbrChapterGroupingUsesNaturalSorting() {
		val grouped = CbrMangaParser.groupChapters(
			listOf(
				"Ch 10/page_10.jpg",
				"Ch 2/page_2.jpg",
				"Ch 2/page_10.jpg",
				"Ch 2/page_1.jpg",
				"Ch 10/page_2.jpg",
			),
		)
		assertEquals(listOf("Ch 2", "Ch 10"), grouped.keys.toList())
		assertEquals(
			listOf("Ch 2/page_1.jpg", "Ch 2/page_2.jpg", "Ch 2/page_10.jpg"),
			grouped["Ch 2"],
		)
		assertEquals(
			listOf("Ch 10/page_2.jpg", "Ch 10/page_10.jpg"),
			grouped["Ch 10"],
		)
	}
}
