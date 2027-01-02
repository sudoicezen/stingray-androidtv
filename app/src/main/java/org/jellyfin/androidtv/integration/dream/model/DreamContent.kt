package org.jellyfin.androidtv.integration.dream.model

import android.graphics.Bitmap
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.sdk.model.api.BaseItemDto

sealed interface DreamContent {
	data object Logo : DreamContent
	data class LibraryShowcase(val item: BaseItemDto, val backdrop: Bitmap, val logo: Bitmap?) : DreamContent
	data class NowPlaying(val entry: QueueEntry, val item: BaseItemDto) : DreamContent

	/** Stingray: a photo from the server's Immich albums (the "Photos" screensaver). */
	data class Photo(val bitmap: Bitmap, val caption: String) : DreamContent
}
