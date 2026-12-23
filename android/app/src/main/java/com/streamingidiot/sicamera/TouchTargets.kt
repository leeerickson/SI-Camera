package com.streamingidiot.sicamera

import android.graphics.Rect
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup

/**
 * Bigger tap areas without bigger buttons: each small control answers to touches in a box of
 * at least [minDp] around it (Android's 48 dp guideline), as long as the touch lands on its
 * parent strip and not on another control. Recomputed whenever the strip is laid out.
 */
object TouchTargets {
    fun install(parent: ViewGroup, minDp: Int = 48, views: () -> List<View>) {
        val px = (minDp * parent.resources.displayMetrics.density).toInt()
        parent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            parent.post { parent.touchDelegate = Composite(parent, views().filter { it.isShown }.map { v -> delegateFor(parent, v, px) }) }
        }
    }

    private fun delegateFor(parent: ViewGroup, v: View, min: Int): TouchDelegate {
        val r = Rect()
        v.getHitRect(r)
        // getHitRect is in the view's own parent's coordinates: walk up to [parent].
        var p = v.parent
        while (p is View && p !== parent) { r.offset(p.left, p.top); p = p.parent }
        val growX = ((min - r.width()) / 2).coerceAtLeast(0)
        val growY = ((min - r.height()) / 2).coerceAtLeast(0)
        r.inset(-growX, -growY)
        r.intersect(0, 0, parent.width, parent.height)
        return TouchDelegate(r, v)
    }

    /** Several delegates on one parent: the first whose box holds the touch takes the gesture. */
    private class Composite(parent: View, private val list: List<TouchDelegate>) : TouchDelegate(Rect(), parent) {
        private var active: TouchDelegate? = null
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                active = list.firstOrNull { d -> val e = MotionEvent.obtain(event); val hit = d.onTouchEvent(e); e.recycle(); hit }
                return active != null
            }
            val d = active ?: return false
            val handled = d.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) active = null
            return handled
        }
    }
}
