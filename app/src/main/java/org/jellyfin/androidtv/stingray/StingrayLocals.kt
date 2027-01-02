package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.androidtv.ui.livetv.TvManager
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get

/**
 * My Local Channels, as on the Roku: your ZIP code finds your local stations, shows which are in your channels (the
 * server can add the rest), and puts them in or out of your favourites. The ZIP code follows you to every TV.
 */
object StingrayLocals {
	private fun api() = get<ApiClient>(ApiClient::class.java)

	private fun JsonElement?.bool(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.booleanOrNull == true

	@JvmStatic
	fun open(activity: FragmentActivity) = show(activity, activity.lifecycleScope, polls = 0)

	private fun show(context: Context, scope: CoroutineScope, polls: Int, reply: JsonObject? = null) {
		scope.launch {
			val api = api()
			StingrayGuide.refresh(api)
			if (!StingrayGuide.has("locals")) return@launch message(context, "My Local Channels", "My Local Channels needs Stingray Server.")
			val data = reply ?: StingrayServer.get(api, "/Stingray/Locals") as? JsonObject
				?: return@launch message(context, "My Local Channels", "Couldn't reach Stingray Server.")
			val zip = data.string("Zip").orEmpty()
			val stations = data["Stations"].objects()
			val status = data.string("Status").orEmpty()
			val have = stations.count { it.bool("InLineup") }

			val rows = mutableListOf<Pair<String, (() -> Unit)?>>()
			rows += (if (zip.isEmpty()) "Enter my ZIP code…" else "ZIP code: $zip  (change)") to { askZip(context, scope, zip) }
			if (have > 0) {
				rows += "★ Add my local channels to my favourites" to { favourites(context, scope, remove = false) }
				rows += "Take them out of my favourites" to { favourites(context, scope, remove = true) }
			}
			stations.forEach { s ->
				val network = s.string("Network").orEmpty()
				val call = s.string("Call").orEmpty()
				val name = if (network.isNotEmpty()) "$network ${s.string("Virtual").orEmpty()} ($call)" else call
				val miles = (s["Miles"] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: 0
				val where = "${s.string("City").orEmpty()}, $miles mi"
				rows += if (s.bool("InLineup")) {
					"✓ ${s.string("ChannelNumber").orEmpty()}  ${s.string("ChannelName") ?: name}  ·  $where" + (if (s.bool("Favorite")) "  ★" else "") to null
				} else {
					"✗ $name  ·  $where  —  not in your channels" to null
				}
			}
			val title = when {
				zip.isEmpty() -> "My Local Channels  ·  enter your ZIP code"
				status.isNotBlank() -> "My Local Channels  ·  $status"
				else -> "My Local Channels  ·  $have of ${stations.size} in your channels"
			}
			AlertDialog.Builder(context)
				.setTitle(title)
				.setItems(rows.map { it.first }.toTypedArray()) { _, which -> rows[which].second?.invoke() }
				.setNegativeButton(android.R.string.cancel, null)
				.show()

		}
	}

	private fun askZip(context: Context, scope: CoroutineScope, current: String) {
		val field = EditText(context).apply {
			inputType = InputType.TYPE_CLASS_NUMBER
			filters = arrayOf(InputFilter.LengthFilter(5))
			setText(current)
			hint = "78701"
		}
		AlertDialog.Builder(context)
			.setTitle("Your ZIP code")
			.setMessage("Five digits, for example 78701.")
			.setView(field)
			.setPositiveButton(android.R.string.ok) { _, _ ->
				scope.launch {
					val body = buildJsonObject { put("Zip", field.text.toString().trim()) }
					val reply = StingrayServer.post(api(), "/Stingray/Locals", body.toString()) as? JsonObject
					if (reply == null || reply.string("Error") != null) {
						Toast.makeText(context, "That isn't a US ZIP code we know. Try again.", Toast.LENGTH_LONG).show()
					} else {
						TvManager.forceReload()
						show(context, scope, polls = 0, reply = reply)
					}
				}
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
		field.requestFocus()
	}

	private fun favourites(context: Context, scope: CoroutineScope, remove: Boolean) {
		scope.launch {
			val reply = StingrayServer.post(api(), "/Stingray/Locals/Favorites" + if (remove) "?remove=true" else "") as? JsonObject
			val changed = (reply?.get("Changed") as? JsonPrimitive)?.intOrNull
			Toast.makeText(
				context,
				when {
					changed == null -> "That didn't work."
					remove -> "Took $changed channel(s) out of your favourites."
					else -> "Added $changed channel(s) to your favourites."
				},
				Toast.LENGTH_LONG
			).show()
			TvManager.forceReload()
			show(context, scope, polls = 0)
		}
	}

	private fun message(context: Context, title: String, text: String) {
		AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
	}
}
