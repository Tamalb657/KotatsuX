package org.koitharu.kotatsu.core.image

import android.net.Uri
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.toAndroidUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okio.Buffer
import org.koitharu.kotatsu.core.util.MimeTypes
import org.koitharu.kotatsu.core.util.ext.isRarUri
import org.koitharu.kotatsu.local.data.input.CbrArchive
import java.io.File
import java.io.FileNotFoundException
import coil3.Uri as CoilUri

class CbrFetcher(
	private val uri: Uri,
	private val options: Options,
) : Fetcher {

	override suspend fun fetch() = runInterruptible(Dispatchers.IO) {
		val filePath = Uri.decode(uri.schemeSpecificPart.orEmpty()).removePrefix("//")
		val entryName = requireNotNull(uri.fragment) { "Missing CBR entry fragment in $uri" }
		val bytes = CbrArchive.readEntryBytes(File(filePath), entryName)
			?: throw FileNotFoundException("Entry $entryName not found in $filePath")
		val buffer = Buffer().write(bytes)
		SourceFetchResult(
			source = ImageSource(buffer, options.fileSystem),
			mimeType = MimeTypes.getMimeTypeFromExtension(entryName)?.toString(),
			dataSource = DataSource.DISK,
		)
	}

	class Factory : Fetcher.Factory<CoilUri> {

		override fun create(
			data: CoilUri,
			options: Options,
			imageLoader: ImageLoader,
		): Fetcher? {
			val androidUri = data.toAndroidUri()
			return if (androidUri.isRarUri()) {
				CbrFetcher(androidUri, options)
			} else {
				null
			}
		}
	}
}
