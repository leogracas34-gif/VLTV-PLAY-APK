package com.vltv.play

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.ProgressBar
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.bumptech.glide.Glide
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap
import kotlin.concurrent.thread

/** Aplica o visual da aba "App APK" do painel (/lg/apk-config). */
object ApkVisual : Application.ActivityLifecycleCallbacks {
    private const val URL = "https://api.vltvplay.tech/lg/apk-config"
    private const val TAG_AVISO = "apk_aviso"
    private const val TAG_AVISO_TV = "apk_aviso_tv"
    private const val TAG_AVISO_BARRA = "apk_aviso_barra"
    private const val TAG_AVISO_TITULO = "apk_aviso_titulo"
    private const val TAG_AVISO_TEXTO = "apk_aviso_texto"
    private val FUNDOS = listOf("#0A0A0C", "#0B0B0C", "#000000", "#141414").map { Color.parseColor(it) }
    private val DESTAQUES = listOf("#2563EB", "#C1443B", "#E50914").map { Color.parseColor(it) }.toMutableList()

    private val fundos = WeakHashMap<View, Int>()
    private val marcadas = WeakHashMap<ImageView, String>()
    private val logos = HashMap<Int, Bitmap>()
    private var config = JSONObject()
    private var ultimaBusca = 0L
    private val ouvintes = WeakHashMap<Activity, ViewTreeObserver.OnGlobalLayoutListener>()

    fun iniciar(app: Application) {
        val salvo = app.getSharedPreferences("apk_visual", Context.MODE_PRIVATE).getString("json", "{}")
        config = runCatching { JSONObject(salvo ?: "{}") }.getOrDefault(JSONObject())
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        // Player de vídeo e tela do YouTube Music: sem varredura de visual (deixava os toques lentos).
        if (activity is PlayerActivity || activity is SpotifyActivity) return
        val raiz = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (!ouvintes.containsKey(activity)) {
            // Listas carregam depois da tela abrir: reaplica quando o layout muda.
            var agendado = false
            val ouvinte = ViewTreeObserver.OnGlobalLayoutListener {
                if (!agendado) {
                    agendado = true
                    raiz.postDelayed({ agendado = false; aplicar(activity, raiz) }, 300)
                }
            }
            raiz.viewTreeObserver.addOnGlobalLayoutListener(ouvinte)
            ouvintes[activity] = ouvinte
        }
        aplicar(activity, raiz)
        raiz.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                raiz.viewTreeObserver.removeOnPreDrawListener(this)
                aplicar(activity, raiz)
                return true
            }
        })
        buscar(activity, raiz)
    }

    private fun buscar(activity: Activity, raiz: ViewGroup) {
        val agora = System.currentTimeMillis()
        if (agora - ultimaBusca < 30_000) return
        ultimaBusca = agora
        thread {
            runCatching {
                val pedido = Request.Builder().url("$URL?_=$agora").build()
                SharedHttpClient.client.newCall(pedido).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val texto = r.body?.string() ?: return@use
                    val novo = JSONObject(texto)
                    activity.runOnUiThread {
                        config = novo
                        activity.getSharedPreferences("apk_visual", Context.MODE_PRIVATE)
                            .edit().putString("json", texto).apply()
                        if (!activity.isFinishing && !activity.isDestroyed) aplicar(activity, raiz)
                        // Deixa a logo do painel guardada no aparelho: a abertura (Splash) já a usa na próxima vez, sem esperar a internet.
                        logoDoPainel().takeIf { it.isNotBlank() }?.let {
                            runCatching { Glide.with(activity.applicationContext).load(it).preload() }
                        }
                    }
                }
            }
        }
    }

    /** Endereço da logo escolhida no painel (vazio = usar a logo padrão, ou fora do período da campanha). */
    fun logoDoPainel(): String =
        if (vale("logo_inicio", "logo_fim")) config.optString("logo_url").trim() else ""

    private fun vale(inicio: String, fim: String): Boolean {
        val hoje = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val i = config.optString(inicio)
        val f = config.optString(fim)
        return (i.isBlank() || hoje >= i) && (f.isBlank() || hoje <= f)
    }

    private fun cor(chave: String): Int? =
        config.optString(chave).takeIf { it.isNotBlank() }?.let { runCatching { Color.parseColor(it) }.getOrNull() }

    private fun aplicar(activity: Activity, raiz: ViewGroup) {
        if (activity.isFinishing || activity.isDestroyed) return
        val cores = vale("cor_inicio", "cor_fim")
        percorrer(activity, raiz, if (cores) cor("cor_fundo") else null,
            if (cores) cor("cor_destaque") ?: cor("cor_botao") else null)
        if (cores) (cor("cor_destaque") ?: cor("cor_botao"))?.let { if (it !in DESTAQUES) DESTAQUES.add(it) }
        recado(activity, raiz)
    }

    private fun percorrer(activity: Activity, v: View, fundo: Int?, botao: Int?) {
        val tela = activity.resources.displayMetrics
        val grande = v.width >= tela.widthPixels * 0.9 && v.height >= tela.heightPixels * 0.6
        val bg: Drawable? = v.background
        if (fundo != null && ((grande && bg is ColorDrawable && bg.color in FUNDOS) ||
                (fundos.containsKey(v) && fundos[v] != fundo))) {
            fundos[v] = fundo
            val topo = ColorUtils.blendARGB(fundo, Color.WHITE, 0.07f)
            v.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(topo, fundo))
        }
        if (botao != null) {
            val tinta = ColorStateList.valueOf(botao)
            if (v.backgroundTintList?.defaultColor in DESTAQUES) v.backgroundTintList = tinta
            if (bg is ColorDrawable && bg.color in DESTAQUES) v.setBackgroundColor(botao) else pintar(bg, botao)
            if (v is TextView && v.currentTextColor in DESTAQUES) v.setTextColor(botao)
            if (v is ImageView && v.imageTintList?.defaultColor in DESTAQUES) v.imageTintList = tinta
            if (v is ProgressBar && v.progressTintList?.defaultColor in DESTAQUES) v.progressTintList = tinta
        }
        if (v is ImageView) logo(activity, v)
        if (v is ViewGroup) for (i in 0 until v.childCount) percorrer(activity, v.getChildAt(i), fundo, botao)
    }

    private fun pintar(d: Drawable?, cor: Int) {
        when {
            d is GradientDrawable && Build.VERSION.SDK_INT >= 24 && d.color?.defaultColor in DESTAQUES ->
                (d.mutate() as GradientDrawable).setColor(cor)
            d is LayerDrawable -> for (i in 0 until d.numberOfLayers) pintar(d.getDrawable(i), cor)
            d is StateListDrawable && Build.VERSION.SDK_INT >= 29 ->
                for (i in 0 until d.stateCount) pintar(d.getStateDrawable(i), cor)
        }
    }

    /** Logo como na LG: a imagem do painel; sem ela, a logo VL na "cor da logo". */
    private fun logo(activity: Activity, v: ImageView) {
        val padrao = ContextCompat.getDrawable(activity, R.drawable.ic_logo_vl)?.constantState
        val ehLogo = v.id == R.id.tvLogoVl || marcadas.containsKey(v) ||
            (v.drawable != null && v.drawable.constantState == padrao)
        if (!ehLogo) return
        val url = if (vale("logo_inicio", "logo_fim")) config.optString("logo_url") else ""
        val corLogo = (if (vale("cor_inicio", "cor_fim")) cor("cor_logo") else null) ?: DESTAQUES[0]
        val chave = url.ifBlank { "cor:$corLogo" }
        if (marcadas[v] == chave) return
        marcadas[v] = chave
        if (url.isNotBlank()) {
            Glide.with(activity).load(url).placeholder(v.drawable).into(v)
        } else {
            Glide.with(activity).clear(v)
            v.setImageBitmap(logoPintada(activity, corLogo))
        }
    }

    /** Troca só as partes vermelhas ou azuis da logo; o V prata e a caixa ficam. */
    private fun logoPintada(context: Context, cor: Int): Bitmap = logos.getOrPut(cor) {
        val original = BitmapFactory.decodeResource(context.resources, R.drawable.logo_vl_marca)
        val b = original.copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val alvo = FloatArray(3).also { Color.colorToHSV(cor, it) }
        val hsv = FloatArray(3)
        for (i in px.indices) {
            Color.colorToHSV(px[i], hsv)
            if (hsv[1] > 0.35f && (hsv[0] < 25f || hsv[0] > 335f || hsv[0] in 200f..250f)) {
                hsv[0] = alvo[0]
                hsv[1] = hsv[1] * alvo[1]
                px[i] = Color.HSVToColor(Color.alpha(px[i]), hsv)
            }
        }
        b.setPixels(px, 0, b.width, 0, 0, b.width, b.height)
        b
    }

    /**
     * Recado/campanha do painel (aviso_titulo, aviso_texto, aviso_cor, aviso_onde): um cartão arredondado dentro da
     * própria Home, logo abaixo dos botões Ao vivo / Filmes / Séries e acima do "Destaque da semana".
     * Rola junto com a tela (não fica por cima de nada, nem tampa a barra de baixo) e some quando a campanha acaba.
     */
    private fun recado(activity: Activity, raiz: ViewGroup) {
        val titulo = config.optString("aviso_titulo").trim()
        val texto = if (vale("aviso_inicio", "aviso_ate")) config.optString("aviso_texto").trim() else ""
        val ehTv = (activity.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
            .currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val onde = config.optString("aviso_onde", "ambos")
        val querMostrar = activity is HomeActivity && texto.isNotBlank() &&
            (onde == "ambos" || onde.isBlank() || (onde == "tv") == ehTv)
        if (ehTv) {
            // TV: o cartão não cabe embaixo dos botões grandes (a Home da TV não rola), então vai no topo, no meio do
            // cabeçalho, como na LG. Texto comprido corre devagar (letreiro).
            pilulaTv(activity, raiz, if (querMostrar) (if (titulo.isBlank()) texto else "$titulo — $texto") else "")
            return
        }
        val botoes = activity.findViewById<View>(R.id.mainButtonsLayout)
        val pai = botoes?.parent as? LinearLayout
        val mostrar = querMostrar && pai != null

        var cartao = raiz.findViewWithTag<LinearLayout>(TAG_AVISO)
        if (!mostrar || pai == null || botoes == null) {
            cartao?.let { (it.parent as? ViewGroup)?.removeView(it) }
            return
        }
        val dp = activity.resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()

        if (cartao == null) {
            val barra = View(activity).apply { tag = TAG_AVISO_BARRA }
            val tTitulo = TextView(activity).apply {
                tag = TAG_AVISO_TITULO
                setTextColor(Color.WHITE)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                textSize = if (ehTv) 18f else 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val tTexto = TextView(activity).apply {
                tag = TAG_AVISO_TEXTO
                setTextColor(Color.parseColor("#D0FFFFFF"))
                textSize = if (ehTv) 16f else 13.5f
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.1f)
            }
            val coluna = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(16f), px(12f), px(16f), px(12f))
                addView(tTitulo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(tTexto, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            cartao = LinearLayout(activity).apply {
                tag = TAG_AVISO
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply {
                    cornerRadius = px(16f).toFloat()
                    setColor(Color.parseColor("#E6101522"))
                    setStroke(px(1f), Color.parseColor("#26FFFFFF"))
                }
                clipToOutline = true          // a barra de cor acompanha o canto arredondado
                isFocusable = false
                addView(barra, LinearLayout.LayoutParams(px(5f), ViewGroup.LayoutParams.MATCH_PARENT))
                addView(coluna, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }

        val c: LinearLayout = cartao ?: return
        // posição: logo depois dos botões Ao vivo / Filmes / Séries, com as mesmas margens laterais deles
        val margemBotoes = botoes.layoutParams as? ViewGroup.MarginLayoutParams
        val lateralIni = margemBotoes?.marginStart ?: px(20f)
        val lateralFim = margemBotoes?.marginEnd ?: px(20f)
        val desejado = pai.indexOfChild(botoes) + 1
        val atual = c.parent
        if (atual !== pai) {
            (atual as? ViewGroup)?.removeView(c)
            pai.addView(c, desejado, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else if (pai.indexOfChild(c) != desejado) {
            pai.removeView(c)
            pai.addView(c, desejado, c.layoutParams)
        }
        (c.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val topo = px(if (ehTv) 12f else 16f)
            if (lp.marginStart != lateralIni || lp.marginEnd != lateralFim || lp.topMargin != topo) {
                lp.setMargins(lateralIni, topo, lateralFim, 0)
                lp.marginStart = lateralIni
                lp.marginEnd = lateralFim
                c.layoutParams = lp
            }
        }

        val tTitulo = c.findViewWithTag<TextView>(TAG_AVISO_TITULO)
        val tTexto = c.findViewWithTag<TextView>(TAG_AVISO_TEXTO)
        if (tTitulo.text.toString() != titulo) tTitulo.text = titulo
        tTitulo.visibility = if (titulo.isBlank()) View.GONE else View.VISIBLE
        if (tTexto.text.toString() != texto) tTexto.text = texto
        c.findViewWithTag<View>(TAG_AVISO_BARRA).setBackgroundColor(cor("aviso_cor") ?: DESTAQUES[0])
    }

    /** Aviso na TV: pílula discreta no meio do cabeçalho (igual à da LG). texto vazio = esconde. */
    private fun pilulaTv(activity: Activity, raiz: ViewGroup, texto: String) {
        var pilula = raiz.findViewWithTag<LinearLayout>(TAG_AVISO_TV)
        if (texto.isBlank()) {
            pilula?.let { (it.parent as? ViewGroup)?.removeView(it) }
            return
        }
        val tela = activity.resources.displayMetrics
        val k = tela.heightPixels / 1080f                    // medidas pensadas em 1080 px de altura
        fun px(v: Float) = (v * k).toInt()
        if (pilula == null) {
            val bolinha = View(activity).apply {
                tag = TAG_AVISO_BARRA
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
            }
            val t = TextView(activity).apply {
                tag = TAG_AVISO_TEXTO
                setTextColor(Color.WHITE)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 22f * k)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true                            // o letreiro só anda com o texto "selecionado"
                maxWidth = (tela.widthPixels * 0.40f).toInt()
            }
            pilula = LinearLayout(activity).apply {
                tag = TAG_AVISO_TV
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(22f), px(8f), px(26f), px(8f))
                background = GradientDrawable().apply {
                    cornerRadius = px(26f).toFloat()
                    setColor(Color.parseColor("#E6101522"))
                    setStroke(maxOf(1, px(1.5f)), Color.parseColor("#33FFFFFF"))
                }
                isFocusable = false
                addView(bolinha, LinearLayout.LayoutParams(px(12f), px(12f)).apply { marginEnd = px(14f) })
                addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            raiz.addView(pilula, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = px(14f) })
        }
        val p: LinearLayout = pilula ?: return
        val t = p.findViewWithTag<TextView>(TAG_AVISO_TEXTO)
        if (t.text.toString() != texto) { t.text = texto; t.isSelected = false; t.isSelected = true }
        (p.findViewWithTag<View>(TAG_AVISO_BARRA).background as? GradientDrawable)
            ?.setColor(cor("aviso_cor") ?: DESTAQUES[0])
    }

    override fun onActivityDestroyed(activity: Activity) { ouvintes.remove(activity) }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
}
