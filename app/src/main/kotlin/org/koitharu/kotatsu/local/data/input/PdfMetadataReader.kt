package org.koitharu.kotatsu.local.data.input

import org.koitharu.kotatsu.local.data.output.PdfBuilder
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.RandomAccessFile
import java.io.StringReader
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Lightweight, zero-dependency reader for PDF XMP (`/Metadata`) and `/Info` dictionary
 * metadata. Scans bounded head and tail windows so reading metadata from large PDFs stays fast.
 */
object PdfMetadataReader {

	private const val WINDOW_BYTES = 128 * 1024

	fun read(file: File): PdfBuilder.Metadata? = runCatching {
		if (!file.isFile || !file.canRead() || file.length() == 0L) return null
		val chunks = readHeadAndTail(file)
		val xmp = chunks.firstNotNullOfOrNull(::parseXmpFromText)
		val info = chunks.firstNotNullOfOrNull(::parseInfoDictFromText)
		merge(xmp, info)
	}.getOrNull()

	private fun readHeadAndTail(file: File): List<String> {
		val len = file.length()
		val result = ArrayList<String>(2)
		RandomAccessFile(file, "r").use { raf ->
			// Tail first: PdfBuilder writes /Info and XMP near the end of the file
			val tailSize = minOf(len, WINDOW_BYTES.toLong()).toInt()
			val tailBuf = ByteArray(tailSize)
			raf.seek(len - tailSize)
			raf.readFully(tailBuf)
			result += String(tailBuf, Charsets.ISO_8859_1)
			if (len > WINDOW_BYTES) {
				val headSize = minOf(len - tailSize, (WINDOW_BYTES / 2).toLong()).toInt()
				if (headSize > 0) {
					val headBuf = ByteArray(headSize)
					raf.seek(0L)
					raf.readFully(headBuf)
					result += String(headBuf, Charsets.ISO_8859_1)
				}
			}
		}
		return result
	}

	private fun parseXmpFromText(latinText: String): PdfBuilder.Metadata? {
		val start = latinText.indexOf("<x:xmpmeta")
		if (start < 0) return null
		val endTag = "</x:xmpmeta>"
		val end = latinText.indexOf(endTag, start)
		if (end < 0) return null
		val rawBytes = latinText.substring(start, end + endTag.length).toByteArray(Charsets.ISO_8859_1)
		val xml = String(rawBytes, Charsets.UTF_8)

		var title: String? = null
		val authors = LinkedHashSet<String>()
		val tags = LinkedHashSet<String>()
		var description: String? = null
		var sourceName: String? = null
		var sourceUrl: String? = null
		var keywords: String? = null

		val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
		val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))

		fun listValues(parentTag: String): List<String> {
			val nodes = doc.getElementsByTagName(parentTag)
			val out = ArrayList<String>()
			for (i in 0 until nodes.length) {
				val el = nodes.item(i) as? Element ?: continue
				val lis = el.getElementsByTagName("rdf:li")
				if (lis.length > 0) {
					for (j in 0 until lis.length) {
						val text = lis.item(j).textContent?.trim().orEmpty()
						if (text.isNotEmpty()) out += text
					}
				} else {
					val text = el.textContent?.trim().orEmpty()
					if (text.isNotEmpty()) out += text
				}
			}
			return out
		}

		title = listValues("dc:title").firstOrNull()
		authors.addAll(listValues("dc:creator"))
		description = listValues("dc:description").firstOrNull()
		tags.addAll(listValues("dc:subject"))
		sourceName = listValues("dc:publisher").firstOrNull()
		sourceUrl = listValues("dc:source").firstOrNull()
		keywords = listValues("pdf:Keywords").firstOrNull()
			?: listValues("pdf:keywords").firstOrNull()

		if (keywords != null) {
			parseKeywords(keywords, tags) { url ->
				if (sourceUrl == null) sourceUrl = url
			}
		}

		if (title == null && authors.isEmpty() && tags.isEmpty() && description == null && sourceUrl == null) {
			return null
		}
		return PdfBuilder.Metadata(
			title = title.orEmpty(),
			authors = authors,
			tags = tags,
			description = description,
			sourceName = sourceName,
			sourceUrl = sourceUrl,
		)
	}

	private fun parseInfoDictFromText(latinText: String): PdfBuilder.Metadata? {
		val title = extractPdfField(latinText, "Title")
		val authorRaw = extractPdfField(latinText, "Author")
		val subject = extractPdfField(latinText, "Subject")
		val keywords = extractPdfField(latinText, "Keywords")
		if (title == null && authorRaw == null && subject == null && keywords == null) {
			return null
		}
		val authors = LinkedHashSet<String>()
		authorRaw?.split(',', ';')?.forEach { part ->
			val clean = part.trim()
			if (clean.isNotEmpty()) authors += clean
		}
		val tags = LinkedHashSet<String>()
		var sourceUrl: String? = null
		if (keywords != null) {
			parseKeywords(keywords, tags) { url ->
				if (sourceUrl == null) sourceUrl = url
			}
		}
		return PdfBuilder.Metadata(
			title = title.orEmpty(),
			authors = authors,
			tags = tags,
			description = subject,
			sourceName = null,
			sourceUrl = sourceUrl,
		)
	}

	private fun parseKeywords(raw: String, tags: MutableSet<String>, onUrl: (String) -> Unit) {
		for (part in raw.split(',', ';')) {
			val clean = part.trim()
			if (clean.isEmpty()) continue
			if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
				onUrl(clean)
			} else {
				tags += clean
			}
		}
	}

	private fun extractPdfField(text: String, key: String): String? {
		val marker = "/$key"
		var searchFrom = text.lastIndexOf(marker)
		while (searchFrom >= 0) {
			var idx = searchFrom + marker.length
			while (idx < text.length && text[idx].isWhitespace()) idx++
			if (idx < text.length) {
				when (text[idx]) {
					'<' -> {
						val end = text.indexOf('>', idx + 1)
						if (end > idx) {
							return decodePdfHexString(text.substring(idx + 1, end))
						}
					}

					'(' -> {
						val decoded = decodePdfLiteralString(text, idx + 1)
						if (decoded != null) return decoded
					}
				}
			}
			searchFrom = text.lastIndexOf(marker, searchFrom - 1)
		}
		return null
	}

	private fun decodePdfHexString(hexRaw: String): String? {
		val hex = hexRaw.filter { !it.isWhitespace() }
		if (hex.isEmpty() || hex.length % 2 != 0) return null
		val bytes = ByteArray(hex.length / 2)
		for (i in bytes.indices) {
			val v = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
			bytes[i] = v.toByte()
		}
		return if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
			String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE).trim().ifEmpty { null }
		} else {
			String(bytes, Charsets.UTF_8).trim().ifEmpty { null }
		}
	}

	private fun decodePdfLiteralString(text: String, startIndex: Int): String? {
		val sb = StringBuilder()
		var depth = 1
		var i = startIndex
		while (i < text.length && depth > 0) {
			val c = text[i]
			if (c == '\\' && i + 1 < text.length) {
				i++
				when (val next = text[i]) {
					'n' -> sb.append('\n')
					'r' -> sb.append('\r')
					't' -> sb.append('\t')
					'(', ')', '\\' -> sb.append(next)
					else -> sb.append(next)
				}
			} else if (c == '(') {
				depth++
				sb.append(c)
			} else if (c == ')') {
				depth--
				if (depth > 0) sb.append(c)
			} else {
				sb.append(c)
			}
			i++
		}
		return sb.toString().trim().ifEmpty { null }
	}

	private fun merge(xmp: PdfBuilder.Metadata?, info: PdfBuilder.Metadata?): PdfBuilder.Metadata? {
		if (xmp == null) return info
		if (info == null) return xmp
		return PdfBuilder.Metadata(
			title = xmp.title.ifBlank { info.title },
			authors = xmp.authors.ifEmpty { info.authors },
			tags = xmp.tags.ifEmpty { info.tags },
			description = xmp.description ?: info.description,
			sourceName = xmp.sourceName ?: info.sourceName,
			sourceUrl = xmp.sourceUrl ?: info.sourceUrl,
		)
	}
}
