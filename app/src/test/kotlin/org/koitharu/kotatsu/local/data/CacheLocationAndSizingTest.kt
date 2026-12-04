package org.koitharu.kotatsu.local.data

import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CacheLocationAndSizingTest {

	@get:Rule
	val tempFolder = TemporaryFolder()

	@Test
	fun normalizeCacheDirKeepsAppCacheAndWrapsCustomFolderWithNomedia() {
		val appCache = tempFolder.newFolder("app_cache")
		val normalizedApp = LocalStorageManager.normalizeCacheDir(appCache, isAppCacheDir = true)
		assertEquals(appCache.canonicalPath, normalizedApp.canonicalPath)
		assertFalse(File(appCache, LocalStorageManager.CUSTOM_CACHE_DIR_NAME).exists())

		val customDir = tempFolder.newFolder("sd_comics")
		val normalizedCustom = LocalStorageManager.normalizeCacheDir(customDir, isAppCacheDir = false)
		assertEquals(
			File(customDir, LocalStorageManager.CUSTOM_CACHE_DIR_NAME).canonicalPath,
			normalizedCustom.canonicalPath,
		)
		assertTrue(normalizedCustom.isDirectory)
		assertTrue(File(normalizedCustom, ".nomedia").isFile)

		// Idempotent if already pointing at .kotatsux_cache
		val normalizedAgain = LocalStorageManager.normalizeCacheDir(normalizedCustom, isAppCacheDir = false)
		assertEquals(normalizedCustom.canonicalPath, normalizedAgain.canonicalPath)
	}

	@Test
	fun calculateDiskCacheSizeRespectsAvailableFreeSpace() {
		val mb = 1024L * 1024L
		val maxCap = 150L * mb

		// Zero or negative free space -> 1 MB minimum
		assertEquals(1L * mb, LocalStorageManager.calculateDiskCacheSizeForAvailableBytes(0L, maxCap))
		assertEquals(1L * mb, LocalStorageManager.calculateDiskCacheSizeForAvailableBytes(-5L, maxCap))

		// Very tight free space (5 MB -> 10% = 0.5 MB -> clamped to 1 MB floor)
		assertEquals(1L * mb, LocalStorageManager.calculateDiskCacheSizeForAvailableBytes(5L * mb, maxCap))

		// Low internal storage (80 MB free -> 10% = 8 MB, never tries to claim 150 MB)
		assertEquals(8L * mb, LocalStorageManager.calculateDiskCacheSizeForAvailableBytes(80L * mb, maxCap))

		// Plenty of free space on SD card (10 GB -> clamped to maxCap = 150 MB)
		assertEquals(maxCap, LocalStorageManager.calculateDiskCacheSizeForAvailableBytes(10L * 1024L * mb, maxCap))
	}

	@Test
	fun clearManagedCachesOnlyDeletesCacheSubdirsAndPreservesUserFiles() {
		val root = tempFolder.newFolder("mixed_root")
		val userComic = File(root, "favorite.cbr").apply { writeBytes(ByteArray(128) { 7 }) }
		val userSubfolder = File(root, "MyManga").apply { mkdirs() }
		val userCbz = File(userSubfolder, "vol1.cbz").apply { writeBytes(ByteArray(64) { 3 }) }
		val legacyPdf = File(root, "kotatsu_pdf_1234_0.jpg").apply { writeBytes(ByteArray(32) { 1 }) }

		for (sub in LocalStorageManager.MANAGED_CACHE_SUBDIRS) {
			val dir = File(root, sub).apply { mkdirs() }
			File(dir, "cached_item.dat").writeBytes(ByteArray(40) { 9 })
		}

		LocalStorageManager.clearManagedCachesIn(root)

		for (sub in LocalStorageManager.MANAGED_CACHE_SUBDIRS) {
			assertFalse("Expected cache subdir $sub to be deleted", File(root, sub).exists())
		}
		assertFalse("Expected legacy PDF cache jpg to be deleted", legacyPdf.exists())
		assertTrue("User comic file must never be deleted", userComic.exists())
		assertTrue("User manga subfolder must never be deleted", userCbz.exists())
	}

	@Test
	fun customCacheInsideMangaFolderIsExcludedFromStorageSizeAndLocalDiscovery() {
		val mangaRoot = tempFolder.newFolder("Comics")
		val comic = File(mangaRoot, "book.cbz").apply { writeBytes(ByteArray(500) { 1 }) }
		val cacheRoot = LocalStorageManager.normalizeCacheDir(mangaRoot, isAppCacheDir = false)
		val pagesDir = File(cacheRoot, CacheDir.PAGES.dir).apply { mkdirs() }
		File(pagesDir, "page_01.jpg").writeBytes(ByteArray(2000) { 2 })
		File(pagesDir, "fake_comic.cbr").writeBytes(ByteArray(1500) { 3 })

		val measuredMangaBytes = LocalStorageManager.computeDirSizeExcludingCache(mangaRoot)
		assertEquals(500L, measuredMangaBytes)

		val discovered = LocalMangaRepository.collectLocalMangaFiles(
			roots = listOf(mangaRoot),
			linkedFiles = emptyList(),
		).map { it.canonicalPath }.toList()
		assertEquals(listOf(comic.canonicalPath), discovered)
	}

	@Test
	fun localStorageCacheSwitchesDirectoryAndSizeDynamically() = runBlocking {
		val rootA = tempFolder.newFolder("cache_a")
		val rootB = tempFolder.newFolder("cache_b")
		var activeRoot = rootA
		var activeMaxBytes = 2L * 1024L * 1024L

		val cache = LocalStorageCache(
			dirProvider = { File(activeRoot, CacheDir.PAGES.dir) },
			maxSizeProvider = { activeMaxBytes },
			minSize = 512L * 1024L,
			availableBytesProvider = { 500L * 1024L * 1024L },
		)

		val payloadA = ByteArray(1024) { 42 }
		val storedA = cache.set("https://example.com/page1.jpg", Buffer().write(payloadA), null)
		assertTrue(storedA.canonicalPath.startsWith(File(rootA, CacheDir.PAGES.dir).canonicalPath))
		assertNotNull(cache["https://example.com/page1.jpg"])

		// Switch cache directory to rootB (e.g., SD card) and change size limit
		activeRoot = rootB
		activeMaxBytes = 4L * 1024L * 1024L
		cache.reset()

		// Old entry in rootA is no longer returned from rootB
		assertNull(cache["https://example.com/page1.jpg"])

		// New writes go directly into rootB
		val payloadB = ByteArray(2048) { 99 }
		val storedB = cache.set("https://example.com/page2.jpg", Buffer().write(payloadB), null)
		assertTrue(storedB.canonicalPath.startsWith(File(rootB, CacheDir.PAGES.dir).canonicalPath))
		assertNotNull(cache["https://example.com/page2.jpg"])

		// Clear wipes active cache and permits clean re-write
		cache.clear()
		assertNull(cache["https://example.com/page2.jpg"])
		val rewritten = cache.set("https://example.com/page3.jpg", Buffer().write(payloadB), null)
		assertTrue(rewritten.exists())
	}
}
