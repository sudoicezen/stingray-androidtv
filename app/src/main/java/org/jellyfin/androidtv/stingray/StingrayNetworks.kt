package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.util.PlaybackHelper
import org.jellyfin.sdk.api.client.ApiClient
import java.net.URLEncoder
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Networks (with Stingray Server 0.41+): every show a channel airs in the next two weeks, or every show of a genre on
 * all channels, from Stingray Server's Stingray/Shows. Each show: watch if it's on, record new episodes, episodes you
 * don't have, the next airing, or a reminder. On a genre, Wishlists (when the server's owner allows them).
 */
object StingrayNetworks {
	private val categories = listOf("Locals", "News", "Entertainment", "Reality & Lifestyle", "Kids & Family", "Movies & Premium", "Sports", "Regional Sports")
	private val genres = listOf("Anime", "Animated", "Comedy", "Drama", "Documentary", "Reality", "Cooking", "Science fiction", "Horror", "Crime")

	private data class Channel(val id: String, val name: String, val number: String, val group: String)

	/** Opens Networks from any screen (the Live TV row on the home screen, the Live TV library's buttons). */
	@JvmStatic
	fun open(activity: androidx.fragment.app.FragmentActivity) {
		val api = org.koin.java.KoinJavaComponent.get<ApiClient>(ApiClient::class.java)
		val playback = org.koin.java.KoinJavaComponent.get<PlaybackHelper>(PlaybackHelper::class.java)
		show(activity, api, activity.lifecycleScope, playback)
	}

	fun show(context: Context, api: ApiClient, scope: CoroutineScope, playback: PlaybackHelper) {
		scope.launch {
			StingrayGuide.refresh(api)
			if (!StingrayGuide.has("shows")) {
				message(context, "Networks", "Networks needs Stingray Server 0.41 or newer on your Jellyfin server.")
				return@launch
			}
			val channels = loadChannels(api)
			val present = (categories + "Other").filter { group -> channels.any { it.group == group } }
			val items = listOf("Shows by genre, on every channel") + present
			AlertDialog.Builder(context)
				.setTitle("Networks")
				.setItems(items.toTypedArray()) { _, which ->
					if (which == 0) pickGenre(context, api, scope, playback)
					else pickChannel(context, api, scope, playback, channels.filter { it.group == present[which - 1] }, present[which - 1])
				}
				.setNegativeButton(android.R.string.cancel, null)
				.show()
		}
	}

	private suspend fun loadChannels(api: ApiClient): List<Channel> {
		val reply = StingrayServer.get(api, "/LiveTv/Channels?fields=Tags&enableImages=false&enableUserData=false&limit=5000") as? JsonObject
		return reply?.get("Items").objects().mapNotNull { c ->
			val id = c.string("Id") ?: return@mapNotNull null
			val number = c.string("ChannelNumber").orEmpty()
			val tags = StingrayServer.strings(c["Tags"])
			// Event channels (2000 and up) come and go with their events; hidden and (unless shown) adult channels stay out
			if ((number.toDoubleOrNull() ?: 0.0) >= 2000 || StingrayGuide.hiddenHere(id, tags)) return@mapNotNull null
			Channel(id, c.string("Name").orEmpty(), number, tags.firstOrNull { it in categories } ?: "Other")
		}
	}

	private fun pickGenre(context: Context, api: ApiClient, scope: CoroutineScope, playback: PlaybackHelper) {
		AlertDialog.Builder(context)
			.setTitle("Shows by genre")
			.setItems(genres.toTypedArray()) { _, which -> shows(context, api, scope, playback, null, genres[which], "${genres[which]} on every channel") }
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun pickChannel(context: Context, api: ApiClient, scope: CoroutineScope, playback: PlaybackHelper, channels: List<Channel>, group: String) {
		AlertDialog.Builder(context)
			.setTitle(group)
			.setItems(channels.map { (if (it.number.isNotBlank()) it.number + "  " else "") + it.name }.toTypedArray()) { _, which ->
				shows(context, api, scope, playback, channels[which].id, null, channels[which].name)
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun shows(context: Context, api: ApiClient, scope: CoroutineScope, playback: PlaybackHelper, channel: String?, genre: String?, title: String) {
		scope.launch {
			val query = buildList {
				add("days=14")
				channel?.let { add("channel=$it") }
				genre?.let { add("genre=" + URLEncoder.encode(it, "UTF-8")) }
			}.joinToString("&")
			val reply = StingrayServer.get(api, "/Stingray/Shows?$query") as? JsonObject
			val list = reply?.get("Shows").objects()
			if (list.isEmpty()) {
				message(context, title, "Nothing in the guide for the next two weeks.")
				return@launch
			}
			val wishlist = genre != null && StingrayGuide.has("record-wishlists")
			val rows = buildList {
				if (wishlist) add("\u2605 Record new $genre automatically (Wishlists)")
				list.forEach { add(line(it, channel == null)) }
			}
			AlertDialog.Builder(context)
				.setTitle(title)
				.setItems(rows.toTypedArray()) { _, which ->
					if (wishlist && which == 0) addWishlist(context, api, scope, genre!!)
					else showActions(context, api, scope, playback, list[which - if (wishlist) 1 else 0]) { shows(context, api, scope, playback, channel, genre, title) }
				}
				.setNegativeButton(android.R.string.cancel, null)
				.show()
		}
	}

	private fun JsonObject.next(): JsonObject? = this["Next"] as? JsonObject
	private fun JsonElement?.bool(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.booleanOrNull == true
	private fun JsonElement?.int(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.intOrNull ?: 0

	private fun line(s: JsonObject, everyChannel: Boolean): String {
		val next = s.next()
		val badges = buildList {
			if (!s.string("SeriesTimerId").isNullOrBlank() || !next.string("TimerId").isNullOrBlank()) add("REC")
			if (next.bool("OnNow")) add("ON NOW") else if (s.int("NewAirings") > 0 && !s.bool("IsMovie")) add("NEW")
		}
		val whenText = if (next.bool("OnNow")) "on now" else whenText(next.string("Start"))
		return s.string("Name").orEmpty() + "  \u2014  " + whenText + (if (everyChannel) " \u00b7 " + next.string("ChannelName").orEmpty() else "") +
			(if (badges.isNotEmpty()) "   [" + badges.joinToString(", ") + "]" else "")
	}

	/** "Today 4:00 AM", "Tomorrow 9:30 PM", "Sat 2 Jan 11:00 PM" in the TV's time zone. */
	private fun whenText(iso: String?): String {
		val time = runCatching { OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()) }.getOrNull() ?: return ""
		val days = ChronoUnit.DAYS.between(java.time.LocalDate.now(), time.toLocalDate())
		val day = when (days) {
			0L -> "Today"
			1L -> "Tomorrow"
			else -> time.format(DateTimeFormatter.ofPattern("EEE d MMM"))
		}
		return day + " " + time.format(DateTimeFormatter.ofPattern("h:mm a"))
	}

	private fun showActions(context: Context, api: ApiClient, scope: CoroutineScope, playback: PlaybackHelper, s: JsonObject, reload: () -> Unit) {
		val next = s.next() ?: return
		val programId = next.string("ProgramId") ?: return
		val seriesTimer = s.string("SeriesTimerId")
		val timer = next.string("TimerId")
		val movie = s.bool("IsMovie")
		val actions = mutableListOf<Pair<String, suspend () -> String?>>()
		if (next.bool("OnNow")) actions += "Watch now" to {
			next.string("ChannelId")?.let { id -> runCatching { UUID.fromString(id.toDashed()) }.getOrNull() }?.let { playback.retrieveAndPlay(it, false, context) }
			null
		}
		if (!movie) {
			if (!seriesTimer.isNullOrBlank()) actions += "Stop recording this series" to {
				if (StingrayServer.delete(api, "/LiveTv/SeriesTimers/$seriesTimer")) "Series recording stopped." else null
			} else {
				actions += "Record new episodes" to { if (series(api, programId, "new")) "New episodes will be recorded." else null }
				actions += "Record episodes I don't have" to { if (series(api, programId, "missing")) "Episodes you don't have will be recorded, on any channel." else null }
			}
		}
		if (!timer.isNullOrBlank()) actions += "Cancel the next recording" to {
			if (StingrayServer.delete(api, "/LiveTv/Timers/$timer")) "Recording cancelled." else null
		} else if (seriesTimer.isNullOrBlank()) actions += (if (movie) "Record" else "Record the next one") to {
			if (one(api, programId)) "It will be recorded." else null
		}
		if (!next.bool("OnNow") && StingrayGuide.has("reminders")) actions += "Remind me" to {
			if (StingrayServer.post(api, "/Stingray/Reminders?programId=$programId") != null) "Your TV will remind you when it starts." else null
		}
		val text = listOfNotNull(line(s, true), next.string("Episode")?.takeIf { it.isNotBlank() }, s.string("Overview")?.takeIf { it.isNotBlank() }?.take(300)).joinToString("\n\n")
		AlertDialog.Builder(context)
			.setTitle(s.string("Name").orEmpty())
			.setItems(actions.map { it.first }.toTypedArray()) { _, which ->
				val (label, act) = actions[which]
				scope.launch {
					val done = act()
					if (label == "Watch now") return@launch
					Toast.makeText(context, done ?: "That didn't work. Can this profile record?", Toast.LENGTH_LONG).show()
					if (done != null) reload()
				}
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
			.also { if (text.isNotBlank()) Toast.makeText(context, text.take(200), Toast.LENGTH_SHORT).show() }
	}

	private fun String.toDashed(): String =
		if (length == 32) "${substring(0, 8)}-${substring(8, 12)}-${substring(12, 16)}-${substring(16, 20)}-${substring(20)}" else this

	/** A series recording the way Stingray's other apps make them (see stingraySeries.bs on the Roku). */
	private suspend fun series(api: ApiClient, programId: String, mode: String): Boolean {
		val defaults = StingrayServer.get(api, "/LiveTv/Timers/Defaults?programId=$programId") as? JsonObject ?: return false
		val body = JsonObject(defaults + mapOf(
			"RecordAnyTime" to JsonPrimitive(true),
			"SkipEpisodesInLibrary" to JsonPrimitive(true),
			"RecordNewOnly" to JsonPrimitive(mode == "new"),
			"RecordAnyChannel" to JsonPrimitive(mode == "missing"),
		))
		return StingrayServer.post(api, "/LiveTv/SeriesTimers", body.toString()) != null
	}

	private suspend fun one(api: ApiClient, programId: String): Boolean {
		val defaults = StingrayServer.get(api, "/LiveTv/Timers/Defaults?programId=$programId") as? JsonObject ?: return false
		return StingrayServer.post(api, "/LiveTv/Timers", defaults.toString()) != null
	}

	private fun addWishlist(context: Context, api: ApiClient, scope: CoroutineScope, genre: String) {
		scope.launch {
			val body = buildJsonObject {
				put("Genre", genre); put("Words", ""); put("ChannelId", ""); put("NewOnly", true)
			}
			val ok = StingrayServer.post(api, "/Stingray/Wishlists", body.toString()) != null
			Toast.makeText(
				context,
				if (ok) "Added to your Wishlists: new $genre will be recorded. Manage them in Stingray Web, under Recordings."
				else "Couldn't add it: you may have it already, or the most allowed.",
				Toast.LENGTH_LONG
			).show()
		}
	}

	private fun message(context: Context, title: String, text: String) {
		AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
	}
}
