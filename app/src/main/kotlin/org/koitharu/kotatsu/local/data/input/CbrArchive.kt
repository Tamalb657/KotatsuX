package org.koitharu.kotatsu.local.data.input

import android.os.ParcelFileDescriptor
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import org.koitharu.kotatsu.core.util.AlphanumComparator
import org.koitharu.kotatsu.core.util.MimeTypes
import org.koitharu.kotatsu.core.util.ext.isImage
import org.koitharu.kotatsu.local.data.output.ComicInfoMetadata
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * Native RAR4 / RAR5 (and fallback multi-format) archive reader powered by libarchive.
 * Handles `.cbr` and `.rar` files — including modern RAR5 and ZIP-renamed-as-CBR files.
 */
object CbrArchive {

	private const val BLOCK_SIZE = 65536L
	private const val MAX_METADATA_BYTES = 2 * 1024 * 1024

	data class Listing(
		val imageEntries: List<String>,
		val comicInfo: ComicInfoMetadata.Data?,
	)

	fun listEntries(file: File): Listing {
		val images = ArrayList<String>()
		var comicInfo: ComicInfoMetadata.Data? = null
		withOpenedArchive(file) { archive ->
			while (true) {
				val entry = Archive.readNextHeader(archive)
				if (entry == 0L) break
				val fileType = ArchiveEntry.filetype(entry)
				val isRegular = fileType == 0 || fileType == ArchiveEntry.AE_IFREG
				if (!isRegular) {
					Archive.readDataSkip(archive)
					continue
				}
				val rawName = entryName(entry)
				if (rawName.isNullOrBlank()) {
					Archive.readDataSkip(archive)
					continue
				}
				val normalized = normalizeEntryPath(rawName)
				val fileName = normalized.substringAfterLast('/')
				if (comicInfo == null && fileName.equals(ComicInfoMetadata.ENTRY_NAME, ignoreCase = true)) {
					val bytes = readCurrentEntryBytes(archive, MAX_METADATA_BYTES)
					comicInfo = ComicInfoMetadata.parse(bytes.toString(Charsets.UTF_8))
				} else if (isImageEntry(fileName)) {
					images += normalized
					Archive.readDataSkip(archive)
				} else {
					Archive.readDataSkip(archive)
				}
			}
		}
		images.sortWith(AlphanumComparator())
		return Listing(imageEntries = images, comicInfo = comicInfo)
	}

	fun readEntryBytes(file: File, targetEntry: String): ByteArray? {
		val target = normalizeEntryPath(targetEntry)
		var result: ByteArray? = null
		withOpenedArchive(file) { archive ->
			while (true) {
				val entry = Archive.readNextHeader(archive)
				if (entry == 0L) break
				val rawName = entryName(entry)
				if (rawName != null && normalizeEntryPath(rawName) == target) {
					result = readCurrentEntryBytes(archive)
					break
				} else {
					Archive.readDataSkip(archive)
				}
			}
		}
		return result
	}

	fun extractEntryToFile(file: File, targetEntry: String, destFile: File): Boolean {
		val target = normalizeEntryPath(targetEntry)
		var extracted = false
		withOpenedArchive(file) { archive ->
			while (true) {
				val entry = Archive.readNextHeader(archive)
				if (entry == 0L) break
				val rawName = entryName(entry)
				if (rawName != null && normalizeEntryPath(rawName) == target) {
					destFile.parentFile?.mkdirs()
					ParcelFileDescriptor.open(
						destFile,
						ParcelFileDescriptor.MODE_CREATE or
							ParcelFileDescriptor.MODE_TRUNCATE or
							ParcelFileDescriptor.MODE_WRITE_ONLY,
					).use { pfd ->
						Archive.readDataIntoFd(archive, pfd.fd)
					}
					extracted = destFile.isFile && destFile.length() > 0L
					break
				} else {
					Archive.readDataSkip(archive)
				}
			}
		}
		return extracted
	}

	private inline fun withOpenedArchive(file: File, block: (Long) -> Unit) {
		val archive = Archive.readNew()
		try {
			Archive.readSupportFilterAll(archive)
			Archive.readSupportFormatAll(archive)
			Archive.readOpenFileName(archive, file.absolutePath.toByteArray(Charsets.UTF_8), BLOCK_SIZE)
			block(archive)
		} finally {
			runCatching { Archive.readClose(archive) }
			runCatching { Archive.readFree(archive) }
		}
	}

	private fun readCurrentEntryBytes(archive: Long, maxBytes: Int = Int.MAX_VALUE): ByteArray {
		val out = ByteArrayOutputStream(32 * 1024)
		val buf = ByteBuffer.allocate(65536)
		var total = 0
		while (total < maxBytes) {
			buf.clear()
			Archive.readData(archive, buf)
			val read = buf.position()
			if (read <= 0) break
			val toWrite = minOf(read, maxBytes - total)
			out.write(buf.array(), 0, toWrite)
			total += toWrite
		}
		return out.toByteArray()
	}

	private fun entryName(entry: Long): String? {
		return ArchiveEntry.pathnameUtf8(entry)?.takeIf { it.isNotEmpty() }
			?: ArchiveEntry.pathname(entry)?.toString(Charsets.UTF_8)
	}

	internal fun normalizeEntryPath(path: String): String {
		return path.replace('\\', '/').trimStart('/')
	}

	private fun isImageEntry(fileName: String): Boolean {
		if (fileName.startsWith('.') || fileName.startsWith("__MACOSX")) return false
		return MimeTypes.getMimeTypeFromExtension(fileName)?.isImage == true
	}
}
