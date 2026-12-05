package org.vera20k

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.util.Log

/**
 * The Ctrl / Shift / Alt strip over the game surface.
 *
 * A phone has no modifier key, and a synthetic key event would not help: winit
 * rebuilds the modifier state from the real keyboard, so anything injected is
 * cleared by the next event. The chips therefore set a flag in the engine
 * (`sticky_modifiers.rs`) that every modifier set is merged from, and stay lit
 * until tapped again.
 *
 * The strip is a `PopupWindow` on purpose: it owns its own window, so it draws
 * over the `GameActivity` surface, where a view added to the activity's content
 * would be below it. It is draggable — a long press on the same spot to aim is
 * worth more than a fixed corner — and a tap still reaches the chip, because
 * the down event is not consumed and a move only counts after 8 dp.
 *
 * Upstream's engine already has its own keyboard handling (`util::android_ime`),
 * so this file carries nothing about text entry: only the modifiers are
 * VeraZip's own.
 */
internal object VerazipChips {
    private var popup: PopupWindow? = null
    private var bar: LinearLayout? = null
    private var keys: LinearLayout? = null
    private var host: Activity? = null
    private var maskOf: (() -> Int)? = null
    private var setModifier: ((String, Boolean) -> Boolean)? = null

    /** Strip position in decor-view pixels; -1 until first shown. */
    private var chipX = -1
    private var chipY = -1

    private var dragRawX = 0f
    private var dragRawY = 0f
    private var dragOriginX = 0
    private var dragOriginY = 0
    private var dragging = false

    /** Bits must match `sticky_modifiers.rs`: CTRL = 1, SHIFT = 2, ALT = 4. */
    private val CHIPS = listOf(
        Triple("Ctrl", 0x0001, "ctrl"),
        Triple("Shift", 0x0002, "shift"),
        Triple("Alt", 0x0004, "alt"),
    )

    fun install(
        activity: Activity,
        mask: () -> Int,
        set: (String, Boolean) -> Boolean,
    ) {
        host = activity
        maskOf = mask
        setModifier = set
    }

    fun show() {
        val activity = host ?: return
        if (bar == null) build(activity)
        val popup = popup ?: return
        val strip = bar ?: return
        val decor = activity.window.decorView
        if (chipX < 0) {
            strip.measure(
                View.MeasureSpec.makeMeasureSpec(decor.width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(decor.height, View.MeasureSpec.AT_MOST),
            )
            // Bottom-left: out of the way of the sidebar and the minimap.
            chipX = activity.dp(12)
            chipY = (decor.height - activity.dp(16) - strip.measuredHeight)
                .coerceAtLeast(activity.dp(16))
        }
        if (popup.isShowing) {
            popup.update(chipX, chipY, -1, -1)
            sync()
            return
        }
        runCatching {
            popup.showAtLocation(decor, Gravity.TOP or Gravity.START, chipX, chipY)
        }.onFailure { Log.w("VeraZip", "chip strip: " + it.message) }
        sync()
    }

    fun hide() {
        popup?.let { if (it.isShowing) it.dismiss() }
    }

    private fun build(activity: Activity) {
        val strip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(activity.dp(10), activity.dp(6), activity.dp(10), activity.dp(6))
            background = GradientDrawable().apply {
                cornerRadius = activity.dp(18).toFloat()
                setColor(Color.parseColor("#E60B0D10"))
                setStroke(activity.dp(1), Color.parseColor("#66EFB44C"))
            }
        }
        keys = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        strip.addView(keys)
        strip.setOnTouchListener(dragListener)
        bar = strip
        popup = PopupWindow(
            strip,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false,
        ).apply {
            isOutsideTouchable = false
            isFocusable = false
        }
    }

    /** Drag the strip; taps still reach the chips. */
    private val dragListener = View.OnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragRawX = event.rawX
                dragRawY = event.rawY
                dragOriginX = chipX.coerceAtLeast(0)
                dragOriginY = chipY.coerceAtLeast(0)
                dragging = false
                // Not consumed: a tap must reach the chip's click.
                false
            }
            MotionEvent.ACTION_MOVE -> {
                val hostActivity = host ?: return@OnTouchListener false
                val dx = (event.rawX - dragRawX).toInt()
                val dy = (event.rawY - dragRawY).toInt()
                if (!dragging && kotlin.math.abs(dx) + kotlin.math.abs(dy) > hostActivity.dp(8)) {
                    dragging = true
                }
                if (dragging) {
                    val decor = hostActivity.window.decorView
                    val stripWidth = bar?.width ?: view.width
                    val stripHeight = bar?.height ?: view.height
                    chipX = (dragOriginX + dx).coerceIn(0, (decor.width - stripWidth).coerceAtLeast(0))
                    chipY = (dragOriginY + dy).coerceIn(0, (decor.height - stripHeight).coerceAtLeast(0))
                    popup?.update(chipX, chipY, -1, -1)
                }
                dragging
            }
            MotionEvent.ACTION_UP -> {
                val wasDragging = dragging
                dragging = false
                wasDragging
            }
            else -> false
        }
    }

    /** Rebuilds the chips from what the engine reports as held. */
    private fun sync() {
        val container = keys ?: return
        val activity = host ?: return
        val mask = runCatching { maskOf?.invoke() }.getOrNull() ?: 0
        if (container.childCount == CHIPS.size && container.tag == mask) return
        container.tag = mask
        container.removeAllViews()
        for ((label, bit, name) in CHIPS) {
            val chip = chipView(activity, label, mask and bit != 0)
            chip.setOnTouchListener(dragListener)
            chip.setOnClickListener {
                // Re-read the live mask on the tap instead of trusting the
                // closure: a rebuild between two taps could flip the wrong key.
                val live = runCatching { maskOf?.invoke() }.getOrNull() ?: 0
                val down = live and bit != 0
                runCatching { setModifier?.invoke(name, !down) }
                sync()
            }
            container.addView(
                chip,
                LinearLayout.LayoutParams(activity.dp(52), activity.dp(34)).apply {
                    rightMargin = activity.dp(6)
                },
            )
        }
    }

    private fun chipView(activity: Activity, label: String, active: Boolean): TextView =
        TextView(activity).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 12f
            setTextColor(if (active) Color.parseColor("#0B0D10") else Color.parseColor("#EFB44C"))
            background = GradientDrawable().apply {
                cornerRadius = activity.dp(8).toFloat()
                setColor(if (active) Color.parseColor("#EFB44C") else Color.parseColor("#22EFB44C"))
                setStroke(activity.dp(1), Color.parseColor("#66EFB44C"))
            }
        }

    private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
