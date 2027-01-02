package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.jellyfin.androidtv.BuildConfig
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates from the server, like the Roku app's: Stingray for Android TV isn't in the Play Store or Amazon's store yet,
 * so once it's on a TV (with Downloader), Stingray Server hands out each new version and the app offers it as it starts.
 * Android always asks the person to confirm an install; that can't be skipped.
 */
object StingrayUpdater {
	private const val PREFS = "stingray_updates"
	private const val SKIPPED = "skipped"
	private const val START_DELAY_MS = 8_000L
	private const val DEV_RELEASE = "https://github.com/sudoicezen/stingray-androidtv/releases/download/dev/"

	/** Whether [newest] is a later version than [installed] ("0.5.0" vs "0.4.0"); anything unreadable is not. */
	fun isNewer(newest: String?, installed: String?): Boolean {
		val a = parts(newest) ?: return false
		val b = parts(installed) ?: return false
		for (i in 0 until 3) {
			if (a[i] != b[i]) return a[i] > b[i]
		}
		return false
	}

	// "v0.4.0", "0.4.0" or "0.4.0-dev.1" -> [0, 4, 0]
	private fun parts(version: String?): List<Int>? {
		val core = version?.trim()?.removePrefix("v")?.substringBefore('-')?.split('.') ?: return null
		if (core.size < 2) return null
		return (core + listOf("0", "0")).take(3).map { it.toIntOrNull() ?: return null }
	}

	/** Asks the server once, shortly after the app opens, and offers a newer version if it has one. */
	fun check(activity: ComponentActivity) {
		// A debug build is signed with another key, so it doesn't offer updates; for testing, a "debug_offer" flag in
		// its stingray_updates preferences (set with adb run-as) lets it, and the release then installs as its own app
		val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
		if (BuildConfig.DEV_BUILD > 0) return checkDev(activity)
		if (BuildConfig.DEBUG && !prefs.getBoolean("debug_offer", false)) return
		val api by activity.inject<ApiClient>()
		activity.lifecycleScope.launch {
			delay(START_DELAY_MS)
			val reply = StingrayServer.get(api, "/Stingray/Get/Android") as? JsonObject ?: return@launch
			val newest = reply.string("Version") ?: return@launch
			val installed = BuildConfig.VERSION_NAME
			if (!isNewer(newest, installed)) return@launch
			if (prefs.getString(SKIPPED, null) == newest) return@launch
			val path = reply.string("Download") ?: return@launch
			Timber.i("Stingray update offered: %s (installed %s)", newest, installed)
			AlertDialog.Builder(activity)
				.setTitle("Stingray $newest is ready")
				.setMessage("Your server has a newer Stingray for Android TV (this TV has $installed).")
				.setPositiveButton("Update") { _, _ -> update(activity, newest) { download(api.baseUrl?.trimEnd('/')?.plus(path), newest, it) } }
				.setNegativeButton("Not now") { _, _ -> prefs.edit().putString(SKIPPED, newest).apply() }
				.show()
		}
	}

	/**
	 * Stingray Dev (a CI build of the dev branch): asks GitHub's rolling "dev" pre-release, not the server, each time
	 * the app opens, and offers every newer build at once, with what changed, so testing a change is one click.
	 */
	private fun checkDev(activity: ComponentActivity) {
		activity.lifecycleScope.launch {
			delay(START_DELAY_MS / 2)
			val info = withContext(Dispatchers.IO) {
				runCatching {
					val text = fetch(DEV_RELEASE + "dev.json")?.use { it.readText() } ?: return@runCatching null
					kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject
				}.onFailure { Timber.w(it, "Stingray Dev update check failed") }.getOrNull()
			} ?: return@launch
			val build = info.string("Build")?.toIntOrNull() ?: return@launch
			if (build <= BuildConfig.DEV_BUILD) return@launch
			val version = "dev $build"
			AlertDialog.Builder(activity)
				.setTitle("Stingray Dev build $build is ready")
				.setMessage("This TV has build ${BuildConfig.DEV_BUILD}.\n\n" + (info.string("Notes") ?: "").take(1500))
				.setPositiveButton("Update") { _, _ -> update(activity, version) { download(DEV_RELEASE + "stingray-androidtv-dev.apk", version, it) } }
				.setNegativeButton("Not now", null)
				.show()
		}
	}

	private fun update(activity: ComponentActivity, version: String, fetchApk: (File) -> File?) {
		// Android 8+: the person allows Stingray to install apps once
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
			Toast.makeText(activity, "Allow Stingray to install updates, then press Back: the update carries on.", Toast.LENGTH_LONG).show()
			// Back from that setting: carry on with the update at once (once, and only if it was allowed). Android replays
			// "resumed" to a listener added while the app is on screen, so it only counts after the app has really left
			// for the setting (paused) and come back.
			activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
				private var left = false

				override fun onPause(owner: LifecycleOwner) {
					left = true
				}

				override fun onResume(owner: LifecycleOwner) {
					if (!left) return
					activity.lifecycle.removeObserver(this)
					if (activity.packageManager.canRequestPackageInstalls()) update(activity, version, fetchApk)
					else Toast.makeText(activity, "Stingray isn't allowed to install updates, so it stays on this version for now.", Toast.LENGTH_LONG).show()
				}
			})
			try {
				activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName)))
			} catch (e: ActivityNotFoundException) {
				Timber.w(e, "No settings screen for installing apps")
				Toast.makeText(activity, "Open Settings > Apps > Security & restrictions and allow Stingray to install apps.", Toast.LENGTH_LONG).show()
			}
			return
		}

		Toast.makeText(activity, "Downloading Stingray $version…", Toast.LENGTH_SHORT).show()
		activity.lifecycleScope.launch {
			val file = withContext(Dispatchers.IO) { fetchApk(File(activity.cacheDir, "updates")) }
			if (file == null) {
				Toast.makeText(activity, "Couldn't download the update. Try again later.", Toast.LENGTH_LONG).show()
				return@launch
			}
			val uri = FileProvider.getUriForFile(activity, activity.packageName + ".stingray.updates", file)
			try {
				activity.startActivity(
					Intent(Intent.ACTION_VIEW)
						.setDataAndType(uri, "application/vnd.android.package-archive")
						.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
				)
			} catch (e: ActivityNotFoundException) {
				Timber.w(e, "No installer for the update")
				Toast.makeText(activity, "This TV has no installer for the update.", Toast.LENGTH_LONG).show()
			}
		}
	}

	// Into the app's own cache (the only update kept): from this server, or GitHub for Stingray Dev
	private fun download(url: String?, version: String, folder: File): File? = runCatching {
		url ?: return null
		folder.mkdirs()
		folder.listFiles()?.forEach { it.delete() }
		val file = File(folder, "stingray-androidtv-$version.apk".replace(' ', '-'))
		val connection = open(url) ?: return null
		try {
			connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
		} finally {
			connection.disconnect()
		}
		file
	}.onFailure { Timber.w(it, "Stingray update download failed") }.getOrNull()

	private fun fetch(url: String): java.io.Reader? {
		val connection = open(url) ?: return null
		return connection.inputStream.bufferedReader()
	}

	// GitHub answers with a redirect to its file host, which HttpURLConnection follows (both https)
	private fun open(url: String): HttpURLConnection? {
		val connection = URL(url).openConnection() as HttpURLConnection
		connection.connectTimeout = 15_000
		connection.readTimeout = 60_000
		connection.instanceFollowRedirects = true
		if (connection.responseCode !in 200..299) {
			connection.disconnect()
			return null
		}
		return connection
	}
}
