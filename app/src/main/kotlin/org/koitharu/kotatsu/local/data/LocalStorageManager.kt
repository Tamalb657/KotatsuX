package org.koitharu.kotatsu.local.data

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import androidx.core.net.toFile
import dagger.Reusable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.Cache
import org.koitharu.kotatsu.core.LocalizedAppContext
import org.koitharu.kotatsu.core.exceptions.NonFileUriException
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.util.ext.computeSize
import org.koitharu.kotatsu.core.util.ext.getStorageName
import org.koitharu.kotatsu.core.util.ext.isFileUri
import org.koitharu.kotatsu.core.util.ext.isReadable
import org.koitharu.kotatsu.core.util.ext.isWriteable
import org.koitharu.kotatsu.core.util.ext.resolveFile
import org.koitharu.kotatsu.core.util.ext.takeIfWriteable
import org.koitharu.kotatsu.parsers.util.mapToSet
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject

private const val DIR_NAME = "manga"
private const val NOMEDIA = ".nomedia"
private const val CACHE_FREE_SPACE_RATIO = 0.10
private const val LOW_SPACE_CACHE_SIZE_MIN: Long = 1 * 1024 * 1024 // 1MB
private const val HTTP_CACHE_SIZE_MAX: Long = 100 * 1024 * 1024 // 100MB
private const val CACHE_SIZE_MAX: Long = 150 * 1024 * 1024 // 150MB

@Reusable
class LocalStorageManager @Inject constructor(
    @LocalizedAppContext private val context: Context,
    private val settings: AppSettings,
) {

	val contentResolver: ContentResolver
		get() = context.contentResolver

	@WorkerThread
	fun createHttpCache(): Cache {
		val directory = getCacheSubDir(HTTP_CACHE_DIR_NAME)
		val maxSize = calculateDiskCacheSize(directory, HTTP_CACHE_SIZE_MAX)
		return Cache(directory, maxSize)
	}

	@WorkerThread
	fun getDefaultAppCacheDir(): File {
		return context.externalCacheDir ?: context.cacheDir
	}

	@WorkerThread
	fun getAvailableAppCacheDirs(): List<File> {
		val seen = HashSet<String>()
		val result = ArrayList<File>()
		val candidates = buildList {
			context.externalCacheDirs.filterNotNullTo(this)
			add(context.cacheDir)
		}
		for (dir in candidates) {
			val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
			if (seen.add(key) && (dir.exists() || dir.mkdirs()) && dir.isWriteable()) {
				result += dir
			}
		}
		return result
	}

	@WorkerThread
	fun isAppCacheDir(dir: File): Boolean {
		val targetPath = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
		val appDirs = buildList {
			context.externalCacheDirs.filterNotNullTo(this)
			add(context.cacheDir)
		}
		return appDirs.any { candidate ->
			val candidatePath = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
			candidatePath == targetPath
		}
	}

	@WorkerThread
	fun normalizeCacheDir(dir: File): File {
		return normalizeCacheDir(dir, isAppCacheDir(dir))
	}

	@WorkerThread
	fun isConfiguredCacheDirUnavailable(): Boolean {
		val configured = settings.cacheStorageDir ?: return false
		return !((configured.exists() || configured.mkdirs()) && configured.isWriteable())
	}

	@WorkerThread
	fun getCacheRootDir(): File {
		val configured = settings.cacheStorageDir
		if (configured != null && (configured.exists() || configured.mkdirs()) && configured.isWriteable()) {
			return configured
		}
		return getDefaultAppCacheDir()
	}

	@WorkerThread
	fun getCacheSubDir(subDir: String): File {
		val root = getCacheRootDir()
		if (!isAppCacheDir(root)) {
			runCatching {
				val noMedia = File(root, NOMEDIA)
				if (!noMedia.exists()) {
					noMedia.createNewFile()
				}
			}
		}
		return File(root, subDir).apply { mkdirs() }
	}

	@WorkerThread
	fun getAvailableBytes(dir: File): Long {
		var existing: File? = dir
		while (existing != null && !existing.exists()) {
			existing = existing.parentFile
		}
		if (existing == null) return 0L
		return try {
			StatFs(existing.absolutePath).availableBytes
		} catch (_: Exception) {
			0L
		}
	}

	suspend fun getCacheDisplayName(dir: File, isFullPath: Boolean): String = runInterruptible(Dispatchers.IO) {
		if (isAppCacheDir(dir)) {
			dir.getStorageName(context)
		} else {
			val displayDir = if (dir.name == CUSTOM_CACHE_DIR_NAME && dir.parentFile != null) {
				dir.parentFile!!
			} else {
				dir
			}
			if (isFullPath) displayDir.path else displayDir.name
		}
	}

	suspend fun computeCacheSize(cache: CacheDir): Long = withContext(Dispatchers.IO) {
		var total = getCacheDirs(cache.dir).sumOf { it.computeSize() }
		if (cache == CacheDir.PAGES) {
			total += getCacheDirs(PDF_CACHE_DIR_NAME).sumOf { it.computeSize() }
			total += computeLegacyPdfCacheSize()
		}
		total
	}

	suspend fun computeCacheSize(): Long = withContext(Dispatchers.IO) {
		var total = 0L
		for (subDir in MANAGED_CACHE_SUBDIRS) {
			total += getCacheDirs(subDir).sumOf { it.computeSize() }
		}
		total += computeLegacyPdfCacheSize()
		context.getExternalFilesDir(LEGACY_TEMP_PAGES_DIR_NAME)?.takeIf { it.exists() }?.let {
			total += it.computeSize()
		}
		total
	}

	suspend fun computeStorageSize(): Long = runInterruptible(Dispatchers.IO) {
		getConfiguredStorageDirs().sumOf { computeDirSizeExcludingCache(it) }
	}

	suspend fun computeAvailableSize() = runInterruptible(Dispatchers.IO) {
		val dirs = LinkedHashSet(getConfiguredStorageDirs())
		dirs += getCacheRootDir()
		dirs.mapToSet { it.freeSpace }.sum()
	}

	suspend fun clearCache(cache: CacheDir) = runInterruptible(Dispatchers.IO) {
		getCacheDirs(cache.dir).forEach { it.deleteRecursively() }
		if (cache == CacheDir.PAGES) {
			getCacheDirs(PDF_CACHE_DIR_NAME).forEach { it.deleteRecursively() }
			deleteLegacyPdfCacheFiles(context.cacheDir)
		}
	}

	suspend fun clearAllCache() = runInterruptible(Dispatchers.IO) {
		getAllCacheRoots().forEach { clearManagedCachesIn(it) }
		context.getExternalFilesDir(LEGACY_TEMP_PAGES_DIR_NAME)?.takeIf { it.exists() }?.deleteRecursively()
	}

	suspend fun clearAllCachesIn(rootDir: File) = runInterruptible(Dispatchers.IO) {
		clearManagedCachesIn(rootDir)
	}

	suspend fun cleanupStaleTempFiles(maxAgeMs: Long = TimeUnit.HOURS.toMillis(24)) = runInterruptible(Dispatchers.IO) {
		val cutoff = System.currentTimeMillis() - maxAgeMs
		val tempDirs = LinkedHashSet(getCacheDirs(TEMP_CACHE_DIR_NAME))
		context.getExternalFilesDir(LEGACY_TEMP_PAGES_DIR_NAME)?.let { tempDirs += it }
		for (dir in tempDirs) {
			dir.listFiles()?.forEach { file ->
				if (file.isFile && file.lastModified() < cutoff) {
					file.delete()
				}
			}
		}
	}

	suspend fun getReadableDirs(): List<File> = runInterruptible(Dispatchers.IO) {
		getConfiguredStorageDirs()
			.filter { it.isReadable() }
	}

	suspend fun getWriteableDirs(): List<File> = runInterruptible(Dispatchers.IO) {
		getConfiguredStorageDirs()
			.filter { it.isWriteable() }
	}

	suspend fun getDefaultWriteableDir(): File? = runInterruptible(Dispatchers.IO) {
		val preferredDir = settings.mangaStorageDir?.takeIfWriteable()
		preferredDir ?: getFallbackStorageDir()?.takeIfWriteable()
	}

	suspend fun getApplicationStorageDirs(): Set<File> = runInterruptible(Dispatchers.IO) {
		getAvailableStorageDirs()
	}

	suspend fun resolveUri(uri: Uri): File = runInterruptible(Dispatchers.IO) {
		if (uri.isFileUri()) {
			uri.toFile()
		} else {
			uri.resolveFile(context) ?: throw NonFileUriException(uri)
		}
	}

	suspend fun setDirIsNoMedia(dir: File) = runInterruptible(Dispatchers.IO) {
		File(dir, NOMEDIA).createNewFile()
	}

	fun takePermissions(uri: Uri) {
		val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
		contentResolver.takePersistableUriPermission(uri, flags)
	}

	fun isOnExternalStorage(file: File): Boolean {
		return !file.absolutePath.contains(context.packageName)
	}

	fun hasExternalStoragePermission(isReadOnly: Boolean): Boolean {
		return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			Environment.isExternalStorageManager()
		} else {
			val permission = if (isReadOnly) {
				Manifest.permission.READ_EXTERNAL_STORAGE
			} else {
				Manifest.permission.WRITE_EXTERNAL_STORAGE
			}
			ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
		}
	}

	suspend fun getDirectoryDisplayName(dir: File, isFullPath: Boolean): String = runInterruptible(Dispatchers.IO) {
		val packageName = context.packageName
		if (dir.absolutePath.contains(packageName)) {
			dir.getStorageName(context)
		} else if (isFullPath) {
			dir.path
		} else {
			dir.name
		}
	}

	@WorkerThread
	private fun getConfiguredStorageDirs(): MutableSet<File> {
		val set = getAvailableStorageDirs()
		set.addAll(settings.userSpecifiedMangaDirectories)
		return set
	}

	@WorkerThread
	private fun getAvailableStorageDirs(): MutableSet<File> {
		val result = LinkedHashSet<File>()
		result += File(context.filesDir, DIR_NAME)
		context.getExternalFilesDirs(DIR_NAME).filterNotNullTo(result)
		result.retainAll { it.exists() || it.mkdirs() }
		return result
	}

	@WorkerThread
	private fun getFallbackStorageDir(): File? {
		return context.getExternalFilesDir(DIR_NAME) ?: File(context.filesDir, DIR_NAME).takeIf {
			it.exists() || it.mkdirs()
		}
	}

	@WorkerThread
	fun calculateDiskCacheSize(cacheDirectory: File, maxBytes: Long = CACHE_SIZE_MAX): Long {
		return calculateDiskCacheSizeForAvailableBytes(getAvailableBytes(cacheDirectory), maxBytes)
	}

	@WorkerThread
	private fun getAllCacheRoots(): LinkedHashSet<File> {
		val seen = HashSet<String>()
		val result = LinkedHashSet<File>()
		val candidates = buildList {
			add(context.cacheDir)
			context.externalCacheDirs.filterNotNullTo(this)
			settings.cacheStorageDir?.let { add(it) }
		}
		for (dir in candidates) {
			val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
			if (seen.add(key)) {
				result += dir
			}
		}
		return result
	}

	@WorkerThread
	private fun getCacheDirs(subDir: String): MutableSet<File> {
		val result = LinkedHashSet<File>()
		for (root in getAllCacheRoots()) {
			val sub = File(root, subDir)
			if (sub.exists()) {
				result += sub
			}
		}
		return result
	}

	@WorkerThread
	private fun computeLegacyPdfCacheSize(): Long {
		val dir = context.cacheDir
		return dir.listFiles()
			?.filter { it.isFile && isLegacyPdfCacheFile(it.name) }
			?.sumOf { it.length() }
			?: 0L
	}

	companion object {
		const val CUSTOM_CACHE_DIR_NAME = ".kotatsux_cache"
		const val PDF_CACHE_DIR_NAME = "pdf_pages"
		const val DISCOVER_CACHE_DIR_NAME = "discover"
		const val TEMP_CACHE_DIR_NAME = "temp"
		const val LEGACY_TEMP_PAGES_DIR_NAME = "pages"
		const val EXTERNAL_OPEN_CACHE_DIR_NAME = "external_open"
		const val HTTP_CACHE_DIR_NAME = "http"

		val MANAGED_CACHE_SUBDIRS: Set<String> = setOf(
			CacheDir.PAGES.dir,
			CacheDir.THUMBS.dir,
			CacheDir.FAVICONS.dir,
			HTTP_CACHE_DIR_NAME,
			PDF_CACHE_DIR_NAME,
			DISCOVER_CACHE_DIR_NAME,
			TEMP_CACHE_DIR_NAME,
			EXTERNAL_OPEN_CACHE_DIR_NAME,
		)

		fun normalizeCacheDir(dir: File, isAppCacheDir: Boolean): File {
			if (isAppCacheDir) {
				dir.mkdirs()
				return dir
			}
			val target = if (dir.name == CUSTOM_CACHE_DIR_NAME) {
				dir
			} else {
				File(dir, CUSTOM_CACHE_DIR_NAME)
			}
			target.mkdirs()
			runCatching {
				val noMedia = File(target, NOMEDIA)
				if (!noMedia.exists()) {
					noMedia.createNewFile()
				}
			}
			return target
		}

		fun calculateDiskCacheSizeForAvailableBytes(
			availableBytes: Long,
			maxBytes: Long = CACHE_SIZE_MAX,
		): Long {
			val safeMax = maxBytes.coerceAtLeast(1L)
			val floor = minOf(LOW_SPACE_CACHE_SIZE_MIN, safeMax)
			if (availableBytes <= 0L) {
				return floor
			}
			val target = (availableBytes * CACHE_FREE_SPACE_RATIO).toLong()
			return target.coerceIn(floor, safeMax)
		}

		fun clearManagedCachesIn(rootDir: File) {
			if (!rootDir.exists()) return
			for (subDir in MANAGED_CACHE_SUBDIRS) {
				val target = File(rootDir, subDir)
				if (target.exists()) {
					target.deleteRecursively()
				}
			}
			deleteLegacyPdfCacheFiles(rootDir)
		}

		fun computeDirSizeExcludingCache(root: File): Long {
			if (!root.exists()) return 0L
			var total = 0L
			fun walk(dir: File) {
				val children = dir.listFiles() ?: return
				for (child in children) {
					if (child.isDirectory) {
						if (child.name == CUSTOM_CACHE_DIR_NAME) continue
						walk(child)
					} else if (child.isFile) {
						total += child.length()
					}
				}
			}
			if (root.isFile) return root.length()
			walk(root)
			return total
		}

		private fun isLegacyPdfCacheFile(name: String): Boolean {
			return name.startsWith("kotatsu_pdf_") && name.endsWith(".jpg")
		}

		private fun deleteLegacyPdfCacheFiles(dir: File) {
			dir.listFiles()?.forEach { file ->
				if (file.isFile && isLegacyPdfCacheFile(file.name)) {
					file.delete()
				}
			}
		}
	}
}
