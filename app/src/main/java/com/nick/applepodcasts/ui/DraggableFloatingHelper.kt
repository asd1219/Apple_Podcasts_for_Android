package com.nick.applepodcasts.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Makes a floating control pill draggable within safe screen bounds, snaps
 * it to the nearest horizontal edge on release, and remembers its position.
 */
class DraggableFloatingHelper(
    private val targetView: View,
    private val onClick: () -> Unit
) {

    private val prefs = targetView.context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val touchSlop = ViewConfiguration.get(targetView.context).scaledTouchSlop
    private val edgeMarginPx = dpToPx(12)
    private val initialEndMarginPx = dpToPx(16)
    private val initialBottomMarginPx = dpToPx(92)

    private var safeTop = 0
    private var safeBottom = 0
    private var safeLeft = 0
    private var safeRight = 0

    private var hasCustomPosition = false
    private var snappedToEnd = true
    private var savedYRatio = 0.8f

    private var downRawX = 0f
    private var downRawY = 0f
    private var startViewX = 0f
    private var startViewY = 0f
    private var isDragging = false

    private val layoutChangeListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (hasCustomPosition && !isDragging) {
            clampAndSnap(animate = false)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        restoreSavedPosition()
        targetView.addOnLayoutChangeListener(layoutChangeListener)
        (targetView.parent as? ViewGroup)?.addOnLayoutChangeListener(layoutChangeListener)

        targetView.setOnClickListener { onClick() }
        targetView.setOnTouchListener { view, event ->
            val parent = view.parent as? ViewGroup ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startViewX = view.x
                    startViewY = view.y
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                        hasCustomPosition = true
                    }
                    if (isDragging) {
                        val bounds = computeBounds(parent, view)
                        if (bounds != null) {
                            view.x = (startViewX + dx).coerceIn(bounds.minX, bounds.maxX)
                            view.y = (startViewY + dy).coerceIn(bounds.minY, bounds.maxY)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        view.performClick()
                    } else {
                        snapToNearestEdge(parent, view, animate = true)
                    }
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        snapToNearestEdge(parent, view, animate = true)
                    }
                    isDragging = false
                    true
                }

                else -> false
            }
        }
    }

    fun detach() {
        targetView.animate().cancel()
        targetView.setOnTouchListener(null)
        targetView.removeOnLayoutChangeListener(layoutChangeListener)
        (targetView.parent as? ViewGroup)?.removeOnLayoutChangeListener(layoutChangeListener)
    }

    fun updateSafeInsets(top: Int, bottom: Int, left: Int, right: Int) {
        safeTop = top
        safeBottom = bottom
        safeLeft = left
        safeRight = right

        if (!hasCustomPosition) {
            val lp = targetView.layoutParams as? FrameLayout.LayoutParams ?: return
            val targetEnd = initialEndMarginPx + safeRight
            val targetBottom = initialBottomMarginPx + safeBottom
            if (lp.marginEnd != targetEnd || lp.bottomMargin != targetBottom) {
                lp.marginEnd = targetEnd
                lp.bottomMargin = targetBottom
                targetView.layoutParams = lp
            }
        } else {
            clampAndSnap(animate = false)
        }
    }

    private fun snapToNearestEdge(parent: ViewGroup, view: View, animate: Boolean) {
        val bounds = computeBounds(parent, view) ?: return
        val centerX = view.x + view.width / 2f
        snappedToEnd = centerX >= parent.width / 2f
        val targetX = if (snappedToEnd) bounds.maxX else bounds.minX
        val targetY = view.y.coerceIn(bounds.minY, bounds.maxY)
        savePosition(bounds, targetY)

        if (animate) {
            view.animate()
                .x(targetX)
                .y(targetY)
                .setDuration(SNAP_DURATION_MS)
                .start()
        } else {
            view.x = targetX
            view.y = targetY
        }
    }

    private fun clampAndSnap(animate: Boolean) {
        val parent = targetView.parent as? ViewGroup ?: return
        val bounds = computeBounds(parent, targetView) ?: return
        val targetX = if (snappedToEnd) bounds.maxX else bounds.minX
        val desiredY = bounds.minY + (bounds.maxY - bounds.minY) * savedYRatio.coerceIn(0f, 1f)
        val targetY = desiredY.coerceIn(bounds.minY, bounds.maxY)

        if (animate) {
            targetView.animate()
                .x(targetX)
                .y(targetY)
                .setDuration(SNAP_DURATION_MS)
                .start()
        } else {
            targetView.x = targetX
            targetView.y = targetY
        }
    }

    private fun restoreSavedPosition() {
        if (!prefs.getBoolean(KEY_HAS_CUSTOM_POSITION, false)) {
            return
        }
        hasCustomPosition = true
        snappedToEnd = prefs.getBoolean(KEY_SNAPPED_TO_END, true)
        savedYRatio = prefs.getFloat(KEY_Y_RATIO, 0.8f).coerceIn(0f, 1f)
    }

    private fun savePosition(bounds: Bounds, targetY: Float) {
        val spanY = (bounds.maxY - bounds.minY).coerceAtLeast(1f)
        val ratio = ((targetY - bounds.minY) / spanY).coerceIn(0f, 1f)
        savedYRatio = ratio
        prefs.edit()
            .putBoolean(KEY_HAS_CUSTOM_POSITION, true)
            .putBoolean(KEY_SNAPPED_TO_END, snappedToEnd)
            .putFloat(KEY_Y_RATIO, ratio)
            .apply()
    }

    private fun computeBounds(parent: ViewGroup, view: View): Bounds? {
        if (parent.width == 0 || parent.height == 0 || view.width == 0 || view.height == 0) {
            return null
        }
        val minX = (safeLeft + edgeMarginPx).toFloat()
        val maxX = (parent.width - safeRight - edgeMarginPx - view.width)
            .toFloat()
            .coerceAtLeast(minX)
        val minY = (safeTop + edgeMarginPx).toFloat()
        val maxY = (parent.height - safeBottom - edgeMarginPx - view.height)
            .toFloat()
            .coerceAtLeast(minY)
        return Bounds(minX, maxX, minY, maxY)
    }

    private fun dpToPx(dp: Int): Int {
        val density = targetView.resources.displayMetrics.density
        return (dp * density).toInt()
    }

    private data class Bounds(
        val minX: Float,
        val maxX: Float,
        val minY: Float,
        val maxY: Float
    )

    private companion object {
        const val SNAP_DURATION_MS = 180L
        const val PREFS_NAME = "floating_pill_prefs"
        const val KEY_HAS_CUSTOM_POSITION = "has_custom_position"
        const val KEY_SNAPPED_TO_END = "snapped_to_end"
        const val KEY_Y_RATIO = "y_ratio"
    }
}
