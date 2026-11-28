package com.tarjeman.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.TextView

/**
 * Movie-style subtitle text: coloured letters with an outline and soft shadow.
 * Fill and outline colours are configurable from the settings.
 */
class CaptionTextView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TextView(context, attrs) {

    var fillColor: Int = Color.WHITE
        set(v) { field = v; super.setTextColor(v); invalidate() }

    /** null = no outline */
    var outlineColor: Int? = Color.BLACK
        set(v) {
            field = v
            if (v == null) setShadowLayer(0f, 0f, 0f, 0)
            else setShadowLayer(6f, 0f, 2f, Color.argb(150, 0, 0, 0))
            invalidate()
        }

    private var drawingOutline = false

    init {
        super.setTextColor(fillColor)
        setShadowLayer(6f, 0f, 2f, Color.argb(150, 0, 0, 0))
        paint.isAntiAlias = true
    }

    override fun invalidate() {
        if (!drawingOutline) super.invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val outline = outlineColor
        if (outline == null) {
            super.onDraw(canvas)
            return
        }
        drawingOutline = true
        val p = paint
        p.style = Paint.Style.STROKE
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = textSize * 0.14f
        super.setTextColor(outline)
        super.onDraw(canvas)
        p.style = Paint.Style.FILL
        p.strokeWidth = 0f
        super.setTextColor(fillColor)
        super.onDraw(canvas)
        drawingOutline = false
    }
}
