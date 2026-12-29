package org.jellyfin.androidtv.stingray

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.util.PlaybackHelper
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.android.ext.android.inject

/**
 * "Play on my TV" and hand-off from other Stingray TVs and Stingray Web: while the app is open, it asks Stingray Server
 * every few seconds for anything sent to this device, and plays it from the point it was sent at.
 */
object StingrayRemote {
	private const val INTERVAL_MS = 3_000L

	private fun showNotice(activity: ComponentActivity, notice: kotlinx.serialization.json.JsonObject, playbackHelper: PlaybackHelper) {
		val text = notice.string("Text") ?: return
		val channelId = notice.string("ChannelId")?.toUUIDOrNull()
		android.app.AlertDialog.Builder(activity)
			.setTitle(notice.string("Title") ?: "Reminder")
			.setMessage(text)
			.apply {
				if (channelId != null) setPositiveButton("Watch") { _, _ -> playbackHelper.retrieveAndPlay(channelId, false, activity) }
			}
			.setNegativeButton("Not now", null)
			.show()
	}

	fun start(activity: ComponentActivity) {
		val api by activity.inject<ApiClient>()
		val playbackHelper by activity.inject<PlaybackHelper>()

		activity.lifecycleScope.launch {
			activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
				val features = StingrayServer.features(api)
				val handoff = "handoff" in features
				val notices = "reminders" in features || "alerts" in features
				// Without Stingray Server there's nothing to ask for
				if (!handoff && !notices) return@repeatOnLifecycle
				var nextNotices = 0L
				while (true) {
					// Reminders and keyword alerts: "X starts in 2 minutes on Y", with Watch
					if (notices && System.currentTimeMillis() >= nextNotices) {
						val reply = StingrayServer.get(api, "/Stingray/Live/Notices") as? kotlinx.serialization.json.JsonObject
						val seconds = (reply?.get("Seconds") as? JsonPrimitive)?.longOrNull ?: 60L
						nextNotices = System.currentTimeMillis() + seconds.coerceIn(30, 600) * 1000
						for (notice in reply?.get("Notices").objects()) showNotice(activity, notice, playbackHelper)
					}
					if (!handoff) { delay(INTERVAL_MS); continue }
					val reply = StingrayServer.get(api, "/Stingray/Remote/Commands")
					val commands = (reply as? kotlinx.serialization.json.JsonObject)?.get("Commands").objects()
					for (command in commands) {
						if (command.string("Action") != "play") continue
						val id = command.string("ItemId")?.toUUIDOrNull() ?: continue
						val ticks = (command["StartTicks"] as? JsonPrimitive)?.longOrNull ?: 0L
						val from = command.string("From")
						val name = command.string("Name").orEmpty()
						Toast.makeText(activity, if (from.isNullOrBlank()) name else "$name, from $from", Toast.LENGTH_LONG).show()
						playbackHelper.retrieveAndPlay(listOf(id), false, ticks, 0, activity)
					}
					delay(INTERVAL_MS)
				}
			}
		}
	}
}
