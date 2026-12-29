// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.File

internal object NativeScreen {
    init { System.loadLibrary("origin_display") }
    external fun attach(path: String, surface: Surface): Boolean
    external fun detach()
    external fun frames(): Long
}

internal data class Point(val id: Int, val x: Float, val y: Float)

internal fun touchLine(action: Int, index: Int, points: List<Point>): String? {
    if (action !in setOf(0, 1, 2, 3, 5, 6) || index !in points.indices || points.size > 10) return null
    if (points.any { !it.x.isFinite() || !it.y.isFinite() }) return null
    return buildString {
        append("touch $action $index ${points.size}")
        for (p in points) {
            append(" ${p.id} ${p.x.coerceIn(0f, 1f)} ${p.y.coerceIn(0f, 1f)}")
        }
    }
}

/** Surface bounds match the guest aspect ratio. Wayland expects normalized coordinates. */
internal class GuestScreen(context: Context, private val fb: File, private val model: GuestModel) :
    SurfaceView(context), SurfaceHolder.Callback {
    private var attached = false
    private val connect = object : Runnable {
        override fun run() {
            if (!holder.surface.isValid) return
            if (!attached && fb.isFile) attached = NativeScreen.attach(fb.path, holder.surface)
            if (attached && NativeScreen.frames() > 0) model.drewFrame()
            else postDelayed(this, 300)
        }
    }
    init { holder.addCallback(this) }

    override fun surfaceCreated(owner: SurfaceHolder) { post(connect) }
    override fun surfaceChanged(owner: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(owner: SurfaceHolder) {
        removeCallbacks(connect)
        if (attached) {
            NativeScreen.detach()
            attached = false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!attached || width < 1 || height < 1) return false
        val points = List(event.pointerCount) { i ->
            Point(event.getPointerId(i), event.getX(i) / width, event.getY(i) / height)
        }
        touchLine(event.actionMasked, event.actionIndex, points)?.let(model::sendTouch)
        return true
    }
}
