package org.koitharu.kotatsu.settings.storage.directories

import android.net.Uri
import android.os.StatFs
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.koitharu.kotatsu.core.exceptions.UnsupportedFileException
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.ui.BaseViewModel
import org.koitharu.kotatsu.core.util.ext.computeSize
import org.koitharu.kotatsu.core.util.ext.isReadable
import org.koitharu.kotatsu.core.util.ext.isWriteable
import org.koitharu.kotatsu.local.data.LocalStorageChanges
import org.koitharu.kotatsu.local.data.LocalStorageManager
import org.koitharu.kotatsu.local.data.isSupportedLocalArchive
import org.koitharu.kotatsu.local.domain.model.LocalManga
import java.io.File
import javax.inject.Inject

@HiltViewModel
class MangaDirectoriesViewModel @Inject constructor(
    private val storageManager: LocalStorageManager,
    private val settings: AppSettings,
    @param:LocalStorageChanges private val localStorageChanges: MutableSharedFlow<LocalManga?>,
) : BaseViewModel() {

    val items = MutableStateFlow(emptyList<DirectoryConfigModel>())
    private var loadingJob: Job? = null

    init {
        loadList()
    }

    fun updateList() {
        loadList()
    }

    fun onCustomDirectoryPicked(uri: Uri) {
        launchLoadingJob(Dispatchers.Default) {
            loadingJob?.cancelAndJoin()
            runCatching { storageManager.takePermissions(uri) }
            val dir = storageManager.resolveUri(uri)
            if (!dir.canRead()) {
                throw AccessDeniedException(dir)
            }
            if (dir !in storageManager.getApplicationStorageDirs()) {
                settings.userSpecifiedMangaDirectories += dir
                localStorageChanges.emit(null)
                loadList()
            }
        }
    }

    fun onCustomFilesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launchLoadingJob(Dispatchers.Default) {
            loadingJob?.cancelAndJoin()
            val added = LinkedHashSet<File>()
            var lastError: Throwable? = null
            for (uri in uris) {
                runCatching { storageManager.takePermissions(uri) }
                try {
                    val file = storageManager.resolveUri(uri)
                    if (!file.canRead()) {
                        throw AccessDeniedException(file)
                    }
                    if (!file.isSupportedLocalArchive) {
                        throw UnsupportedFileException("Unsupported file ${file.name}")
                    }
                    added += file
                } catch (e: Throwable) {
                    lastError = e
                }
            }
            if (added.isNotEmpty()) {
                settings.userSpecifiedMangaFiles += added
                localStorageChanges.emit(null)
                loadList()
            } else if (lastError != null) {
                throw lastError
            }
        }
    }

    fun onRemoveClick(item: DirectoryConfigModel) {
        if (item.isLinkedFile) {
            settings.userSpecifiedMangaFiles -= item.path
        } else {
            settings.userSpecifiedMangaDirectories -= item.path
            if (settings.mangaStorageDir == item.path) {
                settings.mangaStorageDir = null
            }
        }
        localStorageChanges.tryEmit(null)
        loadList()
    }

    private fun loadList() {
        val prevJob = loadingJob
        loadingJob = launchJob(Dispatchers.Default) {
            prevJob?.cancelAndJoin()
            val downloadDir = storageManager.getDefaultWriteableDir()
            val applicationDirs = storageManager.getApplicationStorageDirs()
            val customDirs = settings.userSpecifiedMangaDirectories - applicationDirs
            val linkedFiles = settings.userSpecifiedMangaFiles.sortedBy { it.name.lowercase() }
            items.value = buildList(applicationDirs.size + customDirs.size + linkedFiles.size) {
                applicationDirs.mapTo(this) { dir ->
                    dir.toDirectoryModel(
                        isDefault = dir == downloadDir,
                        isAppPrivate = true,
                    )
                }
                customDirs.mapTo(this) { dir ->
                    dir.toDirectoryModel(
                        isDefault = dir == downloadDir,
                        isAppPrivate = false,
                    )
                }
                linkedFiles.mapTo(this) { file ->
                    DirectoryConfigModel(
                        title = file.name,
                        path = file,
                        isDefault = false,
                        isAccessible = file.canRead(),
                        isReadOnly = !file.canWrite(),
                        isAppPrivate = false,
                        isLinkedFile = true,
                        size = file.length(),
                        available = 0L,
                    )
                }
            }
        }
    }

    private suspend fun File.toDirectoryModel(
        isDefault: Boolean,
        isAppPrivate: Boolean,
    ): DirectoryConfigModel {
        val readable = isReadable()
        val writeable = isWriteable()
        return DirectoryConfigModel(
            title = storageManager.getDirectoryDisplayName(this, isFullPath = false),
            path = this,
            isDefault = isDefault,
            isAccessible = readable && writeable,
            isReadOnly = readable && !writeable && !isAppPrivate,
            isAppPrivate = isAppPrivate,
            isLinkedFile = false,
            size = computeSize(),
            available = runCatching { StatFs(this.absolutePath).availableBytes }.getOrDefault(0L),
        )
    }
}
