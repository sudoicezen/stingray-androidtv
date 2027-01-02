package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.MessageDigest
import kotlin.coroutines.resume

/**
 * Stingray profile PINs, as on the Roku: a 4-digit PIN kept on this TV only, as a SHA-256 hash of user id and PIN. It
 * guards opening Stingray as that profile and the guide's "Adult channels only". It is not a Jellyfin password.
 */
object StingrayPin {
	private const val STORE = "stingray_pins"
	const val LENGTH = 4

	private fun store(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

	private fun hash(userId: String, pin: String): String =
		MessageDigest.getInstance("SHA-256").digest("$userId:$pin".toByteArray())
			.joinToString("") { "%02x".format(it) }

	fun has(context: Context, userId: String?) = userId != null && store(context).getString(userId, null) != null

	fun matches(context: Context, userId: String, pin: String) = store(context).getString(userId, null) == hash(userId, pin)

	fun set(context: Context, userId: String, pin: String) = store(context).edit().putString(userId, hash(userId, pin)).apply()

	fun remove(context: Context, userId: String) = store(context).edit().remove(userId).apply()

	/** Whether "Adult channels only" must ask for the PIN: only with a PIN and Show Adult Channels off. */
	fun adultNeedsPin(context: Context, userId: String?) = !StingrayGuide.showAdult && has(context, userId)

	private fun pinField(context: Context) = EditText(context).apply {
		inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
		filters = arrayOf(InputFilter.LengthFilter(LENGTH))
		hint = "PIN"
	}

	/**
	 * Asks for this profile's PIN, up to three tries. True when it was right (or the profile has none); false on
	 * Cancel or three wrong PINs.
	 */
	suspend fun ask(context: Context, userId: String, title: String, message: String): Boolean {
		if (!has(context, userId)) return true
		repeat(3) { attempt ->
			val pin = prompt(context, title, if (attempt == 0) message else "$message\n\nWrong PIN. Try again.") ?: return false
			if (matches(context, userId, pin)) return true
		}
		return false
	}

	private suspend fun prompt(context: Context, title: String, message: String): String? =
		suspendCancellableCoroutine { cont ->
			val field = pinField(context)
			val dialog = AlertDialog.Builder(context)
				.setTitle(title)
				.setMessage(message)
				.setView(field)
				.setPositiveButton(android.R.string.ok) { _, _ -> if (cont.isActive) cont.resume(field.text.toString()) }
				.setNegativeButton(android.R.string.cancel) { _, _ -> if (cont.isActive) cont.resume(null) }
				.setOnCancelListener { if (cont.isActive) cont.resume(null) }
				.create()
			cont.invokeOnCancellation { dialog.dismiss() }
			dialog.show()
			field.requestFocus()
		}

	/** Settings: set, change or remove this profile's PIN. */
	fun edit(context: Context, userId: String) {
		val field = pinField(context)
		val builder = AlertDialog.Builder(context)
			.setTitle("Profile PIN")
			.setView(field)
			.setPositiveButton("Save") { _, _ ->
				val pin = field.text.toString()
				if (pin.length == LENGTH && pin.all { it.isDigit() }) {
					set(context, userId, pin)
					Toast.makeText(context, "PIN saved. Stingray will ask for it when opening this profile.", Toast.LENGTH_LONG).show()
				} else {
					Toast.makeText(context, "The PIN needs $LENGTH digits. Nothing changed.", Toast.LENGTH_LONG).show()
				}
			}
			.setNegativeButton(android.R.string.cancel, null)
		if (has(context, userId)) {
			builder.setMessage("Enter a new $LENGTH-digit PIN, or remove the PIN.")
			builder.setNeutralButton("Remove PIN") { _, _ ->
				remove(context, userId)
				Toast.makeText(context, "PIN removed.", Toast.LENGTH_SHORT).show()
			}
		} else {
			builder.setMessage("Choose a $LENGTH-digit PIN. Stingray will ask for it when opening this profile on this TV.")
		}
		builder.show()
		field.requestFocus()
	}
}
