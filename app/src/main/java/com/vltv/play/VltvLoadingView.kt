package com.vltv.play

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView
import com.bumptech.glide.Glide

/**
 * Carregando do player (igual ao da LG/Samsung): anel com rastro girando e, quando há,
 * a logo do canal em cima do anel. Substitui o ProgressBar padrão do player de filme,
 * série e canal. O anel só anima enquanto a view está visível (não gasta bateria escondida).
 */
class VltvLoadingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val dp = resources.displayMetrics.density
    private val logo = ImageView(context)
    private val anel = AnelView(context)
    private val texto = TextView(context)
    private var urlLogoAtual: String? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        logo.scaleType = ImageView.ScaleType.FIT_CENTER
        logo.visibility = View.GONE
        logo.alpha = 0.95f
        addView(logo, LayoutParams((130 * dp).toInt(), (64 * dp).toInt()).apply { bottomMargin = (14 * dp).toInt() })
        addView(anel, LayoutParams((44 * dp).toInt(), (44 * dp).toInt()))
        // "Carregando..." embaixo do anel, igual ao da LG/Samsung.
        texto.text = "Carregando..."
        texto.setTextColor(0xC7FFFFFF.toInt())
        texto.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        texto.gravity = Gravity.CENTER
        addView(texto, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = (8 * dp).toInt() })
    }

    /** Mostra a logo do canal em cima do anel. url vazia/nula esconde a logo. */
    fun definirLogo(url: String?, larguraDp: Int = 130, alturaDp: Int = 64) {
        val limpa = url?.trim().orEmpty()
        if (limpa == urlLogoAtual) return
        urlLogoAtual = limpa
        if (limpa.isEmpty()) {
            try { Glide.with(logo).clear(logo) } catch (e: Exception) { /* sem logo */ }
            logo.visibility = View.GONE
            return
        }
        val lp = logo.layoutParams as LayoutParams
        lp.width = (larguraDp * dp).toInt()
        lp.height = (alturaDp * dp).toInt()
        logo.layoutParams = lp
        logo.visibility = View.VISIBLE
        try {
            Glide.with(logo).load(limpa).into(logo)
        } catch (e: Exception) {
            logo.visibility = View.GONE
        }
    }

    /** Muda o texto embaixo do anel. Vazio esconde o texto. */
    fun definirTexto(t: String) {
        texto.text = t
        texto.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Tamanho do anel em dp (o player pequeno de canais usa um anel menor). */
    fun definirTamanhoAnel(tamanhoDp: Int) {
        val lp = anel.layoutParams
        lp.width = (tamanhoDp * dp).toInt()
        lp.height = (tamanhoDp * dp).toInt()
        anel.layoutParams = lp
    }

    private class AnelView(context: Context) : View(context) {
        private val d = resources.displayMetrics.density
        private val espessura = 3.5f * d
        private val trilho = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = espessura
            color = 0x4DFFFFFF
        }
        private val arco = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = espessura
            strokeCap = Paint.Cap.ROUND
        }
        private val area = RectF()
        private var angulo = 0f
        private var animador: ValueAnimator? = null

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val m = espessura / 2f + 1f
            area.set(m, m, w - m, h - m)
            arco.shader = SweepGradient(
                w / 2f, h / 2f,
                intArrayOf(0x002563EB, 0xFF3B82F6.toInt(), 0xFF93C5FD.toInt()),
                floatArrayOf(0f, 0.75f, 1f)
            )
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawOval(area, trilho)
            canvas.save()
            canvas.rotate(angulo, width / 2f, height / 2f)
            canvas.drawArc(area, 0f, 300f, false, arco)
            canvas.restore()
        }

        private fun ligar() {
            if (animador != null) return
            animador = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 900L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { angulo = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        private fun desligar() {
            animador?.cancel()
            animador = null
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isShown) ligar()
        }

        override fun onDetachedFromWindow() {
            desligar()
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == VISIBLE && isAttachedToWindow) ligar() else if (visibility != VISIBLE) desligar()
        }
    }
}
