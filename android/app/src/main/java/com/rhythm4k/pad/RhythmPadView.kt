package com.rhythm4k.pad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fullscreen single-View 4K rhythm game touch surface.
 *
 * Performance & Edge-Touch Guarantees:
 * - Calls requestUnbufferedDispatch(event) to bypass VSync touch batching
 * - Excludes left & right 200dp middle-lower edge zones from Android back-swipe gestures
 * - Strict raw X mapping [0, width] -> D/F/J/K so x <= 0 and x >= width always hit D / K
 * - Zero object allocation in onTouchEvent and onDraw (pre-allocated IntArrays, Paints, Strings)
 * - Dispatches network key events BEFORE calling invalidate()
 */
class RhythmPadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onKeyStateChanged: ((keyIndex: Int, isDown: Boolean) -> Unit)? = null
    var onReleaseAllRequested: (() -> Unit)? = null

    var editMode: Boolean = false
        set(value) {
            if (field == value) return
            releaseAllActiveTouches(notifyServer = true)
            draggingDivider = -1
            draggingPointerId = -1
            field = value
            invalidate()
        }

    // Divider positions in [0f, 1f]: D|F, F|J, J|K
    private val splits = floatArrayOf(0.25f, 0.50f, 0.75f)

    // Pre-allocated touch tracking state (Zero-GC hot path)
    private val pointerToKey = IntArray(MAX_POINTERS) { -1 }
    private val keyTouchCounts = IntArray(4)

    // Edit mode divider dragging
    private var draggingDivider = -1
    private var draggingPointerId = -1

    // Pre-allocated gesture exclusion rects (left & right edges, <= 200dp each)
    private val leftExclusionRect = Rect()
    private val rightExclusionRect = Rect()
    private val exclusionRects = listOf(leftExclusionRect, rightExclusionRect)

    // Pre-allocated labels & percentage strings (updated only when splits change)
    private val keyLabels = arrayOf("D", "F", "J", "K")
    private val pctLabels = arrayOf("25.0%", "25.0%", "25.0%", "25.0%")
    private val dividerLabels = arrayOf("D | F", "中线 F | J", "J | K")

    // Pre-allocated Paints (Zero-GC onDraw)
    private val density = resources.displayMetrics.density
    private val outerIdlePaint = Paint().apply { color = 0xFF0D111A.toInt() }
    private val innerIdlePaint = Paint().apply { color = 0xFF101522.toInt() }
    private val outerPressedPaint = Paint().apply { color = 0xFF144E6D.toInt() }
    private val innerPressedPaint = Paint().apply { color = 0xFF3A2866.toInt() }
    private val outerAccentPaint = Paint().apply { color = 0xFF38BDF8.toInt() }
    private val innerAccentPaint = Paint().apply { color = 0xFFA78BFA.toInt() }
    private val laneBorderPaint = Paint().apply {
        color = 0x26FFFFFF
        strokeWidth = 1f * density
    }
    private val labelIdlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x45FFFFFF
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val labelPressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val pctTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF8FAFC.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 14f * density
        isFakeBoldText = true
    }
    private val dividerOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        strokeWidth = 3f * density
    }
    private val dividerCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF59E0B.toInt()
        strokeWidth = 3f * density
    }
    private val knobFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0F172A.toInt()
        style = Paint.Style.FILL
    }
    private val knobStrokeOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val knobStrokeCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF59E0B.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val dividerTagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE2E8F0.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 11f * density
        isFakeBoldText = true
    }

    init {
        isHapticFeedbackEnabled = false
        isSoundEffectsEnabled = false
        isFocusable = false
        isClickable = false
        updatePctLabels()
    }

    fun getSplitsCopy(): FloatArray = splits.copyOf()

    fun setSplits(s0: Float, s1: Float, s2: Float) {
        if (isValidSplits(s0, s1, s2)) {
            splits[0] = s0
            splits[1] = s1
            splits[2] = s2
            updatePctLabels()
            invalidate()
        }
    }

    fun resetSplitsToDefault() {
        splits[0] = 0.25f
        splits[1] = 0.50f
        splits[2] = 0.75f
        updatePctLabels()
        invalidate()
    }

    private fun isValidSplits(s0: Float, s1: Float, s2: Float): Boolean {
        return s0 >= MIN_OUTER_WIDTH - 1e-4f &&
            (s1 - s0) >= MIN_INNER_WIDTH - 1e-4f &&
            (s2 - s1) >= MIN_INNER_WIDTH - 1e-4f &&
            (1f - s2) >= MIN_OUTER_WIDTH - 1e-4f
    }

    private fun updatePctLabels() {
        val w0 = splits[0] * 100f
        val w1 = (splits[1] - splits[0]) * 100f
        val w2 = (splits[2] - splits[1]) * 100f
        val w3 = (1f - splits[2]) * 100f
        pctLabels[0] = formatPct(w0)
        pctLabels[1] = formatPct(w1)
        pctLabels[2] = formatPct(w2)
        pctLabels[3] = formatPct(w3)
    }

    private fun formatPct(v: Float): String {
        val tenths = (v * 10f).roundToInt()
        return "${tenths / 10}.${tenths % 10}%"
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return

        // Scale key label size nicely to viewport height
        val labelSize = (h * 0.14f).coerceIn(28f * density, 60f * density)
        labelIdlePaint.textSize = labelSize
        labelPressedPaint.textSize = labelSize

        // Android restricts system gesture exclusion to 200dp vertical height per edge.
        // Prioritize the middle-lower 200dp vertical zone where fingers strike in 4K play.
        val edgeWidthPx = (48f * density).roundToInt().coerceAtMost(w / 4)
        val maxExcludeHeightPx = min(h, (200f * density).roundToInt())
        val excludeTop = ((h - maxExcludeHeightPx) * 0.65f).roundToInt().coerceAtLeast(0)
        val excludeBottom = (excludeTop + maxExcludeHeightPx).coerceAtMost(h)

        leftExclusionRect.set(0, excludeTop, edgeWidthPx, excludeBottom)
        rightExclusionRect.set(w - edgeWidthPx, excludeTop, w, excludeBottom)
        ViewCompat.setSystemGestureExclusionRects(this, exclusionRects)
    }

    // -------------------------------------------------------------------------
    // Touch Handling (Unbuffered, Zero-GC, Raw Edge Coordinate Mapping)
    // -------------------------------------------------------------------------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked

        // Bypass VSync frame batching immediately for touchscreen input
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            if ((event.source and InputDevice.SOURCE_TOUCHSCREEN) != 0) {
                requestUnbufferedDispatch(event)
            }
        }

        if (editMode) {
            return handleEditTouch(event, action)
        }
        return handleGameTouch(event, action)
    }

    private fun handleGameTouch(event: MotionEvent, action: Int): Boolean {
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                if (pid in 0 until MAX_POINTERS) {
                    val prevKey = pointerToKey[pid]
                    if (prevKey != -1) {
                        releaseKeyRef(prevKey)
                    }
                    val key = mapXToKey(event.getX(idx))
                    pointerToKey[pid] = key
                    pressKeyRef(key)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                if (pid in 0 until MAX_POINTERS) {
                    val key = pointerToKey[pid]
                    if (key != -1) {
                        pointerToKey[pid] = -1
                        releaseKeyRef(key)
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseAllActiveTouches(notifyServer = true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                // Keep each finger locked to its initial touch-down lane to prevent LN drops
                return true
            }
        }
        return true
    }

    private fun mapXToKey(x: Float): Int {
        val w = width
        if (w <= 0) return 0
        // Strict [0, width] clamping: x <= 0 always maps to D(0), x >= width always maps to K(3)
        val nx = when {
            x <= 0f -> 0f
            x >= w -> 1f
            else -> x / w.toFloat()
        }
        return when {
            nx < splits[0] -> 0
            nx < splits[1] -> 1
            nx < splits[2] -> 2
            else -> 3
        }
    }

    private fun pressKeyRef(key: Int) {
        val count = keyTouchCounts[key] + 1
        keyTouchCounts[key] = count
        if (count == 1) {
            // CRITICAL: Send network packet FIRST, then trigger lightweight UI redraw
            onKeyStateChanged?.invoke(key, true)
            invalidateLane(key)
        }
    }

    private fun releaseKeyRef(key: Int) {
        val cur = keyTouchCounts[key]
        if (cur <= 0) return
        val next = cur - 1
        keyTouchCounts[key] = next
        if (next == 0) {
            onKeyStateChanged?.invoke(key, false)
            invalidateLane(key)
        }
    }

    private fun invalidateLane(key: Int) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            invalidate()
            return
        }
        val left = (laneStartRatio(key) * w).toInt()
        val right = (laneEndRatio(key) * w).toInt() + 1
        @Suppress("DEPRECATION")
        invalidate(left, 0, right, h)
    }

    fun releaseAllActiveTouches(notifyServer: Boolean) {
        var anyHeld = false
        for (i in 0 until MAX_POINTERS) {
            pointerToKey[i] = -1
        }
        for (k in 0 until 4) {
            if (keyTouchCounts[k] > 0) {
                anyHeld = true
                keyTouchCounts[k] = 0
            }
        }
        if (notifyServer) {
            onReleaseAllRequested?.invoke()
        }
        if (anyHeld) {
            invalidate()
        }
    }

    // -------------------------------------------------------------------------
    // Edit Mode Divider Dragging (D/K min 5%, F/J min 10%)
    // -------------------------------------------------------------------------

    private fun handleEditTouch(event: MotionEvent, action: Int): Boolean {
        val w = width
        if (w <= 0) return true

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.x
                val hitRadiusPx = 30f * density
                var bestDiv = -1
                var bestDist = Float.MAX_VALUE
                for (d in 0 until 3) {
                    val divX = splits[d] * w
                    val dist = abs(x - divX)
                    if (dist <= hitRadiusPx && dist < bestDist) {
                        bestDist = dist
                        bestDiv = d
                    }
                }
                if (bestDiv != -1) {
                    draggingDivider = bestDiv
                    draggingPointerId = event.getPointerId(0)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (draggingDivider == -1) return true
                val idx = event.findPointerIndex(draggingPointerId)
                if (idx < 0) return true
                var nx = (event.getX(idx) / w.toFloat()).coerceIn(0f, 1f)

                when (draggingDivider) {
                    0 -> {
                        val minB = MIN_OUTER_WIDTH
                        val maxB = splits[1] - MIN_INNER_WIDTH
                        nx = nx.coerceIn(minB, maxB)
                    }
                    1 -> {
                        val minB = splits[0] + MIN_INNER_WIDTH
                        val maxB = splits[2] - MIN_INNER_WIDTH
                        nx = nx.coerceIn(minB, maxB)
                        if (abs(nx - 0.5f) < CENTER_SNAP_EPS && 0.5f in minB..maxB) {
                            nx = 0.5f
                        }
                    }
                    2 -> {
                        val minB = splits[1] + MIN_INNER_WIDTH
                        val maxB = 1f - MIN_OUTER_WIDTH
                        nx = nx.coerceIn(minB, maxB)
                    }
                }

                splits[draggingDivider] = nx
                updatePctLabels()
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingDivider != -1) {
                    draggingDivider = -1
                    draggingPointerId = -1
                    invalidate()
                }
                return true
            }
        }
        return true
    }

    // -------------------------------------------------------------------------
    // Zero-Allocation Canvas Rendering
    // -------------------------------------------------------------------------

    private fun laneStartRatio(k: Int): Float = if (k == 0) 0f else splits[k - 1]
    private fun laneEndRatio(k: Int): Float = if (k == 3) 1f else splits[k]

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val stripIdleH = 5f * density
        val stripPressedH = 9f * density
        val centerY = h * 0.52f

        for (k in 0 until 4) {
            val l = laneStartRatio(k) * w
            val r = laneEndRatio(k) * w
            val pressed = !editMode && keyTouchCounts[k] > 0
            val isOuter = (k == 0 || k == 3)

            // Lane background (zero-transition instant color switch)
            val bgPaint = when {
                pressed && isOuter -> outerPressedPaint
                pressed -> innerPressedPaint
                isOuter -> outerIdlePaint
                else -> innerIdlePaint
            }
            canvas.drawRect(l, 0f, r, h, bgPaint)

            // Top & bottom accent bars
            val accentPaint = if (isOuter) outerAccentPaint else innerAccentPaint
            accentPaint.alpha = if (pressed) 255 else 60
            val stripH = if (pressed) stripPressedH else stripIdleH
            canvas.drawRect(l, 0f, r, stripH, accentPaint)
            canvas.drawRect(l, h - stripH, r, h, accentPaint)

            // Subtle divider line on right edge of lanes 0..2
            if (k < 3) {
                canvas.drawLine(r, 0f, r, h, laneBorderPaint)
            }

            // Key label
            val cx = (l + r) * 0.5f
            val lblPaint = if (pressed) labelPressedPaint else labelIdlePaint
            canvas.drawText(keyLabels[k], cx, centerY, lblPaint)

            // Live width percentage in Edit Mode
            if (editMode) {
                canvas.drawText(pctLabels[k], cx, centerY + 34f * density, pctTextPaint)
            }
        }

        // Draggable divider handles (Edit Mode only)
        if (editMode) {
            val knobW = 24f * density
            val knobH = 58f * density
            val knobRadius = 12f * density
            val knobTop = (h - knobH) * 0.5f
            val knobBottom = knobTop + knobH

            for (d in 0 until 3) {
                val x = splits[d] * w
                val isCenter = (d == 1)
                val linePaint = if (isCenter) dividerCenterPaint else dividerOuterPaint
                val strokePaint = if (isCenter) knobStrokeCenterPaint else knobStrokeOuterPaint
                val scale = if (draggingDivider == d) 1.12f else 1f
                val hw = knobW * 0.5f * scale

                canvas.drawLine(x, 0f, x, h, linePaint)
                canvas.drawRoundRect(
                    x - hw,
                    knobTop,
                    x + hw,
                    knobBottom,
                    knobRadius,
                    knobRadius,
                    knobFillPaint
                )
                canvas.drawRoundRect(
                    x - hw,
                    knobTop,
                    x + hw,
                    knobBottom,
                    knobRadius,
                    knobRadius,
                    strokePaint
                )
                canvas.drawText(dividerLabels[d], x, h - 18f * density, dividerTagPaint)
            }
        }
    }

    companion object {
        private const val MAX_POINTERS = 64
        const val MIN_OUTER_WIDTH = 0.05f   // D and K minimum width: 5%
        const val MIN_INNER_WIDTH = 0.10f   // F and J minimum width: 10%
        private const val CENTER_SNAP_EPS = 0.008f
    }
}
