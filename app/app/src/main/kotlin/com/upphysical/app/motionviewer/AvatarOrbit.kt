package com.upphysical.app.motionviewer

import android.content.Context
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

// Fixed above the hip origin to preserve headroom for an overhead racket throughout the clip.
internal const val AVATAR_FOCUS_Y = .10f

/** One orbit for the athlete viewport and its optional comparison pane. */
internal class AvatarOrbit(context: Context, private val homeDistance: Float) {
    var yaw = 0f
        private set
    var pitch = 8f
        private set
    var distance = homeDistance
        private set
    var onChange: () -> Unit = {}
    private var lastX = 0f
    private var lastY = 0f
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            distance = (distance / detector.scaleFactor).coerceIn(1.2f, 8f)
            onChange()
            return true
        }
    })

    fun reset() { yaw = 0f; pitch = 8f; distance = homeDistance; onChange() }

    fun touch(view: View, event: MotionEvent): Boolean {
        scale.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scale.isInProgress && event.pointerCount == 1) {
                    yaw += (event.x-lastX)*.4f
                    pitch = (pitch+(event.y-lastY)*.3f).coerceIn(-75f,75f)
                    onChange()
                }
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (event.actionIndex == 0) 1 else 0
                lastX = event.getX(remaining); lastY = event.getY(remaining)
            }
            MotionEvent.ACTION_UP -> { view.parent?.requestDisallowInterceptTouchEvent(false); view.performClick() }
            MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}
