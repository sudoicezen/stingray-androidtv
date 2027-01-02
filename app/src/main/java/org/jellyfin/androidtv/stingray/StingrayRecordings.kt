package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.util.PlaybackHelper
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Stingray's Recordings manager, as on the Roku: what's coming up (with clashes), series recordings (what to record,
 * how many to keep, start early / end late, stop), what's recorded (play, mark watched, delete), and what won't record
 * and why (Stingray Server's episode guard). Works with Jellyfin's own recording API plus Stingray Server's extras.
 */
object StingrayRecordings {
	private fun api() = get<ApiClient>(ApiClient::class.java)
	private fun userId() = get<org.jellyfin.androidtv.auth.repository.UserRepository>(org.jellyfin.androidtv.auth.repository.UserRepository::class.java).currentUser.value?.id?.toString().orEmpty()
	private fun playback() = get<PlaybackHelper>(PlaybackHelper::class.java)

	private fun JsonElement?.bool(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.booleanOrNull == true
	private fun JsonElement?.int(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.intOrNull
	private fun JsonElement?.long(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.longOrNull

	private data class Data(
		val timers: List<JsonObject>,
		val series: List<JsonObject>,
		val recordings: List<JsonObject>,
		val history: List<JsonObject>,
		val status: JsonObject?,
	)

	@JvmStatic
	fun open(activity: FragmentActivity) = home(activity, activity.lifecycleScope)

	private suspend fun load(api: ApiClient): Data {
		val now = System.currentTimeMillis()
		val timers = (StingrayServer.get(api, "/LiveTv/Timers") as? JsonObject)?.get("Items").objects()
			.filter { it.string("Status") in setOf("New", "InProgress") && (millis(it.string("EndDate")) ?: 0) > now }
			.sortedBy { millis(it.string("StartDate")) ?: 0 }
		val series = (StingrayServer.get(api, "/LiveTv/SeriesTimers") as? JsonObject)?.get("Items").objects()
		val userId = userId()
		val recordings = (StingrayServer.get(api, "/LiveTv/Recordings?userId=$userId&fields=DateCreated,Overview&enableUserData=true&limit=2000") as? JsonObject)
			?.get("Items").objects().sortedByDescending { it.string("DateCreated").orEmpty() }
		val history = if (StingrayGuide.has("recording-history"))
			(StingrayServer.get(api, "/Stingray/Recordings/History?limit=200") as? JsonObject)?.get("Items").objects() else emptyList()
		val status = if (StingrayGuide.has("dvr-status")) StingrayServer.get(api, "/Stingray/Recordings/Status") as? JsonObject else null
		return Data(timers, series, recordings, history, status)
	}

	private fun home(context: Context, scope: CoroutineScope) {
		scope.launch {
			val api = api()
			StingrayGuide.refresh(api)
			val d = load(api)
			val clashes = clashCount(d.timers, d.status.int("StreamLimit"))
			val sections = listOf<Pair<String, () -> Unit>>(
				"Coming up (${d.timers.size})" + (if (clashes > 0) "  ·  $clashes clash" + (if (clashes > 1) "es" else "") else "") to { upcoming(context, scope, d) },
				"Series recordings (${d.series.size})" to { series(context, scope, d.series) },
				"Recorded (${d.recordings.size})" to { recorded(context, scope, d.recordings) },
				"Won't record (${d.history.size})" to { history(context, scope, d.history) },
			)
			AlertDialog.Builder(context)
				.setTitle("Recordings" + space(d.status))
				.setItems(sections.map { it.first }.toTypedArray()) { _, which -> sections[which].second() }
				.setNegativeButton(android.R.string.cancel, null)
				.show()
		}
	}

	private fun space(status: JsonObject?): String {
		val free = status.long("FreeBytes") ?: return ""
		val total = status.long("TotalBytes") ?: return ""
		val gb = { b: Long -> "%.0f GB".format(b / 1_073_741_824.0) }
		return "  ·  ${gb(free)} free of ${gb(total)}" + if (status.bool("LowSpace")) "  ·  NEARLY FULL" else ""
	}

	/** How many recordings overlap more than the provider allows at once. */
	private fun clashCount(timers: List<JsonObject>, limit: Int?): Int {
		val max = limit ?: return 0
		return timers.count { t ->
			val s = millis(t.string("StartDate")) ?: return@count false
			timers.count { o -> (millis(o.string("StartDate")) ?: 0) <= s && (millis(o.string("EndDate")) ?: 0) > s } > max
		}
	}

	// ---- Coming up ----

	private fun upcoming(context: Context, scope: CoroutineScope, d: Data) {
		if (d.timers.isEmpty()) return message(context, "Coming up", "Nothing will record. Choose a programme in the guide and press Record or Record Series.")
		val lines = d.timers.map { t ->
			val now = t.string("Status") == "InProgress"
			"${t.string("Name").orEmpty()}\n${if (now) "RECORDING NOW" else whenText(t.string("StartDate"))}  ·  ${t.string("ChannelName").orEmpty()}"
		}
		AlertDialog.Builder(context)
			.setTitle("Coming up")
			.setItems(lines.toTypedArray()) { _, which ->
				val t = d.timers[which]
				val id = t.string("Id") ?: return@setItems
				AlertDialog.Builder(context)
					.setTitle(t.string("Name").orEmpty())
					.setMessage(listOfNotNull(whenText(t.string("StartDate")) + "  ·  " + t.string("ChannelName").orEmpty(), t.string("Overview")?.take(300)).joinToString("\n\n"))
					.setPositiveButton("Don't record this airing") { _, _ ->
						scope.launch {
							val ok = cancelTimer(id)
							toast(context, if (ok) "It won't record." else "Jellyfin didn't accept the change (recording needs permission in Jellyfin).")
							home(context, scope)
						}
					}
					.setNegativeButton("Back") { _, _ -> upcoming(context, scope, d) }
					.show()
			}
			.setNegativeButton("Back") { _, _ -> home(context, scope) }
			.show()
	}

	/**
	 * Cancels one scheduled recording. Jellyfin marks an episode of a series recording Cancelled but leaves its start
	 * timer running, so it records anyway unless the server restarts first; saving the timer again stops it.
	 */
	private suspend fun cancelTimer(id: String): Boolean {
		val api = api()
		val timer = StingrayServer.get(api, "/LiveTv/Timers/$id") as? JsonObject
		val ok = StingrayServer.delete(api, "/LiveTv/Timers/$id")
		if (ok && !timer.string("SeriesTimerId").isNullOrBlank()) StingrayServer.post(api, "/LiveTv/Timers/$id", timer.toString())
		return ok
	}

	// ---- Series ----

	private fun describe(t: JsonObject): String {
		val any = t.bool("RecordAnyChannel")
		return when {
			t.bool("RecordNewOnly") -> "new episodes only"
			t.bool("SkipEpisodesInLibrary") -> if (any) "episodes you don't have, any channel" else "episodes you don't have"
			any -> "every airing, any channel"
			else -> "every airing"
		}
	}

	private fun series(context: Context, scope: CoroutineScope, list: List<JsonObject>) {
		if (list.isEmpty()) return message(context, "Series recordings", "No series recordings. Choose an episode in the guide and press Record Series.")
		val lines = list.map { t ->
			val keep = t.int("KeepUpTo") ?: 0
			"${t.string("Name").orEmpty()}\n${describe(t)}  ·  ${if (keep > 0) "keeps $keep" else "keeps all"}"
		}
		AlertDialog.Builder(context)
			.setTitle("Series recordings")
			.setItems(lines.toTypedArray()) { _, which -> seriesActions(context, scope, list[which]) }
			.setNegativeButton("Back") { _, _ -> home(context, scope) }
			.show()
	}

	private fun seriesActions(context: Context, scope: CoroutineScope, t: JsonObject) {
		val id = t.string("Id") ?: return
		val actions = listOf<Pair<String, () -> Unit>>(
			"What to record…" to {
				val modes = listOf("new" to "New episodes only", "missing" to "Episodes you don't have (any channel)", "all" to "Every airing")
				choose(context, "What to record", modes.map { it.second }) { i -> change(context, scope, id) { apply(it, modes[i].first) } }
			},
			"How many to keep…" to {
				val keeps = listOf(0, 1, 3, 5, 10, 20)
				choose(context, "How many to keep", keeps.map { if (it == 0) "Keep all" else "Keep the last $it" }) { i ->
					change(context, scope, id) { it.with("KeepUpTo" to JsonPrimitive(keeps[i])) }
				}
			},
			"Start early…" to {
				val mins = listOf(0, 1, 2, 5, 10, 15)
				choose(context, "Start early", mins.map { if (it == 0) "On time" else "$it min early" }) { i ->
					change(context, scope, id) { it.with("PrePaddingSeconds" to JsonPrimitive(mins[i] * 60), "IsPrePaddingRequired" to JsonPrimitive(mins[i] > 0)) }
				}
			},
			"End late…" to {
				val mins = listOf(0, 5, 10, 15, 30, 60)
				choose(context, "End late (for sport that runs over)", mins.map { if (it == 0) "On time" else "$it min late" }) { i ->
					change(context, scope, id) { it.with("PostPaddingSeconds" to JsonPrimitive(mins[i] * 60), "IsPostPaddingRequired" to JsonPrimitive(mins[i] > 0)) }
				}
			},
			"Stop recording this series" to {
				scope.launch {
					val ok = StingrayServer.delete(api(), "/LiveTv/SeriesTimers/$id")
					toast(context, if (ok) "Series recording stopped." else "Jellyfin didn't accept the change.")
					home(context, scope)
				}
			},
		)
		AlertDialog.Builder(context)
			.setTitle(t.string("Name").orEmpty())
			.setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun apply(timer: JsonObject, mode: String): JsonObject = JsonObject(timer + mapOf(
		"RecordAnyTime" to JsonPrimitive(true),
		"SkipEpisodesInLibrary" to JsonPrimitive(mode != "all"),
		"RecordNewOnly" to JsonPrimitive(mode == "new"),
		"RecordAnyChannel" to JsonPrimitive(mode == "missing"),
	))

	private fun JsonObject.with(vararg pairs: Pair<String, JsonElement>) = JsonObject(this.toMap() + pairs)

	/** Changes a series recording; Jellyfin re-plans its recordings when it's saved, and the episode guard re-checks. */
	private fun change(context: Context, scope: CoroutineScope, id: String, edit: (JsonObject) -> JsonObject) {
		scope.launch {
			val api = api()
			val timer = StingrayServer.get(api, "/LiveTv/SeriesTimers/$id") as? JsonObject
			val ok = timer != null && StingrayServer.post(api, "/LiveTv/SeriesTimers/$id", edit(timer).toString()) != null
			if (ok && StingrayGuide.has("recording-history")) StingrayServer.post(api, "/Stingray/Recordings/Guard/Run")
			toast(context, if (ok) "Saved." else "Jellyfin didn't accept the change (recording needs permission in Jellyfin).")
			home(context, scope)
		}
	}

	// ---- Recorded ----

	private fun watched(r: JsonObject) = ((r["UserData"] as? JsonObject).bool("Played"))

	private fun recorded(context: Context, scope: CoroutineScope, list: List<JsonObject>) {
		if (list.isEmpty()) return message(context, "Recorded", "Nothing recorded yet. Choose a programme in the guide and press Record or Record Series.")
		val watchedOnes = list.filter(::watched)
		val lines = buildList {
			if (watchedOnes.isNotEmpty()) add("Delete the watched ones (${watchedOnes.size})")
			list.forEach { r ->
				val ep = r.string("EpisodeTitle")?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
				add("${r.string("Name").orEmpty()}$ep\n${whenText(r.string("DateCreated"))}${if (watched(r)) "  ·  WATCHED" else ""}")
			}
		}
		val offset = if (watchedOnes.isNotEmpty()) 1 else 0
		AlertDialog.Builder(context)
			.setTitle("Recorded")
			.setItems(lines.toTypedArray()) { _, which ->
				if (which == 0 && offset == 1) confirmDelete(context, scope, watchedOnes, "Delete ${watchedOnes.size} watched recordings? Unwatched recordings stay.")
				else recordingActions(context, scope, list[which - offset])
			}
			.setNegativeButton("Back") { _, _ -> home(context, scope) }
			.show()
	}

	private fun recordingActions(context: Context, scope: CoroutineScope, r: JsonObject) {
		val id = r.string("Id")?.toUuid() ?: return
		val actions = listOf<Pair<String, () -> Unit>>(
			"Play" to { playback().retrieveAndPlay(id, false, context) },
			"Play from the start" to { playback().retrieveAndPlay(listOf(id), false, 0L, 0, context) },
			"Mark as watched" to {
				scope.launch {
					val api = api()
					val ok = StingrayServer.post(api, "/Users/${userId()}/PlayedItems/${r.string("Id")}") != null
					toast(context, if (ok) "Marked as watched." else "That didn't work.")
				}
			},
			"Delete this recording" to { confirmDelete(context, scope, listOf(r), "Delete ${r.string("Name")}? This frees the space and can't be undone.") },
		)
		AlertDialog.Builder(context)
			.setTitle(r.string("Name").orEmpty())
			.setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun confirmDelete(context: Context, scope: CoroutineScope, items: List<JsonObject>, text: String) {
		AlertDialog.Builder(context)
			.setTitle("Delete")
			.setMessage(text)
			.setPositiveButton("Delete") { _, _ ->
				scope.launch {
					val api = api()
					val done = items.count { StingrayServer.delete(api, "/Items/${it.string("Id")}") }
					toast(
						context,
						if (done == items.size) "Deleted." else "Jellyfin didn't delete ${items.size - done}: this account needs the right to delete in Jellyfin (Dashboard > Users > the account > Allow media deletion)."
					)
					home(context, scope)
				}
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	// ---- Won't record ----

	private fun history(context: Context, scope: CoroutineScope, list: List<JsonObject>) {
		if (list.isEmpty()) return message(context, "Won't record", "Nothing skipped. Airings of series recordings that won't record (a repeat, or an episode you have) show here, with the reason.")
		val lines = list.map { h ->
			val se = h.int("Season")?.let { s -> "S$s" + (h.int("Episode")?.let { "E$it" } ?: "") + " " }.orEmpty()
			"${h.string("Name").orEmpty()} $se${h.string("EpisodeTitle").orEmpty()}\n${h.string("Reason").orEmpty()}  ·  ${whenText(h.string("Start"))}"
		}
		AlertDialog.Builder(context)
			.setTitle("Won't record")
			.setItems(lines.toTypedArray()) { _, which ->
				val programId = list[which].string("ProgramId") ?: return@setItems
				AlertDialog.Builder(context)
					.setTitle(list[which].string("Name").orEmpty())
					.setMessage(list[which].string("Reason").orEmpty())
					.setPositiveButton("Record this airing anyway") { _, _ ->
						scope.launch {
							val api = api()
							val defaults = StingrayServer.get(api, "/LiveTv/Timers/Defaults?programId=$programId") as? JsonObject
							val ok = defaults != null && StingrayServer.post(api, "/LiveTv/Timers", defaults.toString()) != null
							toast(context, if (ok) "It will be recorded." else "Jellyfin didn't accept the change.")
						}
					}
					.setNegativeButton("Back") { _, _ -> history(context, scope, list) }
					.show()
			}
			.setNegativeButton("Back") { _, _ -> home(context, scope) }
			.show()
	}

	// ---- Helpers ----

	private fun choose(context: Context, title: String, options: List<String>, picked: (Int) -> Unit) {
		AlertDialog.Builder(context)
			.setTitle(title)
			.setItems(options.toTypedArray()) { _, which -> picked(which) }
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun millis(iso: String?): Long? = runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
		?: runCatching { java.time.LocalDateTime.parse(iso?.take(19)).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli() }.getOrNull()

	private fun whenText(iso: String?): String {
		val ms = millis(iso) ?: return ""
		val time = java.time.Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
		val day = when (ChronoUnit.DAYS.between(java.time.LocalDate.now(), time.toLocalDate())) {
			0L -> "Today"
			1L -> "Tomorrow"
			-1L -> "Yesterday"
			else -> time.format(DateTimeFormatter.ofPattern("EEE d MMM"))
		}
		return day + " " + time.format(DateTimeFormatter.ofPattern("h:mm a"))
	}

	private fun String.toUuid(): UUID? = runCatching {
		UUID.fromString(if (length == 32) "${substring(0, 8)}-${substring(8, 12)}-${substring(12, 16)}-${substring(16, 20)}-${substring(20)}" else this)
	}.getOrNull()

	private fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

	private fun message(context: Context, title: String, text: String) {
		AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
	}
}
