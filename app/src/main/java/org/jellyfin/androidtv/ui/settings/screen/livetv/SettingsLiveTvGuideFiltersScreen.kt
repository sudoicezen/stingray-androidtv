package org.jellyfin.androidtv.ui.settings.screen.livetv

import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.preference.SystemPreferences
import org.jellyfin.androidtv.stingray.StingrayGuide
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.form.Checkbox
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.navigation.focus.focusKey
import org.jellyfin.androidtv.ui.settings.compat.rememberPreference
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import org.koin.compose.koinInject

@Composable
fun SettingsLiveTvGuideFiltersScreen() {
	val systemPreferences = koinInject<SystemPreferences>()

	val filters = listOf(
		rememberPreference(systemPreferences, SystemPreferences.liveTvGuideFilterMovies) to stringResource(R.string.lbl_movies),
		rememberPreference(systemPreferences, SystemPreferences.liveTvGuideFilterSeries) to stringResource(R.string.lbl_series),
		rememberPreference(systemPreferences, SystemPreferences.liveTvGuideFilterNews) to stringResource(R.string.lbl_news),
		rememberPreference(systemPreferences, SystemPreferences.liveTvGuideFilterKids) to stringResource(R.string.lbl_kids),
		rememberPreference(systemPreferences, SystemPreferences.liveTvGuideFilterSports) to stringResource(R.string.lbl_sports),
		rememberPreference(systemPreferences, SystemPreferences.liveTvGuideFilterPremiere) to stringResource(R.string.lbl_new_only),
	)

	SettingsColumn {
		item {
			ListSection(
				overlineContent = { Text(stringResource(R.string.lbl_live_tv_guide).uppercase()) },
				headingContent = { Text(stringResource(R.string.filters)) },
			)
		}

		items(filters) { (preference, label) ->
			var enabled by preference

			ListButton(
				headingContent = { Text(label) },
				trailingContent = { Checkbox(checked = enabled) },
				onClick = { enabled = !enabled },
				modifier = Modifier.focusKey("filter_$label")
			)
		}

		// Stingray: channel toggles (with Stingray Server). A channel shows when it matches any toggle that's on.
		if (StingrayGuide.features.isNotEmpty()) {
			val channelToggles = buildList {
				add(StingrayGuide.FAVORITES to "Favourites")
				if (StingrayGuide.has("locals")) add(StingrayGuide.LOCAL to "Local channels")
				if (StingrayGuide.has("teams")) add(StingrayGuide.MY_TEAMS to "My teams")
				StingrayGuide.groups.forEach { add(StingrayGuide.TAG_PREFIX + it to "Group: $it") }
				if (StingrayGuide.showAdult) add(StingrayGuide.NO_ADULT to "No adult channels")
			}

			item {
				ListSection(
					headingContent = { Text("Channels") },
					captionContent = { Text("Shows channels that match any filter that's on") },
				)
			}

			items(channelToggles) { (toggle, label) ->
				var enabled by remember(toggle) { mutableStateOf(StingrayGuide.isOn(toggle)) }

				ListButton(
					headingContent = { Text(label) },
					trailingContent = { Checkbox(checked = enabled) },
					onClick = {
						enabled = !enabled
						StingrayGuide.setOn(toggle, enabled)
					},
					modifier = Modifier.focusKey("stingray_$toggle")
				)
			}
		}
	}
}
