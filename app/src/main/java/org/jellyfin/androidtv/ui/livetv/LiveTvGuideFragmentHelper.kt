package org.jellyfin.androidtv.ui.livetv

import android.content.Context
import android.view.View
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.model.DataRefreshService
import org.jellyfin.androidtv.data.repository.ItemMutationRepository
import org.jellyfin.androidtv.databinding.LiveTvGuideBinding
import org.jellyfin.androidtv.ui.GuideChannelHeader
import org.jellyfin.androidtv.ui.navigation.ProvideRouter
import org.jellyfin.androidtv.ui.settings.Routes
import org.jellyfin.androidtv.ui.settings.composable.SettingsDialog
import org.jellyfin.androidtv.ui.settings.composable.SettingsRouterContent
import org.jellyfin.androidtv.ui.settings.routes
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID

fun createNoProgramDataBaseItem(
	context: Context,
	channelId: UUID?,
	startDate: LocalDateTime?,
	endDate: LocalDateTime?
) = BaseItemDto(
	id = UUID.randomUUID(),
	type = BaseItemKind.FOLDER,
	mediaType = MediaType.UNKNOWN,
	name = context.getString(R.string.no_program_data),
	channelId = channelId,
	startDate = startDate,
	endDate = endDate,
)

fun LiveTvGuideFragment.toggleFavorite() {
	val header = mSelectedProgramView as? GuideChannelHeader
	val channel = header?.channel ?: return

	val itemMutationRepository by inject<ItemMutationRepository>()
	val dataRefreshService by inject<DataRefreshService>()

	lifecycleScope.launch {
		runCatching {
			val userData = itemMutationRepository.setFavorite(
				item = header.channel.id,
				favorite = !(channel.userData?.isFavorite ?: false)
			)

			header.channel = header.channel.copy(userData = userData)
			header.findViewById<View>(R.id.favImage).isVisible = userData.isFavorite
			dataRefreshService.lastFavoriteUpdate = Instant.now()
		}
	}
}

fun LiveTvGuideFragment.refreshSelectedProgram() {
	val api by inject<ApiClient>()

	viewLifecycleOwnerLiveData.value?.lifecycleScope?.launch {
		runCatching {
			val item = withContext(Dispatchers.IO) {
				api.userLibraryApi.getItem(mSelectedProgram.id).content
			}
			mSelectedProgram = item
		}.onFailure { error ->
			if (error is CancellationException) throw error
			Timber.e(error, "Unable to get program details")
		}

		detailUpdateInternal()
	}
}

fun LiveTvGuideFragment.addSettingsOptions(binding: LiveTvGuideBinding): MutableStateFlow<Boolean> {
	val visible = MutableStateFlow(false)

	binding.settingsOptions.setContent {
		val isVisible by visible.collectAsState(false)

		ProvideRouter(
			routes,
			Routes.LIVETV_GUIDE_OPTIONS
		) {
			SettingsDialog(
				visible = isVisible,
				onDismissRequest = {
					visible.value = false
					TvManager.forceReload()
					doLoad()
				}
			) {
				SettingsRouterContent()
			}
		}
	}

	return visible
}

fun LiveTvGuideFragment.addSettingsFilters(binding: LiveTvGuideBinding): MutableStateFlow<Boolean> {
	val visible = MutableStateFlow(false)

	binding.settingsFilters.setContent {
		val isVisible by visible.collectAsState(false)

		ProvideRouter(
			routes,
			Routes.LIVETV_GUIDE_FILTERS
		) {
			SettingsDialog(
				visible = isVisible,
				onDismissRequest = {
					visible.value = false
					TvManager.forceReload()
					doLoad()
				}
			) {
				SettingsRouterContent()
			}
		}
	}

	return visible
}

/**
 * Stingray: long-press on a channel's name. With Stingray Server: favourite or unfavourite, or hide the channel on
 * every TV (Settings brings it back). Without it: favourite, as before.
 */
private var channelMenu: android.app.AlertDialog? = null

fun LiveTvGuideFragment.showChannelMenu() {
	// A held button repeats the long press: one menu at a time
	if (channelMenu?.isShowing == true) return
	val header = mSelectedProgramView as? GuideChannelHeader ?: return
	val channel = header.channel
	if (!org.jellyfin.androidtv.stingray.StingrayGuide.has("userprefs")) {
		toggleFavorite()
		return
	}
	val favorite = channel.userData?.isFavorite == true
	val wrongGuide = org.jellyfin.androidtv.stingray.StingrayGuide.has("guide-check")
	val choices = listOfNotNull(
		if (favorite) "Remove from favourites" else "Add to favourites",
		"Hide this channel",
		if (wrongGuide) "Wrong guide? Tell the server's owner" else null,
	).toTypedArray()
	android.app.AlertDialog.Builder(requireContext())
		.setTitle(channel.name ?: "")
		.setItems(choices) { _, which ->
			when (which) {
				0 -> toggleFavorite()
				1 -> hideChannel(channel.id)
				2 -> reportWrongGuide(channel.id)
			}
		}
		.setNegativeButton(android.R.string.cancel, null)
		.show()
		.also { channelMenu = it }
}

// Stingray: the guide for this channel doesn't match what's on; Stingray Server lists it for the owner's Guide check
private fun LiveTvGuideFragment.reportWrongGuide(channelId: UUID) {
	val api by inject<ApiClient>()
	lifecycleScope.launch {
		val ok = org.jellyfin.androidtv.stingray.StingrayServer.post(api, "/Stingray/GuideCheck/Report?channel=" + channelId.toString().replace("-", "")) != null
		android.widget.Toast.makeText(
			requireContext(),
			if (ok) "Thanks: the server's owner will check this channel's guide." else "Couldn't send it: Stingray Server didn't answer.",
			android.widget.Toast.LENGTH_LONG
		).show()
	}
}

private fun LiveTvGuideFragment.hideChannel(channelId: UUID) {
	val api by inject<ApiClient>()
	lifecycleScope.launch {
		val ok = org.jellyfin.androidtv.stingray.StingrayGuide.hide(api, channelId)
		android.widget.Toast.makeText(
			requireContext(),
			if (ok) "Hidden on every TV. Stingray Web's Settings brings it back." else "Couldn't hide it: Stingray Server didn't answer.",
			android.widget.Toast.LENGTH_LONG
		).show()
		if (ok) {
			TvManager.forceReload()
			doLoad()
		}
	}
}
