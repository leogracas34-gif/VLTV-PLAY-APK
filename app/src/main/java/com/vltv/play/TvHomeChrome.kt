package com.vltv.play

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.vltv.play.data.AppDatabase
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * TvHomeChrome — topo e rodapé da Home da TV, iguais ao app da LG/Samsung:
 *  - topo (direita): hora/data, vencimento, perfil e engrenagem de configurações;
 *  - rodapé: "Listas" (esquerda) e "Sair" (direita).
 *
 * Só funciona nos layouts de TV (res/layout e res/layout-television), que têm os ids
 * tvBtnConfig, tvBtnPerfil, tvBtnListas e tvBtnSair. No celular (layout-port) esses
 * ids não existem e a função devolve false sem fazer nada — o celular não muda.
 */
object TvHomeChrome {

    private const val TAG_RELOGIO = "tv_home_relogio_ativo"
    private var iconeAplicado: String? = null

    /** Devolve true se o layout atual é o da TV (tem o topo/rodapé estilo LG). */
    fun layoutDeTv(activity: AppCompatActivity): Boolean =
        activity.findViewById<View>(R.id.tvBtnConfig) != null

    /** Pode ser chamada quantas vezes quiser (onResume): é idempotente. */
    fun aplicar(activity: AppCompatActivity, nomePerfil: String?, iconePerfil: String?): Boolean {
        val btnConfig = activity.findViewById<View>(R.id.tvBtnConfig) ?: return false
        ajustarProporcoes(activity)
        val btnPerfil = activity.findViewById<View>(R.id.tvBtnPerfil)
        val btnListas = activity.findViewById<View>(R.id.tvBtnListas)
        val btnSair = activity.findViewById<View>(R.id.tvBtnSair)

        // Engrenagem: Configurações da TV (menu à esquerda, conteúdo à direita, como na LG).
        btnConfig.setOnClickListener {
            activity.startActivity(Intent(activity, SettingsTvActivity::class.java).apply {
                putExtra("PROFILE_NAME", nomePerfil)
                putExtra("PROFILE_ICON", iconePerfil)
            })
        }

        // Perfil: abre a seleção de perfis (mesmo caminho usado ao sair do perfil Infantil).
        btnPerfil?.setOnClickListener {
            activity.startActivity(Intent(activity, ProfilesActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            })
            activity.finish()
        }

        // Listas: por enquanto abre a tela de usuário/senha/servidor ("Trocar Credenciais").
        btnListas?.setOnClickListener {
            activity.startActivity(Intent(activity, SettingsActivity::class.java).apply {
                putExtra("PROFILE_NAME", nomePerfil)
                putExtra("PROFILE_ICON", iconePerfil)
            })
        }

        btnSair?.setOnClickListener { confirmarSaida(activity) }

        iniciarRelogio(activity)
        atualizarVencimento(activity)
        atualizarAvatar(activity, nomePerfil, iconePerfil)
        return true
    }


    // ═══════════════════════════════════════════════════════════════════════════
    //  MEDIDAS DA LG
    //  A LG desenha em 1920x1080 com margem de 60px. Aqui tudo é calculado em
    //  proporção da altura real da tela (px da LG × altura/1080), então a Home fica
    //  com as mesmas proporções em qualquer TV, sem depender de dp.
    // ═══════════════════════════════════════════════════════════════════════════
    private val COR_SUAVE = 0xFF9C9CA8.toInt()
    private val COR_ANEL = 0x802563EB.toInt()      // rgba(229,9,20,.5) — brilho do foco
    private const val TAG_FOCO_GLOBAL = "tv_home_foco_global"

    private fun escala(a: AppCompatActivity): Float = a.resources.displayMetrics.heightPixels / 1080f

    private fun forma(cor: Int, raio: Float, traco: Float = 0f, corTraco: Int = 0, oval: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            shape = if (oval) GradientDrawable.OVAL else GradientDrawable.RECTANGLE
            setColor(cor)
            if (!oval) cornerRadius = raio
            if (traco > 0f) setStroke(traco.roundToInt().coerceAtLeast(1), corTraco)
        }

    private fun degrade(c1: Int, c2: Int, c3: Int, raio: Float, traco: Float, corTraco: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c1, c2, c3)).apply {
            cornerRadius = raio
            setStroke(traco.roundToInt().coerceAtLeast(1), corTraco)
        }

    private fun seletor(foco: Drawable, normal: Drawable): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), foco)
            addState(intArrayOf(), normal)
        }

    private fun TextView.pxTam(v: Float) = setTextSize(TypedValue.COMPLEX_UNIT_PX, v)

    private fun View.tamanho(w: Int? = null, h: Int? = null) {
        val p = layoutParams ?: return
        if (w != null) p.width = w
        if (h != null) p.height = h
        layoutParams = p
    }

    private fun View.margens(l: Int, t: Int, r: Int, b: Int) {
        val p = layoutParams as? ViewGroup.MarginLayoutParams ?: return
        p.setMargins(l, t, r, b)
        layoutParams = p
    }

    /** Idempotente: pode rodar em todo onResume. */
    private fun ajustarProporcoes(a: AppCompatActivity) {
        val s = escala(a)
        val larg = a.resources.displayMetrics.widthPixels
        fun i(v: Float) = (v * s).roundToInt()
        fun f(v: Float) = v * s
        val anel = i(8f)
        val lateral = (larg * 0.03125f).roundToInt()      // 60px da LG
        fun transp() = ColorDrawable(Color.TRANSPARENT)   // um novo a cada uso (drawable não pode ser compartilhado)

        // ── Topo (.topo da LG) ───────────────────────────────────────────────
        // Logo VL quadrada (58px) com "VLTV PLAY" embaixo (19px), como na LG
        a.findViewById<View>(R.id.tvLogoVl)?.tamanho(i(58f), i(58f))
        a.findViewById<TextView>(R.id.tvLogoNome)?.pxTam(f(19f))
        a.findViewById<TextView>(R.id.tvLogoNome2)?.pxTam(f(19f))
        a.findViewById<TextView>(R.id.tvHoraHome)?.pxTam(f(24f))
        a.findViewById<TextView>(R.id.tvVencimentoHome)?.let { it.pxTam(f(26f)); it.margens(0, i(6f), 0, 0) }
        a.findViewById<View>(R.id.tvConta)?.margens(0, 0, i(24f), 0)

        // Perfil: avatar quadrado arredondado 56px; anel vermelho + borda branca no foco; setinha só no foco
        val btnPerfil = a.findViewById<View>(R.id.tvBtnPerfil)
        val anelPerfil = a.findViewById<View>(R.id.tvPerfilAnel)
        val avatar = a.findViewById<ImageView>(R.id.ivPerfilMini)
        val seta = a.findViewById<TextView>(R.id.tvPerfilSeta)
        btnPerfil?.margens(0, 0, i(6f), 0)
        anelPerfil?.setPadding(anel, anel, anel, anel)
        anelPerfil?.background = seletor(forma(COR_ANEL, f(18f)), transp())
        avatar?.tamanho(i(56f), i(56f))
        avatar?.setPadding(i(4f), i(4f), i(4f), i(4f))
        avatar?.background = seletor(
            forma(Color.TRANSPARENT, f(10f), f(4f), Color.WHITE),
            forma(Color.TRANSPARENT, f(10f), f(4f), Color.TRANSPARENT)
        )
        seta?.pxTam(f(28f))
        seta?.margens(-i(2f), 0, 0, 0)
        btnPerfil?.setOnFocusChangeListener { _, tem -> seta?.alpha = if (tem) 1f else 0f }

        // Engrenagem: disco de 76px + anel de 8px no foco; ícone fica branco no foco
        val btnConfig = a.findViewById<View>(R.id.tvBtnConfig)
        val disco = a.findViewById<View>(R.id.tvConfigDisco)
        val icone = a.findViewById<ImageView>(R.id.tvConfigIcone)
        btnConfig?.setPadding(anel, anel, anel, anel)
        btnConfig?.background = seletor(forma(COR_ANEL, 0f, oval = true), transp())
        btnConfig?.margens(0, 0, -anel, 0)
        disco?.tamanho(i(76f), i(76f))
        disco?.background = seletor(
            forma(0xFF2563EB.toInt(), 0f, f(3f), Color.WHITE, oval = true),
            forma(0xFF141416.toInt(), 0f, f(3f), 0xFF2E2E34.toInt(), oval = true)
        )
        icone?.tamanho(i(44f), i(44f))
        icone?.setColorFilter(COR_SUAVE, PorterDuff.Mode.SRC_IN)
        btnConfig?.setOnFocusChangeListener { _, tem ->
            icone?.setColorFilter(if (tem) Color.WHITE else COR_SUAVE, PorterDuff.Mode.SRC_IN)
        }

        // ── Banner (.banner da LG): 1800 x 610 px, cantos de 24px, começa 14px abaixo do topo ──
        a.findViewById<View>(R.id.tvBannerLinha)?.margens(lateral - anel, i(6f), lateral - anel, 0)
        val anelBanner = a.findViewById<ViewGroup>(R.id.tvBannerAnel)
        anelBanner?.setPadding(anel, anel, anel, anel)
        a.findViewById<CardView>(R.id.tvBannerCard)?.radius = f(24f)
        a.findViewById<View>(R.id.bannerViewPager)?.tamanho(h = i(610f))
        a.findViewById<View>(R.id.tvBannerBorda)?.background = forma(Color.TRANSPARENT, f(24f), f(4f), Color.WHITE)

        // ── Destaque da semana (.destaque da LG): 676 x 610 px ao lado do banner, 24px de espaço ──
        val anelDestaque = a.findViewById<ViewGroup>(R.id.tvDestaqueAnel)
        anelDestaque?.setPadding(anel, anel, anel, anel)
        anelDestaque?.margens(i(8f), 0, 0, 0)
        a.findViewById<CardView>(R.id.cardFeaturedBanner)?.let { it.radius = f(24f); it.tamanho(h = i(610f)) }
        a.findViewById<View>(R.id.tvDestaqueBorda)?.background = forma(Color.TRANSPARENT, f(24f), f(4f), Color.WHITE)
        a.findViewById<View>(R.id.tvDestaqueBorda)?.visibility = View.INVISIBLE
        a.findViewById<View>(R.id.tvDestaqueConteudo)?.setPadding(i(44f), 0, i(44f), i(48f))
        a.findViewById<TextView>(R.id.tvDestaqueEtiqueta)?.let { it.pxTam(f(24f)); it.letterSpacing = 0.08f; it.margens(0, 0, 0, i(14f)) }
        a.findViewById<TextView>(R.id.tvFeaturedTitle)?.pxTam(f(46f))
        a.findViewById<TextView>(R.id.tvFeaturedSynopsis)?.let { it.pxTam(f(22f)); it.setLineSpacing(0f, 1.3f); it.margens(0, i(12f), 0, 0) }
        a.findViewById<CardView>(R.id.btnFeaturedAssistir)?.let { it.radius = f(33f); it.margens(0, i(22f), 0, 0) }
        a.findViewById<TextView>(R.id.tvDestaqueBotaoTexto)?.let { it.pxTam(f(28f)); it.setPadding(i(36f), 0, i(36f), 0); it.tamanho(h = i(66f)) }
        registrarFocoDoBanner(a)

        // ── Botões grandes (.tile da LG): 584 x 160 px, 24px de espaço, brilho de 8px no foco ──
        val linha = a.findViewById<LinearLayout>(R.id.mainButtonsLayout)
        linha?.margens(lateral - anel, 0, lateral - anel, 0)
        linha?.setPadding(0, i(10f), 0, i(8f))
        class Tile(
            val anel: Int, val card: Int, val corpo: Int, val titulo: Int, val sub: Int,
            val f1: Int, val f2: Int, val f3: Int, val n1: Int, val n2: Int, val n3: Int, val ultimo: Boolean
        )
        val tiles = listOf(
            Tile(R.id.tvAnelLive, R.id.cardLiveTv, R.id.tvTileLive, R.id.tvTileLiveTitulo, R.id.tvTileLiveSub,
                0xFF2A6DFF.toInt(), 0xFF1241A8.toInt(), 0xFF2A1228.toInt(),
                0xFF104ED4.toInt(), 0xFF0B2E7A.toInt(), 0xFF1A0F1C.toInt(), false),
            Tile(R.id.tvAnelFilmes, R.id.cardMovies, R.id.tvTileFilmes, R.id.tvTileFilmesTitulo, R.id.tvTileFilmesSub,
                0xFF1857E0.toInt(), 0xFF6A1D86.toInt(), 0xFF221840.toInt(),
                0xFF1247B8.toInt(), 0xFF4A1560.toInt(), 0xFF14122A.toInt(), false),
            Tile(R.id.tvAnelSeries, R.id.cardSeries, R.id.tvTileSeries, R.id.tvTileSeriesTitulo, R.id.tvTileSeriesSub,
                0xFF6A80FF.toInt(), 0xFF8E1C6C.toInt(), 0xFF241A42.toInt(),
                0xFF4A5FD0.toInt(), 0xFF6A1450.toInt(), 0xFF16102A.toInt(), true)
        )
        val bordaNormal = 0x734B84FF
        tiles.forEach { t ->
            val env = a.findViewById<View>(t.anel)
            env?.setPadding(anel, anel, anel, anel)
            env?.background = seletor(forma(COR_ANEL, f(30f)), transp())
            env?.margens(0, 0, if (t.ultimo) 0 else anel, 0)
            val card = a.findViewById<CardView>(t.card)
            card?.radius = f(22f)
            card?.tamanho(h = i(160f))
            val corpo = a.findViewById<View>(t.corpo)
            corpo?.setPadding(i(40f), 0, i(40f), 0)
            corpo?.background = seletor(
                degrade(t.f1, t.f2, t.f3, f(22f), f(3f), Color.WHITE),
                degrade(t.n1, t.n2, t.n3, f(22f), f(3f), bordaNormal)
            )
            a.findViewById<TextView>(t.titulo)?.pxTam(f(40f))
            a.findViewById<TextView>(t.sub)?.let { it.pxTam(f(25f)); it.margens(0, i(6f), 0, 0) }
        }

        // ── Rodapé (.rodape / .btn-discreto da LG) ──
        listOf(R.id.tvBtnListas, R.id.cardSpotifyHome, R.id.tvBtnSair).forEach { id ->
            val b = a.findViewById<TextView>(id) ?: return@forEach
            b.pxTam(f(24f))
            b.setPadding(i(28f), i(8f), i(28f), i(8f))
            b.setTextColor(COR_SUAVE)
            b.background = seletor(
                forma(0xFF1F1F23.toInt(), f(12f), f(2f), Color.WHITE),
                forma(Color.TRANSPARENT, f(12f), f(2f), 0xFF2E2E34.toInt())
            )
            b.setOnFocusChangeListener { v, tem -> (v as TextView).setTextColor(if (tem) Color.WHITE else COR_SUAVE) }
        }
    }

    // O banner é um ViewPager2 cujo foco fica nos botões de dentro; aqui o anel vermelho e a
    // borda branca aparecem sempre que o foco estiver em qualquer parte do banner ou no destaque (como na LG).
    // Também mantém o anel do destaque visível só quando o card do destaque está visível
    // (a HomeActivity liga/desliga o card conforme a VPS).
    private fun dentroDe(alvo: View?, pai: View?): Boolean {
        var v: View? = alvo
        while (v != null) {
            if (v === pai) return true
            v = v.parent as? View
        }
        return false
    }

    private fun registrarFocoDoBanner(a: AppCompatActivity) {
        val raiz = a.window.decorView
        if (raiz.getTag(R.id.tvBannerAnel) == TAG_FOCO_GLOBAL) return
        raiz.setTag(R.id.tvBannerAnel, TAG_FOCO_GLOBAL)
        raiz.viewTreeObserver.addOnGlobalFocusChangeListener { _, novo ->
            val s = escala(a)
            val card = a.findViewById<View>(R.id.tvBannerCard)
            val noBanner = dentroDe(novo, card)
            a.findViewById<View>(R.id.tvBannerBorda)?.visibility = if (noBanner) View.VISIBLE else View.INVISIBLE
            a.findViewById<View>(R.id.tvBannerAnel)?.background = if (noBanner) forma(COR_ANEL, 32f * s) else null

            val destaque = a.findViewById<View>(R.id.cardFeaturedBanner)
            val noDestaque = dentroDe(novo, destaque)
            a.findViewById<View>(R.id.tvDestaqueBorda)?.visibility = if (noDestaque) View.VISIBLE else View.INVISIBLE
            a.findViewById<View>(R.id.tvDestaqueAnel)?.background = if (noDestaque) forma(COR_ANEL, 32f * s) else null
        }
        raiz.viewTreeObserver.addOnGlobalLayoutListener {
            val card = a.findViewById<View>(R.id.cardFeaturedBanner) ?: return@addOnGlobalLayoutListener
            val anel = a.findViewById<View>(R.id.tvDestaqueAnel) ?: return@addOnGlobalLayoutListener
            if (anel.visibility != card.visibility) anel.visibility = card.visibility
        }
    }

    /**
     * Tamanhos do texto do banner (item_banner_home da TV) nas medidas da LG:
     * logo/título em caixa de 170px, informações 28px, botão branco de 78px.
     * Chamada uma vez por item (idempotente); não faz nada no layout do celular.
     */
    fun escalarItemBanner(item: View) {
        val col = item.findViewById<View>(R.id.tvBannerTextoCol) ?: return
        val s = item.resources.displayMetrics.heightPixels / 1080f
        fun i(v: Float) = (v * s).roundToInt()
        fun f(v: Float) = v * s
        col.setPadding(i(80f), 0, 0, 0)
        // Largura do texto = 60% do banner (660 de 1100 px na LG com o destaque ligado); acompanha o banner
        // quando ele encolhe ou volta a ocupar a largura toda.
        item.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = ((r - l) * 0.6f).roundToInt()
            val p = col.layoutParams
            if (w > 0 && p != null && p.width != w) { p.width = w; col.layoutParams = p }
        }
        item.findViewById<View>(R.id.tvBannerTituloCaixa)?.tamanho(h = i(170f))
        item.findViewById<View>(R.id.imgBannerLogo)?.tamanho(i(720f), i(170f))
        item.findViewById<TextView>(R.id.tvBannerTitle)?.let { it.pxTam(f(68f)); it.setLineSpacing(0f, 1.08f) }
        item.findViewById<TextView>(R.id.tvBannerGenre)?.let { it.pxTam(f(28f)); it.margens(0, i(16f), 0, 0) }
        item.findViewById<CardView>(R.id.btnBannerPlay)?.let {
            it.radius = f(39f)
            it.tamanho(h = i(78f))
            it.margens(0, i(30f), 0, 0)
        }
        item.findViewById<View>(R.id.tvBannerBotaoConteudo)?.setPadding(i(44f), 0, i(44f), 0)
        item.findViewById<TextView>(R.id.tvBannerBotaoIcone)?.let { it.pxTam(f(30f)); it.margens(0, 0, i(12f), 0) }
        item.findViewById<TextView>(R.id.tvBannerBotaoTexto)?.pxTam(f(32f))
    }

    // ── Hora e data (atualiza a cada 20 s enquanto a tela existir) ───────────────
    private fun iniciarRelogio(activity: AppCompatActivity) {
        val tv = activity.findViewById<TextView>(R.id.tvHoraHome) ?: return
        if (tv.getTag(R.id.tvHoraHome) == TAG_RELOGIO) return
        tv.setTag(R.id.tvHoraHome, TAG_RELOGIO)
        val fmt = SimpleDateFormat("EEE, d MMM  •  HH:mm", Locale("pt", "BR"))
        activity.lifecycleScope.launch {
            while (isActive) {
                tv.text = fmt.format(Date())
                delay(20_000)
            }
        }
    }

    // ── Vencimento da lista (mesmo exp_date que a LicencaHomeHelper mantém atualizado) ──
    fun atualizarVencimento(activity: AppCompatActivity) {
        val tv = activity.findViewById<TextView>(R.id.tvVencimentoHome) ?: return
        val exp = activity.getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).getString("exp_date", null)
        if (exp == null) { tv.text = "-"; return }
        val info = PlanoUtils.classificarPlano(exp)
        tv.text = when {
            info.isVitalicio -> "Sem vencimento"
            info.tempoRestante.isNotBlank() -> info.tempoRestante
            else -> info.dataFormatada
        }
    }

    // ── Avatar do perfil (mesma regra que o menu de baixo usava) ─────────────────
    private fun atualizarAvatar(activity: AppCompatActivity, nome: String?, icone: String?) {
        val img = activity.findViewById<ImageView>(R.id.ivPerfilMini) ?: return
        val bruto = icone?.takeIf { it.isNotEmpty() } ?: return
        if (bruto == iconeAplicado) return
        val valor = if (bruto.startsWith("http://") || bruto.startsWith("https://")) bruto
                    else AvatarHelper.resolver(activity, bruto, nome)
        val remoto = valor.startsWith("http://") || valor.startsWith("https://")
        val resId = if (!remoto) activity.resources.getIdentifier(valor, "drawable", activity.packageName) else 0
        val req = if (resId != 0) Glide.with(activity).asBitmap().load(resId)
                  else Glide.with(activity).asBitmap().load(valor)
        req.transform(CenterCrop(), RoundedCorners((96 * 0.18f).roundToInt()))
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .into(object : CustomTarget<Bitmap>(96, 96) {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        img.setImageBitmap(resource)
                        iconeAplicado = bruto
                    }
                }
                override fun onLoadCleared(placeholder: Drawable?) {}
            })
    }

    // ── Sair: mesma limpeza completa do "Sair da Conta" das Configurações ────────
    private fun confirmarSaida(activity: AppCompatActivity) {
        AlertDialog.Builder(activity)
            .setTitle("Sair da Conta")
            .setMessage("Você será desconectado e redirecionado para a tela de login. Perfis, favoritos, downloads e histórico deste usuário serão apagados deste aparelho.")
            .setPositiveButton("Sair") { _, _ -> sairDaConta(activity) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun sairDaConta(activity: AppCompatActivity) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val db = AppDatabase.getDatabase(activity)
                val dao = db.streamDao()
                dao.deleteAllProfiles()
                dao.deleteAllDownloads()
                dao.clearLive()
                db.openHelper.writableDatabase.execSQL("DELETE FROM vod_streams")
                db.openHelper.writableDatabase.execSQL("DELETE FROM series_streams")
                db.openHelper.writableDatabase.execSQL("DELETE FROM watch_history")
            } catch (e: Exception) {
                Log.e("VLTV_TV_HOME", "Erro ao limpar dados no logout: ${e.message}")
            }
            withContext(Dispatchers.Main) {
                activity.getSharedPreferences("vltv_favoritos", Context.MODE_PRIVATE).edit().clear().apply()
                activity.getSharedPreferences("vltv_logos_cache", Context.MODE_PRIVATE).edit().clear().apply()
                activity.getSharedPreferences("vltv_text_cache", Context.MODE_PRIVATE).edit().clear().apply()
                Thread { Glide.get(activity).clearDiskCache() }.start()
                Glide.get(activity).clearMemory()
                activity.getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).edit()
                    .clear()
                    .putBoolean("logout_requested", true)
                    .commit()
                SessionManager.encerrarSessao()
                activity.startActivity(Intent(activity, LoginActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                })
                activity.finish()
            }
        }
    }
}
