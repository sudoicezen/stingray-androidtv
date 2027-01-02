package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jellyfin.androidtv.ui.livetv.TvManager
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get

/**
 * Settings that follow you, as on the Roku: Stingray's own settings are kept on the server per person, so a change
 * here is the same on every TV (Roku, Android TV, Google TV) where you sign in.
 */
object StingraySettings {
	private fun api() = get<ApiClient>(ApiClient::class.java)
	private fun userId() = get<org.jellyfin.androidtv.auth.repository.UserRepository>(org.jellyfin.androidtv.auth.repository.UserRepository::class.java).currentUser.value?.id?.toString()

	private class Toggle(val key: String, val title: String, val default: Boolean, val feature: String? = null)

	private val toggles = listOf(
		Toggle("stingray.liveShared", "Shared channels (switch instantly, Start Over)", true, "live-shared"),
		Toggle("stingray.guidePreview", "Guide preview in the corner", true, "guide-preview"),
		Toggle("stingray.showAdult", "Show adult channels", false),
		Toggle("stingray.showAllLocals", "Show every local channel (not only yours)", false, "locals-hidden"),
		Toggle("stingray.shareWatching", "Let others in the house see what I watch", true, "watching-now"),
		Toggle("stingray.themeMusic", "Theme music on film and show pages", true),
		Toggle("stingray.serverNotices", "Server notices", true, "server-notices"),
		Toggle("stingray.seerrNotices", "Request notices", true, "seerr"),
	)

	private val screensaverChoices = listOf("artwork" to "Library artwork", "photos" to "Photos (Immich albums)")

	private val keepChoices = listOf(0 to "The server's setting", 2 to "2 minutes", 5 to "5 minutes", 15 to "15 minutes", 30 to "30 minutes", 60 to "1 hour")

	fun open(context: Context) {
		if (!StingrayGuide.has("userprefs")) {
			Toast.makeText(context, "These settings need Stingray Server.", Toast.LENGTH_LONG).show()
			return
		}
		ProcessLifecycleOwner.get().lifecycleScope.launch {
			val settings = (StingrayServer.get(api(), "/Stingray/UserPrefs/settings") as? JsonObject)?.toMutableMap() ?: mutableMapOf()
			show(context, settings)
		}
	}

	private fun value(settings: Map<String, JsonElement>, key: String) = (settings[key] as? JsonPrimitive)?.contentOrNull

	private fun on(settings: Map<String, JsonElement>, t: Toggle) =
		value(settings, t.key)?.let { it.equals("true", true) } ?: t.default

	private fun show(context: Context, settings: MutableMap<String, JsonElement>) {
		val shown = toggles.filter { it.feature == null || StingrayGuide.has(it.feature) }
		val keep = value(settings, "stingray.liveKeepMinutes")?.toIntOrNull() ?: 0
		val labels = shown.map { "${it.title}:  ${if (on(settings, it)) "On" else "Off"}" }.toMutableList()
		val extras = mutableListOf<() -> Unit>()
		if (StingrayGuide.has("live-shared")) {
			labels += "Keep a channel open after leaving it:  ${keepChoices.firstOrNull { it.first == keep }?.second ?: "$keep minutes"}"
			extras += { chooseKeep(context, settings) }
		}
		if (StingrayGuide.has("live-shared")) {
			labels += "Channel groups…"
			extras += { StingrayExtras.channelGroups(context) }
			labels += "Hidden channels…"
			extras += { StingrayExtras.hiddenChannels(context) }
		}
		labels += "Your viewing stats"
		extras += { StingrayExtras.stats(context) }
		labels += "Run the first-start setup again"
		extras += { StingrayExtras.setup(context) }
		if (StingrayPhotos.available()) {
			val saver = value(settings, "stingray.screensaver") ?: "artwork"
			labels += "Screensaver:  ${screensaverChoices.firstOrNull { it.first == saver }?.second ?: "Library artwork"}"
			extras += { chooseScreensaver(context, settings) }
		}
		AlertDialog.Builder(context)
			.setTitle("Stingray settings (the same on every TV)")
			.setItems(labels.toTypedArray()) { _, which ->
				if (which >= shown.size) return@setItems extras[which - shown.size]()
				val t = shown[which]
				val turnOn = !on(settings, t)
				ProcessLifecycleOwner.get().lifecycleScope.launch {
					// Adult channels behind this profile's PIN, when it has one
					val user = userId()
					if (t.key == "stingray.showAdult" && turnOn && StingrayPin.has(context, user) &&
						!StingrayPin.ask(context, user!!, "Enter PIN", "Show adult channels")) return@launch show(context, settings)
					settings[t.key] = JsonPrimitive(if (turnOn) "true" else "false")
					save(context, settings)
					show(context, settings)
				}
			}
			.setNegativeButton("Done", null)
			.show()
	}

	private fun chooseScreensaver(context: Context, settings: MutableMap<String, JsonElement>) {
		AlertDialog.Builder(context)
			.setTitle("Screensaver")
			.setItems(screensaverChoices.map { it.second }.toTypedArray()) { _, which ->
				settings["stingray.screensaver"] = JsonPrimitive(screensaverChoices[which].first)
				ProcessLifecycleOwner.get().lifecycleScope.launch {
					save(context, settings)
					show(context, settings)
				}
			}
			.show()
	}

	private fun chooseKeep(context: Context, settings: MutableMap<String, JsonElement>) {
		AlertDialog.Builder(context)
			.setTitle("Keep a channel open after leaving it")
			.setItems(keepChoices.map { it.second }.toTypedArray()) { _, which ->
				settings["stingray.liveKeepMinutes"] = JsonPrimitive(keepChoices[which].first.toString())
				ProcessLifecycleOwner.get().lifecycleScope.launch {
					save(context, settings)
					show(context, settings)
				}
			}
			.show()
	}

	private suspend fun save(context: Context, settings: Map<String, JsonElement>) {
		val ok = StingrayServer.post(api(), "/Stingray/UserPrefs/settings", JsonObject(settings).toString()) != null
		if (!ok) {
			Toast.makeText(context, "Couldn't save that on the server.", Toast.LENGTH_LONG).show()
			return
		}
		StingrayGuide.refresh(api())
		TvManager.forceReload()
	}
}
