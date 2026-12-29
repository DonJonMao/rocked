package com.inspection.demo.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

internal data class Action(val label: String, val select: () -> Unit)

/** One focused command. Only UP activates; swipes are consumed on DOWN. */
internal class TempleKeys(
    private val binding: () -> Long? = { 0L },
    private val action: (Int) -> Unit,
) {
    private var pressedAt: Long? = null
    private var down: Int? = null
    private var repeated = false
    private var last = 0L
    private var source = ""
    private var previous = -1

    // Some firmwares deliver only CLICK. Once a raw button edge is observed,
    // accept clicks only for an uninterrupted press on the same focused action.
    private var hasButtonEdges = false
    private var buttonBinding: Long? = null

    fun buttonDown() {
        hasButtonEdges = true
        buttonBinding = binding()
    }

    fun buttonUp() {
        hasButtonEdges = true
        if (buttonBinding != binding()) buttonBinding = null
    }

    fun buttonLong() {
        hasButtonEdges = true
        buttonBinding = null
    }

    fun buttonClick(double: Boolean): Boolean {
        val bound = buttonBinding
        buttonBinding = null
        val current = binding() ?: return false
        if (hasButtonEdges && bound != current) return false
        activate(if (double) 2 else 0, "button")
        return true
    }

    fun cancelPress() {
        buttonBinding = null
        pressedAt = null
        down = null
        repeated = false
    }

    fun key(event: KeyEvent): Boolean {
        val code = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            KeyEvent.KEYCODE_DPAD_LEFT -> -1
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> 0
            KeyEvent.KEYCODE_BACK -> 2
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount > 0 || event.isLongPress) {
                repeated = true
            } else {
                pressedAt = binding()
                down = code
                repeated = false
                if (code == 1 || code == -1) action(code)
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (down == code && pressedAt != null && pressedAt == binding() && !event.isCanceled && !repeated && (code == 0 || code == 2) &&
                event.eventTime - event.downTime < android.view.ViewConfiguration.getLongPressTimeout()) {
                activate(code, "temple")
            }
            down = null
        }
        return true
    }

    fun activate(code: Int, origin: String) {
        val at = SystemClock.uptimeMillis()
        if (origin != source && previous == code && at - last in 0..280) return
        source = origin
        previous = code
        last = at
        action(code)
    }
}

/** Physical pixel scale follows the actual window, independent of Android's dp density. */
internal class TempleScreen(context: Context) : LinearLayout(context) {
    private val green = Color.rgb(103, 255, 154)
    private val scale = resources.displayMetrics.run { minOf(widthPixels / 480f, heightPixels / 640f) }
    private fun px(n: Int) = (n * scale).toInt()
    private fun label(h: Int, primary: Boolean = false): TextView {
        val v = TextView(context).apply {
            setTextColor(if (primary) Color.WHITE else green)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, (if (primary) 18 else 16) * scale)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            setPadding(px(13), 0, px(13), 0)
            if (primary) setTypeface(typeface, Typeface.BOLD)
        }
        addView(v, LayoutParams(LayoutParams.MATCH_PARENT, px(h)))
        return v
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(px(12), px(40), px(12), 0)
    }

    private val progress = label(48)
    private val title = label(72, true)
    private val info = label(122, true)
    private val image = ImageView(context).also { addView(it, LayoutParams(-1, px(252))) }
    private val error = label(74)
    private val rows = List(3) { label(66, true) }
    private val navigation = label(40)
    private val status = label(40)
    private var actions = emptyList<Action>()
    private var pos = 0
    private var photo = false
    var back: () -> Unit = {}
    var busy = false
    var generation = 0L
        private set
    val selected get() = actions.getOrNull(pos)?.label.orEmpty()
    val message get() = error.text.toString()

    fun show(heading: String, detail: String, choices: List<Action>, initial: Int = 0,
             picture: Bitmap? = null, onBack: () -> Unit) {
        back = onBack
        title.text = heading
        info.text = detail
        actions = choices
        pos = initial.coerceIn(0, (choices.size - 1).coerceAtLeast(0))
        error.text = ""
        photo = picture != null
        image.setImageBitmap(picture)
        image.visibility = if (photo) View.VISIBLE else View.GONE
        info.visibility = if (photo) View.GONE else View.VISIBLE
        refresh()
    }

    fun progress(value: String) { progress.text = value }
    fun status(value: String) { status.text = value.take(21) }
    fun error(value: String, target: String? = null) {
        error.text = if (value.isEmpty()) "" else "!  $value"
        if (target != null) actions.indexOfFirst { it.label.startsWith(target) }.takeIf { it >= 0 }?.let {
            pos = it
            refresh()
        }
    }

    fun handle(code: Int, allowEditorInput: Boolean = false) {
        if (busy && !allowEditorInput) return
        when (code) {
            2 -> back()
            0 -> actions.getOrNull(pos)?.select?.invoke()
            else -> if (actions.isNotEmpty()) {
                pos = (pos + code + actions.size) % actions.size
                refresh()
            }
        }
    }

    private fun refresh() {
        generation++
        val count = if (photo) 1 else rows.size
        val first = pos / count * count
        rows.forEachIndexed { i, row ->
            val index = first + i
            val choice = actions.getOrNull(index)
            row.visibility = if (choice != null && i < count) View.VISIBLE else View.GONE
            if (row.visibility == View.VISIBLE && choice != null) {
                val focused = index == pos
                row.isFocusableInTouchMode = true
                row.setBackgroundColor(if (focused) green else Color.BLACK)
                row.setTextColor(if (focused) Color.BLACK else Color.WHITE)
                row.text = (if (focused) "▶  " else "    ") + choice.label
                row.contentDescription = choice.label
                row.setOnClickListener { if (!busy) { pos = index; choice.select() } }
                if (focused) row.requestFocus()
            }
        }
        navigation.text = if (actions.isEmpty()) "" else "‹ 滑动 ›    单击选择    双击返回    ${pos + 1}/${actions.size}"
    }
}
