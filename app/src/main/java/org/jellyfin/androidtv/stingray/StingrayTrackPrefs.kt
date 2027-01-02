package org.jellyfin.androidtv.stingray

import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.ui.playback.VideoQueueManager
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaStreamType
import org.koin.java.KoinJavaComponent.get

/**
 * Audio and subtitle languages remembered per show, as on the Roku: pick Spanish audio or English subtitles in one
 * episode and the rest of that show starts with them, on every TV (Stingray Server keeps them per person).
 * Subtitles are a language code or "off".
 */
object StingrayTrackPrefs {
	private fun api() = get<ApiClient>(ApiClient::class.java)

	private fun seriesOf(item: BaseItemDto?): String? =
		item?.takeIf { it.type == BaseItemKind.EPISODE }?.seriesId?.toString()?.takeIf { StingrayGuide.has("trackprefs") }

	/**
	 * Before an episode starts: puts the show's saved languages where the player looks for "the language chosen
	 * last", then [then] plays (at once when there's nothing saved, or after at most 3 seconds).
	 */
	@JvmStatic
	fun apply(owner: LifecycleOwner?, item: BaseItemDto, queue: VideoQueueManager, then: Runnable) {
		val series = seriesOf(item)
		if (series == null || owner == null) {
			then.run()
			return
		}
		owner.lifecycleScope.launch {
			val reply = withTimeoutOrNull(3_000) { StingrayServer.get(api(), "/Stingray/TrackPrefs/$series") } as? JsonObject
			reply.string("Audio")?.takeIf { it.isNotBlank() }?.let { queue.setLastPlayedAudioLanguageIsoCode(it) }
			reply.string("Subtitle")?.takeIf { it.isNotBlank() }?.let { sub ->
				queue.setLastPlayedSubtitleLanguageIsoCode(if (sub.equals("off", true)) "" else sub.substringBefore(":"))
			}
			then.run()
		}
	}

	/** The person chose an audio track: keep its language for the rest of the show. */
	@JvmStatic
	fun saveAudio(item: BaseItemDto?, source: org.jellyfin.sdk.model.api.MediaSourceInfo?, index: Int) {
		val stream = (source ?: item?.mediaSources?.firstOrNull())?.mediaStreams?.firstOrNull { it.type == MediaStreamType.AUDIO && it.index == index }
		save(item, stream?.language ?: return, null)
	}

	/** The person chose subtitles (-1: off): keep the choice for the rest of the show. */
	@JvmStatic
	fun saveSubtitle(item: BaseItemDto?, source: org.jellyfin.sdk.model.api.MediaSourceInfo?, index: Int) {
		if (index == -1) return save(item, null, "off")
		val stream = (source ?: item?.mediaSources?.firstOrNull())?.mediaStreams?.firstOrNull { it.type == MediaStreamType.SUBTITLE && it.index == index }
		val lang = stream?.language ?: return
		save(item, null, if (stream.isForced) "$lang:forced" else lang)
	}

	private fun save(item: BaseItemDto?, audio: String?, subtitle: String?) {
		val series = seriesOf(item) ?: return
		val body = JsonObject(buildMap {
			audio?.let { put("Audio", JsonPrimitive(it.lowercase())) }
			subtitle?.let { put("Subtitle", JsonPrimitive(it.lowercase())) }
		}).toString()
		ProcessLifecycleOwner.get().lifecycleScope.launch { StingrayServer.post(api(), "/Stingray/TrackPrefs/$series", body) }
	}
}
