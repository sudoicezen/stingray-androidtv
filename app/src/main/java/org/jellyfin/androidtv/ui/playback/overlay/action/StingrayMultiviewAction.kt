package org.jellyfin.androidtv.ui.playback.overlay.action

import android.content.Context
import android.view.View
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.stingray.StingrayMultiviewActivity
import org.jellyfin.androidtv.ui.playback.PlaybackController
import org.jellyfin.androidtv.ui.playback.overlay.CustomPlaybackTransportControlGlue
import org.jellyfin.androidtv.ui.playback.overlay.VideoPlayerAdapter

/** Stingray: watch this channel and another, in picture in picture or side by side (Multiview). */
class StingrayMultiviewAction(
	context: Context,
	customPlaybackTransportControlGlue: CustomPlaybackTransportControlGlue,
) : CustomAction(context, customPlaybackTransportControlGlue) {
	init {
		initializeWithIcon(R.drawable.ic_grid)
	}

	override fun handleClickAction(
		playbackController: PlaybackController,
		videoPlayerAdapter: VideoPlayerAdapter,
		context: Context,
		view: View,
	) {
		val item = playbackController.currentlyPlayingItem ?: return
		val fragment = playbackController.fragment ?: return
		val activity = fragment.activity ?: return
		videoPlayerAdapter.leanbackOverlayFragment.hideOverlay()
		StingrayMultiviewActivity.fromPlayer(activity, item.id.toString(), item.name ?: "This channel") { fragment.closePlayer() }
	}
}
