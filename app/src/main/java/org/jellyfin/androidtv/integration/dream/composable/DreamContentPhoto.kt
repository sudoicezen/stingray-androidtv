package org.jellyfin.androidtv.integration.dream.composable

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import org.jellyfin.androidtv.integration.dream.model.DreamContent
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.composable.ZoomBox
import org.jellyfin.androidtv.ui.composable.modifier.overscan

/** Stingray: a photo from the server's Immich albums, slowly zooming, with its album and date. */
@Composable
fun DreamContentPhoto(content: DreamContent.Photo) = Box(modifier = Modifier.fillMaxSize()) {
	ZoomBox(
		initialValue = 1f,
		targetValue = 1.06f,
		delayMillis = 500,
		durationMillis = 15_000,
	) {
		Image(
			bitmap = content.bitmap.asImageBitmap(),
			contentDescription = null,
			alignment = Alignment.Center,
			contentScale = ContentScale.Fit,
			modifier = Modifier.fillMaxSize(),
		)
	}
	if (content.caption.isNotBlank()) Text(
		text = content.caption,
		style = TextStyle(color = Color.White, fontSize = 20.sp),
		modifier = Modifier
			.align(Alignment.BottomStart)
			.overscan(),
	)
}
