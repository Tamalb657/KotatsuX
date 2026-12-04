package org.koitharu.kotatsu.settings.storage

import android.content.Context
import android.net.Uri
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.LocalizedAppContext
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.ui.BaseViewModel
import org.koitharu.kotatsu.core.util.FileSize
import org.koitharu.kotatsu.core.util.ext.MutableEventFlow
import org.koitharu.kotatsu.core.util.ext.call
import org.koitharu.kotatsu.core.util.ext.isWriteable
import org.koitharu.kotatsu.discover.data.DiscoverCache
import org.koitharu.kotatsu.local.data.FaviconCache
import org.koitharu.kotatsu.local.data.LocalStorageCache
import org.koitharu.kotatsu.local.data.LocalStorageManager
import org.koitharu.kotatsu.local.data.PageCache
import java.io.File
import javax.inject.Inject

@HiltViewModel
class CacheDirectorySelectViewModel @Inject constructor(
	@LocalizedAppContext private val context: Context,
	private val storageManager: LocalStorageManager,
	private val settings: AppSettings,
	@PageCache private val pagesCache: LocalStorageCache,
	@FaviconCache private val faviconCache: LocalStorageCache,
	private val discoverCache: DiscoverCache,
) : BaseViewModel() {

	val items = MutableStateFlow(emptyList<DirectoryModel>())
	val onDismissDialog = MutableEventFlow<Unit>()
	val onPickDirectory = MutableEventFlow<Unit>()

	init {
		refresh()
	}

	fun onItemClick(item: DirectoryModel) {
		val file = item.file
		if (file != null) {
			selectDirectory(file)
		} else {
			onPickDirectory.call(Unit)
		}
	}

	fun onCustomDirectoryPicked(uri: Uri) {
		launchJob(Dispatchers.IO) {
			storageManager.takePermissions(uri)
			val dir = storageManager.resolveUri(uri)
			if (!dir.isWriteable()) {
				throw AccessDeniedException(dir)
			}
			applyDirectorySelection(dir)
		}
	}

	private fun selectDirectory(dir: File) {
		launchJob(Dispatchers.IO) {
			applyDirectorySelection(dir)
		}
	}

	private suspend fun applyDirectorySelection(selectedDir: File) {
		val defaultAppDir = storageManager.getDefaultAppCacheDir()
		val isDefault = selectedDir.canonicalOrAbs() == defaultAppDir.canonicalOrAbs()
		val normalizedTarget: File? = if (isDefault) {
			null
		} else {
			storageManager.normalizeCacheDir(selectedDir)
		}
		val newEffectiveRoot = normalizedTarget ?: defaultAppDir
		if (!(newEffectiveRoot.exists() || newEffectiveRoot.mkdirs()) || !newEffectiveRoot.isWriteable()) {
			throw AccessDeniedException(newEffectiveRoot)
		}
		val previousEffectiveRoot = storageManager.getCacheRootDir()
		val previousConfigured = settings.cacheStorageDir
		val changed = previousConfigured?.canonicalOrAbs() != normalizedTarget?.canonicalOrAbs()
		if (changed) {
			settings.cacheStorageDir = normalizedTarget
			pagesCache.reset()
			faviconCache.reset()
			discoverCache.clear()
			if (previousEffectiveRoot.canonicalOrAbs() != newEffectiveRoot.canonicalOrAbs()) {
				storageManager.clearAllCachesIn(previousEffectiveRoot)
			}
		}
		onDismissDialog.call(Unit)
	}

	fun refresh() {
		launchJob(Dispatchers.IO) {
			val configured = settings.cacheStorageDir
			val defaultAppDir = storageManager.getDefaultAppCacheDir()
			val appDirs = storageManager.getAvailableAppCacheDirs()
			val seen = HashSet<String>()
			val list = ArrayList<DirectoryModel>(appDirs.size + 3)

			for (dir in appDirs) {
				val canonical = dir.canonicalOrAbs()
				if (!seen.add(canonical)) continue
				val isDefault = canonical == defaultAppDir.canonicalOrAbs()
				val isChecked = if (configured == null) isDefault else configured.canonicalOrAbs() == canonical
				val storageName = storageManager.getCacheDisplayName(dir, isFullPath = false)
				val title = context.getString(R.string.app_cache_suffix, storageName)
				val freeSpace = FileSize.BYTES.format(context, storageManager.getAvailableBytes(dir))
				val subtitle = context.getString(R.string.free_space_path_pattern, freeSpace, dir.absolutePath)
				list += DirectoryModel(
					title = title,
					titleRes = 0,
					file = dir,
					isChecked = isChecked,
					isAvailable = true,
					isRemovable = false,
					subtitle = subtitle,
				)
			}

			val mangaDir = settings.mangaStorageDir
			if (mangaDir != null && mangaDir.exists() && mangaDir.isWriteable() && !storageManager.isAppCacheDir(mangaDir)) {
				val target = if (mangaDir.name == LocalStorageManager.CUSTOM_CACHE_DIR_NAME) {
					mangaDir
				} else {
					File(mangaDir, LocalStorageManager.CUSTOM_CACHE_DIR_NAME)
				}
				val canonical = target.canonicalOrAbs()
				if (seen.add(canonical)) {
					val isChecked = configured?.canonicalOrAbs() == canonical
					val freeSpace = FileSize.BYTES.format(context, storageManager.getAvailableBytes(mangaDir))
					val subtitle = context.getString(R.string.free_space_path_pattern, freeSpace, mangaDir.absolutePath)
					list += DirectoryModel(
						title = context.getString(R.string.same_as_manga_storage),
						titleRes = 0,
						file = target,
						isChecked = isChecked,
						isAvailable = true,
						isRemovable = false,
						subtitle = subtitle,
					)
				}
			}

			if (configured != null && seen.add(configured.canonicalOrAbs())) {
				val unavailable = storageManager.isConfiguredCacheDirUnavailable()
				val displayTitle = storageManager.getCacheDisplayName(configured, isFullPath = false)
				val displayPath = storageManager.getCacheDisplayName(configured, isFullPath = true)
				val subtitle = if (unavailable) {
					context.getString(R.string.cache_location_unavailable_fallback)
				} else {
					val freeSpace = FileSize.BYTES.format(context, storageManager.getAvailableBytes(configured))
					context.getString(R.string.free_space_path_pattern, freeSpace, displayPath)
				}
				list += DirectoryModel(
					title = displayTitle,
					titleRes = 0,
					file = configured,
					isChecked = true,
					isAvailable = !unavailable,
					isRemovable = false,
					subtitle = subtitle,
				)
			}

			list += DirectoryModel(
				title = null,
				titleRes = R.string.pick_custom_directory,
				file = null,
				isChecked = false,
				isAvailable = true,
				isRemovable = false,
				subtitle = null,
			)
			items.value = list
		}
	}

	private fun File.canonicalOrAbs(): String = runCatching { canonicalPath }.getOrDefault(absolutePath)
}
