package org.koitharu.kotatsu.core.util.ext

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import androidx.core.net.toFile
import org.koitharu.kotatsu.parsers.util.nullIfEmpty
import org.koitharu.kotatsu.parsers.util.removeSuffix
import java.io.File
import java.lang.reflect.Array as ArrayReflect

private const val PRIMARY_VOLUME_NAME = "primary"

fun Uri.resolveFile(context: Context): File? {
	if (isFileUri()) {
		return runCatching { toFile() }.getOrNull()
	}
	val docId = extractDocumentId(context, this)
	if (docId != null) {
		if (docId.startsWith("raw:")) {
			return File(docId.removePrefix("raw:"))
		}
		val split = docId.split(':')
		val volumeId = split.firstOrNull()?.nullIfEmpty()
		val documentPath = if (split.size >= 2) split[1].removeSuffix(File.separatorChar) else ""
		if (volumeId != null) {
			val volumePath = getVolumePath(volumeId, context)?.removeSuffix(File.separatorChar)
			if (volumePath != null) {
				return File(
					if (documentPath.isNotEmpty()) {
						if (documentPath.startsWith(File.separator)) {
							volumePath + documentPath
						} else {
							volumePath + File.separator + documentPath
						}
					} else {
						volumePath
					},
				)
			}
		}
	}
	// Fallback: check file path from URI path (e.g., third-party file manager FileProvider URIs) or MediaStore _data
	resolveFromMediaStoreOrPath(context, this)?.let { return it }
	return null
}

private fun extractDocumentId(context: Context, uri: Uri): String? = runCatching {
	when {
		DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.getDocumentId(uri)
		DocumentsContract.isTreeUri(uri) -> DocumentsContract.getTreeDocumentId(uri)
		else -> null
	}
}.getOrNull()

private fun resolveFromMediaStoreOrPath(context: Context, uri: Uri): File? = runCatching {
	if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
		context.contentResolver.query(uri, arrayOf("_data"), null, null, null)?.use { cursor ->
			val col = cursor.getColumnIndex("_data")
			if (col >= 0 && cursor.moveToFirst()) {
				val p = cursor.getString(col)
				if (!p.isNullOrBlank()) {
					val f = File(p)
					if (f.exists()) return@runCatching f
				}
			}
		}
		val rawPath = uri.path
		if (!rawPath.isNullOrBlank()) {
			val storageIdx = rawPath.indexOf("/storage/")
			if (storageIdx >= 0) {
				val f = File(rawPath.substring(storageIdx))
				if (f.exists()) return@runCatching f
			}
		}
	}
	null
}.getOrNull()

fun ContentResolver.getFileDisplayName(uri: Uri): String? = runCatching {
	if (uri.isFileUri()) {
		return@runCatching uri.toFile().name
	}
	query(uri, null, null, null, null)?.use { cursor ->
		if (cursor.moveToFirst()) {
			cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
		} else {
			null
		}
	}
}.onFailure { e ->
	e.printStackTraceDebug()
}.getOrNull()

private fun getVolumePath(volumeId: String, context: Context): String? {
	return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
		getVolumePathForAndroid11AndAbove(volumeId, context)
	} else {
		getVolumePathBeforeAndroid11(volumeId, context)
	}
}


private fun getVolumePathBeforeAndroid11(volumeId: String, context: Context): String? = runCatching {
	val mStorageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
	val storageVolumeClazz = Class.forName("android.os.storage.StorageVolume")
	val getVolumeList = mStorageManager.javaClass.getMethod("getVolumeList")
	val getUuid = storageVolumeClazz.getMethod("getUuid")
	val getPath = storageVolumeClazz.getMethod("getPath")
	val isPrimary = storageVolumeClazz.getMethod("isPrimary")
	val result = getVolumeList.invoke(mStorageManager)
	val length = ArrayReflect.getLength(checkNotNull(result))
	(0 until length).firstNotNullOfOrNull { i ->
		val storageVolumeElement = ArrayReflect.get(result, i)
		val uuid = getUuid.invoke(storageVolumeElement) as String?
		val primary = isPrimary.invoke(storageVolumeElement) as Boolean
		when {
			primary && volumeId == PRIMARY_VOLUME_NAME -> getPath.invoke(storageVolumeElement) as String
			uuid == volumeId -> getPath.invoke(storageVolumeElement) as String
			else -> null
		}
	}
}.onFailure {
	it.printStackTraceDebug()
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.R)
private fun getVolumePathForAndroid11AndAbove(volumeId: String, context: Context): String? = runCatching {
	val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
	storageManager.storageVolumes.firstNotNullOfOrNull { volume ->
		if (volume.isPrimary && volumeId == PRIMARY_VOLUME_NAME) {
			volume.directory?.path
		} else {
			val uuid = volume.uuid
			if (uuid != null && uuid == volumeId) volume.directory?.path else null
		}
	}
}.onFailure {
	it.printStackTraceDebug()
}.getOrNull()
