package org.koitharu.kotatsu.local.data

import java.io.File

private fun isZipExtension(ext: String?): Boolean {
	return ext.equals("cbz", ignoreCase = true) || ext.equals("zip", ignoreCase = true)
}

private fun isRarExtension(ext: String?): Boolean {
	return ext.equals("cbr", ignoreCase = true) || ext.equals("rar", ignoreCase = true)
}

fun hasZipExtension(string: String): Boolean {
	val ext = string.substringAfterLast('.', "")
	return isZipExtension(ext)
}

fun hasRarExtension(string: String): Boolean {
	val ext = string.substringAfterLast('.', "")
	return isRarExtension(ext)
}

private val IMAGE_EXTENSIONS = setOf(
	"jpg", "jpeg", "png", "webp", "gif", "avif", "jxl", "bmp", "heic", "heif",
)

fun hasImageExtension(string: String): Boolean {
	val ext = string.substringAfterLast('.', "").lowercase()
	return ext in IMAGE_EXTENSIONS
}

fun hasSupportedLocalArchiveExtension(string: String): Boolean {
	val ext = string.substringAfterLast('.', "")
	return isZipExtension(ext) ||
		isRarExtension(ext) ||
		ext.equals("pdf", ignoreCase = true) ||
		ext.equals("epub", ignoreCase = true)
}

val File.isZipArchive: Boolean
	get() = isFile && isZipExtension(extension)

val File.isRarArchive: Boolean
	get() = isFile && isRarExtension(extension)

val File.isEpubArchive: Boolean
	get() = isFile && extension.equals("epub", ignoreCase = true)

val File.isPdfDocument: Boolean
	get() = isFile && extension.equals("pdf", ignoreCase = true)

val File.isSupportedLocalArchive: Boolean
	get() = isZipArchive || isRarArchive || isPdfDocument || isEpubArchive
