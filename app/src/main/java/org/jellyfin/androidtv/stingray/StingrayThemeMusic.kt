package org.jellyfin.androidtv.stingray

import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.koin.java.KoinJavaComponent.get

/**
 * Theme music, as on the Roku: a film's, show's or season's theme song (from the library, Jellyfin's "theme songs")
 * plays quietly on its details page. Going from a show to one of its seasons carries on the same song; leaving
 * stops it. Off with the "Theme music" Stingray setting (on by default).
 */
object StingrayThemeMusic {
	private fun api() = get<ApiClient>(ApiClient::class.java)
	private fun userId() = get<org.jellyfin.androidtv.auth.repository.UserRepository>(org.jellyfin.androidtv.auth.repository.UserRepository::class.java).currentUser.value?.id?.toString().orEmpty()

	private var player: ExoPlayer? = null
	private var songId: String? = null
	private var stopping: Job? = null
	private var finding: Job? = null

	private val kinds = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.SEASON)

	/** A details page opened (or came back) for [item]. */
	@JvmStatic
	fun show(context: Context, item: BaseItemDto?) {
		stopping?.cancel()
		if (item == null || item.type !in kinds || !StingrayGuide.settingOn("stingray.themeMusic", true)) return stop(now = true)
		finding?.cancel()
		finding = ProcessLifecycleOwner.get().lifecycleScope.launch {
			val reply = StingrayServer.get(api(), "/Items/${item.id}/ThemeSongs?userId=${userId()}&inheritFromParent=true") as? JsonObject
			val song = reply?.get("Items").objects().firstOrNull()?.string("Id")
			if (song == null) return@launch stop(now = true)
			if (song == songId && player?.isPlaying == true) return@launch
			val base = api().baseUrl?.trimEnd('/') ?: return@launch
			val token = api().accessToken ?: return@launch
			songId = song
			val exo = player ?: ExoPlayer.Builder(context.applicationContext).build().also { player = it }
			exo.volume = 0.6f
			exo.repeatMode = Player.REPEAT_MODE_OFF
			exo.setMediaItem(MediaItem.fromUri("$base/Audio/$song/stream.mp3?ApiKey=$token"))
			exo.prepare()
			exo.play()
		}
	}

	/** The details page went away: stop after a moment (the next page may be the same show, and the song carries on). */
	@JvmStatic
	fun leave() {
		stopping?.cancel()
		stopping = ProcessLifecycleOwner.get().lifecycleScope.launch {
			delay(1_500)
			stop(now = true)
		}
	}

	private fun stop(now: Boolean) {
		if (!now) return
		finding?.cancel()
		player?.release()
		player = null
		songId = null
	}
}
