package com.photosphere360.viewer.viewer

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

class PhotoSphereGLSurfaceView(
    context: Context,
    file: File,
    onSingleTap: () -> Unit,
    onLoadProgress: (loaded: Int, total: Int) -> Unit,
    onLoadError: (String) -> Unit
) : GLSurfaceView(context) {

    private val renderer: TiledSphereRenderer
    private val gestureDetector: GestureDetector
    private val scaleDetector: ScaleGestureDetector
    private val flingScroller = OverScroller(context)

    private var zoomAnimator: ValueAnimator? = null
    private var lastFlingX = 0
    private var lastFlingY = 0
    private var isFlinging = false

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)

        renderer = TiledSphereRenderer(
            file = file,
            glView = this,
            onLoadProgress = onLoadProgress,
            onLoadError = onLoadError
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY

        scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val factor = detector.scaleFactor
                    if (factor > 0f && !factor.isNaN()) {
                        renderer.fovDeg = (renderer.fovDeg / factor).coerceIn(
                            TiledSphereRenderer.MIN_FOV,
                            TiledSphereRenderer.MAX_FOV
                        )
                        requestRender()
                    }
                    return true
                }
            }
        )

        gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    stopFling()
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (scaleDetector.isInProgress) return false
                    applyPanDelta(distanceX, distanceY)
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    if (scaleDetector.isInProgress) return false
                    lastFlingX = 0
                    lastFlingY = 0
                    isFlinging = true
                    flingScroller.fling(
                        0, 0,
                        velocityX.roundToInt(), velocityY.roundToInt(),
                        Int.MIN_VALUE, Int.MAX_VALUE,
                        Int.MIN_VALUE, Int.MAX_VALUE
                    )
                    postOnAnimation(flingRunnable)
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    resetZoomAnimated()
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    onSingleTap()
                    return true
                }
            }
        )
    }

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (!isFlinging || flingScroller.isFinished || !flingScroller.computeScrollOffset()) {
                isFlinging = false
                return
            }
            val curX = flingScroller.currX
            val curY = flingScroller.currY
            val dx = (lastFlingX - curX).toFloat()
            val dy = (lastFlingY - curY).toFloat()
            lastFlingX = curX
            lastFlingY = curY
            applyPanDelta(dx, dy)
            postOnAnimation(this)
        }
    }

    private fun applyPanDelta(distanceX: Float, distanceY: Float) {
        val h = max(1, height).toFloat()
        val degPerPixel = renderer.fovDeg / h
        renderer.yawDeg += distanceX * degPerPixel
        renderer.pitchDeg = (renderer.pitchDeg - distanceY * degPerPixel).coerceIn(-89f, 89f)
        requestRender()
    }

    private fun stopFling() {
        isFlinging = false
        flingScroller.forceFinished(true)
        removeCallbacks(flingRunnable)
    }

    private fun resetZoomAnimated() {
        zoomAnimator?.cancel()
        val startFov = renderer.fovDeg
        val targetFov = TiledSphereRenderer.DEFAULT_FOV
        zoomAnimator = ValueAnimator.ofFloat(startFov, targetFov).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                renderer.fovDeg = anim.animatedValue as Float
                requestRender()
            }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        var handled = scaleDetector.onTouchEvent(event)
        handled = gestureDetector.onTouchEvent(event) || handled
        return handled || super.onTouchEvent(event)
    }

    fun release() {
        stopFling()
        zoomAnimator?.cancel()
        renderer.destroy()
    }
}
