package com.vltv.play

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.app.Activity
import android.util.TypedValue
import androidx.cardview.widget.CardView
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * TvListaLg — a lista de categorias (à esquerda) das telas de Filmes, Séries e TV ao vivo da TV,
 * com as mesmas cores, medidas e foco do app da LG/Samsung (.painel e .lista li do style.css):
 *
 *  - painel: fundo #141416, borda de 3 px #2E2E34 (vira #FF4B55 quando o foco está na lista), cantos de 18 px;
 *  - item: 84 px de altura, 6 px de espaço, texto de 27 px, cantos de 12 px, borda de 3 px;
 *  - item com foco: fundo vermelho #E50914 com borda branca;
 *  - categoria aberta (sem foco): fundo #1F1F23, borda #2E2E34 e faixa clara #FF4B55 de 8 px na esquerda.
 *
 * As medidas da LG são de uma tela 1920x1080; aqui tudo é proporcional à altura real da tela.
 */
object TvListaLg {

    private const val COR_PAINEL = 0xFF141416.toInt()
    private const val COR_PAINEL_2 = 0xFF1F1F23.toInt()
    private const val COR_BORDA = 0xFF2E2E34.toInt()
    private const val COR_DESTAQUE = 0xFFE50914.toInt()
    private const val COR_DESTAQUE_CLARO = 0xFFFF4B55.toInt()
    private const val COR_TEXTO = 0xFFF5F5F7.toInt()
    private const val TAG_PAINEL = "tv_lista_lg_painel"
    private const val COR_OK = 0xFF5BE3A4.toInt()
    private const val COR_SUAVE = 0xFF9C9CA8.toInt()

    private fun esc(v: View) = v.resources.displayMetrics.heightPixels / 1080f
    private fun px(v: View, n: Float) = (n * esc(v)).roundToInt()

    private fun caixa(cor: Int, raio: Float, borda: Float, corBorda: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(cor)
            cornerRadius = raio
            if (borda > 0f) setStroke(max(1, borda.roundToInt()), corBorda)
        }

    /** Painel da lista (o RecyclerView de categorias). larguraLg = largura na LG (380); null = não mexe na largura. */
    fun painel(rv: View, larguraLg: Float?) {
        val s = esc(rv)
        if (larguraLg != null) {
            val p = rv.layoutParams
            if (p != null) { p.width = px(rv, larguraLg); rv.layoutParams = p }
        }
        rv.setPadding(px(rv, 20f), px(rv, 24f), px(rv, 20f), px(rv, 24f))
        (rv as? ViewGroup)?.clipToPadding = false
        rv.background = caixa(COR_PAINEL, 18f * s, 3f * s, COR_BORDA)

        // A borda do painel fica clara enquanto o foco estiver dentro da lista (.painel.ativo da LG).
        if (rv.getTag(R.id.rvCategories) == TAG_PAINEL) return
        rv.setTag(R.id.rvCategories, TAG_PAINEL)
        rv.viewTreeObserver.addOnGlobalFocusChangeListener { _, novo ->
            var dentro = false
            var v: View? = novo
            while (v != null) { if (v === rv) { dentro = true; break }; v = v.parent as? View }
            rv.background = caixa(COR_PAINEL, 18f * s, 3f * s, if (dentro) COR_DESTAQUE_CLARO else COR_BORDA)
        }
    }

    /** Aplica a aparência de um item da lista. itemView é a linha inteira; nome é o texto dela. */
    fun item(itemView: View, nome: TextView, selecionado: Boolean, focado: Boolean, corFaixa: Int = COR_DESTAQUE_CLARO) {
        val s = esc(itemView)
        val raio = 12f * s
        val borda = 3f * s

        // Medidas da linha
        (itemView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.height = px(itemView, 84f)
            lp.setMargins(0, 0, 0, px(itemView, 6f))
            itemView.layoutParams = lp
        }
        itemView.setPadding(px(itemView, 16f), 0, px(itemView, 16f), 0)
        nome.setTextSize(TypedValue.COMPLEX_UNIT_PX, 27f * s)
        nome.gravity = Gravity.CENTER_VERTICAL or Gravity.START
        nome.maxLines = 1
        nome.ellipsize = android.text.TextUtils.TruncateAt.END
        nome.setTypeface(null, android.graphics.Typeface.NORMAL)
        nome.setTextColor(if (focado || selecionado) Color.WHITE else COR_TEXTO)

        val fundo: Drawable = when {
            focado -> caixa(COR_DESTAQUE, raio, borda, Color.WHITE)
            selecionado -> LayerDrawable(arrayOf<Drawable>(
                caixa(corFaixa, raio, 0f, 0),
                caixa(COR_PAINEL_2, raio * 0.6f, borda, COR_BORDA)
            )).also { it.setLayerInset(1, (8f * s).roundToInt(), 0, 0, 0) }
            else -> ColorDrawable(Color.TRANSPARENT)
        }
        itemView.background = fundo
    }

    /** Fundo das telas da TV: o mesmo da LG (escuro com brilho vermelho no canto e azul discreto embaixo). */
    fun fundo(activity: Activity, idRaiz: Int) {
        activity.findViewById<View>(idRaiz)?.setBackgroundResource(R.drawable.bg_tv_home_lg)
    }

    /**
     * Capa da grade de Filmes/Séries, igual à LG (.celula/.capa): só a capa, SEM nome nem logo por cima
     * (a logo já vem na própria capa), 206x296 proporcional, cantos de 12 px, 6 por linha.
     * Foco: borda branca de 4 px com anel vermelho claro por dentro, sem aumentar o cartão.
     */
    fun celulaCapa(card: View, rv: View, colunas: Int = 6) {
        val s = esc(card)
        val m = px(card, 7f)
        val util = (rv.width - rv.paddingLeft - rv.paddingRight).takeIf { it > 0 } ?: px(card, 1330f)
        val w = max(px(card, 60f), util / colunas - 2 * m)
        val h = (w * 296f / 206f).roundToInt()
        (card.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.width = w
            lp.height = h
            lp.setMargins(m, m, m, m)
            card.layoutParams = lp
        }
        (card as? CardView)?.apply {
            radius = 12f * s
            setCardBackgroundColor(COR_PAINEL_2)
            cardElevation = 0f
            maxCardElevation = 0f
        }
        // Tira do cartão tudo o que a LG não mostra (nome, logo, degradê e ícone de download).
        for (id in intArrayOf(R.id.vGradBottom, R.id.imgLogo, R.id.tvName, R.id.imgDownload)) {
            val v = card.findViewById<View>(id) ?: continue
            (v.parent as? ViewGroup)?.removeView(v)
        }
        card.findViewById<View>(R.id.viewFocusBorder)?.background = LayerDrawable(arrayOf<Drawable>(
            caixa(Color.TRANSPARENT, 12f * s, 4f * s, Color.WHITE),
            caixa(Color.TRANSPARENT, 8f * s, 4f * s, 0x8CFF4B55.toInt())
        )).also { val i = (4f * s).roundToInt(); it.setLayerInset(1, i, i, i, i) }
    }

    fun focoCapa(card: View, focado: Boolean) {
        card.findViewById<View>(R.id.viewFocusBorder)?.visibility = if (focado) View.VISIBLE else View.INVISIBLE
    }

    /** Linha de canal da TV ao vivo, igual à da LG: logo 64x48, só o nome (27 px) e a estrela no fim; o canal tocando tem faixa verde. */
    fun canal(
        itemView: View, nome: TextView, agora: TextView?, proximo: TextView?,
        logo: android.widget.ImageView, estrela: android.widget.ImageView,
        selecionado: Boolean, focado: Boolean
    ) {
        val s = esc(itemView)
        item(itemView, nome, selecionado, focado, COR_OK)
        agora?.visibility = View.GONE
        proximo?.visibility = View.GONE
        (logo.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.width = px(itemView, 64f)
            lp.height = px(itemView, 48f)
            lp.setMargins(0, 0, px(itemView, 18f), 0)
            logo.layoutParams = lp
        }
        logo.setPadding(0, 0, 0, 0)
        logo.background = null
        logo.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        (nome.parent as? View)?.let { col ->
            (col.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp -> lp.marginStart = 0; col.layoutParams = lp }
        }
        // Estrela no fim da linha (como na LG), 44 px.
        val raiz = itemView as? ViewGroup
        if (raiz != null && raiz.indexOfChild(estrela) != raiz.childCount - 1) {
            raiz.removeView(estrela)
            raiz.addView(estrela)
        }
        (estrela.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.width = px(itemView, 44f)
            lp.height = px(itemView, 44f)
            lp.setMargins(px(itemView, 10f), 0, 0, 0)
            estrela.layoutParams = lp
        }
        val p5 = px(itemView, 5f)
        estrela.setPadding(p5, p5, p5, p5)
        estrela.background = null
    }

    /**
     * Tela de TV ao vivo igual à da LG (1800x960 numa tela 1920x1080): categorias 380, canais 420,
     * 30 de espaço entre as colunas, mini tela de 940x529 e a programação embaixo.
     * Precisa rodar ANTES de montar os ConstraintSets (mini x expandido).
     */
    fun telaAoVivo(a: Activity) {
        val raiz = a.findViewById<View>(R.id.root) ?: return
        val s = esc(raiz)
        raiz.setBackgroundResource(R.drawable.bg_tv_home_lg)
        fun margens(id: Int, ini: Float, topo: Float, fim: Float, base: Float) {
            val v = a.findViewById<View>(id) ?: return
            (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                it.setMargins(px(raiz, ini), px(raiz, topo), px(raiz, fim), px(raiz, base))
                v.layoutParams = it
            }
        }
        val categorias = a.findViewById<View>(R.id.sidebarCategories)
        val canais = a.findViewById<View>(R.id.columnChannels)
        val mini = a.findViewById<View>(R.id.playerCard)
        margens(R.id.sidebarCategories, 60f, 60f, 0f, 60f)
        margens(R.id.columnChannels, 30f, 60f, 0f, 60f)
        margens(R.id.playerCard, 30f, 60f, 60f, 0f)
        margens(R.id.epgContainer, 0f, 30f, 0f, 60f)
        if (categorias != null) painel(categorias, 380f)
        if (canais != null) painel(canais, 420f)
        mini?.let { m -> val lp = m.layoutParams; lp.height = px(raiz, 529f); m.layoutParams = lp }

        // Títulos dos painéis: "Categorias" / "Canais", 32 px, cinza suave, sem barrinha nem linha.
        (categorias as? ViewGroup)?.let { col ->
            val linha = col.getChildAt(0) as? ViewGroup
            (linha?.getChildAt(0))?.visibility = View.GONE
            (linha?.getChildAt(1) as? TextView)?.let { t ->
                t.text = "Categorias"
                estiloTituloPainel(t, s)
            }
            linha?.setPadding(px(raiz, 12f), 0, px(raiz, 12f), 0)
            col.getChildAt(1)?.visibility = View.GONE
        }
        (canais as? ViewGroup)?.let { col ->
            val linha = col.getChildAt(0) as? ViewGroup
            (linha?.getChildAt(0))?.visibility = View.GONE
            linha?.setPadding(px(raiz, 12f), 0, px(raiz, 12f), 0)
        }
        a.findViewById<TextView>(R.id.tvCategoryTitle)?.let { estiloTituloPainel(it, s) }
    }

    private fun estiloTituloPainel(t: TextView, s: Float) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 32f * s)
        t.setTextColor(COR_SUAVE)
        t.setTypeface(null, android.graphics.Typeface.BOLD)
        t.letterSpacing = 0f
        t.maxLines = 1
        t.ellipsize = android.text.TextUtils.TruncateAt.END
    }
}
