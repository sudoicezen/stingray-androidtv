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
	class Result(@JvmField val streamInfo: StreamInfo?, @JvmField val error: String?)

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
		// A channel nobody has open can take a while to start
		val reply = StingrayServer.post(api, "/Stingray/Live/Watch?channel=${item.id}&keep=$keep") as? JsonObject
			?: return Result(null, null)
		reply.string("Error")?.takeIf { it.isNotBlank() }?.let { return Result(null, it) }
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
}
