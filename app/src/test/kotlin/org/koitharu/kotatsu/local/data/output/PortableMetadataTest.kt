package org.koitharu.kotatsu.local.data.output

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koitharu.kotatsu.local.data.input.PdfMetadataReader
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class PortableMetadataTest {

	@get:Rule
	val tempFolder = TemporaryFolder()

	private val testSource = object : MangaSource {
		override val name: String = "MANGADEX"
	}

	private fun sampleManga() = Manga(
		id = 123456L,
		title = "Witch's Cabin & Tales",
		altTitles = setOf("Majou no Koya"),
		url = "/manga/witchs-cabin",
		publicUrl = "https://example.org/manga/witchs-cabin",
		rating = 0.9f,
		contentRating = ContentRating.ADULT,
		coverUrl = null,
		tags = setOf(
			MangaTag(title = "Fantasy", key = "fantasy", source = testSource),
			MangaTag(title = "Slice of Life", key = "sol", source = testSource),
		),
		state = null,
		authors = setOf("Esebayashi F", "Co-Author"),
		largeCoverUrl = null,
		description = "<p>A story about <b>magic</b> &amp; tea.</p>",
		chapters = null,
		source = testSource,
	)

	@Test
	fun comicInfoRoundTripPreservesAuthorTagsDescriptionAndUrl() {
		val manga = sampleManga()
		val chapter = MangaChapter(
			id = 99L,
			title = "Chapter 1: Arrival",
			number = 1f,
			volume = 1,
			url = "/ch/1",
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = testSource,
		)
		val xml = ComicInfoMetadata.buildXml(manga, chapter = chapter, pageCount = 24)
		assertTrue(xml.contains("<Series>Witch&apos;s Cabin &amp; Tales</Series>"))
		assertTrue(xml.contains("<Writer>Esebayashi F, Co-Author</Writer>"))
		assertTrue(xml.contains("<Web>https://example.org/manga/witchs-cabin</Web>"))
		assertTrue(xml.contains("<Publisher>MANGADEX</Publisher>"))
		assertTrue(xml.contains("<PageCount>24</PageCount>"))
		assertTrue(xml.contains("<AgeRating>Adults Only 18+</AgeRating>"))

		val parsed = ComicInfoMetadata.parse(xml)
		assertNotNull(parsed)
		assertEquals("Witch's Cabin & Tales", parsed!!.series)
		assertEquals("Chapter 1: Arrival", parsed.title)
		assertEquals(setOf("Esebayashi F", "Co-Author"), parsed.authors)
		assertEquals(setOf("Fantasy", "Slice of Life"), parsed.tags)
		assertEquals("A story about magic & tea.", parsed.summary)
		assertEquals("https://example.org/manga/witchs-cabin", parsed.webUrl)
		assertEquals("MANGADEX", parsed.publisher)
		assertEquals(24, parsed.pageCount)
		assertEquals(ContentRating.ADULT, parsed.contentRating)
	}

	@Test
	fun pdfBuilderEmbedsInfoAndXmpAndReadsBack() {
		val bufferZip = createMinimalJpegArchive()
		val outPdf = File(tempFolder.root, "sample.pdf")
		val chapter = MangaChapter(
			id = 1L,
			title = "Ch 1",
			number = 1f,
			volume = 0,
			url = "/ch1",
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = testSource,
		)
		ZipFile(bufferZip).use { zf ->
			PdfBuilder.build(
				archive = zf,
				chapters = listOf(ArchiveChapter(chapter, listOf(ArchivePage(0, "p01.jpg")))),
				coverEntryName = null,
				target = outPdf,
				metadata = PdfBuilder.Metadata(
					title = "Witch's Cabin ★",
					authors = setOf("Esebayashi F"),
					tags = setOf("Fantasy", "Witch"),
					description = "Forest magic story",
					sourceName = "HENTAINEXUS",
					sourceUrl = "https://hentainexus.com/view/22415",
				),
			)
		}

		val raw = outPdf.readBytes().toString(Charsets.ISO_8859_1)
		assertTrue(raw.startsWith("%PDF-1.4\n"))
		assertTrue(raw.contains("/Author <FEFF"))
		assertTrue(raw.contains("/Keywords <FEFF"))
		assertTrue(raw.contains("/Metadata "))
		assertTrue(raw.contains("<dc:source>https://hentainexus.com/view/22415</dc:source>"))
		assertTrue(raw.contains("<rdf:li>Fantasy</rdf:li>"))
		assertTrue(raw.contains("<rdf:li>Witch</rdf:li>"))

		val parsed = PdfMetadataReader.read(outPdf)
		assertNotNull(parsed)
		assertEquals("Witch's Cabin ★", parsed!!.title)
		assertEquals(setOf("Esebayashi F"), parsed.authors)
		assertEquals(setOf("Fantasy", "Witch"), parsed.tags)
		assertEquals("Forest magic story", parsed.description)
		assertEquals("HENTAINEXUS", parsed.sourceName)
		assertEquals("https://hentainexus.com/view/22415", parsed.sourceUrl)
	}

	@Test
	fun epubBuilderEmbedsAllDublinCoreMetadata() {
		val bufferZip = createMinimalJpegArchive()
		val outEpub = File(tempFolder.root, "sample.epub")
		val chapter = MangaChapter(
			id = 1L,
			title = "Chapter 1",
			number = 1f,
			volume = 0,
			url = "/ch1",
			scanlator = null,
			uploadDate = 0L,
			branch = null,
			source = testSource,
		)
		ZipFile(bufferZip).use { zf ->
			EpubBuilder.build(
				archive = zf,
				chapters = listOf(ArchiveChapter(chapter, listOf(ArchivePage(0, "p01.jpg")))),
				coverEntryName = null,
				target = outEpub,
				metadata = EpubBuilder.Metadata(
					title = "Witch's Cabin",
					authors = setOf("Author One", "Author Two"),
					tags = setOf("Fantasy", "Elf"),
					description = "Cozy cabin manga",
					sourceName = "MANGADEX",
					sourceUrl = "https://mangadex.org/title/abc",
				),
			)
		}

		val opf = ZipFile(outEpub).use { zf ->
			zf.getInputStream(zf.getEntry("OEBPS/content.opf")).bufferedReader().readText()
		}
		assertTrue(opf.contains("<dc:title>Witch&#39;s Cabin</dc:title>"))
		assertTrue(opf.contains("<dc:creator>Author One</dc:creator>"))
		assertTrue(opf.contains("<dc:creator>Author Two</dc:creator>"))
		assertTrue(opf.contains("<dc:subject>Fantasy</dc:subject>"))
		assertTrue(opf.contains("<dc:subject>Elf</dc:subject>"))
		assertTrue(opf.contains("<dc:description>Cozy cabin manga</dc:description>"))
		assertTrue(opf.contains("<dc:publisher>MANGADEX</dc:publisher>"))
		assertTrue(opf.contains("<dc:source>https://mangadex.org/title/abc</dc:source>"))
		assertTrue(opf.contains("name=\"kotatsux:source_url\" content=\"https://mangadex.org/title/abc\""))
	}

	private fun createMinimalJpegArchive(): File {
		// Minimal valid 1x1 JPEG with SOF0 header so PdfBuilder.jpegSize() parses width=1, height=1 without Android BitmapFactory!
		val minimalJpeg = byteArrayOf(
			0xFF.toByte(), 0xD8.toByte(), // SOI
			0xFF.toByte(), 0xC0.toByte(), // SOF0
			0x00, 0x11, // length = 17
			0x08, // 8-bit precision
			0x00, 0x0A, // height = 10
			0x00, 0x08, // width = 8
			0x03, // 3 components (RGB)
			0x01, 0x11, 0x00,
			0x02, 0x11, 0x01,
			0x03, 0x11, 0x01,
			0xFF.toByte(), 0xD9.toByte(), // EOI
		)
		val zipFile = File(tempFolder.root, "buf.zip")
		ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
			zos.putNextEntry(ZipEntry("p01.jpg"))
			zos.write(minimalJpeg)
			zos.closeEntry()
		}
		return zipFile
	}
}
