package com.macle.royaleassist.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Holds the deck panel. It can be dragged anywhere (past a side edge it is stashed); taps still reach
 * the buttons inside. When not [freeDrag] (a scrollable card) only sideways moves drag.
 * While [tucked], any touch pulls it back.
 */
class SwipeFrame(
    context: Context,
    private val tucked: () -> Boolean,
    private val freeDrag: () -> Boolean,
    private val onDrag: (totalDx: Int, totalDy: Int) -> Unit,
    private val onRelease: (totalDx: Int, totalDy: Int, vx: Float, vy: Float) -> Unit,
) : FrameLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var velocity: VelocityTracker? = null

    /** The window moves under the finger, so velocity is measured in screen coordinates. */
    private fun track(ev: MotionEvent) {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
        }
        val copy = MotionEvent.obtain(ev)
        copy.offsetLocation(ev.rawX - ev.x, ev.rawY - ev.y)
        velocity?.addMovement(copy)
        copy.recycle()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        track(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; dragging = false
                return tucked()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(ev.rawX - downX)
                val dy = abs(ev.rawY - downY)
                if (freeDrag() && (dx > slop || dy > slop) || dx > slop && dx > dy) dragging = true
            }
        }
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val dx = (ev.rawX - downX).toInt()
        val dy = (ev.rawY - downY).toInt()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; dragging = false }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                if (dragging) onDrag(dx, dy)
            }
            MotionEvent.ACTION_UP -> { velocity?.computeCurrentVelocity(1000)
                if (dragging) onRelease(dx, dy, velocity?.xVelocity ?: 0f, velocity?.yVelocity ?: 0f)
                else onRelease(0, 0, 0f, 0f)
                dragging = false }
            MotionEvent.ACTION_CANCEL -> { onRelease(0, 0, 0f, 0f); dragging = false }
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
