package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jellyfin.androidtv.stingray.StingrayServer.string
import org.jellyfin.sdk.api.client.ApiClient

/**
 * Invite someone (administrators, with Wizarr linked in Stingray Server): pick a kind of invitation, Stingray Server
 * makes it in Wizarr, and the link shows as a QR code to scan with a phone and text to the new person.
 */
object StingrayInvite {
	private data class Kind(val title: String, val people: Int, val days: Int)

	private val kinds = listOf(
		Kind("One person, for good", 1, 0),
		Kind("One person, for a month", 1, 30),
		Kind("One person, for a week", 1, 7),
		Kind("Up to 5 people, for good", 5, 0),
	)

	fun show(context: Context, api: ApiClient, scope: CoroutineScope) {
		AlertDialog.Builder(context)
			.setTitle("Invite someone")
			.setItems(kinds.map { it.title }.toTypedArray()) { _, which -> make(context, api, scope, kinds[which]) }
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun make(context: Context, api: ApiClient, scope: CoroutineScope, kind: Kind) {
		scope.launch {
			val body = buildJsonObject {
				put("LinkDays", 7)
				put("AccessDays", kind.days)
				put("People", kind.people)
				put("LiveTv", true)
				put("Label", "From the TV")
			}
			val reply = StingrayServer.post(api, "/Stingray/Wizarr/Invite", body.toString()) as? JsonObject
			val link = reply.string("Link")
			if (link.isNullOrBlank()) {
				AlertDialog.Builder(context)
					.setTitle("Invite someone")
					.setMessage(reply.string("Message") ?: "Wizarr didn't make the invitation. Check the Wizarr link on Stingray Server's page.")
					.setPositiveButton(android.R.string.ok, null)
					.show()
				return@launch
			}
			val rows = StingrayServer.strings(reply?.get("QrRows"))
			showLink(context, link, rows)
		}
	}

	private fun showLink(context: Context, link: String, rows: List<String>) {
		val layout = LinearLayout(context).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER_HORIZONTAL
			setPadding(40, 20, 40, 10)
		}
		qrBitmap(rows)?.let { bitmap ->
			layout.addView(ImageView(context).apply {
				setImageBitmap(bitmap)
				adjustViewBounds = true
				layoutParams = LinearLayout.LayoutParams(420, 420)
			})
		}
		layout.addView(TextView(context).apply {
			text = link
			gravity = Gravity.CENTER
			setPadding(0, 20, 0, 0)
		})
		AlertDialog.Builder(context)
			.setTitle("Scan, then text the link to them")
			.setMessage("It makes their account on this server. The link works for a week.")
			.setView(layout)
			.setPositiveButton(android.R.string.ok, null)
			.show()
	}

	/** The QR code from Stingray Server's rows of 1s and 0s, with the quiet zone around it. */
	private fun qrBitmap(rows: List<String>): Bitmap? {
		if (rows.isEmpty()) return null
		val modules = rows.size
		val scale = 10
		val size = (modules + 8) * scale
		val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
		bitmap.eraseColor(Color.WHITE)
		rows.forEachIndexed { y, row ->
			row.forEachIndexed { x, c ->
				if (c == '1') {
					for (dy in 0 until scale) for (dx in 0 until scale)
						bitmap.setPixel((x + 4) * scale + dx, (y + 4) * scale + dy, Color.BLACK)
				}
			}
		}
		return bitmap
	}
}
