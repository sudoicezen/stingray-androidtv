package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.util.PlaybackHelper
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.TimeZone
import java.util.UUID

/**
 * Stingray's live TV hubs, as on the Roku: Tonight (this evening across your channels) and Sports (your teams' games,
 * every sport on now, and choosing your teams). Live programmes play; ones still to come get a reminder.
 */
object StingrayLiveHubs {
	private fun api() = get<ApiClient>(ApiClient::class.java)
	private fun playback() = get<PlaybackHelper>(PlaybackHelper::class.java)

	private fun JsonElement?.bool(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.booleanOrNull == true

	// ---- Tonight ----

	@JvmStatic
	fun openTonight(activity: FragmentActivity) = tonight(activity, activity.lifecycleScope)

	private fun tonight(context: Context, scope: CoroutineScope) {
		scope.launch {
			val api = api()
			StingrayGuide.refresh(api)
			if (!StingrayGuide.has("tonight")) return@launch message(context, "Tonight", "Tonight needs a newer Stingray Server.")
			// The viewer's evening, not the server's (servers often run on UTC)
			val offset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
			val reply = StingrayServer.get(api, "/Stingray/Tonight?offsetMinutes=$offset") as? JsonObject
			val rows = reply?.get("Rows").objects().filter { it["Items"].objects().isNotEmpty() }
			if (rows.isEmpty()) return@launch message(
				context, "Tonight",
				"Nothing listed on your channels for this evening yet. Check back later, or make sure your guide is up to date."
			)
			val title = "Tonight" + (reply.string("WindowLabel")?.let { "  ·  $it" } ?: "")
			AlertDialog.Builder(context)
				.setTitle(title)
				.setItems(rows.map { r -> "${r.string("Title")}  (${r["Items"].objects().size})" }.toTypedArray()) { _, which ->
					programmes(context, scope, rows[which].string("Title").orEmpty(), rows[which]["Items"].objects()) { tonight(context, scope) }
				}
				.setNegativeButton(android.R.string.cancel, null)
				.show()
		}
	}

	// ---- Sports ----

	@JvmStatic
	fun openSports(activity: FragmentActivity) = sports(activity, activity.lifecycleScope)

	private fun sports(context: Context, scope: CoroutineScope) {
		scope.launch {
			val api = api()
			StingrayGuide.refresh(api)
			if (!StingrayGuide.has("sports")) return@launch message(context, "Sports", "Sports needs a newer Stingray Server.")
			val reply = StingrayServer.get(api, "/Stingray/Teams/Sports?hours=72") as? JsonObject
			val onNow = reply?.get("OnNow").objects()
			val upcoming = reply?.get("Upcoming").objects()
			val liveNow = reply?.get("LiveNow").objects()
			val sections = buildList<Pair<String, () -> Unit>> {
				if (onNow.isNotEmpty()) add("Your teams, on now (${onNow.size})" to { programmes(context, scope, "Your teams, on now", onNow) { sports(context, scope) } })
				if (upcoming.isNotEmpty()) add("Your teams, coming up (${upcoming.size})" to { programmes(context, scope, "Your teams, coming up", upcoming) { sports(context, scope) } })
				if (liveNow.isNotEmpty()) add("All sports on now (${liveNow.size})" to { programmes(context, scope, "All sports on now", liveNow) { sports(context, scope) } })
				add("My teams…" to { myTeams(context, scope) })
			}
			val title = if (reply.bool("HasTeams")) "Sports" else "Sports  ·  pick your teams to see their games"
			AlertDialog.Builder(context)
				.setTitle(title)
				.setItems(sections.map { it.first }.toTypedArray()) { _, which -> sections[which].second() }
				.setNegativeButton(android.R.string.cancel, null)
				.show()
		}
	}

	private fun myTeams(context: Context, scope: CoroutineScope) {
		scope.launch {
			val api = api()
			val reply = StingrayServer.get(api, "/Stingray/Teams") as? JsonObject ?: return@launch message(context, "My teams", "Couldn't reach Stingray Server.")
			val mine = StingrayServer.strings(reply["Mine"]).toMutableList()
			val record = reply.bool("Record")
			val stations = reply.bool("Stations")
			val playing = reply["Playing"].objects().mapNotNull { it.string("Name") }
			val leagues = reply["Known"].objects().groupBy { it.string("League").orEmpty() }.toSortedMap()

			val entries = buildList {
				add("Playing in the next 3 days")
				addAll(leagues.keys.map { it.ifBlank { "Other" } })
				add(if (record) "✓ Record my teams' games (turn off)" else "Record my teams' games (turn on)")
			}
			AlertDialog.Builder(context)
				.setTitle("My teams" + if (mine.isNotEmpty()) "  ·  ${mine.size} picked" else "")
				.setItems(entries.toTypedArray()) { _, which ->
					when (which) {
						0 -> pickTeams(context, scope, "Playing soon", playing, mine, record, stations)
						entries.size - 1 -> save(context, scope, mine, !record, stations)
						else -> {
							val league = leagues.keys.elementAt(which - 1)
							pickTeams(context, scope, league.ifBlank { "Other" }, leagues[league].orEmpty().mapNotNull { it.string("Name") }, mine, record, stations)
						}
					}
				}
				.setNegativeButton(android.R.string.cancel, null)
				.show()
		}
	}

	private fun pickTeams(context: Context, scope: CoroutineScope, title: String, names: List<String>, mine: MutableList<String>, record: Boolean, stations: Boolean) {
		if (names.isEmpty()) return message(context, title, "No teams here right now.")
		val checked = names.map { n -> mine.any { it.equals(n, true) } }.toBooleanArray()
		AlertDialog.Builder(context)
			.setTitle(title)
			.setMultiChoiceItems(names.toTypedArray(), checked) { _, which, on -> checked[which] = on }
			.setPositiveButton("Save") { _, _ ->
				names.forEachIndexed { i, n ->
					mine.removeAll { it.equals(n, true) }
					if (checked[i]) mine.add(n)
				}
				save(context, scope, mine, record, stations)
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun save(context: Context, scope: CoroutineScope, mine: List<String>, record: Boolean, stations: Boolean) {
		scope.launch {
			val body = buildJsonObject {
				put("Teams", JsonArray(mine.map { JsonPrimitive(it) }))
				put("Record", record)
				put("Stations", stations)
			}
			val ok = StingrayServer.post(api(), "/Stingray/Teams", body.toString()) != null
			Toast.makeText(context, if (ok) "Your teams are saved, on every TV." else "Couldn't save your teams.", Toast.LENGTH_LONG).show()
			if (ok) myTeams(context, scope)
		}
	}

	// ---- Shared: a list of programmes (Tonight's rows, games) ----

	private fun line(p: JsonObject): String {
		val channel = listOfNotNull(p.string("ChannelNumber")?.takeIf { it.isNotBlank() }, p.string("ChannelName")).joinToString(" ")
		val whenText = if (p.bool("Live")) "ON NOW" else whenText(p.string("Start"))
		val score = p.string("Score")?.takeIf { it.isNotBlank() }?.let { "  $it" + (p.string("GameStatus")?.let { s -> " ($s)" } ?: "") }.orEmpty()
		val bell = if (p.bool("Reminder")) "  🔔" else ""
		return "${p.string("Name").orEmpty()}$score\n$whenText  ·  $channel$bell"
	}

	private fun programmes(context: Context, scope: CoroutineScope, title: String, items: List<JsonObject>, back: () -> Unit) {
		AlertDialog.Builder(context)
			.setTitle(title)
			.setItems(items.map(::line).toTypedArray()) { _, which -> pick(context, scope, items[which], back) }
			.setNegativeButton("Back") { _, _ -> back() }
			.show()
	}

	private fun pick(context: Context, scope: CoroutineScope, p: JsonObject, back: () -> Unit) {
		val api = api()
		if (p.bool("Live")) {
			val id = p.string("ChannelId")?.toUuid() ?: return
			playback().retrieveAndPlay(id, false, context)
			return
		}
		val programId = p.string("ProgramId") ?: return
		scope.launch {
			val remind = !p.bool("Reminder")
			val ok = if (remind) StingrayServer.post(api, "/Stingray/Reminders?programId=$programId") != null
			else StingrayServer.delete(api, "/Stingray/Reminders?programId=$programId")
			Toast.makeText(
				context,
				when {
					!ok -> "That didn't work."
					remind -> "Your TV will remind you when ${p.string("Name")} starts."
					else -> "Reminder cancelled."
				},
				Toast.LENGTH_LONG
			).show()
			back()
		}
	}

	private fun String.toUuid(): UUID? = runCatching {
		UUID.fromString(if (length == 32) "${substring(0, 8)}-${substring(8, 12)}-${substring(12, 16)}-${substring(16, 20)}-${substring(20)}" else this)
	}.getOrNull()

	/** "Today 8:00 PM", "Tomorrow 1:00 PM", "Sat 2 Jan 7:30 PM" in the TV's time zone. */
	private fun whenText(iso: String?): String {
		val time = runCatching { OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()) }.getOrNull() ?: return ""
		val day = when (ChronoUnit.DAYS.between(java.time.LocalDate.now(), time.toLocalDate())) {
			0L -> "Today"
			1L -> "Tomorrow"
			else -> time.format(DateTimeFormatter.ofPattern("EEE d MMM"))
		}
		return day + " " + time.format(DateTimeFormatter.ofPattern("h:mm a"))
	}

	private fun message(context: Context, title: String, text: String) {
		AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
	}
}
