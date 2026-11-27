package dev.serena.vault.ui.shimmer

import android.animation.Animator
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import dev.serena.vault.R

/**
 * A skeleton placeholder with a soft moving highlight - the YouTube/Instagram
 * style "loading" feel.  Each instance is one block (a cover, a text line…);
 * layout them exactly where the real content will sit so nothing jumps when
 * data arrives.
 */
class ShimmerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val base: Int
    private val highlight: Int
    private var sweep = 0f

    private val animation: AnimatorSet by lazy {
        val move =
            ValueAnimator.ofFloat(0f, 1.6f).apply {
                duration = 1400
                repeatCount = ValueAnimator.INFINITE
                interpolator = DecelerateInterpolator()
                addUpdateListener { sweep = it.animatedValue as Float }
            }
        AnimatorSet().apply {
            playTogether(move)
            addListener(
                object : Animator.AnimatorListener {
                    override fun onAnimationStart(animation: Animator) {
                        visibility = VISIBLE
                    }

                    override fun onAnimationEnd(animation: Animator) = Unit
                    override fun onAnimationCancel(animation: Animator) {
                        visibility = GONE
                    }

                    override fun onAnimationRepeat(animation: Animator) = Unit
                }
            )
        }
    }

    init {
        // day/night aware via values / values-night color resources
        base = context.getColor(R.color.vault_shimmer)
        highlight = context.getColor(R.color.vault_shimmer_hi)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        paint.shader =
            LinearGradient(
                (sweep - 1f) * width, 0f,
                sweep * width, height.toFloat(),
                intArrayOf(base, highlight, base),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
    }

    private var radiusPx: Float = 0f

    /** Rounded corners for cover-shaped skeletons (else sharp text lines). */
    fun setRadiusDp(dp: Float) {
        radiusPx = dp * resources.displayMetrics.density
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animation.isRunning) animation.start()
    }

    override fun onDetachedFromWindow() {
        if (animation.isRunning) animation.cancel()
        super.onDetachedFromWindow()
    }
}
