package org.koitharu.kotatsu.local.data

import android.graphics.Bitmap
import android.os.StatFs
import android.webkit.MimeTypeMap
import com.tomclaw.cache.DiskLruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Source
import okio.buffer
import okio.sink
import okio.use
import org.koitharu.kotatsu.core.exceptions.NoDataReceivedException
import org.koitharu.kotatsu.core.util.MimeTypes
import org.koitharu.kotatsu.core.util.ext.MimeType
import org.koitharu.kotatsu.core.util.ext.compressToPNG
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.core.util.ext.takeIfReadable
import org.koitharu.kotatsu.core.util.ext.writeAllCancellable
import org.koitharu.kotatsu.parsers.util.ifNullOrEmpty
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.io.File
import java.util.UUID

class LocalStorageCache(
	private val dirProvider: () -> File,
	private val maxSizeProvider: () -> Long,
	private val minSize: Long,
	private val availableBytesProvider: (File) -> Long = { dir ->
		runCatching {
			StatFs(dir.absolutePath).availableBytes
		}.getOrDefault(Long.MAX_VALUE)
	},
) {

	constructor(
		storageManager: LocalStorageManager,
		dir: CacheDir,
		maxSizeProvider: () -> Long,
		minSize: Long,
	) : this(
		dirProvider = { storageManager.getCacheSubDir(dir.dir) },
		maxSizeProvider = maxSizeProvider,
		minSize = minSize,
		availableBytesProvider = { storageManager.getAvailableBytes(it) },
	)

	private val mutex = Mutex()
	private var activeDir: File? = null
	private var activeMaxSize: Long = -1L
	private var activeCache: DiskLruCache? = null

	private suspend fun getOrCreateCache(): Pair<File, DiskLruCache> = mutex.withLock {
		val dir = runInterruptible(Dispatchers.IO) {
			dirProvider().apply { mkdirs() }
		}
		val configuredMax = maxSizeProvider().coerceAtLeast(1L)
		val existing = activeCache
		if (existing != null && activeDir?.absolutePath == dir.absolutePath && activeMaxSize == configuredMax && dir.exists()) {
			return@withLock dir to existing
		}
		val effectiveMin = minOf(minSize, configuredMax)
		val availableSize = runCatchingCancellable {
			runInterruptible(Dispatchers.IO) {
				(availableBytesProvider(dir) * 0.8).toLong()
			}
		}.onFailure {
			it.printStackTraceDebug()
		}.getOrDefault(configuredMax)
		val size = if (availableSize > 0L) {
			configuredMax.coerceAtMost(availableSize).coerceAtLeast(effectiveMin)
		} else {
			effectiveMin
		}
		val cache = runInterruptible(Dispatchers.IO) {
			runCatchingCancellable {
				DiskLruCache.create(dir, size)
			}.recoverCatching { error ->
				error.printStackTraceDebug()
				dir.deleteRecursively()
				dir.mkdirs()
				DiskLruCache.create(dir, size)
			}.getOrThrow()
		}
		activeDir = dir
		activeMaxSize = configuredMax
		activeCache = cache
		dir to cache
	}

	suspend operator fun get(url: String): File? = withContext(Dispatchers.IO) {
		val (_, cache) = getOrCreateCache()
		runInterruptible {
			cache.get(url)?.takeIfReadable()
		}
	}

	suspend operator fun set(url: String, source: Source, mimeType: MimeType?): File = withContext(Dispatchers.IO) {
		val (dir, cache) = getOrCreateCache()
		val file = createBufferFile(dir, url, mimeType)
		try {
			val bytes = file.sink(append = false).buffer().use {
				it.writeAllCancellable(source)
			}
			if (bytes == 0L) {
				throw NoDataReceivedException(url)
			}
			runInterruptible {
				cache.put(url, file)
			}
		} finally {
			file.delete()
		}
	}

	suspend operator fun set(url: String, bitmap: Bitmap): File = withContext(Dispatchers.IO) {
		val (dir, cache) = getOrCreateCache()
		val file = createBufferFile(dir, url, MimeType("image/png"))
		try {
			bitmap.compressToPNG(file)
			runInterruptible {
				cache.put(url, file)
			}
		} finally {
			file.delete()
		}
	}

	suspend fun clear() = mutex.withLock {
		val existing = activeCache
		activeCache = null
		activeDir = null
		activeMaxSize = -1L
		runInterruptible(Dispatchers.IO) {
			if (existing != null) {
				runCatching { existing.clearCache() }
			}
		}
	}

	suspend fun reset() = mutex.withLock {
		activeCache = null
		activeDir = null
		activeMaxSize = -1L
	}

	private fun createBufferFile(cacheDir: File, url: String, mimeType: MimeType?): File {
		val ext = runCatching { MimeTypes.getExtension(mimeType) }.getOrNull()
			?: runCatching { MimeTypeMap.getFileExtensionFromUrl(url) }.getOrNull().ifNullOrEmpty {
				url.substringBefore('#').substringBefore('?').substringAfterLast('/', "")
					.substringAfterLast('.', "").ifEmpty { "dat" }
			}
		val rootDir = cacheDir.parentFile?.takeIf { it.exists() || it.mkdirs() } ?: cacheDir
		val name = UUID.randomUUID().toString() + "." + ext
		return File(rootDir, name)
	}
}
