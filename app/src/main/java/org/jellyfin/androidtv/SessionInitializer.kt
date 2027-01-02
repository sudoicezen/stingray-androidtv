package org.jellyfin.androidtv

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.startup.AppInitializer
import androidx.startup.Initializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.di.KoinInitializer
import org.jellyfin.androidtv.stingray.StingrayGuide
import org.jellyfin.androidtv.ui.livetv.TvManager

@Suppress("unused")
class SessionInitializer : Initializer<Unit> {
	override fun create(context: Context) {
		val koin = AppInitializer.getInstance(context)
			.initializeComponent(KoinInitializer::class.java)
			.koin

		// Restore system session
		ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
			koin.get<SessionRepository>().restoreSession(destroyOnly = false)
		}

		// Stingray: "adult channels only" lasts one visit, as on the Roku. Android keeps the app alive when it leaves
		// the screen (Home, Back, screensaver), so opening it again isn't a fresh start: clear it when it leaves.
		ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
			override fun onStop(owner: LifecycleOwner) {
				if (!StingrayGuide.adultOnly) return
				StingrayGuide.adultOnly = false
				TvManager.forceReload()
			}
		})
	}

	override fun dependencies() = listOf(KoinInitializer::class.java)
}
