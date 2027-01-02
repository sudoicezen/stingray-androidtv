package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.jellyfin.androidtv.stingray.StingrayServer.objects
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.java.KoinJavaComponent.get
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Photos, as on the Roku: the Immich albums the administrator shared with the server (Stingray Server, "immich"),
 * and "On this day" (photos from this date in earlier years). Photos show full screen: Left and Right step through,
 * OK starts or stops the slideshow, videos play in place.
 */
object StingrayPhotos {
	data class Photo(val preview: String, val video: String?, val caption: String)

	private fun api() = get<ApiClient>(ApiClient::class.java)
	private fun JsonElement?.int(name: String) = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.intOrNull ?: 0

	/** Whether this server has photos to show (Stingray Server with Immich album links). */
	fun available() = StingrayGuide.has("immich")

	fun open(activity: FragmentActivity) {
		activity.lifecycleScope.launch {
			val albums = StingrayServer.get(api(), "/ImmichSync/Browse/Albums").objects().filter { it.string("AlbumName") != null }
			val today = LocalDate.now()
			val onThisDay = StingrayServer.get(api(), "/ImmichSync/Browse/OnThisDay?month=${today.monthValue}&day=${today.dayOfMonth}&year=${today.year}").objects()
			if (albums.isEmpty() && onThisDay.isEmpty()) {
				Toast.makeText(activity, "No photo albums yet. An administrator adds Immich album links in Stingray Server's settings.", Toast.LENGTH_LONG).show()
				return@launch
			}
			val actions = mutableListOf<Pair<String, () -> Unit>>()
			if (onThisDay.isNotEmpty()) actions += "On this day (${onThisDay.size})" to {
				show(activity, onThisDay.map { p ->
					val years = p.int("YearsAgo")
					photo(p, if (years == 1) "1 year ago today" else "$years years ago today")
				})
			}
			albums.forEach { a ->
				val name = a.string("AlbumName") ?: "Album"
				val count = listOfNotNull(
					a.int("Photos").takeIf { it > 0 }?.let { "$it photos" },
					a.int("Videos").takeIf { it > 0 }?.let { "$it videos" },
				).joinToString(", ")
				val link = a.string("LinkId") ?: return@forEach
				actions += "$name   ($count)" to { openAlbum(activity, link, name) }
			}
			AlertDialog.Builder(activity)
				.setTitle("Photos")
				.setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
				.show()
		}
	}

	private fun photo(p: JsonObject, caption: String): Photo {
		val base = api().baseUrl?.trimEnd('/').orEmpty()
		return Photo(
			preview = base + (p.string("Preview") ?: ""),
			video = p.string("Video")?.let { if (it.startsWith("http")) it else base + it },
			caption = caption,
		)
	}

	private fun dateText(text: String?): String = runCatching {
		LocalDateTime.parse(text).format(DateTimeFormatter.ofPattern("d MMMM yyyy"))
	}.getOrDefault("")

	private fun openAlbum(activity: FragmentActivity, linkId: String, name: String) {
		activity.lifecycleScope.launch {
			val reply = StingrayServer.get(api(), "/ImmichSync/Browse/Albums/$linkId/Assets") as? JsonObject
			val items = reply?.get("Items").objects().map { photo(it, listOf(name, dateText(it.string("Date"))).filter { s -> s.isNotBlank() }.joinToString("  •  ")) }
			if (items.isEmpty()) {
				Toast.makeText(activity, "This album is empty.", Toast.LENGTH_SHORT).show()
				return@launch
			}
			show(activity, items)
		}
	}

	private fun show(context: Context, photos: List<Photo>) {
		StingrayPhotoViewerActivity.photos = photos
		context.startActivity(Intent(context, StingrayPhotoViewerActivity::class.java))
	}

	/** Every photo (not videos) in every album, shuffled, for the screensaver. */
	suspend fun screensaverPhotos(): List<Photo> {
		val albums = StingrayServer.get(api(), "/ImmichSync/Browse/Albums").objects()
		val all = mutableListOf<Photo>()
		for (a in albums) {
			val link = a.string("LinkId") ?: continue
			val name = a.string("AlbumName") ?: ""
			val reply = StingrayServer.get(api(), "/ImmichSync/Browse/Albums/$link/Assets") as? JsonObject
			reply?.get("Items").objects().filter { it.string("Type") == "IMAGE" }.forEach { all += photo(it, listOf(name, dateText(it.string("Date"))).filter { s -> s.isNotBlank() }.joinToString("  •  ")) }
		}
		return all.shuffled()
	}

	/** A photo, scaled to fit about [maxSide] pixels (the links are signed, so no sign-in is needed). */
	suspend fun loadBitmap(url: String, maxSide: Int = 1920): Bitmap? = withContext(Dispatchers.IO) {
		runCatching {
			val bytes = (URL(url).openConnection() as HttpURLConnection).run {
				connectTimeout = 15_000
				readTimeout = 30_000
				try {
					if (responseCode !in 200..299) return@runCatching null
					inputStream.use { it.readBytes() }
				} finally {
					disconnect()
				}
			}
			val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
			BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
			var sample = 1
			while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
			BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
		}.onFailure { Timber.w(it, "Photo didn't load") }.getOrNull()
	}
}

/** Full-screen photos: Left/Right step, OK starts or stops the slideshow, videos play in place, Back leaves. */
class StingrayPhotoViewerActivity : FragmentActivity() {
	companion object {
		var photos: List<StingrayPhotos.Photo> = emptyList()
		private const val SLIDE_MS = 8_000L
	}

	private lateinit var image: ImageView
	private lateinit var playerView: PlayerView
	private lateinit var caption: TextView
	private var player: ExoPlayer? = null
	private var index = 0
	private var slideshow = false
	private var slideJob: Job? = null
	private var loadJob: Job? = null
	private var captionJob: Job? = null

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		if (photos.isEmpty()) {
			finish()
			return
		}
		val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
		image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
		playerView = PlayerView(this).apply {
			useController = false
			visibility = View.GONE
			isFocusable = false
		}
		caption = TextView(this).apply {
			setTextColor(Color.WHITE)
			textSize = 18f
			setShadowLayer(6f, 0f, 0f, Color.BLACK)
			setPadding(48, 24, 48, 32)
		}
		root.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		root.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		root.addView(caption, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
		setContentView(root)
		showCurrent()
	}

	override fun onDestroy() {
		player?.release()
		player = null
		super.onDestroy()
	}

	override fun onStop() {
		super.onStop()
		player?.pause()
		setSlideshow(false)
	}

	private fun showCurrent() {
		val photo = photos[index]
		showCaption("${photo.caption}   ${index + 1} / ${photos.size}" + if (slideshow) "   •   slideshow" else "")
		loadJob?.cancel()
		if (photo.video != null) {
			image.setImageBitmap(null)
			val exo = player ?: ExoPlayer.Builder(this).build().also {
				player = it
				playerView.player = it
				it.addListener(object : Player.Listener {
					override fun onPlaybackStateChanged(state: Int) {
						if (state == Player.STATE_ENDED && slideshow) step(1)
					}
				})
			}
			playerView.visibility = View.VISIBLE
			exo.setMediaItem(MediaItem.fromUri(photo.video))
			exo.prepare()
			exo.play()
			slideJob?.cancel()
		} else {
			player?.stop()
			playerView.visibility = View.GONE
			loadJob = lifecycleScope.launch {
				val bitmap = StingrayPhotos.loadBitmap(photo.preview)
				if (bitmap != null) image.setImageBitmap(bitmap) else showCaption("This photo didn't load.")
				if (slideshow) scheduleNext()
			}
		}
	}

	private fun showCaption(text: String) {
		caption.text = text
		caption.visibility = View.VISIBLE
		captionJob?.cancel()
		captionJob = lifecycleScope.launch {
			delay(5_000)
			caption.visibility = View.GONE
		}
	}

	private fun step(by: Int) {
		index = (index + by + photos.size) % photos.size
		showCurrent()
	}

	private fun scheduleNext() {
		slideJob?.cancel()
		slideJob = lifecycleScope.launch {
			delay(SLIDE_MS)
			step(1)
		}
	}

	private fun setSlideshow(on: Boolean) {
		slideshow = on
		if (!on) slideJob?.cancel() else if (photos[index].video == null) scheduleNext()
	}

	override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
		when (keyCode) {
			KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> step(1)
			KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> step(-1)
			KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
				val exo = player
				if (photos[index].video != null && exo != null) {
					if (exo.isPlaying) exo.pause() else exo.play()
				} else {
					setSlideshow(!slideshow)
					showCaption(if (slideshow) "Slideshow on" else "Slideshow off")
				}
			}
			KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> showCaption("${photos[index].caption}   ${index + 1} / ${photos.size}")
			else -> return super.onKeyDown(keyCode, event)
		}
		return true
	}
}
