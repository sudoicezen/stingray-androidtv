package org.jellyfin.androidtv.stingray

import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import org.jellyfin.androidtv.data.compat.StreamInfo
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaSourceType
import org.jellyfin.sdk.model.api.PlayMethod
import org.koin.java.KoinJavaComponent.get
import timber.log.Timber
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Stingray's shared channels, as on the Roku: a live channel plays through Stingray Server (/Stingray/Live/Watch),
 * which keeps one copy open for every TV watching it, switches to another source when one fails, and keeps the last
 * while so Start Over can go back to the programme's beginning. Anything unexpected falls back to Jellyfin's own
 * live stream, so nothing here can stop a channel playing.
 */
object StingrayLive {
	private fun api() = get<ApiClient>(ApiClient::class.java)

	/** What came back for a channel: a stream to play, a reason it can't play (all streams in use), or neither. */
	class Result(@JvmField val streamInfo: StreamInfo?, @JvmField val error: String?, @JvmField val busy: JsonObject? = null)

	/** This TV's other channels still open on the server, most recent first (from the last Watch), for Left/Right. */
	@Volatile
	private var recent: List<String> = emptyList()

	/** Whether this person plays channels through Stingray Server (on unless turned off in their settings). */
	private fun wanted(): Boolean =
		StingrayGuide.has("live-shared") && !StingrayGuide.setting("stingray.liveShared").equals("false", ignoreCase = true)

	/** Asks Stingray Server for a channel; calls back on the main thread. */
	@JvmStatic
	fun watch(owner: LifecycleOwner, item: BaseItemDto, callback: (Result) -> Unit) {
		owner.lifecycleScope.launch {
			val result = runCatching { watch(item) }.onFailure { Timber.w(it, "Stingray shared channel failed") }.getOrNull()
			callback(result ?: Result(null, null))
		}
	}

	private suspend fun watch(item: BaseItemDto): Result {
		val api = api()
		if (StingrayGuide.features.isEmpty()) StingrayGuide.refresh(api)
		if (!wanted()) return Result(null, null)
		val keep = StingrayGuide.setting("stingray.liveKeepMinutes") ?: "0"
		// A channel nobody has open can take a while to start (some sources take up to two minutes)
		val (code, element) = StingrayServer.postStatus(api, "/Stingray/Live/Watch?channel=${item.id}&keep=$keep", readTimeoutMs = 150_000)
		val reply = element as? JsonObject
		// Every stream is in use: the server lists the ones that may be taken over
		if (code == 409 && reply != null) return Result(null, reply.string("Error"), busy = reply)
		if (code == 400) reply.string("Error")?.takeIf { it.isNotBlank() }?.let { return Result(null, it) }
		if (code !in 200..299 || reply == null) return Result(null, null)
		reply.string("Error")?.takeIf { it.isNotBlank() }?.let { return Result(null, it) }
		recent = StingrayServer.strings(reply["Recent"]).map { it.replace("-", "").lowercase() }
		val path = reply.string("Url") ?: return Result(null, null)
		val base = api.baseUrl?.trimEnd('/') ?: return Result(null, null)
		Timber.i("Stingray shared channel %s: %s", item.name, path)
		return Result(streamInfo(item, base + path), null)
	}

	/** A stream description for the player: an HLS address with no Jellyfin session behind it. */
	@JvmStatic
	fun streamInfo(item: BaseItemDto, url: String): StreamInfo = StreamInfo().apply {
		itemId = item.id
		mediaUrl = url
		playMethod = PlayMethod.DIRECT_STREAM
		container = "hls"
		mediaSource = MediaSourceInfo(
			protocol = MediaProtocol.HTTP,
			id = item.id.toString().replace("-", ""),
			path = url,
			type = MediaSourceType.DEFAULT,
			container = "hls",
			isRemote = false,
			readAtNativeFramerate = false,
			ignoreDts = false,
			ignoreIndex = false,
			genPtsInput = false,
			supportsTranscoding = false,
			supportsDirectStream = true,
			supportsDirectPlay = true,
			isInfiniteStream = true,
			useMostCompatibleTranscodingProfile = false,
			requiresOpening = false,
			requiresClosing = false,
			requiresLooping = false,
			supportsProbing = false,
			mediaStreams = emptyList(),
			mediaAttachments = emptyList(),
			formats = emptyList(),
			requiredHttpHeaders = emptyMap(),
			transcodingSubProtocol = org.jellyfin.sdk.model.api.MediaStreamProtocol.HTTP,
			hasSegments = false,
		)
	}

	/** The answer to Start Over: a new address, and a line to show. */
	class StartOver(@JvmField val url: String?, @JvmField val message: String)

	/**
	 * Start Over: plays the channel from when the programme began (or as far back as the server kept); with backToLive,
	 * returns to live.
	 */
	@JvmStatic
	fun startOver(owner: LifecycleOwner, channelId: java.util.UUID, programStart: LocalDateTime?, backToLive: Boolean, callback: (StartOver) -> Unit) {
		owner.lifecycleScope.launch {
			val api = api()
			val start = if (backToLive || programStart == null) null
			else programStart.atZone(ZoneId.systemDefault()).toOffsetDateTime().toString()
			if (!backToLive && start == null) return@launch callback(StartOver(null, "No programme information: can't tell when it began"))
			val query = "channel=$channelId" + (start?.let { "&start=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
			val reply = StingrayServer.get(api, "/Stingray/Live/StartOver?$query") as? JsonObject
			val path = reply?.string("Url")
			val base = api.baseUrl?.trimEnd('/')
			if (path == null || base == null) return@launch callback(StartOver(null, "Start Over isn't available for this channel right now"))
			val behind = (reply["MinutesBehind"] as? JsonPrimitive)?.intOrNull ?: 0
			val reaches = (reply["Reaches"] as? JsonPrimitive)?.booleanOrNull == true
			callback(StartOver(base + path, when {
				backToLive -> "Live"
				reaches -> "From the beginning ($behind min ago). Start Over again: back to live"
				else -> "From $behind min ago, as far back as the server kept"
			}))
		}
	}

	// ---- Still watching: the server lets a channel go when a TV stops saying so ----

	private var heartbeat: kotlinx.coroutines.Job? = null

	/**
	 * Tells the server every 20 seconds that this TV is still watching [channelId] (paused or not), as the Roku does:
	 * without it the server's hold lapses after 45 seconds and the channel closes a few minutes later, mid-programme.
	 * [onMessage] gets the server's note when someone else took this TV's stream over.
	 */
	@JvmStatic
	fun hold(channelId: java.util.UUID, onMessage: (String) -> Unit) {
		heartbeat?.cancel()
		heartbeat = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch {
			while (true) {
				kotlinx.coroutines.delay(20_000)
				val (code, reply) = StingrayServer.postStatus(api(), "/Stingray/Live/Heartbeat?channel=$channelId")
				when (code) {
					410 -> {
						onMessage(reply.string("Message") ?: "Someone else needed this stream.")
						break
					}
					404 -> break
				}
			}
		}
	}

	/** Stops saying "still watching" (another channel, or the player is going). */
	@JvmStatic
	fun stopHolding() {
		heartbeat?.cancel()
		heartbeat = null
	}

	/** This TV left live TV: its channels stay open for their keep-open time, then close. */
	@JvmStatic
	fun leave() {
		stopHolding()
		androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch { StingrayServer.post(api(), "/Stingray/Live/Leave") }
	}

	// ---- Every stream in use: take one over ----

	/**
	 * The server said every stream is in use and listed them. Asks which to take over (or takes the first one that
	 * may be, when the administrator turned the question off), then calls [retry]; [cancel] when there's nothing to
	 * take or the person says no.
	 */
	@JvmStatic
	fun askTakeover(context: android.content.Context, busy: JsonObject, retry: Runnable, cancel: Runnable) {
		val streams = (busy["Streams"]).let { runCatching { it?.let { e -> (e as kotlinx.serialization.json.JsonArray).map { x -> x as JsonObject } } }.getOrNull() }.orEmpty()
		val takeable = streams.filter { (it["CanTakeOver"] as? JsonPrimitive)?.booleanOrNull == true }
		if (takeable.isEmpty()) {
			android.widget.Toast.makeText(context, (busy.string("Error") ?: "Every stream is in use.") + " None can be taken over right now.", android.widget.Toast.LENGTH_LONG).show()
			cancel.run()
			return
		}
		val confirm = (busy["Confirm"] as? JsonPrimitive)?.booleanOrNull != false
		if (!confirm) return takeOver(context, takeable.first().string("Id").orEmpty(), retry, cancel)
		val labels = takeable.map { s -> "${s.string("Channel") ?: "A channel"}  (${s.string("Who") ?: "someone"})" }
		android.app.AlertDialog.Builder(context)
			.setTitle("Every stream is in use")
			.setMessage(null)
			.setItems(labels.toTypedArray()) { _, which -> takeOver(context, takeable[which].string("Id").orEmpty(), retry, cancel) }
			.setNegativeButton("Cancel") { _, _ -> cancel.run() }
			.setOnCancelListener { cancel.run() }
			.show()
	}

	private fun takeOver(context: android.content.Context, id: String, retry: Runnable, cancel: Runnable) {
		androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch {
			val (code, reply) = StingrayServer.postStatus(api(), "/Stingray/Live/Takeover?target=${java.net.URLEncoder.encode(id, "UTF-8")}", readTimeoutMs = 60_000)
			if (code in 200..299) {
				android.widget.Toast.makeText(context, "Took the stream over. Starting the channel…", android.widget.Toast.LENGTH_SHORT).show()
				kotlinx.coroutines.delay(3_000)
				retry.run()
			} else {
				android.widget.Toast.makeText(context, reply.string("Error") ?: "Couldn't take that stream over.", android.widget.Toast.LENGTH_LONG).show()
				cancel.run()
			}
		}
	}

	// ---- Bad picture: another feed ----

	/** Asks the server to switch the channel to its next feed and restart its copy; [done] gets whether it worked. */
	@JvmStatic
	fun badPicture(context: android.content.Context, channelId: java.util.UUID, done: (Boolean) -> Unit) {
		android.widget.Toast.makeText(context, "Trying another feed…", android.widget.Toast.LENGTH_SHORT).show()
		androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch {
			val (code, reply) = StingrayServer.postStatus(api(), "/Stingray/Live/BadChannel?channel=$channelId", readTimeoutMs = 60_000)
			val ok = code in 200..299
			val message = reply.string("Message") ?: if (ok) "Restarted the channel." else "Couldn't reach the server."
			android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
			done(ok)
		}
	}

	// ---- Left/Right: this TV's recent channels ----

	private var surfIds: List<String> = emptyList()
	private var surfPos = 0

	/**
	 * Where Left/Right go, as on the Roku: this channel, this TV's other channels still open on the server (most
	 * recent first, so they start at once), then the guide from the next channel on. Left goes back the same way.
	 */
	@JvmStatic
	fun surf(current: java.util.UUID, forward: Boolean, channels: List<BaseItemDto>?): java.util.UUID? {
		if (!wanted() || channels.isNullOrEmpty()) return null
		val id = current.toString().replace("-", "").lowercase()
		val byId = channels.associateBy { it.id.toString().replace("-", "").lowercase() }
		if (surfIds.getOrNull(surfPos) != id || surfIds.any { it !in byId }) {
			val index = channels.indexOfFirst { it.id.toString().replace("-", "").lowercase() == id }
			if (index < 0) return null
			val ring = LinkedHashSet<String>()
			ring += id
			recent.filter { it in byId }.forEach { ring += it }
			for (i in 1 until channels.size) ring += channels[(index + i) % channels.size].id.toString().replace("-", "").lowercase()
			surfIds = ring.toList()
			surfPos = 0
		}
		if (surfIds.size < 2) return null
		surfPos = (surfPos + (if (forward) 1 else -1) + surfIds.size) % surfIds.size
		return byId[surfIds[surfPos]]?.id
	}
}
