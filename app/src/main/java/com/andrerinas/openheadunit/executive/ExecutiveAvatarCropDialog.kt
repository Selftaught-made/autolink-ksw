// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * CR7-13: Interactive drag-and-zoom square crop dialog for driver avatars, seeded with the
 * [ExecutivePhotoProcessor.proposeFaceOrCenterCrop] proposal. Supports touch pan, pinch-to-zoom,
 * and `-` / `+` zoom buttons for reliable adjustment on car head units.
 */
internal object ExecutiveAvatarCropDialog {

    fun show(
        context: Context,
        originalBitmap: Bitmap,
        initialCrop: ExecutivePhotoProcessor.CropRect,
        onConfirm: (ExecutivePhotoProcessor.CropRect) -> Unit,
    ): AlertDialog {
        val density = context.resources.displayMetrics.density
        val cropView = AvatarCropView(context, originalBitmap, initialCrop)
        val previewSize = (280 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (16 * density).toInt()
            setPadding(pad, pad, pad, (8 * density).toInt())
        }
        container.addView(cropView, LinearLayout.LayoutParams(previewSize, previewSize))

        val zoomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val topPad = (10 * density).toInt()
            setPadding(0, topPad, 0, 0)
        }
        val zoomOut = Button(context).apply {
            text = "−"
            contentDescription = context.getString(com.andrerinas.openheadunit.R.string.exec_photo_zoom_out)
            setOnClickListener { cropView.adjustZoom(1.15f) }
        }
        val zoomIn = Button(context).apply {
            text = "+"
            contentDescription = context.getString(com.andrerinas.openheadunit.R.string.exec_photo_zoom_in)
            setOnClickListener { cropView.adjustZoom(0.87f) }
        }
        zoomRow.addView(zoomOut)
        zoomRow.addView(zoomIn)
        container.addView(zoomRow)

        return MaterialAlertDialogBuilder(context)
            .setTitle(com.andrerinas.openheadunit.R.string.exec_photo_crop_title)
            .setView(container)
            .setPositiveButton(com.andrerinas.openheadunit.R.string.exec_photo_crop_confirm) { _, _ -> onConfirm(cropView.currentCrop()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private class AvatarCropView(
        context: Context,
        private val bitmap: Bitmap,
        initialCrop: ExecutivePhotoProcessor.CropRect,
    ) : View(context) {

        private var crop = initialCrop.clampedTo(bitmap.width, bitmap.height)
        private var lastTouchX = 0f
        private var lastTouchY = 0f
        private val srcRect = android.graphics.Rect()
        private val dstRect = RectF()
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E3CAA0")
            style = Paint.Style.STROKE
            strokeWidth = 3f * context.resources.displayMetrics.density
        }
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#66000000")
            style = Paint.Style.STROKE
            strokeWidth = 1000f
        }
        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val factor = detector.scaleFactor
                    if (factor > 0.1f && factor.isFinite()) {
                        adjustZoom(1f / factor)
                    }
                    return true
                }
            },
        )

        fun currentCrop(): ExecutivePhotoProcessor.CropRect = crop

        fun adjustZoom(sizeMultiplier: Float) {
            val cx = crop.left + crop.size / 2f
            val cy = crop.top + crop.size / 2f
            val nextSize = crop.size * sizeMultiplier
            crop = ExecutivePhotoProcessor.CropRect(
                left = cx - nextSize / 2f,
                top = cy - nextSize / 2f,
                size = nextSize,
            ).clampedTo(bitmap.width, bitmap.height)
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && width > 0) {
                        val dx = event.x - lastTouchX
                        val dy = event.y - lastTouchY
                        lastTouchX = event.x
                        lastTouchY = event.y
                        val pxPerViewPx = crop.size / width.toFloat()
                        crop = ExecutivePhotoProcessor.CropRect(
                            left = crop.left - dx * pxPerViewPx,
                            top = crop.top - dy * pxPerViewPx,
                            size = crop.size,
                        ).clampedTo(bitmap.width, bitmap.height)
                        invalidate()
                    }
                }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || bitmap.isRecycled) return
            val clamped = crop.clampedTo(bitmap.width, bitmap.height)
            srcRect.set(
                clamped.left.toInt(),
                clamped.top.toInt(),
                (clamped.left + clamped.size).toInt().coerceAtMost(bitmap.width),
                (clamped.top + clamped.size).toInt().coerceAtMost(bitmap.height),
            )
            dstRect.set(0f, 0f, w, h)
            canvas.drawBitmap(bitmap, srcRect, dstRect, null)
            val radius = minOf(w, h) / 2f - borderPaint.strokeWidth
            canvas.drawCircle(w / 2f, h / 2f, radius, borderPaint)
        }
    }
}
