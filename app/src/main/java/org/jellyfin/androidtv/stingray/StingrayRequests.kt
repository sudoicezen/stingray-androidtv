package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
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
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get
import java.net.URLEncoder
import java.util.UUID

/**
 * Requests through Seerr, as on the Roku (Stingray Server talks to Seerr for us): search, what's trending and coming
 * soon, My Requests, and for people Seerr lets approve, Waiting for Approval. A title shows what's known about it and
 * offers Request (every season, or chosen ones) or, when it's already here, Open.
 */
object StingrayRequests {
	private fun api() = get<ApiClient>(ApiClient::class.java)

	private fun JsonElement?.bool(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.booleanOrNull == true
	private fun JsonElement?.int(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.intOrNull

	@JvmStatic
	fun open(activity: FragmentActivity) = home(activity, activity.lifecycleScope)

	private fun home(context: Context, scope: CoroutineScope) {
		scope.launch {
			val api = api()
			StingrayGuide.refresh(api)
			if (!StingrayGuide.has("seerr")) return@launch message(context, "Requests", "Requests need Seerr linked to Stingray Server.")
			val me = StingrayServer.get(api, "/Stingray/Seerr/Me") as? JsonObject
			if (me == null || !me.bool("Linked")) return@launch message(context, "Requests", me.string("Message") ?: "Seerr isn't available.")
			val canManage = me.bool("CanManage")
			val sections = buildList<Pair<String, () -> Unit>> {
				add("Search…" to { search(context, scope, canManage) })
				if (canManage) add("Waiting for Approval" to { requests(context, scope, "pending", "Waiting for Approval", canManage) })
				add("My Requests" to { requests(context, scope, "mine", "My Requests", canManage) })
				add("Trending" to { discover(context, scope, "trending", "Trending", canManage) })
				add("Popular Movies" to { discover(context, scope, "movies", "Popular Movies", canManage) })
				add("Popular Shows" to { discover(context, scope, "tv", "Popular Shows", canManage) })
				add("Coming Soon: Movies" to { discover(context, scope, "upcoming-movies", "Coming Soon: Movies", canManage) })
				add("Coming Soon: Shows" to { discover(context, scope, "upcoming-tv", "Coming Soon: Shows", canManage) })
			}
			AlertDialog.Builder(context)
				.setTitle("Requests  ·  as ${me.string("Name").orEmpty()}")
				.setItems(sections.map { it.first }.toTypedArray()) { _, which -> sections[which].second() }
				.setNegativeButton(android.R.string.cancel, null)
				.show()
		}
	}

	private fun search(context: Context, scope: CoroutineScope, canManage: Boolean) {
		val field = EditText(context).apply { inputType = InputType.TYPE_CLASS_TEXT; hint = "Film or show" }
		AlertDialog.Builder(context)
			.setTitle("Search Seerr")
			.setView(field)
			.setPositiveButton("Search") { _, _ ->
				val query = field.text.toString().trim()
				if (query.length >= 2) titles(context, scope, "\"$query\"", "/Stingray/Seerr/Search?query=" + URLEncoder.encode(query, "UTF-8"), canManage)
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
		field.requestFocus()
	}

	private fun discover(context: Context, scope: CoroutineScope, list: String, title: String, canManage: Boolean) =
		titles(context, scope, title, "/Stingray/Seerr/Discover/$list?page=1", canManage)

	private fun titleLine(t: JsonObject): String {
		val year = t.string("Year")?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
		val kind = if (t.string("Type") == "tv") "Show" else "Film"
		val status = t.string("Status")?.takeIf { it.isNotBlank() }?.let { "  ·  $it" }.orEmpty()
		return "${t.string("Title").orEmpty()}$year\n$kind$status"
	}

	private fun titles(context: Context, scope: CoroutineScope, heading: String, path: String, canManage: Boolean) {
		scope.launch {
			val list = StingrayServer.get(api(), path).objects()
			if (list.isEmpty()) return@launch message(context, heading, "Nothing found. Seerr may be busy; try again in a moment.")
			AlertDialog.Builder(context)
				.setTitle(heading)
				.setItems(list.map(::titleLine).toTypedArray()) { _, which ->
					val t = list[which]
					title(context, scope, t.string("Type") ?: "movie", t.int("TmdbId") ?: return@setItems, t.string("JellyfinId"))
				}
				.setNegativeButton("Back") { _, _ -> home(context, scope) }
				.show()
		}
	}

	private fun requests(context: Context, scope: CoroutineScope, filter: String, heading: String, canManage: Boolean) {
		scope.launch {
			val list = StingrayServer.get(api(), "/Stingray/Seerr/Requests?filter=$filter&take=30").objects()
			if (list.isEmpty()) return@launch message(context, heading, if (filter == "pending") "Nothing is waiting for approval." else "No requests yet.")
			val lines = list.map { r ->
				val year = r.string("Year")?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
				val who = if (filter == "pending") r.string("Who")?.let { "  ·  from $it" }.orEmpty() else ""
				val seasons = r.string("Seasons")?.takeIf { it.isNotBlank() }?.let { "  ·  $it" }.orEmpty()
				val state = listOfNotNull(r.string("Status"), r.string("Availability")?.takeIf { it.isNotBlank() }, r.string("Progress")?.takeIf { it.isNotBlank() }).joinToString(", ")
				"${r.string("Title").orEmpty()}$year$seasons\n$state$who"
			}
			AlertDialog.Builder(context)
				.setTitle(heading)
				.setItems(lines.toTypedArray()) { _, which ->
					val r = list[which]
					if (filter == "pending" && canManage) decide(context, scope, r, canManage)
					else title(context, scope, r.string("Type") ?: "movie", r.int("TmdbId") ?: return@setItems, r.string("JellyfinId"))
				}
				.setNegativeButton("Back") { _, _ -> home(context, scope) }
				.show()
		}
	}

	private fun decide(context: Context, scope: CoroutineScope, r: JsonObject, canManage: Boolean) {
		val id = r.int("Id") ?: return
		AlertDialog.Builder(context)
			.setTitle(r.string("Title").orEmpty())
			.setMessage("Requested by ${r.string("Who").orEmpty()}" + (r.string("Seasons")?.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()))
			.setPositiveButton("Approve") { _, _ -> decision(context, scope, id, "approve", canManage) }
			.setNegativeButton("Decline") { _, _ -> decision(context, scope, id, "decline", canManage) }
			.setNeutralButton("Back") { _, _ -> requests(context, scope, "pending", "Waiting for Approval", canManage) }
			.show()
	}

	private fun decision(context: Context, scope: CoroutineScope, id: Int, decision: String, canManage: Boolean) {
		scope.launch {
			val ok = StingrayServer.post(api(), "/Stingray/Seerr/Requests/$id/$decision") != null
			Toast.makeText(context, if (!ok) "Seerr couldn't do that." else if (decision == "approve") "Approved." else "Declined.", Toast.LENGTH_LONG).show()
			requests(context, scope, "pending", "Waiting for Approval", canManage)
		}
	}

	private fun title(context: Context, scope: CoroutineScope, type: String, tmdbId: Int, jellyfinId: String?) {
		scope.launch {
			val detail = StingrayServer.get(api(), "/Stingray/Seerr/Title/$type/$tmdbId") as? JsonObject
				?: return@launch message(context, "Requests", "Seerr didn't answer. Try again in a moment.")
			val t = detail["Title"] as? JsonObject ?: JsonObject(emptyMap())
			val seasons = detail["Seasons"].objects()
			val text = listOfNotNull(
				listOfNotNull(t.string("Year")?.takeIf { it.isNotBlank() }, detail.string("Genres")?.takeIf { it.isNotBlank() },
					detail.int("Runtime")?.takeIf { it > 0 }?.let { "$it min" }).joinToString("  ·  ").takeIf { it.isNotBlank() },
				t.string("Status")?.takeIf { it.isNotBlank() }?.let { "Status: $it" },
				if (type == "tv" && seasons.isNotEmpty()) seasons.joinToString("\n") { s -> "Season ${s.int("Number")}: ${s.string("Status")?.ifBlank { null } ?: "not requested"}" } else null,
				t.string("Overview")?.takeIf { it.isNotBlank() }?.take(500),
				detail.string("Message")?.takeIf { it.isNotBlank() },
			).joinToString("\n\n")
			val here = (t.string("JellyfinId") ?: jellyfinId ?: detail.string("OnDemandId"))?.toUuid()
			val builder = AlertDialog.Builder(context)
				.setTitle(t.string("Title").orEmpty())
				.setMessage(text)
				.setNegativeButton(android.R.string.cancel, null)
			if (here != null) builder.setNeutralButton("Open") { _, _ ->
				get<NavigationRepository>(NavigationRepository::class.java).navigate(Destinations.itemDetails(here))
			}
			if (detail.bool("CanRequest")) {
				if (type == "tv" && seasons.size > 1) builder.setPositiveButton("Request…") { _, _ -> pickSeasons(context, scope, tmdbId, seasons) }
				else builder.setPositiveButton("Request") { _, _ -> request(context, scope, type, tmdbId, null) }
			}
			builder.show()
		}
	}

	private fun pickSeasons(context: Context, scope: CoroutineScope, tmdbId: Int, seasons: List<JsonObject>) {
		// Only seasons not already here or asked for
		val open = seasons.filter { it.string("Status").isNullOrBlank() || it.string("Status") == "Deleted" }
		val names = listOf("Every season") + open.map { s -> "Season ${s.int("Number")}" + (s.int("Episodes")?.let { " ($it episodes)" }.orEmpty()) }
		val checked = BooleanArray(names.size)
		AlertDialog.Builder(context)
			.setTitle("Which seasons?")
			.setMultiChoiceItems(names.toTypedArray(), checked) { _, which, on -> checked[which] = on }
			.setPositiveButton("Request") { _, _ ->
				val chosen = if (checked[0]) null else open.filterIndexed { i, _ -> checked[i + 1] }.mapNotNull { it.int("Number") }
				if (chosen != null && chosen.isEmpty()) return@setPositiveButton
				request(context, scope, "tv", tmdbId, chosen?.joinToString(","))
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun request(context: Context, scope: CoroutineScope, type: String, tmdbId: Int, seasons: String?) {
		scope.launch {
			val path = "/Stingray/Seerr/Request?type=$type&tmdbId=$tmdbId" + (seasons?.let { "&seasons=$it" } ?: "")
			val reply = StingrayServer.post(api(), path) as? JsonObject
			val status = reply.string("Status")
			Toast.makeText(
				context,
				when {
					reply == null -> "Seerr couldn't take that request."
					status.equals("Approved", true) -> "Requested and approved. It'll show up in your library when it's ready."
					else -> "Requested. You'll hear when it's approved or ready."
				},
				Toast.LENGTH_LONG
			).show()
		}
	}

	private fun String.toUuid(): UUID? = runCatching {
		UUID.fromString(if (length == 32) "${substring(0, 8)}-${substring(8, 12)}-${substring(12, 16)}-${substring(16, 20)}-${substring(20)}" else this)
	}.getOrNull()

	private fun message(context: Context, title: String, text: String) {
		AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
	}
}
