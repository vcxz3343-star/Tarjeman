package com.tarjeman.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.TextView

/**
 * Movie-style subtitle text: white letters with a black outline and soft shadow,
 * no background box, so it reads on any video without covering it.
 */
class CaptionTextView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TextView(context, attrs) {

    private var drawingOutline = false

    init {
        setTextColor(Color.WHITE)
        setShadowLayer(6f, 0f, 2f, Color.argb(160, 0, 0, 0))
        paint.isAntiAlias = true
    }

    override fun invalidate() {
        if (!drawingOutline) super.invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        drawingOutline = true
        val p = paint
        // 1) black outline
        p.style = Paint.Style.STROKE
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = textSize * 0.14f
        setTextColor(Color.BLACK)
        super.onDraw(canvas)
        // 2) white fill on top
        p.style = Paint.Style.FILL
        p.strokeWidth = 0f
        setTextColor(Color.WHITE)
        super.onDraw(canvas)
        drawingOutline = false
    }
}
