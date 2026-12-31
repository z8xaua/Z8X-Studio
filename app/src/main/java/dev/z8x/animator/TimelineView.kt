package dev.z8x.animator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import kotlin.math.abs
import kotlin.math.max

/** At 1x the entire clip is visible. Pinch around a key, then scrub or step between keys. */
internal class TimelineView(context: Context, private val model: EditorState, private val seek: (Double) -> Unit) : View(context) {
    private val dp = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10 * dp }
    private val diamond = Path().apply {
        moveTo(0f, -4f * dp)
        lineTo(4f * dp, 0f)
        lineTo(0f, 4f * dp)
        lineTo(-4f * dp, 0f)
        close()
    }
    private val start = 12f * dp
    private val span get() = max(1f, width - 2 * start)
    private val duration get() = model.clip.duration.takeIf { it > 0.0 } ?: 1.0
    private var zoom = 1.0
    private var left = 0.0
    private val window get() = duration / zoom
    private val right get() = left + window
    private fun x(time: Double) = start + span * ((time - left) / window).toFloat()
    private fun at(x: Float) = left + ((x - start) / span).coerceIn(0f, 1f) * window
    private fun pan(time: Double) { left = time.coerceIn(0.0, duration - window) }
    private var multiTouch = false
    private var anchor = 0.0
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            anchor = at(detector.focusX)
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom = (zoom * detector.scaleFactor).coerceIn(1.0, max(1.0, duration / .025))
            pan(left + anchor - at(detector.focusX))
            invalidate()
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    init {
        isFocusable = true
        contentDescription = "Timeline in seconds. Drag to scrub, pinch to zoom, tap a flag to select a marker."
    }

    fun resetZoom() {
        zoom = 1.0
        left = 0.0
        invalidate()
    }

    fun followCursor() {
        if (!multiTouch) {
            zoom = zoom.coerceAtMost(max(1.0, duration / .025))
            if (model.time < left || model.time > right) pan(model.time - window / 2) else pan(left)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val y = height * .52f
        val cursor = x(model.time)
        pen.color = 0xff425068.toInt()
        pen.strokeWidth = dp
        for (i in 0..20) {
            val px = start + span * i / 20f
            canvas.drawLine(px, y + 7 * dp, px, y + (if (i % 5 == 0) 12 else 9) * dp, pen)
            if (i % 5 == 0) {
                pen.textAlign = when (i) { 0 -> Paint.Align.LEFT; 20 -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
                pen.color = 0xffa5b6ce.toInt()
                canvas.drawText(seconds(left + window * i / 20, if (window < 1) 3 else 2), px, height - 3 * dp, pen)
                pen.color = 0xff425068.toInt()
            }
        }
        pen.strokeWidth = 2 * dp
        canvas.drawLine(start, y, start + span, y, pen)
        pen.color = 0xff42dcf5.toInt()
        canvas.drawLine(start, y, cursor.coerceIn(start, start + span), y, pen)
        var labelEnd = -Float.MAX_VALUE
        var lastDiamond = -Float.MAX_VALUE
        pen.textAlign = Paint.Align.LEFT
        for (key in model.clip.frames) {
            if (key.time < left) continue
            if (key.time > right + 1e-8) break
            val px = x(key.time)
            if (key.markers.isNotEmpty()) {
                pen.color = 0xffffad59.toInt()
                canvas.drawLine(px, y - 7 * dp, px, 10 * dp, pen)
                canvas.drawCircle(px, 10 * dp, 3 * dp, pen)
                val name = key.markers.first().name.take(16)
                val len = pen.measureText(name)
                val startX = if (px + len + 8 * dp < width) px + 6 * dp else px - len - 6 * dp
                if (startX >= 0 && startX > labelEnd) {
                    canvas.drawText(name, startX, 13 * dp, pen)
                    labelEnd = startX + len + 8 * dp
                }
            }
            if (px - lastDiamond < 3 * dp) continue
            canvas.save()
            canvas.translate(px, y)
            pen.color = 0xffc8d7ec.toInt()
            canvas.drawPath(diamond, pen)
            canvas.restore()
            lastDiamond = px
        }
        if (cursor in start..(start + span)) {
            pen.color = 0xff42dcf5.toInt()
            canvas.drawLine(cursor, 17 * dp, cursor, y + 12 * dp, pen)
            canvas.drawCircle(cursor, y, 6 * dp, pen)
            pen.color = 0xff0c1220.toInt()
            canvas.drawCircle(cursor, y, 2.5f * dp, pen)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouch = false
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
            MotionEvent.ACTION_MOVE -> if (!multiTouch) seek(at(event.x))
            MotionEvent.ACTION_UP -> {
                parent.requestDisallowInterceptTouchEvent(false)
                if (!multiTouch) {
                    val time = at(event.x)
                    val marker = if (event.y < 20 * dp) model.clip.frames.asSequence()
                        .filter { it.markers.isNotEmpty() && it.time in left..right }
                        .minByOrNull { abs(it.time - time) }?.takeIf { abs(x(it.time) - event.x) < 22 * dp } else null
                    seek(marker?.time ?: model.clip.snap(time, window * 8 * dp / span))
                    performClick()
                }
                multiTouch = false
            }
            MotionEvent.ACTION_CANCEL -> {
                parent.requestDisallowInterceptTouchEvent(false)
                multiTouch = false
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = SeekBar::class.java.name
        @Suppress("DEPRECATION")
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, model.clip.duration.toFloat(), model.time.toFloat())
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id && arguments != null) {
            val time = arguments.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)
            if (!time.isFinite()) return false
            seek(time.toDouble())
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }
}
