package org.jellyfin.androidtv.stingray

import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * Reminders and alerts as a corner card, like the Roku app's: it never blocks what's on screen, clears itself after
 * 15 seconds, and OK while it's showing opens it (read it, then Watch or Clear). Several at once wait their turn, and
 * each one's 15 seconds only start when it's shown.
 */
object StingrayNoticeCard {
	private const val SHOW_MS = 15_000L

	/** One notice: what the card says, and the channel Watch tunes (if any). */
	data class Notice(val heading: String, val text: String, val channelId: UUID?)

	private val queue = ArrayDeque<Notice>()
	private val handler = Handler(Looper.getMainLooper())
	private val expire = Runnable { clearCurrent() }
	private var current: Notice? = null
	private var card: View? = null
	private var dialogOpen = false
	private var activityRef = WeakReference<ComponentActivity>(null)
	private var onWatch: (UUID) -> Unit = {}

	/** Queue a notice; it shows now if nothing else is. */
	fun add(activity: ComponentActivity, notice: Notice, watch: (UUID) -> Unit) {
		activityRef = WeakReference(activity)
		onWatch = watch
		queue.addLast(notice)
		Timber.i("Stingray notice queued: %s (showing=%s, dialog=%s, waiting=%d)", notice.heading, current != null, dialogOpen, queue.size)
		if (current == null && !dialogOpen) showNext()
	}

	/** From the activity's dispatchKeyEvent: OK while a card is showing opens it. True when the key was used. */
	fun dispatchKey(activity: ComponentActivity, event: KeyEvent): Boolean {
		val notice = current ?: return false
		Timber.d("Stingray notice key: code=%d action=%d", event.keyCode, event.action)
		if (event.keyCode !in OK_KEYS) return false
		if (event.action == KeyEvent.ACTION_UP) open(activity, notice)
		return true
	}

	private fun showNext() {
		val activity = activityRef.get() ?: return Timber.w("Stingray notice: no activity")
		val notice = queue.removeFirstOrNull() ?: return
		val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return Timber.w("Stingray notice: no content view")
		current = notice
		Timber.i("Stingray notice shown: %s", notice.heading)
		val view = build(activity, notice)
		root.addView(view, FrameLayout.LayoutParams(dp(activity, 440), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
			setMargins(0, dp(activity, 80), dp(activity, 40), 0)
		})
		card = view
		handler.removeCallbacks(expire)
		handler.postDelayed(expire, SHOW_MS)
	}

	private fun removeCard() {
		handler.removeCallbacks(expire)
		card?.let { (it.parent as? FrameLayout)?.removeView(it) }
		card = null
		current = null
	}

	private fun clearCurrent() {
		Timber.i("Stingray notice cleared itself")
		removeCard()
		showNext()
	}

	private fun open(activity: ComponentActivity, notice: Notice) {
		removeCard()
		dialogOpen = true
		AlertDialog.Builder(activity)
			.setTitle(notice.heading)
			.setMessage(notice.text)
			.apply { notice.channelId?.let { id -> setPositiveButton("Watch") { _, _ -> onWatch(id) } } }
			.setNegativeButton("Clear", null)
			.setOnDismissListener {
				dialogOpen = false
				showNext()
			}
			.show()
	}

	private fun build(activity: ComponentActivity, notice: Notice): View = LinearLayout(activity).apply {
		orientation = LinearLayout.VERTICAL
		val pad = dp(activity, 16)
		setPadding(pad, pad, pad, pad)
		elevation = dp(activity, 12).toFloat()
		background = GradientDrawable().apply {
			cornerRadius = dp(activity, 12).toFloat()
			setColor(0xE6202024.toInt())
			setStroke(dp(activity, 2), 0xFF7BA4F7.toInt())
		}
		isFocusable = false
		addView(text(activity, notice.heading, 18f, bold = true))
		addView(text(activity, notice.text, 16f))
		addView(text(activity, if (notice.channelId != null) "Press OK to watch · clears itself" else "Press OK to read · clears itself", 13f, dim = true))
	}

	private fun text(activity: ComponentActivity, value: String, sp: Float, bold: Boolean = false, dim: Boolean = false) = TextView(activity).apply {
		text = value
		setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
		setTextColor(if (dim) 0xFFB0B0B8.toInt() else 0xFFFFFFFF.toInt())
		if (bold) setTypeface(typeface, Typeface.BOLD)
		setPadding(0, dp(activity, 2), 0, dp(activity, 2))
	}

	private fun dp(activity: ComponentActivity, value: Int) =
		TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), activity.resources.displayMetrics).toInt()

	private val OK_KEYS = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A)
}
