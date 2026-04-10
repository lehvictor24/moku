package com.mokuro.reader.ui.reader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.mokuro.reader.model.TextBlock

/**
 * Transparent overlay that draws OCR block rectangles over the manga image.
 * Blocks are drawn as subtle outlines; tapping a block reveals its fill and
 * fires [onBlockTapped] so the parent can show the dictionary sheet.
 *
 * Coordinate mapping: the overlay is sized to cover the *rendered* image area
 * (not the full view if there is letterboxing). Call [setImageBounds] after
 * the ImageView lays out so coordinates are correct.
 */
class OcrOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class BlockState(val block: TextBlock, var revealed: Boolean = false)

    private var blockStates: List<BlockState> = emptyList()
    private var pageWidth: Float = 1f
    private var pageHeight: Float = 1f

    // Offset and scale for letterboxed image rendering
    private var imgLeft: Float = 0f
    private var imgTop: Float  = 0f
    private var scale: Float   = 1f

    var ocrEnabled: Boolean = true
        set(value) { field = value; invalidate() }

    var onBlockTapped: ((TextBlock) -> Unit)? = null

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 79, 142, 247)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(100, 13, 17, 23)
        style = Paint.Style.FILL
    }

    fun setBlocks(blocks: List<TextBlock>, imgWidth: Int, imgHeight: Int) {
        blockStates = blocks.map { BlockState(it) }
        pageWidth = imgWidth.toFloat()
        pageHeight = imgHeight.toFloat()
        recalcScale()
        invalidate()
    }

    fun clearBlocks() {
        blockStates = emptyList()
        invalidate()
    }

    /**
     * Called by the parent when it knows where the image is rendered within
     * the ImageView (after FIT_CENTER scaling/letterboxing).
     */
    fun setImageBounds(left: Float, top: Float, imgScale: Float) {
        imgLeft = left
        imgTop  = top
        scale   = imgScale
        invalidate()
    }

    private fun recalcScale() {
        if (pageWidth <= 0 || width <= 0) return
        val scaleX = width  / pageWidth
        val scaleY = height / pageHeight
        scale = minOf(scaleX, scaleY)
        val renderedW = pageWidth  * scale
        val renderedH = pageHeight * scale
        imgLeft = (width  - renderedW) / 2f
        imgTop  = (height - renderedH) / 2f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalcScale()
    }

    override fun onDraw(canvas: Canvas) {
        if (!ocrEnabled) return
        for (bs in blockStates) {
            val rect = blockRect(bs.block)
            if (bs.revealed) canvas.drawRect(rect, fillPaint)
            canvas.drawRect(rect, outlinePaint)
        }
    }

    /** Returns the TextBlock under (x,y), or null if none. */
    fun hitTest(x: Float, y: Float): TextBlock? {
        if (!ocrEnabled) return null
        return blockStates.lastOrNull { blockRect(it.block).contains(x, y) }?.block
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // OcrOverlayView doesn't consume touches; parent handles gesture detection.
        // We only flip the revealed state and call the callback.
        return false
    }

    /** Toggle reveal state and call callback; called by parent touch logic. */
    fun tapAt(x: Float, y: Float): Boolean {
        if (!ocrEnabled) return false
        val bs = blockStates.lastOrNull { blockRect(it.block).contains(x, y) } ?: return false
        bs.revealed = !bs.revealed
        invalidate()
        onBlockTapped?.invoke(bs.block)
        return true
    }

    fun hideAllRevealed() {
        blockStates.forEach { it.revealed = false }
        invalidate()
    }

    private fun blockRect(block: TextBlock): RectF {
        val (x1, y1, x2, y2) = block.box
        return RectF(
            imgLeft + x1 * scale,
            imgTop  + y1 * scale,
            imgLeft + x2 * scale,
            imgTop  + y2 * scale
        )
    }
}
