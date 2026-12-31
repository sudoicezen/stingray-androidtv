package org.jellyfin.androidtv.stingray

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient
import java.util.UUID

/**
 * The guide's live mini-preview, like the Roku app's: rest on a channel for a moment and it plays muted in a corner.
 *
 * It asks Stingray Server with preview=true, so the server can refuse (409) a channel that plays through a delay buffer
 * (it takes ~30 s to start) or a preview that would take the last free stream; a refusal simply shows nothing. The
 * server's administrator can turn previews off for everyone (the "guide-preview" feature), and each person has their
 * own switch (the synced setting stingray.guidePreview, on by default).
 *
 * The preview is released before a channel is tuned: on some Android TVs, as on the Roku TVs, a second live decoder
 * still holding the screen can push the full player into a corner.
 */
@UnstableApi
class StingrayPreview(
	private val scope: LifecycleCoroutineScope,
	private val api: ApiClient,
	private val window: View,
	private val playerView: PlayerView,
	private val label: TextView,
) {
	private val handler = Handler(Looper.getMainLooper())
	private val dwell = Runnable { open() }
	private var channelId: UUID? = null
	private var channelName: String = ""
	private var job: Job? = null
	private var player: ExoPlayer? = null

	/** Whether previews are wanted: the server offers them and this person hasn't turned them off. */
	fun wanted(): Boolean = StingrayGuide.has("guide-preview") && StingrayGuide.settingOn("stingray.guidePreview", true)

	/** The highlight moved to a channel: drop the old preview and wait for it to settle before opening this one. */
	fun nudge(id: UUID?, name: String?) {
		if (!wanted() || id == null) {
			stop()
			return
		}
		if (id == channelId) return
		hide()
		channelId = id
		channelName = name.orEmpty()
		handler.postDelayed(dwell, DWELL_MS)
	}

	private fun open() {
		val id = channelId ?: return
		job?.cancel()
		job = scope.launch {
			val reply = StingrayServer.post(api, "/Stingray/Live/Watch?channel=$id&keep=0&preview=true") ?: return@launch
			if (id != channelId || !wanted()) return@launch
			val path = reply.string("Url") ?: return@launch
			val base = api.baseUrl?.trimEnd('/') ?: return@launch
			play(base + path)
		}
	}

	private fun play(url: String) {
		val p = player ?: ExoPlayer.Builder(playerView.context).build().also {
			player = it
			playerView.player = it
		}
		p.volume = 0f
		p.setMediaItem(MediaItem.fromUri(url))
		p.prepare()
		p.playWhenReady = true
		label.text = channelName
		window.visibility = View.VISIBLE
	}

	/** Hide the window and stop its stream, and forget any pending open. */
	private fun hide() {
		handler.removeCallbacks(dwell)
		job?.cancel()
		job = null
		player?.stop()
		player?.clearMediaItems()
		window.visibility = View.GONE
	}

	/** Stop for good (tuning a channel, leaving the guide): releases the decoder so the full player has the screen. */
	fun stop() {
		hide()
		channelId = null
		playerView.player = null
		player?.release()
		player = null
	}

	private companion object {
		const val DWELL_MS = 1500L
	}
}
