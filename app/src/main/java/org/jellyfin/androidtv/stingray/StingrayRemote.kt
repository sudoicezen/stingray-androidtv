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

	fun start(activity: ComponentActivity) {
		val api by activity.inject<ApiClient>()
		val playbackHelper by activity.inject<PlaybackHelper>()

		activity.lifecycleScope.launch {
			activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
				// Without Stingray Server (or with hand-off turned off there) there's nothing to ask for
				if (!StingrayServer.features(api).contains("handoff")) return@repeatOnLifecycle
				while (true) {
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
