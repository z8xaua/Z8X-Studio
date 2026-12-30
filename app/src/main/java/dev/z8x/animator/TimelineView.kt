package dev.z8x.animator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import kotlin.math.max

/** Diamonds are poses, amber ticks are events. The thumb snaps to nearby keys on release. */
internal class TimelineView(context: Context, private val model: EditorState, private val seek: (Double) -> Unit) :
    View(context) {
    private val density = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val diamond = Path().apply {
        moveTo(0f, -4f * density)
        lineTo(4f * density, 0f)
        lineTo(0f, 4f * density)
        lineTo(-4f * density, 0f)
        close()
    }
    private val start = 12f * density
    private val span get() = max(1f, width - 2 * start)

    init {
        isFocusable = true
        contentDescription = "Animation timeline in seconds"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val duration = model.clip.duration.takeIf { it > 0.0 } ?: 1.0
        val y = height * 0.57f
        val cursorX = start + span * (model.time / duration).toFloat()
        pen.strokeWidth = density
        pen.color = 0xff445167.toInt()
        for (index in 0..40) {
            val x = start + span * index / 40f
            val length = if (index % 5 == 0) 7f else 3f
            canvas.drawLine(x, y + 7f * density, x, y + (7f + length) * density, pen)
        }
        pen.strokeWidth = 2 * density
        canvas.drawLine(start, y, start + span, y, pen)
        pen.color = 0xff42dcf5.toInt()
        canvas.drawLine(start, y, cursorX, y, pen)
        for (key in model.clip.frames) {
            val x = start + span * (key.time / duration).toFloat()
            canvas.save()
            canvas.translate(x, y)
            if (key.markers.isNotEmpty()) {
                pen.color = 0xffffa34b.toInt()
                canvas.drawLine(0f, -7 * density, 0f, -15 * density, pen)
                canvas.drawCircle(0f, -15 * density, 3 * density, pen)
            }
            pen.color = 0xffcfdbf1.toInt()
            canvas.drawPath(diamond, pen)
            canvas.restore()
        }
        pen.color = 0xff42dcf5.toInt()
        canvas.drawLine(cursorX, 5 * density, cursorX, height - 2 * density, pen)
        canvas.drawCircle(cursorX, y, 6 * density, pen)
        pen.color = 0xff0c1220.toInt()
        canvas.drawCircle(cursorX, y, 2.5f * density, pen)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val clip = model.clip
        val time = ((event.x - start) / span).coerceIn(0f, 1f) * clip.duration
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                seek(time)
            }
            MotionEvent.ACTION_MOVE -> seek(time)
            MotionEvent.ACTION_UP -> {
                parent.requestDisallowInterceptTouchEvent(false)
                seek(clip.snap(time, clip.duration * 6 * density / span))
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> parent.requestDisallowInterceptTouchEvent(false)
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
