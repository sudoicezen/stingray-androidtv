package org.jellyfin.androidtv.ui.home

import android.app.Activity
import android.content.Context
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.Row
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.androidtv.constant.LiveTvOption
import org.jellyfin.androidtv.ui.GridButton
import org.jellyfin.androidtv.ui.presentation.CardPresenter
import org.jellyfin.androidtv.ui.presentation.GridButtonPresenter
import org.jellyfin.androidtv.ui.presentation.MutableObjectAdapter
import org.jellyfin.androidtv.util.Utils

class HomeFragmentLiveTVRow(
	private val activity: Activity,
	private val userRepository: UserRepository,
) : HomeFragmentRow {
	override fun addToRowsAdapter(context: Context, cardPresenter: CardPresenter, rowsAdapter: MutableObjectAdapter<Row>) {
		val header = HeaderItem(rowsAdapter.size().toLong(), activity.getString(R.string.pref_live_tv_cat))
		val adapter = ArrayObjectAdapter(GridButtonPresenter())

		// Live TV Guide button
		adapter.add(GridButton(LiveTvOption.LIVE_TV_GUIDE_OPTION_ID, activity.getString(R.string.lbl_live_tv_guide)))
		// Live TV Recordings button
		adapter.add(GridButton(LiveTvOption.LIVE_TV_RECORDINGS_OPTION_ID, activity.getString(R.string.lbl_recorded_tv)))
		if (Utils.canManageRecordings(userRepository.currentUser.value)) {
			// Recording Schedule button
			adapter.add(GridButton(LiveTvOption.LIVE_TV_SCHEDULE_OPTION_ID, activity.getString(R.string.lbl_schedule)))
			// Recording Series button
			adapter.add(GridButton(LiveTvOption.LIVE_TV_SERIES_OPTION_ID, activity.getString(R.string.lbl_series)))
		}

		// Stingray: Networks (says so if Stingray Server is missing or too old)
		adapter.add(GridButton(LiveTvOption.STINGRAY_NETWORKS_OPTION_ID, "Networks"))
		adapter.add(GridButton(LiveTvOption.STINGRAY_TONIGHT_OPTION_ID, "Tonight"))
		adapter.add(GridButton(LiveTvOption.STINGRAY_SPORTS_OPTION_ID, "Sports"))
		adapter.add(GridButton(LiveTvOption.STINGRAY_RECORDINGS_OPTION_ID, "Recordings manager"))
		adapter.add(GridButton(LiveTvOption.STINGRAY_LOCALS_OPTION_ID, "My local channels"))
		if (org.jellyfin.androidtv.stingray.StingrayMultiviewActivity.available()) adapter.add(GridButton(LiveTvOption.STINGRAY_MULTIVIEW_OPTION_ID, "Multiview"))

		rowsAdapter.add(ListRow(header, adapter))
	}
}
