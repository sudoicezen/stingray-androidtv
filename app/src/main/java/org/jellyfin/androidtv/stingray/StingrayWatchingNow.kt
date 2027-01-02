package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.util.PlaybackHelper
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get
import java.util.UUID

/**
 * Watching now, as on the Roku: what other people in the house are watching (only those who share it, and only what
 * this person may see), to join them: the same channel, or the same title from the same point, each on their own
 * (the other TV is never touched).
 */
object StingrayWatchingNow {
	private fun api() = get<ApiClient>(ApiClient::class.java)
	private fun playback() = get<PlaybackHelper>(PlaybackHelper::class.java)
	private fun JsonElement?.bool(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.booleanOrNull == true
	private fun JsonElement?.long(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.longOrNull ?: 0L

	fun open(activity: FragmentActivity) {
		activity.lifecycleScope.launch {
			val list = StingrayServer.get(api(), "/Stingray/WatchingNow").objects()
			if (list.isEmpty()) {
				Toast.makeText(activity, "Nobody else is watching anything right now.", Toast.LENGTH_LONG).show()
				return@launch
			}
			val labels = list.map { s -> "${s.string("UserName") ?: "Someone"}: ${title(s)}   (${s.string("DeviceName") ?: "another TV"})" }
			AlertDialog.Builder(activity)
				.setTitle("Watching now")
				.setItems(labels.toTypedArray()) { _, which -> ask(activity, list[which]) }
				.show()
		}
	}

	private fun title(s: JsonObject): String {
		val name = s.string("Name").orEmpty()
		val series = s.string("SeriesName")
		return if (series.isNullOrBlank()) name else "$series: $name"
	}

	private fun ask(activity: FragmentActivity, s: JsonObject) {
		val id = s.string("ItemId")?.let { runCatching { UUID.fromString(it.replace(Regex("(\\w{8})(\\w{4})(\\w{4})(\\w{4})(\\w{12})"), "$1-$2-$3-$4-$5")) }.getOrNull() } ?: return
		val who = s.string("UserName") ?: "They"
		val live = s.bool("Live")
		val minutes = s.long("PositionTicks") / 600_000_000L
		val join = if (live) "Watch this channel too" else "Join at $minutes min (on my own)"
		AlertDialog.Builder(activity)
			.setTitle(title(s))
			.setMessage("$who is watching this on ${s.string("DeviceName") ?: "another TV"}." + if (s.bool("Paused")) " (paused)" else "")
			.setPositiveButton(join) { _, _ ->
				if (live) playback().retrieveAndPlay(id, false, activity)
				else playback().retrieveAndPlay(listOf(id), false, s.long("PositionTicks"), 0, activity)
			}
			.setNegativeButton("Cancel", null)
			.show()
	}
}
