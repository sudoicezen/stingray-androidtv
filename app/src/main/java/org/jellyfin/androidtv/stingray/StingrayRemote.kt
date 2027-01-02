package org.jellyfin.androidtv.stingray

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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

	// Each kind has its own switch, synced to every TV (the same settings as the Roku app's), all on by default
	private fun wanted(kind: String, settings: kotlinx.serialization.json.JsonObject?): Boolean {
		val key = when (kind) {
			"alert" -> "keywordAlerts"
			"team" -> "teamAlerts"
			"close" -> "closeGameAlerts"
			else -> "reminderAlerts"
		}
		return (settings?.get("stingray.$key") as? JsonPrimitive)?.contentOrNull?.equals("false", ignoreCase = true) != true
	}

	private fun showNotice(activity: ComponentActivity, notice: kotlinx.serialization.json.JsonObject, settings: kotlinx.serialization.json.JsonObject?, playbackHelper: PlaybackHelper) {
		val text = notice.string("Text") ?: return
		val kind = notice.string("Kind").orEmpty().lowercase()
		if (!wanted(kind, settings)) return
		val keyword = notice.string("Keyword").orEmpty()
		val heading = when (kind) {
			"alert" -> "Alert: $keyword"
			"team" -> "Your team: $keyword"
			"close" -> "Close game: $keyword"
			else -> "Reminder"
		}
		StingrayNoticeCard.add(activity, StingrayNoticeCard.Notice(heading, text, notice.string("ChannelId")?.toUUIDOrNull())) { id ->
			playbackHelper.retrieveAndPlay(id, false, activity)
		}
	}

	// Server notices already shown this run (the server repeats them until they're no longer true)
	private val shownServerNotices = mutableSetOf<String>()

	fun start(activity: ComponentActivity) {
		val api by activity.inject<ApiClient>()
		val playbackHelper by activity.inject<PlaybackHelper>()

		activity.lifecycleScope.launch {
			activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
				val features = StingrayServer.features(api)
				val handoff = "handoff" in features
				val notices = "reminders" in features || "alerts" in features
				val serverNotices = "server-notices" in features
				val seerrNotices = "seerr" in features
				// Without Stingray Server there's nothing to ask for
				if (!handoff && !notices && !serverNotices && !seerrNotices) return@repeatOnLifecycle
				var nextNotices = 0L
				var nextServer = 0L
				var nextSeerr = 0L
				while (true) {
					// Stingray Server's own notices (updates, problems, new episodes): every 5 minutes, each shown once
					if (serverNotices && System.currentTimeMillis() >= nextServer) {
						nextServer = System.currentTimeMillis() + 5 * 60_000
						val settings = if ("userprefs" in features) StingrayServer.get(api, "/Stingray/UserPrefs/settings") as? kotlinx.serialization.json.JsonObject else null
						val on = (settings?.get("stingray.serverNotices") as? JsonPrimitive)?.content?.equals("false", true) != true
						if (on) for (notice in StingrayServer.get(api, "/Stingray/Server/Notices").objects()) {
							val key = notice.string("Key").orEmpty()
							if (key.isEmpty() || !shownServerNotices.add(key)) continue
							StingrayNoticeCard.add(activity, StingrayNoticeCard.Notice(notice.string("Heading") ?: "Server", notice.string("Text").orEmpty(), null)) {}
						}
					}
					// Seerr requests: ready to watch, declined, or (for approvers) waiting for approval
					if (seerrNotices && !StingrayGuide.setting("stingray.seerrNotices").equals("false", true) && System.currentTimeMillis() >= nextSeerr) {
						val reply = StingrayServer.get(api, "/Stingray/Seerr/Notices") as? kotlinx.serialization.json.JsonObject
						val seconds = (reply?.get("Seconds") as? JsonPrimitive)?.longOrNull ?: 120L
						nextSeerr = System.currentTimeMillis() + seconds.coerceIn(30, 900) * 1000
						for (notice in reply?.get("Notices").objects()) {
							val heading = when (notice.string("Kind").orEmpty().lowercase()) {
								"ready" -> "Ready to watch"
								"partly" -> "Partly here"
								"declined" -> "Request declined"
								else -> "New request"
							}
							StingrayNoticeCard.add(activity, StingrayNoticeCard.Notice(heading, notice.string("Text").orEmpty(), null)) {}
						}
					}
					// Reminders and keyword alerts: "X starts in 2 minutes on Y", with Watch
					if (notices && System.currentTimeMillis() >= nextNotices) {
						val reply = StingrayServer.get(api, "/Stingray/Live/Notices") as? kotlinx.serialization.json.JsonObject
						val seconds = (reply?.get("Seconds") as? JsonPrimitive)?.longOrNull ?: 60L
						nextNotices = System.currentTimeMillis() + seconds.coerceIn(30, 600) * 1000
						val found = reply?.get("Notices").objects()
						timber.log.Timber.i("Stingray notices: asked, %d back, next in %d s", found.size, seconds)
						if (found.isNotEmpty()) {
							val settings = if ("userprefs" in features) StingrayServer.get(api, "/Stingray/UserPrefs/settings") as? kotlinx.serialization.json.JsonObject else null
							for (notice in found) showNotice(activity, notice, settings, playbackHelper)
						}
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
