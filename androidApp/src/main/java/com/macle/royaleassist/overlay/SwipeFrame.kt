package com.macle.royaleassist.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Holds the deck panel. A horizontal swipe drags it (to stash it at a screen edge); vertical moves and
 * taps still reach the buttons inside. While [tucked], any touch pulls it back.
 */
class SwipeFrame(
    context: Context,
    private val tucked: () -> Boolean,
    private val onDrag: (totalDx: Int) -> Unit,
    private val onRelease: (totalDx: Int) -> Unit,
) : FrameLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; dragging = false
                return tucked()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(ev.rawX - downX)
                if (dx > slop && dx > abs(ev.rawY - downY)) dragging = true
            }
        }
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val dx = (ev.rawX - downX).toInt()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; dragging = false }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(dx) > slop) dragging = true
                if (dragging) onDrag(dx)
            }
            MotionEvent.ACTION_UP -> { onRelease(if (dragging) dx else 0); dragging = false }
            MotionEvent.ACTION_CANCEL -> { onRelease(0); dragging = false }
        }
        return true
    }

    /** The peeking edge sits in the system back-gesture area: keep swipes there for the panel. */
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= 29) {
            systemGestureExclusionRects = listOf(Rect(0, 0, right - left, bottom - top))
        }
    }
}
