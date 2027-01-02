package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import org.jellyfin.androidtv.constant.HomeSectionType
import org.jellyfin.androidtv.preference.UserSettingPreferences
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.ui.livetv.TvManager
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get
import java.time.Duration
import java.time.OffsetDateTime

/**
 * The Roku's smaller screens, for Android TV: channel groups and hidden channels (both kept on the server, so the
 * same on every TV), viewing stats, and the first-start setup.
 */
object StingrayExtras {
	private fun api() = get<ApiClient>(ApiClient::class.java)
	private fun userId() = get<org.jellyfin.androidtv.auth.repository.UserRepository>(org.jellyfin.androidtv.auth.repository.UserRepository::class.java).currentUser.value?.id?.toString().orEmpty()
	private val scope get() = ProcessLifecycleOwner.get().lifecycleScope
	private fun tags(c: JsonObject) = runCatching { c["Tags"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.content } }.getOrNull().orEmpty()

	private suspend fun channels(): List<JsonObject> =
		(StingrayServer.get(api(), "/LiveTv/Channels?userId=${userId()}&fields=Tags&enableImages=false&enableUserData=false") as? JsonObject)?.get("Items").objects()

	private suspend fun settings(): MutableMap<String, JsonElement> =
		(StingrayServer.get(api(), "/Stingray/UserPrefs/settings") as? JsonObject)?.toMutableMap() ?: mutableMapOf()

	private suspend fun saveSettings(settings: Map<String, JsonElement>): Boolean {
		val ok = StingrayServer.post(api(), "/Stingray/UserPrefs/settings", JsonObject(settings).toString()) != null
		if (ok) {
			StingrayGuide.refresh(api())
			TvManager.forceReload()
		}
		return ok
	}

	// ---- Channel groups: hide a whole group (a channel tag) from the guide, on every TV ----

	fun channelGroups(context: Context) {
		scope.launch {
			val skip = setOf("adult", "kids", "stations")
			val groups = channels().flatMap { tags(it) }.filter { it.lowercase() !in skip }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
			if (groups.isEmpty()) {
				Toast.makeText(context, "No channel groups on this server yet. An administrator gives channels tags in Stingray Server (Live TV > Channel tags).", Toast.LENGTH_LONG).show()
				return@launch
			}
			val settings = settings()
			val hidden = StingrayServer.strings(runCatching { (settings["stingray.hiddenTags"] as? JsonPrimitive)?.content?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) } }.getOrNull())
				.map { it.lowercase() }.toMutableSet()
			val checked = groups.map { it.lowercase() !in hidden }.toBooleanArray()
			AlertDialog.Builder(context)
				.setTitle("Channel groups to show")
				.setMultiChoiceItems(groups.toTypedArray(), checked) { _, which, on -> checked[which] = on }
				.setPositiveButton("Save") { _, _ ->
					val hide = groups.filterIndexed { i, _ -> !checked[i] }
					settings["stingray.hiddenTags"] = JsonPrimitive(JsonArray(hide.map { JsonPrimitive(it) }).toString())
					scope.launch {
						val ok = saveSettings(settings)
						Toast.makeText(context, if (ok) "Saved: ${hide.size} of ${groups.size} groups hidden." else "Couldn't save that on the server.", Toast.LENGTH_SHORT).show()
					}
				}
				.setNegativeButton("Cancel", null)
				.show()
		}
	}

	// ---- Hidden channels: bring back channels hidden from the guide ----

	fun hiddenChannels(context: Context) {
		scope.launch {
			val hiddenIds = StingrayServer.strings(StingrayServer.get(api(), "/Stingray/UserPrefs/hiddenChannels")).map { it.replace("-", "").lowercase() }.toSet()
			val hidden = channels().filter { (it.string("Id") ?: "").replace("-", "").lowercase() in hiddenIds }
			if (hidden.isEmpty()) {
				Toast.makeText(context, "No hidden channels. Hide one from the guide: hold OK on a channel.", Toast.LENGTH_LONG).show()
				return@launch
			}
			val checked = BooleanArray(hidden.size)
			AlertDialog.Builder(context)
				.setTitle("Hidden channels (tick to bring back)")
				.setMultiChoiceItems(hidden.map { listOfNotNull(it.string("Number"), it.string("Name")).joinToString("  ") }.toTypedArray(), checked) { _, which, on -> checked[which] = on }
				.setPositiveButton("Bring back") { _, _ ->
					val back = hidden.filterIndexed { i, _ -> checked[i] }.mapNotNull { it.string("Id")?.replace("-", "")?.lowercase() }.toSet()
					if (back.isEmpty()) return@setPositiveButton
					scope.launch {
						val keep = hiddenIds - back
						val ok = StingrayServer.post(api(), "/Stingray/UserPrefs/hiddenChannels", JsonArray(keep.map { JsonPrimitive(it) }).toString()) != null
						if (ok) {
							StingrayGuide.refresh(api())
							TvManager.forceReload()
						}
						Toast.makeText(context, if (ok) "Brought back ${back.size} channel(s)." else "Couldn't save that on the server.", Toast.LENGTH_SHORT).show()
					}
				}
				.setNegativeButton("Cancel", null)
				.show()
		}
	}

	// ---- Viewing stats ----

	fun stats(context: Context) {
		scope.launch {
			val reply = StingrayServer.get(
				api(),
				"/Users/${userId()}/Items?Filters=IsPlayed&Recursive=true&IncludeItemTypes=Movie,Episode&SortBy=DatePlayed&SortOrder=Descending&Fields=UserData,RunTimeTicks,SeriesName&EnableImages=false&EnableTotalRecordCount=true&Limit=2000"
			) as? JsonObject
			val items = reply?.get("Items").objects()
			val now = OffsetDateTime.now()
			class Totals { var hours = 0.0; var films = 0; var episodes = 0 }
			val week = Totals()
			val month = Totals()
			val shows = mutableMapOf<String, Int>()
			val recent = mutableListOf<String>()
			for (item in items) {
				val played = runCatching { OffsetDateTime.parse((item["UserData"] as? JsonObject).string("LastPlayedDate")) }.getOrNull()
				val days = played?.let { Duration.between(it, now).toHours() / 24.0 } ?: Double.MAX_VALUE
				val hours = ((item["RunTimeTicks"] as? JsonPrimitive)?.longOrNull ?: 0L) / 36_000_000_000.0
				val film = item.string("Type") == "Movie"
				for ((span, totals) in listOf(7 to week, 30 to month)) if (days <= span) {
					totals.hours += hours
					if (film) totals.films++ else totals.episodes++
				}
				val series = item.string("SeriesName")
				if (!film && days <= 30 && !series.isNullOrBlank()) shows[series] = (shows[series] ?: 0) + 1
				if (recent.size < 10) recent += if (film) item.string("Name").orEmpty() else "$series: ${item.string("Name").orEmpty()}"
			}
			fun line(label: String, t: Totals) = "$label: %.1f hours (%d films, %d episodes)".format(t.hours, t.films, t.episodes)
			val total = (reply?.get("TotalRecordCount") as? JsonPrimitive)?.longOrNull ?: items.size.toLong()
			val text = buildString {
				appendLine(line("Last 7 days", week))
				appendLine(line("Last 30 days", month))
				appendLine("Watched in all: $total films and episodes")
				val top = shows.entries.sortedByDescending { it.value }.take(5)
				if (top.isNotEmpty()) {
					appendLine()
					appendLine("Most watched this month:")
					top.forEach { appendLine("  ${it.key} (${it.value})") }
				}
				if (recent.isNotEmpty()) {
					appendLine()
					appendLine("Latest:")
					recent.forEach { appendLine("  $it") }
				}
			}
			AlertDialog.Builder(context)
				.setTitle("Your viewing")
				.setMessage(text.trim())
				.setPositiveButton("OK", null)
				.show()
		}
	}

	// ---- First-start setup ----

	/** Once per person (the "done" mark is kept on the server, so a Roku's setup counts too), shortly after opening. */
	fun maybeSetup(activity: FragmentActivity) {
		activity.lifecycleScope.launch {
			delay(4_000)
			if (StingrayGuide.features.isEmpty()) StingrayGuide.refresh(api())
			if (!StingrayGuide.has("userprefs") || StingrayGuide.settingOn("stingray.setupDone")) return@launch
			setup(activity)
		}
	}

	fun setup(context: Context) {
		scope.launch {
			val hasLive = channels().isNotEmpty()
			val askHome = { live: Boolean ->
				AlertDialog.Builder(context)
					.setTitle("How full should Home be?")
					.setItems(arrayOf("Everything: libraries, continue watching, next up, new arrivals", "Simple: continue watching, next up, new arrivals")) { _, which ->
						finish(context, live, simple = which == 1)
					}
					.setOnCancelListener { finish(context, live, simple = false) }
					.show()
			}
			if (hasLive) {
				AlertDialog.Builder(context)
					.setTitle("Setting up Stingray: do you watch live TV here?")
					.setMessage("This server has live TV. You can change this any time in Settings > Home.")
					.setPositiveButton("Yes") { _, _ -> askHome(true) }
					.setNegativeButton("No") { _, _ -> askHome(false) }
					.setCancelable(false)
					.show()
			} else askHome(false)
		}
	}

	private fun finish(context: Context, live: Boolean, simple: Boolean) {
		scope.launch {
			val prefs = get<UserSettingPreferences>(UserSettingPreferences::class.java)
			val rows = buildList {
				if (!simple) add(HomeSectionType.LIBRARY_TILES_SMALL)
				add(HomeSectionType.RESUME)
				if (live) add(HomeSectionType.LIVE_TV)
				add(HomeSectionType.NEXT_UP)
				add(HomeSectionType.LATEST_MEDIA)
				if (!simple) add(HomeSectionType.RESUME_AUDIO)
			}
			prefs.homesections.forEachIndexed { i, pref -> prefs[pref] = rows.getOrNull(i) ?: HomeSectionType.NONE }
			runCatching { prefs.commit() }
			val settings = settings()
			settings["stingray.setupDone"] = JsonPrimitive("true")
			saveSettings(settings)
			Toast.makeText(context, "All set. Home updates next time it opens.", Toast.LENGTH_LONG).show()
		}
	}
}
