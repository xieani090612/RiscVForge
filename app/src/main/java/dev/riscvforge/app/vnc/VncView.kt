package dev.riscvforge.app.vnc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * 把 VNC 帧直接画到 View 上。
 *
 * 用 Bitmap + Canvas 而非 SurfaceView：帧率要求不高（固件画面通常是静态或低频），
 * 这样实现最简单，且能和普通布局自然共存。
 */
class VncView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var hint = "等待画面…"

    /** 接收一帧。pixels 为 ARGB_8888。 */
    fun setFrame(pixels: IntArray, w: Int, h: Int) {
        val bmp = bitmap
        if (bmp == null || bmp.width != w || bmp.height != h) {
            bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } else {
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        }
        hint = ""
        postInvalidateOnAnimation()
    }

    fun showHint(text: String) {
        hint = text
        postInvalidateOnAnimation()
    }

    fun clear() {
        bitmap = null
        hint = "等待画面…"
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap
        if (bmp == null) {
            paint.color = Color.parseColor("#101418")
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            if (hint.isNotEmpty()) {
                paint.color = Color.parseColor("#607080")
                paint.textSize = 32f
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText(hint, width / 2f, height / 2f, paint)
            }
            return
        }
        // 等比缩放居中
        val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val left = (width - dw) / 2f
        val top = (height - dh) / 2f
        canvas.drawBitmap(bmp, null, android.graphics.RectF(left, top, left + dw, top + dh), paint)
    }
}
