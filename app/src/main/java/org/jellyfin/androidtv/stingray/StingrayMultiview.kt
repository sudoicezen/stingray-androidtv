package org.jellyfin.androidtv.stingray

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get
import java.net.URLEncoder

/**
 * Multiview and picture in picture, as on the Roku: two to four live channels in one picture. Stingray Server does
 * the work (it opens each channel in its shared pool and draws one combined stream, with every channel's sound as its
 * own soundtrack), so switching the sound is instant and the TV only plays one video. Arrows move the frame between
 * channels, OK opens the menu for the framed one, Back leaves full screen or the Multiview.
 */
class StingrayMultiviewActivity : FragmentActivity() {
	data class Channel(val id: String, val title: String)

	private val api by lazy { get<ApiClient>(ApiClient::class.java) }
	private lateinit var playerView: PlayerView
	private lateinit var frame: TileFrame
	private lateinit var banner: TextView
	private var player: ExoPlayer? = null

	private val channels = mutableListOf<Channel>()
	private var layout = "sbs"
	private var audio = 0
	private var selected = 0
	private var sessionId: String? = null
	private var allAudio = false
	private var gridUrl: String? = null
	private val channelUrls = mutableMapOf<String, String>()
	private val recording = mutableSetOf<String>()
	private var fullIndex = -1
	private var starting: Job? = null
	private var hideBanner: Job? = null
	private var hideFrame: Job? = null

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		val ids = intent.getStringArrayExtra(EXTRA_IDS).orEmpty()
		val titles = intent.getStringArrayExtra(EXTRA_TITLES).orEmpty()
		ids.forEachIndexed { i, id -> channels += Channel(id, titles.getOrNull(i) ?: "Channel") }
		layout = intent.getStringExtra(EXTRA_LAYOUT) ?: "sbs"
		audio = intent.getIntExtra(EXTRA_AUDIO, 0)
		if (channels.size < 2) {
			finish()
			return
		}

		val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
		playerView = PlayerView(this).apply {
			useController = false
			resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
			setShutterBackgroundColor(Color.BLACK)
			isFocusable = false
		}
		frame = TileFrame(this)
		banner = TextView(this).apply {
			setTextColor(Color.WHITE)
			textSize = 20f
			setPadding(40, 20, 40, 20)
			setBackgroundColor(0xCC000000.toInt())
			visibility = View.GONE
		}
		root.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		root.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		root.addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 40 })
		setContentView(root)

		player = ExoPlayer.Builder(this).build().also { exo ->
			playerView.player = exo
			exo.addListener(object : Player.Listener {
				override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
					if (fullIndex < 0) selectSoundtrack()
				}

				override fun onPlayerError(error: PlaybackException) {
					timber.log.Timber.w(error, "Multiview playback failed")
					// A live stream that fell behind its window: back to live
					if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
						exo.seekToDefaultPosition()
						exo.prepare()
					} else {
						showBanner("The picture stopped. Trying again…")
						lifecycleScope.launch {
							delay(3_000)
							exo.prepare()
						}
					}
				}
			})
		}
		saveLast(this, channels, layout, audio)
		start("Starting Multiview…")
	}

	override fun onDestroy() {
		player?.release()
		player = null
		// The server also stops it a minute after nobody asks for its picture; this frees the streams at once
		val id = sessionId
		if (id != null) ProcessLifecycleOwner.get().lifecycleScope.launch { StingrayServer.delete(api, "/Stingray/Multiview/Sessions/$id") }
		super.onDestroy()
	}

	override fun onStop() {
		super.onStop()
		// Left for the home screen or another app: a Multiview holds several streams, so it ends
		if (!isChangingConfigurations) finish()
	}

	// ---- The session ----

	private fun start(message: String, soundOnly: Boolean = false) {
		layout = fitLayout(layout, channels.size)
		if (audio >= channels.size) audio = 0
		if (selected >= channels.size) selected = channels.size - 1
		if (!soundOnly) showBanner(message, sticky = true)
		starting?.cancel()
		starting = lifecycleScope.launch {
			val ids = channels.joinToString(",") { it.id }
			val idPart = sessionId?.let { "&id=$it" }.orEmpty()
			val reply = StingrayServer.post(api, "/Stingray/Multiview/Sessions?channels=$ids&layout=$layout&audio=$audio$idPart") as? JsonObject
			if (reply == null) {
				showBanner("Multiview couldn't start. A channel may not be available, or every stream is in use.")
				delay(4_000)
				if (sessionId == null) finish()
				return@launch
			}
			sessionId = reply.string("Id") ?: sessionId
			allAudio = reply.bool("AllAudio")
			reply.int("Audio")?.let { audio = it }
			val base = api.baseUrl?.trimEnd('/').orEmpty()
			val newGrid = reply.string("Grid")?.let { base + it }
			channelUrls.clear()
			recording.clear()
			reply["Channels"].objects().forEach { c ->
				val id = c.string("Id")?.replace("-", "")?.lowercase() ?: return@forEach
				c.string("Url")?.let { channelUrls[id] = base + it }
				if (c.bool("Recording")) recording += id
			}
			reply.string("Warning")?.takeIf { it.isNotBlank() }?.let { Toast.makeText(this@StingrayMultiviewActivity, it, Toast.LENGTH_LONG).show() }
			if (fullIndex >= 0) {
				fullIndex = fullIndex.coerceAtMost(channels.size - 1)
				play(channelUrls[key(channels[fullIndex])])
			} else if (newGrid != gridUrl || player?.playbackState == Player.STATE_IDLE) {
				gridUrl = newGrid
				play(newGrid)
			} else {
				selectSoundtrack()
			}
			gridUrl = newGrid
			if (!soundOnly) hideBanner()
			showFrame()
		}
	}

	private fun play(url: String?) {
		val exo = player ?: return
		url ?: return
		exo.setMediaItem(MediaItem.Builder().setUri(url).setMimeType(MimeTypes.APPLICATION_M3U8).build())
		exo.prepare()
		exo.playWhenReady = true
	}

	// The grid has every channel's sound as its own soundtrack, named audio_1, audio_2... in channel order
	private fun selectSoundtrack(): Boolean {
		val exo = player ?: return false
		if (!allAudio) return false
		val groups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
		if (groups.size < 2) return false
		val wanted = "audio_${audio + 1}"
		val group = groups.firstOrNull { g -> (0 until g.length).any { g.getTrackFormat(it).label == wanted || g.getTrackFormat(it).id?.contains(wanted) == true } }
			?: groups.getOrNull(audio) ?: return false
		exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
			.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
			.build()
		return true
	}

	private fun setSound(index: Int) {
		audio = index
		showFrame()
		if (allAudio && fullIndex < 0 && selectSoundtrack()) {
			showBanner("Sound: ${channels[audio].title}")
			// The server keeps the same stream; it only notes the choice
			start("", soundOnly = true)
		} else {
			start("Switching the sound…")
		}
	}

	// ---- Keys ----

	override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
		when (keyCode) {
			KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
				if (fullIndex >= 0) return true
				moveSelection(keyCode)
				return true
			}

			KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MENU -> {
				showMenu()
				return true
			}

			KeyEvent.KEYCODE_BACK -> {
				if (fullIndex >= 0) {
					fullIndex = -1
					play(gridUrl)
					showFrame()
				} else {
					finish()
				}
				return true
			}
		}
		return super.onKeyDown(keyCode, event)
	}

	private fun moveSelection(keyCode: Int) {
		val count = channels.size
		when {
			layout == "sbs" -> {
				if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) selected = 0
				if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) selected = 1
			}

			isPip(layout) -> selected = 1 - selected
			layout == "focus" -> {
				if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) selected = 0
				if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && selected == 0) selected = 1
				if (keyCode == KeyEvent.KEYCODE_DPAD_UP && selected > 1) selected--
				if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && selected > 0 && selected < count - 1) selected++
			}

			else -> {
				var column = selected % 2
				var row = selected / 2
				if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) column = 0
				if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) column = 1
				if (keyCode == KeyEvent.KEYCODE_DPAD_UP) row = 0
				if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) row = 1
				val target = row * 2 + column
				if (target < count) selected = target
			}
		}
		showFrame()
	}

	// ---- The menu for the framed channel ----

	private fun showMenu() {
		if (channels.isEmpty()) return
		val channel = channels[selected.coerceIn(0, channels.size - 1)]
		val actions = mutableListOf<Pair<String, () -> Unit>>()
		if (fullIndex >= 0) {
			actions += "Back to Multiview" to { fullIndex = -1; play(gridUrl); showFrame() }
		} else {
			if (selected != audio) actions += "Sound from this channel" to { setSound(selected) }
			actions += "Full screen" to {
				fullIndex = selected
				play(channelUrls[key(channel)])
				frame.hide()
				showBanner("${channel.title}: Back returns to Multiview")
			}
		}
		actions += "Change channel…" to { pickChannel(this, "Change ${channel.title} to") { picked -> replaceChannel(selected, picked) } }
		if (channels.size > 2) actions += "Remove this channel" to {
			channels.removeAt(selected)
			if (audio == selected) audio = 0 else if (audio > selected) audio--
			if (fullIndex >= 0) fullIndex = -1
			start("Removing ${channel.title}…")
		}
		if (channels.size < 4) actions += "Add a channel…" to { pickChannel(this, "Add a channel") { picked -> addChannel(picked) } }
		if (isPip(layout)) {
			actions += "Swap the pictures" to { audio = 1; swap(0, 1); start("Swapping…") }
			actions += "Move the small picture" to {
				val corners = listOf("pip", "pip-bl", "pip-tl", "pip-tr")
				layout = corners[(corners.indexOf(layout).coerceAtLeast(0) + 1) % corners.size]
				start("Moving the picture…")
			}
		}
		if (layout == "focus" && selected != 0) actions += "Make this one big" to { swap(0, selected); selected = 0; start("Changing the big picture…") }
		actions += "Layout…" to { askLayout() }
		if (StingrayGuide.has("multiview-record")) {
			val on = key(channel) in recording
			actions += (if (on) "Stop recording ${channel.title}" else "Record ${channel.title}") to { toggleRecording(channel, on) }
		}
		if (StingrayGuide.has("multiview-presets")) actions += "Save as a preset…" to { askPresetName() }
		actions += "Exit Multiview" to { finish() }

		val sound = if (selected == audio) "   •   sound on" else ""
		AlertDialog.Builder(this)
			.setTitle(channel.title + sound)
			.setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
			.show()
	}

	private fun replaceChannel(index: Int, picked: Channel) {
		if (channels.any { key(it) == key(picked) }) {
			Toast.makeText(this, "${picked.title} is already on screen.", Toast.LENGTH_SHORT).show()
			return
		}
		channels[index] = picked
		start("Changing to ${picked.title}…")
	}

	private fun addChannel(picked: Channel) {
		if (channels.any { key(it) == key(picked) }) {
			Toast.makeText(this, "${picked.title} is already on screen.", Toast.LENGTH_SHORT).show()
			return
		}
		channels += picked
		selected = channels.size - 1
		start("Adding ${picked.title}…")
	}

	private fun swap(a: Int, b: Int) {
		if (a == b || b >= channels.size) return
		val first = channels[a]
		channels[a] = channels[b]
		channels[b] = first
		if (audio == a) audio = b else if (audio == b) audio = a
	}

	private fun askLayout() {
		val options = if (channels.size == 2) listOf("sbs" to "Side by side", "pip" to "Picture in picture")
		else listOf("quad" to "Grid", "focus" to "One big, others small")
		val labels = options.map { (id, title) -> if (id == layout || (id == "pip" && isPip(layout))) "$title   (now)" else title }
		AlertDialog.Builder(this)
			.setTitle("Layout")
			.setItems(labels.toTypedArray()) { _, which ->
				val id = options[which].first
				if (id == layout || (id == "pip" && isPip(layout))) return@setItems
				layout = id
				if (isPip(id)) audio = 0
				start("Changing the layout…")
			}
			.show()
	}

	private fun toggleRecording(channel: Channel, on: Boolean) {
		val id = sessionId ?: return
		lifecycleScope.launch {
			if (on) {
				StingrayServer.delete(api, "/Stingray/Multiview/Sessions/$id/Record?channel=${channel.id}")
				recording -= key(channel)
				showBanner("Stopped recording ${channel.title}. It appears in your library after the next scan.")
			} else {
				val reply = StingrayServer.post(api, "/Stingray/Multiview/Sessions/$id/Record?channel=${channel.id}")
				if (reply == null) showBanner("Couldn't record ${channel.title}.")
				else {
					recording += key(channel)
					showBanner("Recording ${channel.title} (from the start of what's buffered).")
				}
			}
			showFrame()
		}
	}

	private fun askPresetName() {
		val input = EditText(this).apply {
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
			setText(channels.joinToString(" + ") { it.title }.take(40))
			setSelectAllOnFocus(true)
		}
		AlertDialog.Builder(this)
			.setTitle("Save as a preset")
			.setMessage("Presets are kept on your server, for every TV.")
			.setView(input)
			.setPositiveButton("Save") { _, _ ->
				val name = input.text.toString().trim().take(40)
				if (name.isEmpty()) return@setPositiveButton
				lifecycleScope.launch {
					val body = JsonObject(
						mapOf(
							"Name" to JsonPrimitive(name),
							"Channels" to JsonArray(channels.map { JsonObject(mapOf("Id" to JsonPrimitive(it.id), "Title" to JsonPrimitive(it.title))) }),
							"Layout" to JsonPrimitive(layout),
							"Audio" to JsonPrimitive(audio),
						)
					).toString()
					val saved = StingrayServer.post(api, "/Stingray/Multiview/Presets", body)
					showBanner(if (saved != null) "Saved \"$name\"." else "Couldn't save it (up to ${20} presets, two to four channels).")
				}
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	// ---- On screen ----

	private fun showFrame() {
		if (fullIndex >= 0 || channels.isEmpty()) {
			frame.hide()
			return
		}
		val channel = channels[selected.coerceIn(0, channels.size - 1)]
		val notes = listOfNotNull(if (selected == audio) "sound" else null, if (key(channel) in recording) "recording" else null)
		frame.show(tileRect(selected), channel.title + if (notes.isEmpty()) "" else "  (${notes.joinToString(", ")})")
		hideFrame?.cancel()
		hideFrame = lifecycleScope.launch {
			delay(4_000)
			frame.hide()
		}
	}

	private fun showBanner(text: String, sticky: Boolean = false) {
		if (text.isBlank()) return
		banner.text = text
		banner.visibility = View.VISIBLE
		hideBanner?.cancel()
		if (!sticky) hideBanner = lifecycleScope.launch {
			delay(4_000)
			banner.visibility = View.GONE
		}
	}

	private fun hideBanner() {
		hideBanner?.cancel()
		banner.visibility = View.GONE
	}

	// Where each channel sits in the combined 1920x1080 picture (matches the server's layouts)
	private fun tileRect(index: Int): IntArray {
		if (layout == "sbs") return intArrayOf(index * 960, 270, 960, 540)
		if (isPip(layout)) {
			if (index == 0) return intArrayOf(0, 0, 1920, 1080)
			var x = 1920 - 640 - 48
			var y = 1080 - 360 - 48
			if (layout == "pip-bl" || layout == "pip-tl") x = 48
			if (layout == "pip-tr" || layout == "pip-tl") y = 48
			return intArrayOf(x, y, 640, 360)
		}
		if (layout == "focus") {
			if (index == 0) return intArrayOf(0, 135, 1440, 810)
			return intArrayOf(1440, 135 + (index - 1) * 270, 480, 270)
		}
		return intArrayOf((index % 2) * 960, (index / 2) * 540, 960, 540)
	}

	/** The frame around the chosen channel, drawn over the picture (scaled from 1920x1080 to the screen). */
	private class TileFrame(context: Context) : View(context) {
		private var rect: IntArray? = null
		private var label = ""
		private val stroke = Paint().apply {
			color = Color.WHITE
			style = Paint.Style.STROKE
			strokeWidth = 6f
		}
		private val back = Paint().apply { color = 0xB0000000.toInt() }
		private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
			color = Color.WHITE
			textSize = 30f
		}

		fun show(r: IntArray, title: String) {
			rect = r
			label = title
			visibility = VISIBLE
			invalidate()
		}

		fun hide() {
			visibility = GONE
		}

		@SuppressLint("DrawAllocation")
		override fun onDraw(canvas: Canvas) {
			val r = rect ?: return
			// The picture is fitted 16:9 in the middle of the screen
			val scale = minOf(width / 1920f, height / 1080f)
			val ox = (width - 1920 * scale) / 2
			val oy = (height - 1080 * scale) / 2
			val l = ox + r[0] * scale + 3
			val t = oy + r[1] * scale + 3
			val w = r[2] * scale - 6
			val h = r[3] * scale - 6
			canvas.drawRect(l, t, l + w, t + h, stroke)
			text.textSize = (30 * scale * 1.2f).coerceAtLeast(18f)
			val shown = android.text.TextUtils.ellipsize(label, android.text.TextPaint(text), w - 40, android.text.TextUtils.TruncateAt.END).toString()
			canvas.drawRect(l + 6, t + 6, l + w - 6, t + 6 + text.textSize * 1.6f, back)
			canvas.drawText(shown, l + 20, t + 6 + text.textSize * 1.15f, text)
		}
	}

	companion object {
		private const val EXTRA_IDS = "ids"
		private const val EXTRA_TITLES = "titles"
		private const val EXTRA_LAYOUT = "layout"
		private const val EXTRA_AUDIO = "audio"
		private const val PREFS = "stingray_multiview"

		private fun api() = get<ApiClient>(ApiClient::class.java)
		private fun userId() = get<org.jellyfin.androidtv.auth.repository.UserRepository>(org.jellyfin.androidtv.auth.repository.UserRepository::class.java).currentUser.value?.id?.toString().orEmpty()
		private fun JsonElement?.bool(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.booleanOrNull == true
		private fun JsonElement?.int(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.intOrNull
		private fun key(c: Channel) = c.id.replace("-", "").lowercase()

		fun isPip(layout: String) = layout.startsWith("pip")

		// Two channels: side by side or picture in picture; three or four: the grid or one big (as the server does)
		fun fitLayout(layout: String, count: Int): String = when {
			count > 2 -> if (layout == "focus") "focus" else "quad"
			layout == "quad" || layout == "focus" -> "sbs"
			else -> layout
		}

		/** Whether this server and this TV can do it (Stingray Server, at home). */
		fun available() = StingrayGuide.has("multiview-live")

		fun start(context: Context, channels: List<Channel>, layout: String = "sbs", audio: Int = 0) {
			context.startActivity(
				Intent(context, StingrayMultiviewActivity::class.java)
					.putExtra(EXTRA_IDS, channels.map { it.id }.toTypedArray())
					.putExtra(EXTRA_TITLES, channels.map { it.title }.toTypedArray())
					.putExtra(EXTRA_LAYOUT, layout)
					.putExtra(EXTRA_AUDIO, audio)
			)
		}

		private fun saveLast(context: Context, channels: List<Channel>, layout: String, audio: Int) {
			context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
				.putString("ids", channels.joinToString("|") { it.id })
				.putString("titles", channels.joinToString("|") { it.title.replace("|", "/") })
				.putString("layout", layout)
				.putInt("audio", audio)
				.apply()
		}

		private fun last(context: Context): Triple<List<Channel>, String, Int>? {
			val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
			val ids = prefs.getString("ids", null)?.split("|")?.filter { it.isNotBlank() } ?: return null
			val titles = prefs.getString("titles", null)?.split("|").orEmpty()
			if (ids.size < 2) return null
			return Triple(ids.mapIndexed { i, id -> Channel(id, titles.getOrNull(i) ?: "Channel") }, prefs.getString("layout", "sbs") ?: "sbs", prefs.getInt("audio", 0))
		}

		/**
		 * The Live TV row's Multiview button: your last Multiview, your presets (kept on the server, for every TV),
		 * or a new one.
		 */
		fun openHub(activity: FragmentActivity) {
			if (!available()) {
				Toast.makeText(activity, "Multiview needs Stingray Server, and works at home only.", Toast.LENGTH_LONG).show()
				return
			}
			activity.lifecycleScope.launch {
				val presets = if (StingrayGuide.has("multiview-presets")) StingrayServer.get(api(), "/Stingray/Multiview/Presets").objects() else emptyList()
				val actions = mutableListOf<Pair<String, () -> Unit>>()
				actions += "New Multiview…" to { newMultiview(activity, "sbs") }
				actions += "New picture in picture…" to { newMultiview(activity, "pip") }
				last(activity)?.let { (chs, layout, audio) ->
					actions += "Last: ${chs.joinToString(" + ") { it.title }}" to { start(activity, chs, layout, audio) }
				}
				presets.forEach { p ->
					val chs = p["Channels"].objects().mapNotNull { c -> c.string("Id")?.let { Channel(it, c.string("Title") ?: "Channel") } }
					if (chs.size < 2) return@forEach
					val name = p.string("Name") ?: "Preset"
					actions += "★ $name" to { presetMenu(activity, p.string("Id").orEmpty(), name, chs, p.string("Layout") ?: "sbs", p.int("Audio") ?: 0) }
				}
				AlertDialog.Builder(activity)
					.setTitle("Multiview")
					.setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
					.show()
			}
		}

		private fun presetMenu(activity: FragmentActivity, id: String, name: String, chs: List<Channel>, layout: String, audio: Int) {
			AlertDialog.Builder(activity)
				.setTitle(name)
				.setMessage(chs.joinToString(" + ") { it.title })
				.setPositiveButton("Watch") { _, _ -> start(activity, chs, layout, audio) }
				.setNeutralButton("Delete") { _, _ ->
					activity.lifecycleScope.launch {
						StingrayServer.delete(api(), "/Stingray/Multiview/Presets/${URLEncoder.encode(id, "UTF-8")}")
						Toast.makeText(activity, "Deleted \"$name\".", Toast.LENGTH_SHORT).show()
					}
				}
				.setNegativeButton("Cancel", null)
				.show()
		}

		private fun newMultiview(activity: FragmentActivity, layout: String) {
			pickChannel(activity, "First channel") { first ->
				pickChannel(activity, if (isPip(layout)) "Small picture" else "Second channel", exclude = first) { second ->
					start(activity, listOf(first, second), layout, 0)
				}
			}
		}

		/**
		 * From the live player: the channel playing and one more, side by side or picture in picture (the channel
		 * playing stays big with the sound). The player is closed first, so its stream is free for the Multiview.
		 */
		fun fromPlayer(activity: Activity, currentId: String, currentTitle: String, closePlayer: () -> Unit) {
			val current = Channel(currentId, currentTitle)
			AlertDialog.Builder(activity)
				.setTitle("Watch two channels")
				.setItems(arrayOf("Picture in picture (this one big)", "Side by side")) { _, which ->
					val layout = if (which == 0) "pip" else "sbs"
					pickChannel(activity, if (which == 0) "Small picture" else "Second channel", exclude = current) { second ->
						closePlayer()
						start(activity, listOf(current, second), layout, 0)
					}
				}
				.show()
		}

		/** A list of the channels this person sees (favourites first), to pick one. */
		fun pickChannel(activity: Activity, title: String, exclude: Channel? = null, picked: (Channel) -> Unit) {
			val scope: CoroutineScope = (activity as? FragmentActivity)?.lifecycleScope ?: ProcessLifecycleOwner.get().lifecycleScope
			scope.launch {
				val reply = StingrayServer.get(api(), "/LiveTv/Channels?userId=${userId()}&fields=Tags&enableImages=false&enableUserData=true&sortBy=SortName")
				val list = (reply as? JsonObject)?.get("Items").objects()
					.filter { c ->
						val id = c.string("Id") ?: return@filter false
						val tags = runCatching { c["Tags"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.content } }.getOrNull().orEmpty()
						!StingrayGuide.hiddenHere(id, tags) && id.replace("-", "").lowercase() != exclude?.let { key(it) }
					}
					.sortedWith(compareBy<JsonObject>({ !(it["UserData"].bool("IsFavorite")) }, { it.string("Number")?.toDoubleOrNull() ?: Double.MAX_VALUE }))
				if (list.isEmpty()) {
					Toast.makeText(activity, "No channels to choose from.", Toast.LENGTH_SHORT).show()
					return@launch
				}
				val labels = list.map { c ->
					val star = if (c["UserData"].bool("IsFavorite")) "★ " else ""
					star + listOfNotNull(c.string("Number"), c.string("Name")).joinToString("  ")
				}
				AlertDialog.Builder(activity)
					.setTitle(title)
					.setItems(labels.toTypedArray()) { _, which ->
						val c = list[which]
						picked(Channel(c.string("Id")!!, c.string("Name") ?: "Channel"))
					}
					.show()
			}
		}
	}
}
