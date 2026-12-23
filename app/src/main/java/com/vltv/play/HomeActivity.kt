package com.vltv.play

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ImageSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.vltv.play.databinding.ActivityHomeBinding
import com.vltv.play.DownloadHelper
import com.vltv.play.data.AppDatabase
import com.vltv.play.data.LiveStreamEntity
import com.vltv.play.data.VodEntity
import com.vltv.play.data.SeriesEntity
import com.vltv.play.data.DownloadEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resumeWithException
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.random.Random


class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding
    private val TMDB_API_KEY = TmdbConfig.API_KEY

    // ✅ Overlay do YouTube Music/Spotify na própria Home (sem removeView/addView ao abrir/fechar)
    private var spotifyOverlayContainer: FrameLayout? = null
    private var spotifyOverlayAberto = false

    // ✅ Selos dos cards (Novidade / Nova temporada / Novo episódio / Em breve):
    // ligado/desligado pelo painel /admin do gateway (GET /config). O último
    // valor fica guardado no aparelho; sem resposta do gateway, usa ele.
    @Volatile private var selosAtivos: Boolean = true
    @Volatile private var seloNovidade: Boolean = true
    @Volatile private var seloTop10: Boolean = true
    @Volatile private var seloEpisodio: Boolean = true
    @Volatile private var seloTemporada: Boolean = true
    @Volatile private var seloEmBreve: Boolean = true

    private var currentProfile: String = "Padrao"
    private var currentProfileIcon: String? = null

    private val database by lazy { AppDatabase.getDatabase(this) }

    private var listaCompletaParaSorteio: List<Any> = emptyList()
    private lateinit var bannerAdapter: BannerAdapter

    private val bannerFila = mutableListOf<Any>()
    private var bannerFilaIndex = 0
    private var bannerCarregado = false
    private var bannerItemAtual: Any? = null
    private var bannerBuscaJob: kotlinx.coroutines.Job? = null
    private val bannerHandler = Handler(Looper.getMainLooper())
    // ✅ Carrossel do banner de destaque mais lento (estilo Netflix — era
    // 8s, ficava rápido demais). 10s dá tempo de ler título/sinopse antes
    // de trocar de item.
    private val BANNER_INTERVALO_MS = 10000L

    private var bannerRequestId = 0

    private var gameBannerCrestJob: kotlinx.coroutines.Job? = null

    private data class GameInfo(
        val competition: String = "",
        val team_home: String = "",
        val team_away: String = "",
        val date: String = "",
        val time: String = "",
        val channel: String = "",
        val image_url: String = "",
        val is_live: Boolean = false,
        // ✅ NOVO: placar do jogo digitado no painel ADM (ex: "2 x 1"). Vazio = só mostra "×".
        val score: String = ""
    )

    // ✅ NOVO: banners da Home controlados pelo painel ADM da VPS (aba "Banners").
    //   banner_modo  "ambos" | "destaque" | "placar" | "intercalar"
    //   placar_ativo "true" | "false"     placar_jogos  lista de jogos (JSON)
    private var bannerModo = "ambos"
    private var placarAtivoVps = false
    private var placarJogosVps = ""
    private val intercalarHandler = Handler(Looper.getMainLooper())
    private var vezDoPlacar = true   // sequência começa pelo jogo A
    private var intercalacaoAgendada = false
    private var montandoGamesJson: String? = null
    private var pulsoAoVivo: android.animation.ObjectAnimator? = null

    // ✅ NOVO: "Ao vivo" automático na hora do jogo + placar/minuto em tempo real (PlacarAoVivo.kt; a VPS consulta a ESPN).
    private val aoVivoResp = mutableMapOf<String, PlacarAoVivo.Resp>()   // jogo -> última resposta da VPS
    private val placarMostrado = mutableMapOf<String, String>()          // jogo -> último placar desenhado (para animar o gol)
    private var vigiaPlacarJob: kotlinx.coroutines.Job? = null

    private data class GameDisplayReady(
        val info: GameInfo,
        val crestHome: Bitmap?,
        val crestAway: Bitmap?
    )

    private val gameRotationHandler = Handler(Looper.getMainLooper())
    private var gameRotationList: List<GameDisplayReady> = emptyList()
    private var gameRotationIndex = 0
    private var gameRotationFetchJob: kotlinx.coroutines.Job? = null
    private val GAME_ROTATION_INTERVALO_MS = 6000L

    private val escudoBitmapCache = mutableMapOf<String, Bitmap?>()
    private var ultimoGamesJsonAplicado: String? = null
    private var ultimoFeaturedTitleAplicado: String? = null
    private var featuredBannerEncontrado = false

    private val featuredResolvedIdCache = mutableMapOf<String, Int>()

    private data class BannerAssets(
        val backdropUrl: String?,
        val logoUrl: String?,
        val cleanTitle: String
    )
    private val bannerAssetsCache = mutableMapOf<String, BannerAssets>()

    private var top10FilmesJob: kotlinx.coroutines.Job? = null
    private var top10SeriesJob: kotlinx.coroutines.Job? = null
    private var removerOuvinteSync: (() -> Unit)? = null

    private var popularSectionsJob: kotlinx.coroutines.Job? = null
    private var popularSectionsPendente: Triple<List<VodItem>, List<VodEntity>, List<SeriesEntity>>? = null

    private var top10FilmesTmdbCache: List<VodEntity>? = null
    private var top10SeriesTmdbCache: List<SeriesEntity>? = null

    private var top10MoviesAdapterRef: Top10Adapter? = null
    private var top10SeriesAdapterRef: Top10Adapter? = null

    // ✅ NOVO: Top 10 Brasil (ranking oficial Netflix por país, calculado
    // pelo vltv-backend) — jobs/adapters separados dos do Top 10 Mundial
    // acima, já que agora são duas fileiras independentes.
    private var top10FilmesBrasilJob: kotlinx.coroutines.Job? = null
    private var top10SeriesBrasilJob: kotlinx.coroutines.Job? = null
    private var top10MoviesBrasilAdapterRef: Top10Adapter? = null
    private var top10SeriesBrasilAdapterRef: Top10Adapter? = null

    // ✅ NOVO: cache (só em memória, por abertura da Home) do preenchimento
    // do Top 10 Brasil com tendência TMDB. Sem isso, toda vez que a Home
    // era redesenhada (abertura + cada aviso do SyncManager) e o ranking
    // do backend vinha incompleto, o app refazia a chamada de rede ao TMDB
    // e até ~120 buscas LIKE '%...%' no catálogo inteiro — o Top 10 Mundial
    // já tinha esse cache (top10FilmesTmdbCache), o Brasil não. A chave é
    // o conjunto de ids já usados, então o resultado é o mesmo de antes.
    private val top10FilmesBrasilExtrasCache = java.util.concurrent.ConcurrentHashMap<String, List<VodEntity>>()
    private val top10SeriesBrasilExtrasCache = java.util.concurrent.ConcurrentHashMap<String, List<SeriesEntity>>()

    // ✅ NOVO: pra cada série do Top 10 Séries Brasil, guarda (só em
    // memória) o tmdb_id e o NOME OFICIAL em pt-BR que o TMDB devolveu.
    // Chave = series_id do catálogo. Só guarda resultado encontrado — se
    // a rede falhar, tenta de novo no próximo redesenho.
    private val serieTmdbBrCache = java.util.concurrent.ConcurrentHashMap<Int, SerieTmdbBr>()

    private var ultimoIconeAplicadoNoNav: String? = null

    // ✅ NOVO: controle do fade da logo "VLTV" fixa no topo da Home. Antes
    // ela ficava sempre visível por cima de tudo (inclusive dos pôsteres e
    // cards quando a página era rolada). Agora ela some suavemente assim
    // que o usuário começa a rolar a tela, e volta a aparecer ao voltar
    // pro topo — sem depender do id do container de rolagem, usando o
    // banner principal (bannerViewPager) como referência de posição.
    private var wordmarkRef: TextView? = null
    private var wordmarkAnchorInitialTop: Int = -1
    private var wordmarkScrollListener: ViewTreeObserver.OnScrollChangedListener? = null

    companion object {
        // ✅ As listas de tarjas (REGEX_EXIBICAO_TAGS, REGEX_EXIBICAO_BRACKETS,
        // REGEX_EXIBICAO_YEAR, REGEX_TMDB_TAGS, REGEX_TMDB_BRACKETS,
        // REGEX_TMDB_SPACES) foram movidas pro TituloCleaner.kt (fonte
        // única, usada em 9 outras telas). Só ficou aqui o que é específico
        // desta tela: corte de traço/bullet sobrando no final do nome.
        private val REGEX_EXIBICAO_TRAILING = Regex("[-|•·]+\\s*$")

        private const val WORDMARK_TAG = "vltv_home_wordmark"

        private const val JANELA_NOVIDADE_MS = 7L * 24 * 60 * 60 * 1000

        private const val TMDB_TIMEOUT_MS = 8000

        // ✅ Destaque da semana vem da VPS (aba "Destaque da semana" do painel admin, a MESMA das TVs LG/Samsung).
        // Rota pública /lg/config: devolve destaque_ativo, destaque_tipo, destaque_nome, destaque_sinopse,
        // destaque_tmdb e destaque_imagem. Com a Home aberta, consulta a cada ~5 s (e na hora ao voltar pro app).
        @Volatile private var ultimoFetchDestaqueMs = 0L
        private const val INTERVALO_MINIMO_DESTAQUE_MS = 3_000L
        private const val INTERVALO_VIGIA_DESTAQUE_MS = 5_000L
        private const val URL_BASE_VPS = "https://api.vltvplay.tech"
        private const val PREF_DESTAQUE_JSON = "destaque_vps_json"
        private const val PREF_DESTAQUE_RESOLVIDO = "destaque_vps_resolvido"
        // ✅ NOVO: no modo "intercalar", troca entre destaque e placar a cada 10 s.
        private const val INTERVALO_INTERCALAR_MS = 10_000L
        // Duração do cross-fade entre destaque e placar (suave, sem pulo).
        private const val TROCA_SUAVE_MS = 900L
    }

    private class UntintableDrawable(private val base: Drawable) : Drawable() {
        override fun draw(canvas: Canvas) = base.draw(canvas)
        override fun setAlpha(alpha: Int) { base.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) {
        }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = base.intrinsicWidth
        override fun getIntrinsicHeight(): Int = base.intrinsicHeight
        override fun setBounds(left: Int, top: Int, right: Int, bottom: Int) {
            super.setBounds(left, top, right, bottom)
            base.setBounds(left, top, right, bottom)
        }
    }

    private fun fetchUrlComTimeout(urlStr: String, timeoutMs: Int = TMDB_TIMEOUT_MS): String {
        val connection = URL(urlStr).openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.requestMethod = "GET"
        return try {
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    // Pergunta ao gateway se os selos estão ligados. Se mudou, grava e redesenha a Home.
    private fun atualizarConfigSelos() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val base = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
                    .getString("dns", "")?.trim()?.removeSuffix("/") ?: ""
                if (base.isEmpty()) return@launch
                val cfg = JSONObject(fetchUrlComTimeout("$base/config", 8000))
                val nGeral = cfg.optBoolean("selos", true)
                val nNovidade = cfg.optBoolean("novidade", true)
                val nTop10 = cfg.optBoolean("top10", true)
                val nEpisodio = cfg.optBoolean("episodio", true)
                val nTemporada = cfg.optBoolean("temporada", true)
                val nEmBreve = cfg.optBoolean("embreve", true)
                val mudou = nGeral != selosAtivos || nNovidade != seloNovidade || nTop10 != seloTop10 ||
                    nEpisodio != seloEpisodio || nTemporada != seloTemporada || nEmBreve != seloEmBreve
                if (mudou) {
                    selosAtivos = nGeral
                    seloNovidade = nNovidade
                    seloTop10 = nTop10
                    seloEpisodio = nEpisodio
                    seloTemporada = nTemporada
                    seloEmBreve = nEmBreve
                    getSharedPreferences("vltv_home_prefs", Context.MODE_PRIVATE).edit()
                        .putBoolean("selos_ativos", nGeral)
                        .putBoolean("selo_novidade", nNovidade)
                        .putBoolean("selo_top10", nTop10)
                        .putBoolean("selo_episodio", nEpisodio)
                        .putBoolean("selo_temporada", nTemporada)
                        .putBoolean("selo_embreve", nEmBreve)
                        .apply()
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) popularTelaDoRepositorio()
                    }
                }
            } catch (e: Exception) {
                // sem resposta: mantém o último valor guardado
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            configurarOrientacaoAutomatica()

            binding = ActivityHomeBinding.inflate(layoutInflater)
            setContentView(binding.root)

            val prefs = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
            val savedName = prefs.getString("last_profile_name", null)
            val savedIcon = prefs.getString("last_profile_icon", null)

            currentProfile = intent.getStringExtra("PROFILE_NAME") ?: savedName ?: "Padrao"
            currentProfileIcon = intent.getStringExtra("PROFILE_ICON")
                ?.takeIf { it.isNotEmpty() }
                ?: savedIcon?.takeIf { it.isNotEmpty() }

            prefs.edit().apply {
                putString("last_profile_name", currentProfile)
                if (currentProfileIcon != null) putString("last_profile_icon", currentProfileIcon)
                apply()
            }

            val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
            windowInsetsController.isAppearanceLightStatusBars = false

            getSharedPreferences("vltv_home_prefs", Context.MODE_PRIVATE).let { sp ->
                selosAtivos = sp.getBoolean("selos_ativos", true)
                seloNovidade = sp.getBoolean("selo_novidade", true)
                seloTop10 = sp.getBoolean("selo_top10", true)
                seloEpisodio = sp.getBoolean("selo_episodio", true)
                seloTemporada = sp.getBoolean("selo_temporada", true)
                seloEmBreve = sp.getBoolean("selo_embreve", true)
            }

            setupSingleBanner()
            setupBottomNavigation()
            setupClicks()

            // ✅ NOVO: badge circular no botão de Downloads (header),
            // mostrando quantos downloads ainda não terminaram (na fila +
            // baixando + pausado) do perfil atual. Usa a LiveData que já
            // existe no StreamDao (getDownloadsByProfile) — atualiza
            // sozinho, sem polling, toda vez que a tabela "downloads" muda.
            if (!isTelevisionDevice()) observarBadgeDownloads()

            // Na TV o topo novo (igual ao da LG) já tem a logo; sem isso o nome aparecia duplicado.
            if (!TvHomeChrome.layoutDeTv(this)) {
                // A logo + nome agora fazem parte do cabeçalho (layout-port): não se adiciona mais o texto "VLTV" por cima do banner.
                ajustarHeaderParaStatusBar()
                configurarFadeDoHeaderNoScroll()
                alinharSeloDaLicenca()
            }

            if (ContentRepository.pronto) {
                popularTelaDoRepositorio()
            } else {
                ContentRepository.aoFicarPronto {
                    popularTelaDoRepositorio()
                }
                carregarDadosLocaisImediato()
            }

            // ✅ REMOVIDO: Toast de diagnóstico ("BANCO — Filmes: Top10=...")
            // que aparecia toda vez que a Home era notificada de uma
            // atualização parcial/total dos selos. Era só um debug interno
            // que ficou esquecido em produção e clientes estavam vendo essa
            // mensagem. O diagnóstico continua sendo calculado internamente
            // em TmdbSyncHelper.ultimoDiagnostico (útil em logcat), só não
            // é mais exibido na tela.

            removerOuvinteSync = SyncManager.registrarOuvinteNovidade {
                if (!isFinishing && !isDestroyed) {
                    popularTelaDoRepositorio()
                    // ✅ O catálogo acabou de chegar ao banco: se o destaque ainda não foi achado, tenta agora.
                    val dest = destaqueAplicado
                    val cardDest = binding.cardFeaturedBanner
                    if (dest != null && cardDest != null && !featuredBannerEncontrado) {
                        ultimaBuscaDestaqueMs = 0L
                        tentarAcharDestaqueDeNovo(cardDest, dest)
                    }
                }
            }
            SyncManager.sincronizarSeNecessario(applicationContext)
            SyncManager.iniciarSyncPeriodica(applicationContext)
            atualizarConfigSelos()

            // Pré-carrega o YouTube Music em segundo plano para a tela abrir instantaneamente
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    SpotifyPlayer.preCarregar(this)
                }
            }, 400L)

        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ✅ Cria (se ainda não existir) o container de overlay com o botão "Início" nativo fixo no topo
    // e anexa a WebView UMA única vez. Ao abrir ou fechar, só redimensiona entre MATCH_PARENT e 1x1
    // — sem nunca chamar removeView/addView (evita o picado de áudio).
    private fun garantirSpotifyOverlay(): Pair<FrameLayout, WebView>? {
        if (isFinishing || isDestroyed) return null
        val contentRoot = window.decorView.findViewById<ViewGroup>(android.R.id.content) ?: return null
        var overlay = spotifyOverlayContainer
        if (overlay == null) {
            overlay = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor(if (SpotifyPlayer.modoSpotify) "#121212" else "#030303"))
                elevation = 100f
                isClickable = false
                isFocusable = false
                visibility = View.VISIBLE
            }
            contentRoot.addView(overlay, FrameLayout.LayoutParams(1, 1))
            spotifyOverlayContainer = overlay
        }

        // Coluna fixa: barra superior (botão "Início") + WebView logo abaixo
        var coluna = overlay.findViewWithTag<LinearLayout>("coluna_musica")
        if (coluna == null) {
            coluna = LinearLayout(this).apply {
                tag = "coluna_musica"
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor(if (SpotifyPlayer.modoSpotify) "#121212" else "#030303"))
            }

            val barraTopo = LinearLayout(this).apply {
                tag = "barra_topo_musica"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(16.dp, 8.dp, 16.dp, 8.dp)
                setBackgroundColor(Color.parseColor(if (SpotifyPlayer.modoSpotify) "#121212" else "#030303"))
            }

            val btnInicio = TextView(this).apply {
                tag = "btn_inicio_musica"
                text = "Início"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(20.dp, 8.dp, 20.dp, 8.dp)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = 24.dp.toFloat()
                    setColor(
                        if (SpotifyPlayer.modoSpotify) Color.parseColor("#1DB954")
                        else Color.parseColor("#FF0033")
                    )
                }
                setOnClickListener {
                    SpotifyPlayer.recolherPlayerExpandido(comoVoltar = false) { fechou ->
                        if (fechou) {
                            postDelayed({ SpotifyPlayer.irPara(false) }, 200L)
                        } else {
                            SpotifyPlayer.irPara(false)
                        }
                    }
                }
            }

            barraTopo.addView(btnInicio)
            coluna.addView(
                barraTopo,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            overlay.addView(
                coluna,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        val wv = SpotifyPlayer.atual() ?: SpotifyPlayer.obter(this)
        if (wv.parent !== coluna) {
            (wv.parent as? ViewGroup)?.removeView(wv)
            coluna.addView(
                wv,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }
        SpotifyPlayer.overlayAtivoNaHome = true
        return Pair(overlay, wv)
    }

    private fun atualizarCorOverlayMusica() {
        val overlay = spotifyOverlayContainer ?: return
        val fundo = Color.parseColor(if (SpotifyPlayer.modoSpotify) "#121212" else "#030303")
        overlay.setBackgroundColor(fundo)
        overlay.findViewWithTag<View>("coluna_musica")?.setBackgroundColor(fundo)
        overlay.findViewWithTag<View>("barra_topo_musica")?.setBackgroundColor(fundo)
        overlay.findViewWithTag<TextView>("btn_inicio_musica")?.let { btn ->
            (btn.background as? android.graphics.drawable.GradientDrawable)?.setColor(
                if (SpotifyPlayer.modoSpotify) Color.parseColor("#1DB954")
                else Color.parseColor("#FF0033")
            )
        }
    }

    private fun abrirSpotifyOverlay() {
        val (overlay, wv) = garantirSpotifyOverlay() ?: return
        spotifyOverlayAberto = true
        SpotifyPlayer.telaAberta = true
        SpotifyPlayer.overlayAtivoNaHome = true

        overlay.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        atualizarCorOverlayMusica()
        overlay.isClickable = true
        overlay.isFocusable = true
        overlay.bringToFront()
        overlay.visibility = View.VISIBLE
        afastarOverlayDasBarras(overlay)

        SpotifyPlayer.expandirOuEncolherNoOverlay(wv, true)
        SpotifyPlayer.aplicarTemaSpotify()
    }

    // ✅ Mantém o YouTube Music abaixo da barra de status e acima dos botões do Android.
    private fun afastarOverlayDasBarras(overlay: FrameLayout) {
        val decor = window.decorView
        val barras = androidx.core.view.ViewCompat.getRootWindowInsets(decor)?.getInsets(
            androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                androidx.core.view.WindowInsetsCompat.Type.displayCutout()
        ) ?: return
        val area = overlay.parent as? View ?: return
        val posicao = IntArray(2)
        area.getLocationInWindow(posicao)
        val topo = (barras.top - posicao[1]).coerceAtLeast(0)
        val base = (barras.bottom - (decor.height - posicao[1] - area.height)).coerceAtLeast(0)
        overlay.setPadding(barras.left, topo, barras.right, base)
    }

    private fun fecharSpotifyOverlay() {
        spotifyOverlayAberto = false
        SpotifyPlayer.telaAberta = false

        val overlay = spotifyOverlayContainer ?: return
        val wv = SpotifyPlayer.atual()
        if (wv != null && wv.parent === overlay.findViewWithTag<View>("coluna_musica")) {
            SpotifyPlayer.expandirOuEncolherNoOverlay(wv, false)
        }
        overlay.setPadding(0, 0, 0, 0)
        overlay.layoutParams = FrameLayout.LayoutParams(1, 1)
        overlay.setBackgroundColor(Color.TRANSPARENT)
        overlay.isClickable = false
        overlay.isFocusable = false
        overlay.requestLayout()
    }

    private fun ajustarHeaderParaStatusBar() {
        val header = binding.headerLayout ?: return

        val statusBarHeightPx = run {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else (24 * resources.displayMetrics.density).toInt()
        }
        header.setPadding(header.paddingLeft, statusBarHeightPx, header.paddingRight, header.paddingBottom)
        val params = header.layoutParams
        if (params != null && params.height > 0) {
            params.height += statusBarHeightPx
            header.layoutParams = params
        }
    }

    // ✅ NOVO: no celular (retrato) o cabeçalho (logo VLTV PLAY à esquerda + botão de Downloads à direita) fica
    // FLUTUANDO por cima da tela. Antes ele ficava parado em cima das capas e das abas quando a Home rolava.
    // Agora ele some suavemente conforme a tela desce (some por completo em ~90dp de rolagem) e volta
    // suavemente quando a tela retorna ao topo. Sem rolagem = totalmente visível. Quando está invisível ele
    // também deixa de receber toque (o botão de Downloads não fica "fantasma" em cima das capas).
    private fun configurarFadeDoHeaderNoScroll() {
        if (resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_PORTRAIT) return
        val header = binding.headerLayout ?: return
        val rolagem = binding.nestedScrollView ?: return
        val raiz = binding.root as? ViewGroup
        val distanciaPx = 90.dp.toFloat()

        fun aplicar(scrollY: Int) {
            val alfa = (1f - scrollY / distanciaPx).coerceIn(0f, 1f)
            header.alpha = alfa
            if (header.visibility != View.GONE) {
                header.visibility = if (alfa <= 0.02f) View.INVISIBLE else View.VISIBLE
            }
            // A pílula de aviso da licença (ao lado do botão de Downloads) acompanha o cabeçalho.
            // Procura só entre os filhos diretos da raiz (barato — roda a cada pixel de rolagem).
            if (raiz != null) {
                for (i in 0 until raiz.childCount) {
                    val v = raiz.getChildAt(i)
                    if (v.tag == "faixa_aviso_licenca") {
                        v.alpha = alfa
                        v.isClickable = alfa > 0.02f
                    }
                }
            }
        }

        rolagem.setOnScrollChangeListener(
            androidx.core.widget.NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, _ -> aplicar(scrollY) }
        )
        // A tela pode abrir já rolada (voltando de outra tela): acerta o estado inicial.
        aplicar(rolagem.scrollY)
    }

    // ✅ Deixa o selo da licença ("Plano vence hoje") na mesma linha do botão de Downloads e da logo.
    // O selo é criado depois (LicencaHomeHelper), por isso o ajuste é feito a cada novo layout.
    private fun alinharSeloDaLicenca() {
        val raiz = binding.root as? ViewGroup ?: return
        raiz.viewTreeObserver.addOnGlobalLayoutListener {
            val selo = raiz.findViewWithTag<View>("faixa_aviso_licenca") ?: return@addOnGlobalLayoutListener
            val botao = binding.cardDownloads
            if (selo.height == 0 || botao.height == 0) return@addOnGlobalLayoutListener
            val posSelo = IntArray(2)
            val posBotao = IntArray(2)
            selo.getLocationInWindow(posSelo)
            botao.getLocationInWindow(posBotao)
            val diferenca = (posBotao[1] + botao.height / 2f) - (posSelo[1] + selo.height / 2f)
            if (kotlin.math.abs(diferenca) > 1f) selo.translationY += diferenca
        }
    }

    private fun adicionarWordmarkVLTV() {
        val contentRoot = window.decorView.findViewById<ViewGroup>(android.R.id.content)
        if (contentRoot.findViewWithTag<View>(WORDMARK_TAG) != null) return

        val statusBarHeightPx = run {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else (24 * resources.displayMetrics.density).toInt()
        }

        val wordmark = TextView(this).apply {
            tag = WORDMARK_TAG
            text = "VLTV"
            setTextColor(Color.WHITE)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.04f
            setShadowLayer(8f, 0f, 2f, Color.parseColor("#B3000000"))
            setPadding(20.dp, 0, 20.dp, 0)
            isClickable = false
            isFocusable = false
            elevation = 24f
        }

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = statusBarHeightPx + 10.dp
        }

        contentRoot.addView(wordmark, params)
        wordmarkRef = wordmark

        // ✅ AJUSTADO A PEDIDO: antes a logo "VLTV" ia sumindo aos poucos
        // conforme rolava (acompanhando a rolagem por ~160dp), o que
        // fazia ela "viajar" junto com a tela por cima de botões e capas
        // por um instante. Agora é um corte seco: ao menor sinal de
        // rolagem (poucos pixels) ela some na hora; ao voltar pro topo
        // exato, reaparece na hora. Não depende do id do container de
        // rolagem (seja NestedScrollView, RecyclerView etc).
        val anchor = binding.bannerViewPager ?: return
        val limiarSumicoPx = 6.dp.toFloat()

        anchor.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (wordmarkAnchorInitialTop == -1) {
                    val loc = IntArray(2)
                    anchor.getLocationOnScreen(loc)
                    if (loc[1] != 0) {
                        wordmarkAnchorInitialTop = loc[1]
                        anchor.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    }
                }
            }
        })

        val listener = ViewTreeObserver.OnScrollChangedListener {
            val wm = wordmarkRef ?: return@OnScrollChangedListener
            if (wordmarkAnchorInitialTop == -1) return@OnScrollChangedListener
            val loc = IntArray(2)
            anchor.getLocationOnScreen(loc)
            val scrolled = (wordmarkAnchorInitialTop - loc[1]).coerceAtLeast(0)
            val deveAparecer = scrolled <= limiarSumicoPx
            wm.alpha = if (deveAparecer) 1f else 0f
            wm.visibility = if (deveAparecer) View.VISIBLE else View.INVISIBLE
        }
        wordmarkScrollListener = listener
        binding.root.viewTreeObserver.addOnScrollChangedListener(listener)
    }

    private fun iniciarCarrosselBanner() {
        bannerHandler.removeCallbacksAndMessages(null)
        if (bannerFila.size < 2) return
        bannerHandler.postDelayed(object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                avancarBanner()
                bannerHandler.postDelayed(this, BANNER_INTERVALO_MS)
            }
        }, BANNER_INTERVALO_MS)
    }

    private fun avancarBanner() {
        if (bannerFila.isEmpty()) return
        bannerFilaIndex = (bannerFilaIndex + 1) % bannerFila.size
        val proximoItem = bannerFila[bannerFilaIndex]
        mostrarItemNoBanner(proximoItem)
    }

    private fun mostrarItemNoBanner(item: Any) {
        if (isFinishing || isDestroyed) return
        bannerItemAtual = item
        bannerAdapter.updateItem(item)
        // preCarregarProximoBanner() desligado: baixava imagens e consultava o TMDB em segundo plano durante o
        // carregamento inicial, disputando a rede com o catálogo no celular. A função continua abaixo, sem uso.
    }

    // Fluidez (como a LG, que prepara o próximo slide antes de trocar): resolve o backdrop/logo do PRÓXIMO
    // título em segundo plano e já deixa as imagens no cache do Glide. Quando o carrossel avança, a troca é instantânea.
    private var bannerPreloadJob: kotlinx.coroutines.Job? = null
    private fun preCarregarProximoBanner() {
        if (bannerFila.size < 2) return
        val prox = bannerFila[(bannerFilaIndex + 1) % bannerFila.size]
        var title = ""; var id = 0; var isSeries = false
        var logoSalva: String? = null; var tmdbIdSalvo: Int? = null; var backdropPathSalvo: String? = null
        when (prox) {
            is VodEntity -> { title = prox.name; id = prox.stream_id; isSeries = false
                logoSalva = prox.logo_url; tmdbIdSalvo = prox.tmdb_id; backdropPathSalvo = prox.backdrop_path }
            is SeriesEntity -> { title = prox.name; id = prox.series_id; isSeries = true
                logoSalva = prox.logo_url; tmdbIdSalvo = prox.tmdb_id; backdropPathSalvo = prox.backdrop_path }
            else -> return
        }
        val chave = "${if (isSeries) "tv" else "movie"}_$id"
        val clean = limparNomeExibicao(title)
        bannerPreloadJob?.cancel()
        bannerPreloadJob = lifecycleScope.launch(Dispatchers.IO) {
            val assets = bannerAssetsCache[chave]
                ?: buscarAssetsBanner(title, clean, isSeries, id, logoSalva, tmdbIdSalvo, backdropPathSalvo)
                    .also { bannerAssetsCache[chave] = it }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                try {
                    assets.backdropUrl?.takeIf { it.isNotBlank() }?.let {
                        Glide.with(this@HomeActivity).load(it).format(DecodeFormat.PREFER_RGB_565)
                            .diskCacheStrategy(DiskCacheStrategy.ALL).preload()
                    }
                    assets.logoUrl?.takeIf { it.isNotBlank() }?.let {
                        Glide.with(this@HomeActivity).load(it).diskCacheStrategy(DiskCacheStrategy.ALL).preload()
                    }
                } catch (e: Exception) {}
            }
        }
    }

    // Banner nunca mostra conteúdo adulto (nem no celular nem na TV), pelo nome do título.
    private fun bannerAdultoPorNome(item: Any): Boolean = when (item) {
        is VodEntity -> ParentalControlManager.isAdultName(item.name) || ParentalControlManager.isAdultName(item.title)
        is SeriesEntity -> ParentalControlManager.isAdultName(item.name)
        else -> false
    }

    private fun construirFilaBannerEIniciar() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Categorias adultas (pelo nome da categoria): filmes e séries delas também ficam fora do banner.
                val catsAdultasFilmes = try {
                    database.streamDao().getCategoriesByType("vod")
                        .filter { ParentalControlManager.isAdultName(it.category_name) }.map { it.category_id }.toSet()
                } catch (e: Exception) { emptySet<String>() }
                val catsAdultasSeries = try {
                    database.streamDao().getCategoriesByType("series")
                        .filter { ParentalControlManager.isAdultName(it.category_name) }.map { it.category_id }.toSet()
                } catch (e: Exception) { emptySet<String>() }
                fun bannerAdulto(item: Any): Boolean = bannerAdultoPorNome(item) || when (item) {
                    is VodEntity -> item.category_id in catsAdultasFilmes
                    is SeriesEntity -> item.category_id in catsAdultasSeries
                    else -> false
                }

                val top10Vods   = database.streamDao().getTop10Vods().filterNot { bannerAdulto(it) }
                val top10Series = database.streamDao().getTop10Series().filterNot { bannerAdulto(it) }

                val fila = mutableListOf<Any>()
                val maxLen = maxOf(top10Vods.size, top10Series.size)
                for (i in 0 until maxLen) {
                    if (i < top10Vods.size)   fila.add(top10Vods[i])
                    if (i < top10Series.size)  fila.add(top10Series[i])
                }

                val filaFinal: List<Any> = if (fila.isNotEmpty()) fila
                else listaCompletaParaSorteio.filterNot { bannerAdulto(it) }.shuffled().take(20)

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (filaFinal.isEmpty()) return@withContext

                    bannerFila.clear()
                    bannerFila.addAll(filaFinal)
                    bannerFilaIndex = 0

                    if (!bannerCarregado) {
                        bannerCarregado = true
                        mostrarItemNoBanner(bannerFila[0])
                    }

                    iniciarCarrosselBanner()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    val primeiroSemAdulto = listaCompletaParaSorteio.firstOrNull { !bannerAdultoPorNome(it) }
                    if (!bannerCarregado && primeiroSemAdulto != null) {
                        bannerCarregado = true
                        mostrarItemNoBanner(primeiroSemAdulto)
                    }
                }
            }
        }
    }

    private fun popularTelaDoRepositorio() {
        val localMovies = ContentRepository.vods
        val localSeries = ContentRepository.series

        if (localMovies.isEmpty() && localSeries.isEmpty()) {
            carregarDadosLocaisImediato()
            return
        }

        lifecycleScope.launch(Dispatchers.Default) {
            assinaturaTop10Home = try { calcularAssinaturaTop10() } catch (e: Exception) { null }
            // ✅ CORRIGIDO (Home vazia por ~5s ao reabrir o app): antes, TODO
            // o catálogo (17 mil+ filmes e 8 mil+ séries) era convertido em
            // VodItem aqui — cada conversão roda a limpeza de nome (várias
            // Regex) e, nas séries, cria um SimpleDateFormat — e só DEPOIS
            // disso a tela era desenhada (banner e fileiras são montados em
            // popularSections). Só que popularSections usa essas listas
            // completas apenas pra 2 coisas: as 20 primeiras (pré-carga de
            // capas) e as 10 últimas (fallback de Novidades). Então
            // convertemos só essas pontas — resultado idêntico, sem esperar
            // 25 mil conversões antes de mostrar a Home.
            val movieItems = amostraPontas(localMovies).map {
                it.paraItem()
            }
            val seriesItems = amostraPontas(localSeries).map {
                it.paraItem()
            }

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                agendarPopularSections(movieItems, seriesItems, localMovies, localSeries)
            }
        }
    }

    // ── Atualização silenciosa da Home ─────────────────────────────────────────
    // Na 1ª entrada a Home abre com o pouco que já está no aparelho; o Top 10 e as Novidades
    // chegam do servidor/sincronização alguns instantes depois. Esta vigia confere (consulta
    // minúscula no banco) se o Top 10 mudou desde que a tela foi desenhada e, se mudou, redesenha
    // sozinha — sem precisar fechar e abrir o app.
    @Volatile private var assinaturaTop10Home: String? = null
    private var vigiaAtualizacaoJob: kotlinx.coroutines.Job? = null

    private suspend fun calcularAssinaturaTop10(): String {
        val dao = database.streamDao()
        val filmes = dao.getTop10Vods().joinToString(",") { it.stream_id.toString() }
        val series = dao.getTop10Series().joinToString(",") { it.series_id.toString() }
        return "$filmes|$series"
    }

    private fun iniciarVigiaAtualizacaoSilenciosa() {
        vigiaAtualizacaoJob?.cancel()
        vigiaAtualizacaoJob = lifecycleScope.launch(Dispatchers.IO) {
            var rodadas = 0
            while (isActive && rodadas < 40) {
                // 1ª conferência logo ao voltar para a Home; depois a cada 6 s por ~4 min
                // (tempo de a sincronização da 1ª entrada terminar).
                if (rodadas > 0) delay(6_000L)
                rodadas++
                try {
                    val atual = calcularAssinaturaTop10()
                    val anterior = assinaturaTop10Home
                    if (anterior != null && anterior != atual) {
                        assinaturaTop10Home = atual
                        // Traz do banco as marcas novas (Top 10, Novidades) para a memória e redesenha.
                        val dao = database.streamDao()
                        val vods = dao.getAllVods()
                        val series = dao.getAllSeries()
                        if (vods.isNotEmpty()) ContentRepository.atualizarVods(vods)
                        if (series.isNotEmpty()) ContentRepository.atualizarSeries(series)
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) popularTelaDoRepositorio()
                        }
                    }
                } catch (e: Exception) {
                    // silencioso: tenta de novo na próxima rodada
                }
            }
        }
    }

    // ✅ NOVO: devolve só o que popularSections realmente lê das listas
    // completas — as 20 primeiras (take(20) em ativarModoSupersonico) e as
    // 10 últimas (takeLast(10) no fallback de Novidades). Se a lista tiver
    // 30 itens ou menos, devolve ela inteira (nada muda).
    private fun <T> amostraPontas(lista: List<T>): List<T> =
        if (lista.size <= 30) lista else lista.take(20) + lista.takeLast(10)

    private fun agendarPopularSections(
        movieItems: List<VodItem>,
        seriesItems: List<VodItem>,
        localMovies: List<VodEntity>,
        localSeries: List<SeriesEntity>
    ) {
        popularSectionsJob?.cancel()
        popularSectionsJob = lifecycleScope.launch(Dispatchers.Main) {
            delay(300)
            if (isFinishing || isDestroyed) return@launch
            popularSections(movieItems, seriesItems, localMovies, localSeries)
        }
    }

    private fun popularSections(
        movieItems: List<VodItem>,
        seriesItems: List<VodItem>,
        localMovies: List<VodEntity>,
        localSeries: List<SeriesEntity>
    ) {
        val filmesOrdenadosItems = if (localMovies.isNotEmpty()) {
            localMovies.sortedWith(
                compareByDescending<VodEntity> { it.is_novidade }
                    .thenByDescending { it.tmdb_release_date ?: "" }
                    .thenByDescending { it.added }
            ).take(20).map {
                it.paraItem()
            }
        } else emptyList()

        // ✅ CORRIGIDO: antes a ordenação só olhava pra is_novidade (que só
        // vale pra lançamento com ano ≥ 2025) e datas — uma série antiga
        // (ex: 2022) que ganhou temporada/episódio novo agora nunca subia
        // ao topo, porque nada aqui checava os selos de atividade. Agora
        // "tem Nova Temporada ou Novo Episódio ativo" vem ANTES de
        // is_novidade — atividade real (algo saiu AGORA) pesa mais do que
        // só a data de lançamento original do título.
        val seriesOrdenadasItems = if (localSeries.isNotEmpty()) {
            localSeries.sortedWith(
                compareByDescending<SeriesEntity> { it.is_nova_temporada == 1 || it.is_novo_episodio == 1 }
                    .thenByDescending { it.is_novidade }
                    .thenByDescending { it.tmdb_flag_marcado_em }
                    .thenByDescending { it.tmdb_release_date ?: "" }
                    .thenByDescending { it.last_modified }
            ).take(20).map {
                it.paraItem()
            }
        } else emptyList()

        if (localMovies.isNotEmpty()) {
            val listaExibicaoFilmes = filmesOrdenadosItems.take(20)

            binding.rvRecentlyAdded.setItemViewCacheSize(20)
            binding.rvRecentlyAdded.adapter = HomeRowAdapter(listaExibicaoFilmes) { selectedItem ->
                val intent = Intent(this@HomeActivity, DetailsActivity::class.java)
                intent.putExtra("stream_id", selectedItem.id.toIntOrNull() ?: 0)
                intent.putExtra("name", selectedItem.name)
                intent.putExtra("icon", selectedItem.streamIcon)
                intent.putExtra("PROFILE_NAME", currentProfile)
                intent.putExtra("is_series", false)
                startActivity(intent)
            }
        }

        if (localSeries.isNotEmpty()) {
            val listaExibicaoSeries = seriesOrdenadasItems.take(20)

            binding.rvRecentSeries.setItemViewCacheSize(20)
            binding.rvRecentSeries.adapter = HomeRowAdapter(listaExibicaoSeries) { selectedItem ->
                val intent = Intent(this@HomeActivity, SeriesDetailsActivity::class.java)
                intent.putExtra("series_id", selectedItem.id.toIntOrNull() ?: 0)
                intent.putExtra("name", selectedItem.name)
                intent.putExtra("icon", selectedItem.streamIcon)
                intent.putExtra("PROFILE_NAME", currentProfile)
                intent.putExtra("is_series", true)
                startActivity(intent)
            }
        }

        top10FilmesJob?.cancel()
        top10FilmesJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                var top10DbVods = database.streamDao().getTop10Vods()
                // ✅ CORRIGIDO: antes caía no fallback (TMDB trending, sem
                // curadoria de atualidade) sempre que o banco tivesse MENOS
                // DE 10 itens — descartando um Top 10 real parcial (ex: 6
                // dos 10 títulos da Netflix bateram no catálogo) por um
                // fallback pior. Agora só usa o fallback quando o banco não
                // tem NENHUM item — confia no Top 10 real sempre que ele
                // encontrar pelo menos um título.
                if (top10DbVods.isEmpty()) {
                    val cache = top10FilmesTmdbCache
                    top10DbVods = if (cache != null) {
                        cache
                    } else {
                        val resultado = buscarTop10FilmesAgora()
                        if (resultado.isNotEmpty()) top10FilmesTmdbCache = resultado
                        resultado
                    }
                }
                val top10Items = top10DbVods.map {
                    it.paraItem()
                }
                val top10Final = if (top10Items.isNotEmpty()) top10Items else filmesOrdenadosItems.take(10)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (top10Final.isNotEmpty()) {
                        aplicarTop10Filmes(top10Final)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    val fallback = filmesOrdenadosItems.take(10)
                    if (fallback.isNotEmpty()) {
                        aplicarTop10Filmes(fallback)
                    }
                }
            }
        }

        top10SeriesJob?.cancel()
        top10SeriesJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                var top10DbSeries = database.streamDao().getTop10Series()
                // ✅ CORRIGIDO: mesma mudança acima, agora pras séries.
                if (top10DbSeries.isEmpty()) {
                    val cache = top10SeriesTmdbCache
                    top10DbSeries = if (cache != null) {
                        cache
                    } else {
                        val resultado = buscarTop10SeriesAgora()
                        if (resultado.isNotEmpty()) top10SeriesTmdbCache = resultado
                        resultado
                    }
                }
                val top10Items = top10DbSeries.map {
                    it.paraItem()
                }
                val top10Final = if (top10Items.isNotEmpty()) top10Items else seriesOrdenadasItems.take(10)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (top10Final.isNotEmpty()) {
                        aplicarTop10Series(top10Final)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    val fallback = seriesOrdenadasItems.take(10)
                    if (fallback.isNotEmpty()) {
                        aplicarTop10Series(fallback)
                    }
                }
            }
        }

        // ✅ Top 10 Brasil (ranking oficial Netflix por país, vindo do
        // vltv-backend). O ranking em si continua sendo o oficial, sem
        // mistura — mas agora passa por completarTop10BrasilFilmes()/
        // completarTop10BrasilSeries() antes de exibir: 1) tira qualquer
        // duplicata (mesmo título em 2 ranks diferentes), 2) se sobrar
        // menos de 10 (rank oficial incompleto porque nem tudo bateu no
        // catálogo do painel), completa com tendência TMDB — sempre no
        // FINAL da lista. Só esconde a fileira inteira se não sobrar
        // NADA depois disso (backend não configurado, ou nada bateu).
        top10FilmesBrasilJob?.cancel()
        top10FilmesBrasilJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val top10DbVodsBrasil = database.streamDao().getTop10VodsBrasil()
                val itens = completarTop10BrasilFilmes(top10DbVodsBrasil)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (itens.isNotEmpty()) aplicarTop10FilmesBrasil(itens) else esconderTop10FilmesBrasil()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) esconderTop10FilmesBrasil()
                }
            }
        }

        top10SeriesBrasilJob?.cancel()
        top10SeriesBrasilJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val top10DbSeriesBrasil = database.streamDao().getTop10SeriesBrasil()
                val itens = completarTop10BrasilSeries(top10DbSeriesBrasil)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (itens.isNotEmpty()) aplicarTop10SeriesBrasil(itens) else esconderTop10SeriesBrasil()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) esconderTop10SeriesBrasil()
                }
            }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val novidadesDbFilmes = database.streamDao().getNovidadesVods()
                val novidadesDbSeries = database.streamDao().getNovidadesSeries()
                val novidades: List<VodItem>
                val seriesIds: Set<String>
                if (novidadesDbFilmes.isNotEmpty() || novidadesDbSeries.isNotEmpty()) {
                    val filmeItems = novidadesDbFilmes.map {
                        it.paraItem()
                    }
                    val serieItems = novidadesDbSeries.map {
                        it.paraItem()
                    }
                    novidades = (filmeItems + serieItems).take(20)
                    seriesIds = novidadesDbSeries.map { it.series_id.toString() }.toSet()
                } else {
                    val novidadesFilmes = movieItems.takeLast(10)
                    val novidadesSeries = seriesItems.takeLast(10)
                    novidades = (novidadesFilmes + novidadesSeries).shuffled().take(20)
                    seriesIds = novidadesSeries.map { it.id }.toSet()
                }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (novidades.isNotEmpty()) {
                        binding.rvNovidades?.itemAnimator = null
                        binding.rvNovidades?.adapter = HomeRowAdapter(novidades, compact = true) { selectedItem ->
                            val ehSerie = seriesIds.contains(selectedItem.id)
                            val intent = if (ehSerie)
                                Intent(this@HomeActivity, SeriesDetailsActivity::class.java).apply { putExtra("series_id", selectedItem.id.toIntOrNull() ?: 0) }
                            else
                                Intent(this@HomeActivity, DetailsActivity::class.java).apply { putExtra("stream_id", selectedItem.id.toIntOrNull() ?: 0) }
                            intent.putExtra("name", selectedItem.name)
                            intent.putExtra("icon", selectedItem.streamIcon)
                            intent.putExtra("PROFILE_NAME", currentProfile)
                            startActivity(intent)
                        }
                    }
                }
            } catch (e: Exception) { e.printStackTrace() }
        }

        listaCompletaParaSorteio = (localMovies + localSeries)
        construirFilaBannerEIniciar()
        ativarModoSupersonico(movieItems, seriesItems)
        carregarContinuarAssistindoLocal()
    }

    private fun aplicarTop10Filmes(lista: List<VodItem>) {
        val onClick: (VodItem) -> Unit = { selectedItem ->
            val intent = Intent(this@HomeActivity, DetailsActivity::class.java)
            intent.putExtra("stream_id", selectedItem.id.toIntOrNull() ?: 0)
            intent.putExtra("name", selectedItem.name)
            intent.putExtra("icon", selectedItem.streamIcon)
            intent.putExtra("PROFILE_NAME", currentProfile)
            intent.putExtra("is_series", false)
            startActivity(intent)
        }
        val existente = top10MoviesAdapterRef
        if (existente != null) {
            existente.updateList(lista)
        } else {
            binding.rvTop10Movies?.itemAnimator = null
            val novoAdapter = Top10Adapter(lista, onClick)
            top10MoviesAdapterRef = novoAdapter
            binding.rvTop10Movies?.adapter = novoAdapter
        }
    }

    private fun aplicarTop10Series(lista: List<VodItem>) {
        val onClick: (VodItem) -> Unit = { selectedItem ->
            val intent = Intent(this@HomeActivity, SeriesDetailsActivity::class.java)
            intent.putExtra("series_id", selectedItem.id.toIntOrNull() ?: 0)
            intent.putExtra("name", selectedItem.name)
            intent.putExtra("icon", selectedItem.streamIcon)
            intent.putExtra("PROFILE_NAME", currentProfile)
            intent.putExtra("is_series", true)
            startActivity(intent)
        }
        val existente = top10SeriesAdapterRef
        if (existente != null) {
            existente.updateList(lista)
        } else {
            binding.rvTop10Series?.itemAnimator = null
            val novoAdapter = Top10Adapter(lista, onClick)
            top10SeriesAdapterRef = novoAdapter
            binding.rvTop10Series?.adapter = novoAdapter
        }
    }

    // ✅ NOVO: Top 10 Filmes BRASIL — mesmo padrão de aplicarTop10Filmes(),
    // mostrando o header + RecyclerView (ambos começam GONE no layout).
    private fun aplicarTop10FilmesBrasil(lista: List<VodItem>) {
        binding.llTop10FilmesBrasilHeader?.visibility = View.VISIBLE
        binding.rvTop10MoviesBrasil?.visibility = View.VISIBLE
        val onClick: (VodItem) -> Unit = { selectedItem ->
            val intent = Intent(this@HomeActivity, DetailsActivity::class.java)
            intent.putExtra("stream_id", selectedItem.id.toIntOrNull() ?: 0)
            intent.putExtra("name", selectedItem.name)
            intent.putExtra("icon", selectedItem.streamIcon)
            intent.putExtra("PROFILE_NAME", currentProfile)
            intent.putExtra("is_series", false)
            startActivity(intent)
        }
        val existente = top10MoviesBrasilAdapterRef
        if (existente != null) {
            existente.updateList(lista)
        } else {
            binding.rvTop10MoviesBrasil?.itemAnimator = null
            val novoAdapter = Top10Adapter(lista, onClick)
            top10MoviesBrasilAdapterRef = novoAdapter
            binding.rvTop10MoviesBrasil?.adapter = novoAdapter
        }
    }

    private fun esconderTop10FilmesBrasil() {
        binding.llTop10FilmesBrasilHeader?.visibility = View.GONE
        binding.rvTop10MoviesBrasil?.visibility = View.GONE
    }

    // ✅ NOVO: Top 10 Séries BRASIL — mesma ideia acima, agora pra séries.
    private fun aplicarTop10SeriesBrasil(lista: List<VodItem>) {
        binding.llTop10SeriesBrasilHeader?.visibility = View.VISIBLE
        binding.rvTop10SeriesBrasil?.visibility = View.VISIBLE
        val onClick: (VodItem) -> Unit = { selectedItem ->
            val intent = Intent(this@HomeActivity, SeriesDetailsActivity::class.java)
            intent.putExtra("series_id", selectedItem.id.toIntOrNull() ?: 0)
            intent.putExtra("name", selectedItem.name)
            intent.putExtra("icon", selectedItem.streamIcon)
            intent.putExtra("PROFILE_NAME", currentProfile)
            intent.putExtra("is_series", true)
            startActivity(intent)
        }
        val existente = top10SeriesBrasilAdapterRef
        if (existente != null) {
            existente.updateList(lista)
        } else {
            binding.rvTop10SeriesBrasil?.itemAnimator = null
            val novoAdapter = Top10Adapter(lista, onClick)
            top10SeriesBrasilAdapterRef = novoAdapter
            binding.rvTop10SeriesBrasil?.adapter = novoAdapter
        }
    }

    private fun esconderTop10SeriesBrasil() {
        binding.llTop10SeriesBrasilHeader?.visibility = View.GONE
        binding.rvTop10SeriesBrasil?.visibility = View.GONE
    }

    // ✅ NOVO: aceita um conjunto de stream_id pra EXCLUIR da busca (usado
    // pelo preenchimento do Top 10 Brasil — ver completarTop10BrasilFilmes
    // — pra não repetir um filme que já apareceu na própria fileira).
    // Comportamento antigo preservado: chamar sem argumento (excluir
    // vazio) continua igual ao Top 10 Mundial.
    private suspend fun buscarTop10FilmesAgora(excluir: Set<Int> = emptySet()): List<VodEntity> {
        return try {
            val tmdbUrl = "https://api.themoviedb.org/3/trending/movie/week?api_key=$TMDB_API_KEY&language=pt-BR&region=BR"
            val tmdbResults = JSONObject(fetchUrlComTimeout(tmdbUrl)).getJSONArray("results")
            val limite = minOf(tmdbResults.length(), 20)
            val candidatos = (0 until limite).map { tmdbResults.getJSONObject(it) }

            val vodsEncontrados = coroutineScope {
                candidatos.map { obj ->
                    async {
                        val tituloPt   = obj.optString("title", "")
                        val tituloOrig = obj.optString("original_title", "")
                        queryVodEntityExato(tituloOrig, excluir)
                            ?: queryVodEntityExato(tituloPt, excluir)
                            ?: queryVodEntity(likeExato(tituloOrig), excluir)
                            ?: queryVodEntity(likeExato(tituloPt), excluir)
                            ?: palavraMaisLonga(tituloOrig)?.let { queryVodEntity("%$it%", excluir) }
                            ?: palavraMaisLonga(tituloPt)?.let { queryVodEntity("%$it%", excluir) }
                    }
                }.awaitAll()
            }

            val idsVistos = mutableSetOf<Int>()
            val resultado = mutableListOf<VodEntity>()
            for (vod in vodsEncontrados) {
                if (vod == null) continue
                if (idsVistos.add(vod.stream_id)) {
                    resultado.add(vod)
                    if (resultado.size >= 10) break
                }
            }
            resultado
        } catch (e: Exception) { emptyList() }
    }

    // ✅ NOVO: mesma ideia acima, pra série.
    private suspend fun buscarTop10SeriesAgora(excluir: Set<Int> = emptySet()): List<SeriesEntity> {
        return try {
            val tmdbUrl = "https://api.themoviedb.org/3/trending/tv/week?api_key=$TMDB_API_KEY&language=pt-BR&region=BR"
            val tmdbResults = JSONObject(fetchUrlComTimeout(tmdbUrl)).getJSONArray("results")
            val limite = minOf(tmdbResults.length(), 20)
            val candidatos = (0 until limite).map { tmdbResults.getJSONObject(it) }

            val seriesEncontradas = coroutineScope {
                candidatos.map { obj ->
                    async {
                        val tituloPt   = obj.optString("name", "")
                        val tituloOrig = obj.optString("original_name", "")
                        querySerieEntityExato(tituloOrig, excluir)
                            ?: querySerieEntityExato(tituloPt, excluir)
                            ?: querySerieEntity(likeExato(tituloOrig), excluir)
                            ?: querySerieEntity(likeExato(tituloPt), excluir)
                            ?: palavraMaisLonga(tituloOrig)?.let { querySerieEntity("%$it%", excluir) }
                            ?: palavraMaisLonga(tituloPt)?.let { querySerieEntity("%$it%", excluir) }
                    }
                }.awaitAll()
            }

            val idsVistos = mutableSetOf<Int>()
            val resultado = mutableListOf<SeriesEntity>()
            for (serie in seriesEncontradas) {
                if (serie == null) continue
                if (idsVistos.add(serie.series_id)) {
                    resultado.add(serie)
                    if (resultado.size >= 10) break
                }
            }
            resultado
        } catch (e: Exception) { emptyList() }
    }

    // ✅ NOVO: monta a versão final da fileira "Top 10 Filmes Brasil" —
    // 1) tira duplicata (mesmo tmdb_id, ou mesmo título normalizado
    //    quando não tem tmdb_id ainda) mantendo a ordem de rank oficial
    //    que veio do vltv-backend; 2) se sobrar menos de 10 depois de
    //    tirar duplicata (ou se o backend só encontrou 8/9 no catálogo
    //    do painel), completa o resto com a MESMA tendência TMDB usada
    //    no Top 10 Mundial — sempre no FINAL da lista, sem embaralhar o
    //    ranking oficial já validado.
    private suspend fun completarTop10BrasilFilmes(brutos: List<VodEntity>): List<VodItem> {
        // ✅ CORRIGIDO: mesma regra de duplicata das séries (mesmo
        // stream_id, mesmo tmdb_id OU mesmo título normalizado).
        val idsTmdbVistos = mutableSetOf<Int>()
        val titulosVistos = mutableSetOf<String>()
        val semDuplicata = mutableListOf<VodEntity>()

        fun tentarAdicionar(vod: VodEntity) {
            val titulo = TituloCleaner.normalizarParaComparacao(vod.name)
            val tmdbId = vod.tmdb_id
            val repetido = semDuplicata.any { it.stream_id == vod.stream_id } ||
                (tmdbId != null && tmdbId in idsTmdbVistos) ||
                (titulo.isNotBlank() && titulo in titulosVistos)
            if (repetido) return
            semDuplicata.add(vod)
            if (tmdbId != null) idsTmdbVistos.add(tmdbId)
            if (titulo.isNotBlank()) titulosVistos.add(titulo)
        }

        for (vod in brutos) tentarAdicionar(vod)

        if (semDuplicata.size < 10) {
            try {
                val idsUsados = semDuplicata.map { it.stream_id }.toSet()
                val chaveCache = idsUsados.sorted().joinToString(",")
                val extras = top10FilmesBrasilExtrasCache[chaveCache]
                    ?: buscarTop10FilmesAgora(idsUsados).also {
                        if (it.isNotEmpty()) top10FilmesBrasilExtrasCache[chaveCache] = it
                    }
                for (extra in extras) {
                    if (semDuplicata.size >= 10) break
                    tentarAdicionar(extra)
                }
            } catch (e: Exception) { e.printStackTrace() }
        }

        return semDuplicata.take(10).map { it.paraItem() }
    }

    // ✅ NOVO: mesma ideia acima, pra "Top 10 Séries Brasil" — com dois
    // acertos a mais (ver mesclarSeriesBr e resolverSerieTmdbBr):
    //  1) a MESMA série cadastrada 2x no painel com nomes DIFERENTES (ex:
    //     "Adim Farah" — título original — e "Meu Nome e Farah" — título
    //     brasileiro) vira UM card só, na posição da melhor colocada; e
    //  2) o nome exibido passa a ser o nome OFICIAL em português do
    //     Brasil que o TMDB devolve (ex: "Meu Nome é Farah").
    // Se o TMDB não responder (sem internet, série não encontrada), cai
    // exatamente no comportamento anterior: nome do catálogo + tirar
    // duplicata por id / tmdb_id / título igual.
    private data class SerieTmdbBr(val id: Int, val nomePt: String, val nomeOriginal: String)

    private data class SerieBrCandidata(
        val serie: SeriesEntity,
        val tmdbId: Int?,
        val nomePt: String?,
        val nomeOriginal: String?
    )

    private suspend fun completarTop10BrasilSeries(brutos: List<SeriesEntity>): List<VodItem> {
        val finais = mutableListOf<SerieBrCandidata>()
        mesclarSeriesBr(resolverCandidatasBr(brutos), finais, permitirTrocar = true)

        if (finais.size < 10) {
            try {
                // Exclui TODAS as séries que já vieram do ranking (inclusive
                // a "gêmea" que foi descartada como duplicata), senão o
                // preenchimento por tendência podia trazê-la de volta.
                val idsExcluidos = brutos.map { it.series_id }.toSet()
                val chaveCache = idsExcluidos.sorted().joinToString(",")
                val extras = top10SeriesBrasilExtrasCache[chaveCache]
                    ?: buscarTop10SeriesAgora(idsExcluidos).also {
                        if (it.isNotEmpty()) top10SeriesBrasilExtrasCache[chaveCache] = it
                    }
                val extrasCandidatas = resolverCandidatasBr(extras)
                mesclarSeriesBr(extrasCandidatas, finais, permitirTrocar = false)
            } catch (e: Exception) { e.printStackTrace() }
        }

        return finais.take(10).map { c ->
            val item = c.serie.paraItem()
            c.nomePt?.takeIf { it.isNotBlank() }?.let { nome -> item.copy(name = nome) } ?: item
        }
    }

    // Consulta o TMDB (em paralelo, com cache em memória) e devolve cada
    // série junto com tmdb_id e nome pt-BR quando foi possível descobrir.
    private suspend fun resolverCandidatasBr(lista: List<SeriesEntity>): List<SerieBrCandidata> {
        try {
            coroutineScope {
                lista.map { s -> async { resolverSerieTmdbBr(s) } }.awaitAll()
            }
        } catch (e: Exception) { e.printStackTrace() }
        return lista.map { s ->
            val info = serieTmdbBrCache[s.series_id]
            SerieBrCandidata(s, info?.id ?: s.tmdb_id, info?.nomePt, info?.nomeOriginal)
        }
    }

    // Só aceita resultado do TMDB cujo título (pt-BR ou original) seja
    // IGUAL ao nome do catálogo depois de normalizar (sem acento, caixa,
    // tarjas) — bem conservador de propósito, pra nunca juntar duas séries
    // diferentes. Se a série já tem tmdb_id no banco, só busca o nome pt-BR.
    private suspend fun resolverSerieTmdbBr(serie: SeriesEntity): SerieTmdbBr? {
        serieTmdbBrCache[serie.series_id]?.let { return it }

        val resolvida: SerieTmdbBr? = withContext(Dispatchers.IO) {
            try {
                val tmdbIdLocal = serie.tmdb_id
                if (tmdbIdLocal != null) {
                    val url = "https://api.themoviedb.org/3/tv/$tmdbIdLocal" +
                        "?api_key=$TMDB_API_KEY&language=pt-BR"
                    val detalhes = JSONObject(fetchUrlComTimeout(url, 5000))
                    val nome = detalhes.optString("name", "")
                    if (nome.isNotBlank()) {
                        SerieTmdbBr(tmdbIdLocal, nome, detalhes.optString("original_name", ""))
                    } else null
                } else {
                    val limpo = TituloCleaner.limparParaBusca(serie.name)
                    val alvo = normalizarTituloTmdbBr(limpo)
                    if (alvo.isBlank()) return@withContext null

                    val query = URLEncoder.encode(limpo, "UTF-8")
                    val url = "https://api.themoviedb.org/3/search/tv" +
                        "?api_key=$TMDB_API_KEY&query=$query&language=pt-BR&page=1"
                    val results = JSONObject(fetchUrlComTimeout(url, 5000)).optJSONArray("results")
                        ?: return@withContext null

                    var melhor: SerieTmdbBr? = null
                    var melhorPontuacao = 0
                    for (i in 0 until minOf(results.length(), 10)) {
                        val obj = results.getJSONObject(i)
                        val id = obj.optInt("id", 0)
                        val nome = obj.optString("name", "")
                        if (id <= 0 || nome.isBlank()) continue
                        val score = when {
                            alvo == normalizarTituloTmdbBr(nome) -> 100
                            alvo == normalizarTituloTmdbBr(obj.optString("original_name", "")) -> 95
                            else -> 0
                        }
                        if (score > melhorPontuacao) {
                            melhorPontuacao = score
                            melhor = SerieTmdbBr(id, nome, obj.optString("original_name", ""))
                        }
                    }
                    melhor
                }
            } catch (e: Exception) { null }
        }

        if (resolvida != null) serieTmdbBrCache[serie.series_id] = resolvida
        return resolvida
    }

    // Normaliza pra comparar títulos. O "ı" turco (sem ponto) não é
    // tratado pelo normalizador padrão e sumiria da palavra — ex: "Adım
    // Farah" viraria "adm farah" e nunca bateria com "Adim Farah".
    private fun normalizarTituloTmdbBr(titulo: String): String =
        TituloCleaner.normalizarParaComparacao(titulo.replace('ı', 'i').replace('İ', 'I'))

    // "É a mesma série?" — mesmo series_id, mesmo tmdb_id, mesmo título de
    // catálogo, OU o nome oficial pt-BR de uma bate com o título (ou o
    // nome oficial) da outra.
    private fun mesmaSerieBr(a: SerieBrCandidata, b: SerieBrCandidata): Boolean {
        if (a.serie.series_id == b.serie.series_id) return true
        val ta = a.tmdbId
        val tb = b.tmdbId
        if (ta != null && ta == tb) return true

        val catalogoA = normalizarTituloTmdbBr(a.serie.name)
        val catalogoB = normalizarTituloTmdbBr(b.serie.name)
        if (catalogoA.isNotBlank() && catalogoA == catalogoB) return true

        val ptA = a.nomePt?.let { normalizarTituloTmdbBr(it) }.orEmpty()
        val ptB = b.nomePt?.let { normalizarTituloTmdbBr(it) }.orEmpty()
        if (ptA.isNotBlank() && (ptA == ptB || ptA == catalogoB)) return true
        if (ptB.isNotBlank() && ptB == catalogoA) return true

        // Título ORIGINAL do TMDB (ex: "Adım Farah") bate com o nome de
        // catálogo da outra — cobre o caso em que o TMDB só achou uma das
        // duas entradas (a de nome em português) e a outra tem o nome
        // original no catálogo ("Adim Farah").
        val origA = a.nomeOriginal?.let { normalizarTituloTmdbBr(it) }.orEmpty()
        val origB = b.nomeOriginal?.let { normalizarTituloTmdbBr(it) }.orEmpty()
        if (origA.isNotBlank() && origA == catalogoB) return true
        if (origB.isNotBlank() && origB == catalogoA) return true
        return false
    }

    // A entrada "brasileira" é a que já se chama, no catálogo, igual ao
    // nome oficial pt-BR (ex: "Meu Nome e Farah" = "Meu Nome é Farah").
    private fun ehEntradaPtBr(c: SerieBrCandidata): Boolean {
        val pt = c.nomePt?.let { normalizarTituloTmdbBr(it) }.orEmpty()
        return pt.isNotBlank() && pt == normalizarTituloTmdbBr(c.serie.name)
    }

    // Junta as candidatas em `base` (que já é a lista final, em ordem de
    // ranking) tirando repetidas. A repetida ocupa a posição da primeira
    // que apareceu; se permitirTrocar, a entrada "brasileira" assume o
    // lugar da outra (mesma posição, mesmo rank).
    private fun mesclarSeriesBr(
        candidatas: List<SerieBrCandidata>,
        base: MutableList<SerieBrCandidata>,
        permitirTrocar: Boolean
    ) {
        for (c in candidatas) {
            val idx = base.indexOfFirst { mesmaSerieBr(it, c) }
            if (idx < 0) {
                base.add(c)
            } else if (permitirTrocar && !ehEntradaPtBr(base[idx]) && ehEntradaPtBr(c)) {
                base[idx] = c
            }
        }
    }

    // ✅ Delega a limpeza de tags pro TituloCleaner (fonte única). Essa
    // função não tem ligação nenhuma com o banner — só é usada no fallback
    // de busca do Top 10.
    private fun normalizarTituloParaMatch(titulo: String): String =
        TituloCleaner.limparParaBusca(titulo)

    private suspend fun queryVodEntityExato(titulo: String, excluir: Set<Int>): VodEntity? =
        withContext(Dispatchers.IO) {
            val tituloLimpo = normalizarTituloParaMatch(titulo)
            if (tituloLimpo.isBlank()) return@withContext null
            val cursor = database.openHelper.readableDatabase.query(
                "SELECT stream_id, name, title, stream_icon, container_extension, rating, " +
                "category_id, added, logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path " +
                "FROM vod_streams WHERE name = ? COLLATE NOCASE LIMIT 10",
                arrayOf(tituloLimpo)
            )
            var resultado: VodEntity? = null
            while (cursor.moveToNext()) {
                val id = cursor.getInt(0)
                if (!excluir.contains(id)) {
                    resultado = VodEntity(
                        stream_id           = id,
                        name                = cursor.getString(1),
                        title               = cursor.getString(2),
                        stream_icon         = cursor.getString(3),
                        container_extension = cursor.getString(4),
                        rating              = cursor.getString(5),
                        category_id         = cursor.getString(6),
                        added               = cursor.getLong(7),
                        logo_url            = cursor.getString(8),
                        tmdb_rank           = cursor.getInt(9),
                        tmdb_release_date   = cursor.getString(10),
                        is_top10            = cursor.getInt(11),
                        is_novidade         = cursor.getInt(12),
                        tmdb_id             = if (cursor.isNull(13)) null else cursor.getInt(13),
                        backdrop_path       = cursor.getString(14)
                    )
                    break
                }
            }
            cursor.close()
            resultado
        }

    private suspend fun querySerieEntityExato(titulo: String, excluir: Set<Int>): SeriesEntity? =
        withContext(Dispatchers.IO) {
            val tituloLimpo = normalizarTituloParaMatch(titulo)
            if (tituloLimpo.isBlank()) return@withContext null
            val cursor = database.openHelper.readableDatabase.query(
                "SELECT series_id, name, cover, rating, category_id, last_modified, " +
                "logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path " +
                "FROM series_streams WHERE name = ? COLLATE NOCASE LIMIT 10",
                arrayOf(tituloLimpo)
            )
            var resultado: SeriesEntity? = null
            while (cursor.moveToNext()) {
                val id = cursor.getInt(0)
                if (!excluir.contains(id)) {
                    resultado = SeriesEntity(
                        series_id         = id,
                        name              = cursor.getString(1),
                        cover             = cursor.getString(2),
                        rating            = cursor.getString(3),
                        category_id       = cursor.getString(4),
                        last_modified     = cursor.getLong(5),
                        logo_url          = cursor.getString(6),
                        tmdb_rank         = cursor.getInt(7),
                        tmdb_release_date = cursor.getString(8),
                        is_top10          = cursor.getInt(9),
                        is_novidade       = cursor.getInt(10),
                        tmdb_id           = if (cursor.isNull(11)) null else cursor.getInt(11),
                        backdrop_path     = cursor.getString(12)
                    )
                    break
                }
            }
            cursor.close()
            resultado
        }

    private suspend fun querySerieEntidadesExatoTodos(titulo: String): List<SeriesEntity> =
        withContext(Dispatchers.IO) {
            val tituloLimpo = normalizarTituloParaMatch(titulo)
            if (tituloLimpo.isBlank()) return@withContext emptyList()
            val cursor = database.openHelper.readableDatabase.query(
                "SELECT series_id, name, cover, rating, category_id, last_modified, " +
                "logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path " +
                "FROM series_streams WHERE name = ? COLLATE NOCASE",
                arrayOf(tituloLimpo)
            )
            val resultado = mutableListOf<SeriesEntity>()
            while (cursor.moveToNext()) {
                resultado.add(
                    SeriesEntity(
                        series_id         = cursor.getInt(0),
                        name              = cursor.getString(1),
                        cover             = cursor.getString(2),
                        rating            = cursor.getString(3),
                        category_id       = cursor.getString(4),
                        last_modified     = cursor.getLong(5),
                        logo_url          = cursor.getString(6),
                        tmdb_rank         = cursor.getInt(7),
                        tmdb_release_date = cursor.getString(8),
                        is_top10          = cursor.getInt(9),
                        is_novidade       = cursor.getInt(10),
                        tmdb_id           = if (cursor.isNull(11)) null else cursor.getInt(11),
                        backdrop_path     = cursor.getString(12)
                    )
                )
            }
            cursor.close()
            resultado
        }

    private suspend fun buscarSeriesPorNomeTolerante(titulo: String): List<SeriesEntity> =
        withContext(Dispatchers.IO) {
            val alvoNormalizado = normalizarParaComparacaoTitulo(limparNomeParaTMDB(titulo))
            if (alvoNormalizado.isBlank()) return@withContext emptyList()
            val termoBusca = palavraMaisLonga(titulo) ?: titulo.trim().take(6)
            if (termoBusca.isBlank()) return@withContext emptyList()

            val cursor = database.openHelper.readableDatabase.query(
                "SELECT series_id, name, cover, rating, category_id, last_modified, " +
                "logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path FROM series_streams WHERE name LIKE ? LIMIT 100",
                arrayOf("%$termoBusca%")
            )
            val candidatos = mutableListOf<SeriesEntity>()
            while (cursor.moveToNext()) {
                candidatos.add(
                    SeriesEntity(
                        series_id         = cursor.getInt(0),
                        name              = cursor.getString(1),
                        cover             = cursor.getString(2),
                        rating            = cursor.getString(3),
                        category_id       = cursor.getString(4),
                        last_modified     = cursor.getLong(5),
                        logo_url          = cursor.getString(6),
                        tmdb_rank         = cursor.getInt(7),
                        tmdb_release_date = cursor.getString(8),
                        is_top10          = cursor.getInt(9),
                        is_novidade       = cursor.getInt(10),
                        tmdb_id           = if (cursor.isNull(11)) null else cursor.getInt(11),
                        backdrop_path     = cursor.getString(12)
                    )
                )
            }
            cursor.close()

            candidatos.filter {
                normalizarParaComparacaoTitulo(limparNomeParaTMDB(it.name)) == alvoNormalizado
            }
        }

    private suspend fun buscarVodsPorNomeTolerante(titulo: String): List<VodEntity> =
        withContext(Dispatchers.IO) {
            val alvoNormalizado = normalizarParaComparacaoTitulo(limparNomeParaTMDB(titulo))
            if (alvoNormalizado.isBlank()) return@withContext emptyList()
            val termoBusca = palavraMaisLonga(titulo) ?: titulo.trim().take(6)
            if (termoBusca.isBlank()) return@withContext emptyList()

            val cursor = database.openHelper.readableDatabase.query(
                "SELECT stream_id, name, title, stream_icon, container_extension, rating, " +
                "category_id, added, logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path FROM vod_streams WHERE name LIKE ? LIMIT 100",
                arrayOf("%$termoBusca%")
            )
            val candidatos = mutableListOf<VodEntity>()
            while (cursor.moveToNext()) {
                candidatos.add(
                    VodEntity(
                        stream_id           = cursor.getInt(0),
                        name                = cursor.getString(1),
                        title               = cursor.getString(2),
                        stream_icon         = cursor.getString(3),
                        container_extension = cursor.getString(4),
                        rating              = cursor.getString(5),
                        category_id         = cursor.getString(6),
                        added               = cursor.getLong(7),
                        logo_url            = cursor.getString(8),
                        tmdb_rank           = cursor.getInt(9),
                        tmdb_release_date   = cursor.getString(10),
                        is_top10            = cursor.getInt(11),
                        is_novidade         = cursor.getInt(12),
                        tmdb_id             = if (cursor.isNull(13)) null else cursor.getInt(13),
                        backdrop_path       = cursor.getString(14)
                    )
                )
            }
            cursor.close()

            candidatos.filter {
                normalizarParaComparacaoTitulo(limparNomeParaTMDB(it.name)) == alvoNormalizado
            }
        }

    private suspend fun serieTemEpisodiosValidos(seriesId: Int): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val prefs    = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
                val username = prefs.getString("username", "") ?: ""
                val password = prefs.getString("password", "") ?: ""
                val response = XtreamApi.service.getSeriesInfoV2(username, password, seriesId = seriesId).execute()
                val episodios = response.body()?.episodes
                !episodios.isNullOrEmpty() && episodios.values.any { it.isNotEmpty() }
            } catch (e: Exception) {
                false
            }
        }

    private suspend fun queryVodEntity(pattern: String, excluir: Set<Int>): VodEntity? =
        withContext(Dispatchers.IO) {
            val cursor = database.openHelper.readableDatabase.query(
                "SELECT stream_id, name, title, stream_icon, container_extension, rating, " +
                "category_id, added, logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path " +
                "FROM vod_streams WHERE name LIKE ? ORDER BY LENGTH(name) ASC LIMIT 10",
                arrayOf(pattern)
            )
            var resultado: VodEntity? = null
            while (cursor.moveToNext()) {
                val id = cursor.getInt(0)
                if (!excluir.contains(id)) {
                    resultado = VodEntity(
                        stream_id           = id,
                        name                = cursor.getString(1),
                        title               = cursor.getString(2),
                        stream_icon         = cursor.getString(3),
                        container_extension = cursor.getString(4),
                        rating              = cursor.getString(5),
                        category_id         = cursor.getString(6),
                        added               = cursor.getLong(7),
                        logo_url            = cursor.getString(8),
                        tmdb_rank           = cursor.getInt(9),
                        tmdb_release_date   = cursor.getString(10),
                        is_top10            = cursor.getInt(11),
                        is_novidade         = cursor.getInt(12),
                        tmdb_id             = if (cursor.isNull(13)) null else cursor.getInt(13),
                        backdrop_path       = cursor.getString(14)
                    )
                    break
                }
            }
            cursor.close()
            resultado
        }

    private suspend fun querySerieEntity(pattern: String, excluir: Set<Int>): SeriesEntity? =
        withContext(Dispatchers.IO) {
            val cursor = database.openHelper.readableDatabase.query(
                "SELECT series_id, name, cover, rating, category_id, last_modified, " +
                "logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path " +
                "FROM series_streams WHERE name LIKE ? ORDER BY LENGTH(name) ASC LIMIT 10",
                arrayOf(pattern)
            )
            var resultado: SeriesEntity? = null
            while (cursor.moveToNext()) {
                val id = cursor.getInt(0)
                if (!excluir.contains(id)) {
                    resultado = SeriesEntity(
                        series_id         = id,
                        name              = cursor.getString(1),
                        cover             = cursor.getString(2),
                        rating            = cursor.getString(3),
                        category_id       = cursor.getString(4),
                        last_modified     = cursor.getLong(5),
                        logo_url          = cursor.getString(6),
                        tmdb_rank         = cursor.getInt(7),
                        tmdb_release_date = cursor.getString(8),
                        is_top10          = cursor.getInt(9),
                        is_novidade       = cursor.getInt(10),
                        tmdb_id           = if (cursor.isNull(11)) null else cursor.getInt(11),
                        backdrop_path     = cursor.getString(12)
                    )
                    break
                }
            }
            cursor.close()
            resultado
        }

    private fun likeExato(titulo: String): String {
        val limpo = titulo
            .replace(Regex("\\(\\d{4}\\)"), "")
            .replace(Regex("(?i)\\b(4K|FULL HD|HD|SD|DUBLADO|LEGENDADO|DUAL|BLURAY|WEB-DL|HEVC|H264|H265|UHD|FHD|HDR)\\b"), "")
            .trim()
        return "%" + limpo
            .replace(Regex("[àáâãäå]"), "_")
            .replace(Regex("[èéêë]"), "_")
            .replace(Regex("[ìíîï]"), "_")
            .replace(Regex("[òóôõö]"), "_")
            .replace(Regex("[ùúûü]"), "_")
            .replace(Regex("[ç]"), "_")
            .replace(Regex("[ñ]"), "_") + "%"
    }

    private fun palavraMaisLonga(titulo: String): String? {
        if (titulo.isBlank()) return null
        return titulo.split(" ").filter { it.length >= 5 }.maxByOrNull { it.length }
            ?.replace(Regex("[àáâãäå]"), "a")
            ?.replace(Regex("[èéêë]"), "e")
            ?.replace(Regex("[ìíîï]"), "i")
            ?.replace(Regex("[òóôõö]"), "o")
            ?.replace(Regex("[ùúûü]"), "u")
            ?.replace(Regex("[ç]"), "c")
            ?.replace(Regex("[ñ]"), "n")
    }

    private fun configurarOrientacaoAutomatica() {
        requestedOrientation = if (isTelevisionDevice()) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun setupSingleBanner() {
        bannerAdapter = BannerAdapter(null)
        binding.bannerViewPager?.adapter = bannerAdapter
        binding.bannerViewPager?.isUserInputEnabled = false
        // Fluidez (como na LG): a troca de slide é feita por nós com crossfade; o animador padrão do
        // RecyclerView criava uma view nova e vazia a cada troca, o que dava o "piscar" do banner.
        (binding.bannerViewPager?.getChildAt(0) as? RecyclerView)?.itemAnimator = null
    }

    private fun setupBottomNavigation() {
        binding.bottomNavigation?.let { nav ->
            val profileItem = nav.menu.findItem(R.id.nav_profile)
            profileItem?.title = currentProfile

            if (!currentProfileIcon.isNullOrEmpty() && currentProfileIcon != ultimoIconeAplicadoNoNav) {
                val iconBruto = currentProfileIcon!!
                // Avatar antigo (personagem/cor) vira o bichinho automático do perfil, igual ao da TV.
                val iconValue = if (iconBruto.startsWith("http://") || iconBruto.startsWith("https://")) iconBruto
                                else AvatarHelper.resolver(this, iconBruto, currentProfile)
                val ehUrlRemota = iconValue.startsWith("http://") || iconValue.startsWith("https://")
                val resId = if (!ehUrlRemota) {
                    resources.getIdentifier(iconValue, "drawable", packageName)
                } else {
                    0
                }

                val requestBuilder = if (resId != 0) {
                    Glide.with(this).asBitmap().load(resId)
                } else {
                    Glide.with(this).asBitmap().load(iconValue)
                }

                requestBuilder
                    .circleCrop()
                    .diskCacheStrategy(DiskCacheStrategy.ALL)
                    .into(object : CustomTarget<Bitmap>(96, 96) {
                        override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                            if (!isFinishing && !isDestroyed) {
                                profileItem?.icon = UntintableDrawable(BitmapDrawable(resources, resource))
                                ultimoIconeAplicadoNoNav = iconBruto
                            }
                        }
                        override fun onLoadCleared(placeholder: Drawable?) {}
                    })
            }
        }

        binding.bottomNavigation?.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> true
                R.id.nav_search -> {
                    val intent = Intent(this, SearchActivity::class.java)
                    intent.putExtra("PROFILE_NAME", currentProfile)
                    intent.putExtra("PROFILE_ICON", currentProfileIcon)
                    startActivity(intent)
                    false
                }
                R.id.nav_novidades -> {
                    val intent = Intent(this, NovidadesActivity::class.java)
                    intent.putExtra("PROFILE_NAME", currentProfile)
                    intent.putExtra("PROFILE_ICON", currentProfileIcon)
                    startActivity(intent)
                    false
                }
                R.id.nav_profile -> {
                    val intent = Intent(this, SettingsActivity::class.java)
                    intent.putExtra("PROFILE_NAME", currentProfile)
                    intent.putExtra("PROFILE_ICON", currentProfileIcon)
                    startActivity(intent)
                    false
                }
                else -> false
            }
        }
    }

    private fun carregarDadosLocaisImediato() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val localMovies = database.streamDao().getRecentVods(60)
                val movieItems = localMovies.map { it.paraItem() }
                val localSeries = database.streamDao().getRecentSeries(60)
                val seriesItems = localSeries.map { it.paraItem() }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    agendarPopularSections(movieItems, seriesItems, localMovies, localSeries)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun ativarModoSupersonico(filmes: List<VodItem>, series: List<VodItem>) {
        CoroutineScope(Dispatchers.IO).launch {
            val preloadList = filmes.take(20) + series.take(20)
            for (item in preloadList) {
                try {
                    if (!item.streamIcon.isNullOrEmpty()) {
                        withContext(Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            Glide.with(applicationContext)
                                .load(item.streamIcon)
                                .format(DecodeFormat.PREFER_RGB_565)
                                .diskCacheStrategy(DiskCacheStrategy.ALL)
                                .onlyRetrieveFromCache(true)
                                .preload(180, 270)
                        }
                    }
                } catch (e: Exception) {}
            }
        }
    }

    // ✅ Delega a limpeza de tags pro TituloCleaner (fonte única, usada em
    // 9 outras telas). Mantém o corte de traço/bullet sobrando no final
    // (ex: "Nome do Filme -"), que é específico dessa função.
    private fun limparNomeExibicao(nome: String): String {
        return TituloCleaner.limparParaBusca(nome)
            .replace(REGEX_EXIBICAO_TRAILING, "")
            .trim()
    }

    private fun VodEntity.paraItem(): VodItem = VodItem(
        id = stream_id.toString(),
        name = limparNomeExibicao(name),
        streamIcon = stream_icon ?: "",
        isSerie = false,
        isTop10 = selosAtivos && seloTop10 && is_top10 == 1,
        isNovidade = selosAtivos && seloNovidade && is_novidade == 1,
        logoUrl = logo_url
    )

    private fun SeriesEntity.paraItem(): VodItem {
        val dentroDaJanela = (System.currentTimeMillis() - tmdb_flag_marcado_em) < JANELA_NOVIDADE_MS
        val hoje = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        return VodItem(
            id = series_id.toString(),
            name = limparNomeExibicao(name),
            streamIcon = cover ?: "",
            isSerie = true,
            isTop10 = selosAtivos && seloTop10 && is_top10 == 1,
            isNovidade = selosAtivos && seloNovidade && is_novidade == 1,
            isNovaTemporada = selosAtivos && seloTemporada && is_nova_temporada == 1 && dentroDaJanela,
            isNovoEpisodio = selosAtivos && seloEpisodio && is_novo_episodio == 1 && dentroDaJanela,
            isNovaTemporadaEmBreve = selosAtivos && seloEmBreve && !tmdb_proxima_temporada_data.isNullOrEmpty() &&
                tmdb_proxima_temporada_data > hoje,
            isNovoEpisodioEmBreve = selosAtivos && seloEmBreve && !tmdb_proximo_episodio_data.isNullOrEmpty() &&
                tmdb_proximo_episodio_data > hoje,
            logoUrl = logo_url
        )
    }

    // ✅ Delega a limpeza de tags pro TituloCleaner (fonte única).
    private fun limparNomeParaTMDB(nome: String): String {
        return TituloCleaner.limparParaBusca(nome).take(50)
    }

    private fun aplicarBannerCompleto(
        imgBanner: ImageView,
        imgLogo: ImageView,
        tvTitle: TextView,
        backdropUrl: String,
        fallbackIcon: String,
        logoUrl: String?,
        cleanTitle: String
    ) {
        imgBanner.scaleType = ImageView.ScaleType.CENTER_CROP
        try {
            // ✅ Cadeia de fallback: tenta o backdrop do TMDB/VPS primeiro; se
            // essa imagem falhar (URL quebrada, caminho salvo errado, proxy
            // fora do ar), cai pra capa do Xtream (a mesma que já funciona
            // nas abas de Filmes/Séries) em vez de deixar o banner vazio.
            // Só mostra o placeholder cinza se nenhuma das duas existir.
            val fallbackRequest = Glide.with(this@HomeActivity)
                .load(fallbackIcon.takeIf { it.isNotBlank() })
                .centerCrop()
                .format(DecodeFormat.PREFER_RGB_565)
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .error(R.drawable.bg_logo_placeholder)

            // Troca suave SEM reaproveitar o drawable antigo (usar a imagem atual como placeholder do Glide causava
            // "Canvas: trying to use a recycled bitmap"): a imagem antiga some rápido (alpha), a nova carrega e entra
            // com fade. Como o próximo banner já vem pré-carregado, isso quase sempre é instantâneo.
            val versao = (imgBanner.getTag(R.id.imgBanner) as? Int ?: 0) + 1
            imgBanner.setTag(R.id.imgBanner, versao)
            // Cross-fade de verdade: antes de trocar, tira uma "foto" da imagem atual e a coloca POR CIMA do
            // banner (abaixo do degradê). A imagem nova carrega por baixo, já opaca, e a foto antiga some devagar.
            // Nunca existe um instante com o banner "vazio"/escuro no meio da troca. A foto é um Bitmap próprio
            // (não do pool do Glide), então não há risco de "recycled bitmap".
            var sobreposicao: ImageView? = null
            val paiBanner = imgBanner.parent as? FrameLayout
            if (paiBanner != null) {
                for (i in paiBanner.childCount - 1 downTo 0) {
                    val sobra = paiBanner.getChildAt(i)
                    if (sobra.tag == "vltv_banner_snap") { sobra.animate().cancel(); paiBanner.removeViewAt(i) }
                }
                if (imgBanner.drawable != null && imgBanner.alpha > 0f && imgBanner.width > 0 && imgBanner.height > 0) {
                    try {
                        val foto = Bitmap.createBitmap(imgBanner.width, imgBanner.height, Bitmap.Config.RGB_565)
                        imgBanner.draw(Canvas(foto))
                        val ov = ImageView(this@HomeActivity)
                        ov.tag = "vltv_banner_snap"
                        ov.setImageBitmap(foto)
                        ov.scaleType = ImageView.ScaleType.FIT_XY
                        ov.isClickable = false
                        ov.isFocusable = false
                        paiBanner.addView(
                            ov, paiBanner.indexOfChild(imgBanner) + 1,
                            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                        )
                        sobreposicao = ov
                    } catch (e: Throwable) { sobreposicao = null }
                }
            }
            fun entrar() {
                if (imgBanner.getTag(R.id.imgBanner) != versao) return
                imgBanner.animate().cancel()
                val ov = sobreposicao
                if (ov != null) {
                    sobreposicao = null
                    imgBanner.alpha = 1f
                    ov.animate().alpha(0f).setDuration(700)
                        .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                        .withEndAction { (ov.parent as? ViewGroup)?.removeView(ov) }
                        .start()
                } else {
                    imgBanner.animate().alpha(1f).setDuration(380).start()
                }
            }
            val ouvinteFinal = object : com.bumptech.glide.request.RequestListener<android.graphics.drawable.Drawable> {
                override fun onLoadFailed(e: com.bumptech.glide.load.engine.GlideException?, model: Any?,
                    target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>, isFirstResource: Boolean): Boolean {
                    entrar(); return false
                }
                override fun onResourceReady(resource: android.graphics.drawable.Drawable, model: Any,
                    target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>?,
                    dataSource: com.bumptech.glide.load.DataSource, isFirstResource: Boolean): Boolean {
                    entrar(); return false
                }
            }
            val fallbackComFade = fallbackRequest.listener(ouvinteFinal)

            fun carregar() {
                if (imgBanner.getTag(R.id.imgBanner) != versao) return
                if (isFinishing || isDestroyed) return
                Glide.with(this@HomeActivity)
                    .load(backdropUrl.takeIf { it.isNotBlank() })
                    .centerCrop()
                    .format(DecodeFormat.PREFER_RGB_565)
                    .diskCacheStrategy(DiskCacheStrategy.ALL)
                    .dontAnimate()
                    .listener(object : com.bumptech.glide.request.RequestListener<android.graphics.drawable.Drawable> {
                        override fun onLoadFailed(e: com.bumptech.glide.load.engine.GlideException?, model: Any?,
                            target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>, isFirstResource: Boolean) = false
                        override fun onResourceReady(resource: android.graphics.drawable.Drawable, model: Any,
                            target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>?,
                            dataSource: com.bumptech.glide.load.DataSource, isFirstResource: Boolean): Boolean {
                            entrar(); return false
                        }
                    })
                    .error(fallbackComFade.dontAnimate())
                    .into(imgBanner)
                // Rede de segurança: se nada avisar, o banner volta a aparecer.
                imgBanner.postDelayed({ entrar() }, 2500)
            }

            if (sobreposicao == null && imgBanner.drawable != null && imgBanner.alpha > 0f) {
                // Sem a foto por cima (não foi possível tirar): mantém o jeito antigo (apaga e volta).
                imgBanner.animate().cancel()
                imgBanner.animate().alpha(0f).setDuration(140).withEndAction { carregar() }.start()
            } else {
                carregar()
            }
        } catch (e: Exception) {}

        // Texto/logo: o antigo some rápido (fade-out) e o novo entra devagar (fade-in), como o texto do banner da LG.
        val versaoTexto = (imgBanner.getTag(R.id.imgBanner) as? Int) ?: 0
        fun mostrarTexto() {
            if (((imgBanner.getTag(R.id.imgBanner) as? Int) ?: 0) != versaoTexto) return
            tvTitle.animate().cancel()
            imgLogo.animate().cancel()
            tvTitle.alpha = 0f
            imgLogo.alpha = 0f
            if (!logoUrl.isNullOrEmpty()) {
                tvTitle.visibility = View.GONE
                imgLogo.visibility = View.VISIBLE
                try {
                    Glide.with(this@HomeActivity)
                        .load(logoUrl)
                        .diskCacheStrategy(DiskCacheStrategy.ALL)
                        .dontAnimate()
                        .into(imgLogo)
                } catch (e: Exception) {}
                imgLogo.animate().alpha(1f).setStartDelay(120).setDuration(550).start()
            } else {
                imgLogo.visibility = View.GONE
                tvTitle.visibility = View.VISIBLE
                tvTitle.text = cleanTitle
                tvTitle.animate().alpha(1f).setStartDelay(120).setDuration(550).start()
            }
        }
        val textoVisivel = (tvTitle.visibility == View.VISIBLE && tvTitle.alpha > 0.05f) ||
            (imgLogo.visibility == View.VISIBLE && imgLogo.alpha > 0.05f)
        if (textoVisivel) {
            tvTitle.animate().cancel()
            imgLogo.animate().cancel()
            tvTitle.animate().alpha(0f).setStartDelay(0).setDuration(220).start()
            imgLogo.animate().alpha(0f).setStartDelay(0).setDuration(220).start()
            imgBanner.postDelayed({ mostrarTexto() }, 230)
        } else {
            mostrarTexto()
        }
    }

    // Busca (TMDB/VPS) o backdrop e o logo de um título. Usada pelo banner atual e pelo pré-carregamento do próximo.
    private suspend fun buscarAssetsBanner(
        titulo: String,
        cleanTitle: String,
        isSeries: Boolean,
        id: Int,
        logoSalvoNoBanco: String?,
        tmdbIdSalvo: Int?,
        backdropPathSalvo: String?
    ): BannerAssets {
        var backdropUrl: String? = null
        var logoUrl: String? = logoSalvoNoBanco?.takeIf { it.isNotEmpty() }
        val tipo = if (isSeries) "tv" else "movie"

        try {
            val temResolucaoConfiavel = tmdbIdSalvo != null && !backdropPathSalvo.isNullOrEmpty()

            if (temResolucaoConfiavel) {
                backdropUrl = VpsConfig.tmdbImage(backdropPathSalvo!!, "original")
                if (logoUrl == null) {
                    logoUrl = buscarMelhorLogoTmdb(tmdbIdSalvo.toString(), tipo, "")
                    if (logoUrl != null) {
                        try {
                            if (isSeries) database.streamDao().updateSeriesTmdbAssets(id, tmdbIdSalvo, backdropPathSalvo, logoUrl)
                            else database.streamDao().updateVodTmdbAssets(id, tmdbIdSalvo, backdropPathSalvo, logoUrl)
                        } catch (e: Exception) {}
                    }
                }
            } else {
                val nomeLimpo = limparNomeParaTMDB(titulo)
                val query = URLEncoder.encode(nomeLimpo, "UTF-8")
                val url = "https://api.themoviedb.org/3/search/$tipo?api_key=$TMDB_API_KEY&query=$query&language=pt-BR&region=BR"
                val response = fetchUrlComTimeout(url)
                val results = JSONObject(response).getJSONArray("results")

                if (results.length() > 0) {
                    val obj = escolherMelhorResultadoTmdb(results, titulo, isSeries)

                    if (obj != null) {
                        val backdropPath = obj.optString("backdrop_path")
                        val tmdbIdStr = obj.optString("id")
                        val tmdbIdInt = tmdbIdStr.toIntOrNull()
                        val originalLanguage = obj.optString("original_language", "")

                        val backdropValido = backdropPath.isNotEmpty() && backdropPath != "null"
                        if (backdropValido) {
                            backdropUrl = VpsConfig.tmdbImage(backdropPath, "original")
                        }

                        logoUrl = buscarMelhorLogoTmdb(tmdbIdStr, tipo, originalLanguage)

                        if (tmdbIdInt != null && backdropValido) {
                            try {
                                if (isSeries) database.streamDao().updateSeriesTmdbAssets(id, tmdbIdInt, backdropPath, logoUrl)
                                else database.streamDao().updateVodTmdbAssets(id, tmdbIdInt, backdropPath, logoUrl)
                            } catch (e: Exception) {}
                        }
                    }
                }
            }
        } catch (e: Exception) {}
        return BannerAssets(backdropUrl, logoUrl, cleanTitle)
    }

    private fun resolverEAplicarBannerCompleto(
        titulo: String,
        cleanTitle: String,
        isSeries: Boolean,
        id: Int,
        fallbackIcon: String,
        chaveCache: String,
        requestId: Int,
        imgBanner: ImageView,
        imgLogo: ImageView,
        tvTitle: TextView,
        logoSalvoNoBanco: String?,
        tmdbIdSalvo: Int?,
        backdropPathSalvo: String?
    ) {
        bannerBuscaJob?.cancel()
        bannerBuscaJob = lifecycleScope.launch(Dispatchers.IO) {
            val assets = bannerAssetsCache[chaveCache]
                ?: buscarAssetsBanner(titulo, cleanTitle, isSeries, id, logoSalvoNoBanco, tmdbIdSalvo, backdropPathSalvo)
            val backdropUrl = assets.backdropUrl
            val logoUrl = assets.logoUrl

            val backdropFinal = backdropUrl ?: ""

            bannerAssetsCache[chaveCache] = BannerAssets(backdropUrl, logoUrl, cleanTitle)

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (requestId != bannerRequestId) return@withContext
                aplicarBannerCompleto(imgBanner, imgLogo, tvTitle, backdropFinal, fallbackIcon, logoUrl, cleanTitle)
            }
        }
    }

    private fun normalizarParaComparacaoTitulo(s: String): String {
        return s.lowercase()
            .replace(Regex("[àáâãäå]"), "a")
            .replace(Regex("[èéêë]"), "e")
            .replace(Regex("[ìíîï]"), "i")
            .replace(Regex("[òóôõö]"), "o")
            .replace(Regex("[ùúûü]"), "u")
            .replace(Regex("[ç]"), "c")
            .replace(Regex("[ñ]"), "n")
            .replace(Regex("[^a-z0-9 ]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun tituloEhCompativel(alvo: String, candidato: String): Boolean {
        val a = normalizarParaComparacaoTitulo(limparNomeParaTMDB(alvo))
        val c = normalizarParaComparacaoTitulo(limparNomeParaTMDB(candidato))
        if (a.isBlank() || c.isBlank()) return false
        if (a == c) return true
        val regexFronteira = Regex("(?<![a-z0-9])" + Regex.escape(a) + "(?![a-z0-9])")
        return regexFronteira.containsMatchIn(c)
    }

    private fun escolherMelhorResultadoTmdb(results: org.json.JSONArray, tituloLocal: String, isSeries: Boolean): JSONObject? {
        val alvo = normalizarParaComparacaoTitulo(limparNomeParaTMDB(tituloLocal))
        if (alvo.isBlank()) return null

        val limite = minOf(results.length(), 10)

        for (i in 0 until limite) {
            val cand = results.getJSONObject(i)
            val nomeCand     = if (isSeries) cand.optString("name") else cand.optString("title")
            val nomeOrigCand = if (isSeries) cand.optString("original_name") else cand.optString("original_title")
            val nCand     = normalizarParaComparacaoTitulo(nomeCand)
            val nOrigCand = normalizarParaComparacaoTitulo(nomeOrigCand)
            if (nCand == alvo || nOrigCand == alvo) return cand
        }

        for (i in 0 until limite) {
            val cand = results.getJSONObject(i)
            val nomeCand     = if (isSeries) cand.optString("name") else cand.optString("title")
            val nomeOrigCand = if (isSeries) cand.optString("original_name") else cand.optString("original_title")
            val nCand     = normalizarParaComparacaoTitulo(nomeCand)
            val nOrigCand = normalizarParaComparacaoTitulo(nomeOrigCand)
            val bateParcial = alvo.length >= 4 && (
                nCand.startsWith(alvo) || alvo.startsWith(nCand) ||
                nOrigCand.startsWith(alvo) || alvo.startsWith(nOrigCand)
            )
            if (bateParcial) return cand
        }

        return null
    }

    private fun buscarMelhorLogoTmdb(tmdbId: String, tipo: String, originalLanguage: String): String? {
        return try {
            val imagesUrl = "https://api.themoviedb.org/3/$tipo/$tmdbId/images?api_key=$TMDB_API_KEY&include_image_language=pt,en,$originalLanguage,null"
            val imagesJson = fetchUrlComTimeout(imagesUrl)
            val imagesObj = JSONObject(imagesJson)
            if (!imagesObj.has("logos")) return null
            val logos = imagesObj.getJSONArray("logos")
            if (logos.length() == 0) return null

            // Mesma ordem da LG (pt-BR → pt → inglês → sem idioma); os passos abaixo só valem se não achar nada.
            var bestPath: String? = TmdbLogos.escolher(logos)

            if (bestPath == null) for (i in 0 until logos.length()) {
                val logo = logos.getJSONObject(i)
                if (logo.optString("iso_639_1") == "pt") { bestPath = logo.getString("file_path"); break }
            }
            if (bestPath == null && originalLanguage.isNotBlank() && originalLanguage != "pt") {
                for (i in 0 until logos.length()) {
                    val logo = logos.getJSONObject(i)
                    if (logo.optString("iso_639_1") == originalLanguage) { bestPath = logo.getString("file_path"); break }
                }
            }
            if (bestPath == null) {
                for (i in 0 until logos.length()) {
                    val logo = logos.getJSONObject(i)
                    val lang = logo.optString("iso_639_1")
                    if (lang == "null" || lang == "xx" || lang.isEmpty()) { bestPath = logo.getString("file_path"); break }
                }
            }
            if (bestPath == null && logos.length() > 0) {
                bestPath = logos.getJSONObject(0).getString("file_path")
            }

            bestPath?.let { VpsConfig.tmdbImage(it, "w500") }
        } catch (e: Exception) { null }
    }

    private suspend fun buscarEscudoBitmap(nomeTime: String, tamanhoPx: Int): Bitmap? {
        if (nomeTime.isBlank()) return null
        escudoBitmapCache[nomeTime]?.let { return it }
        // 1º: a cópia reduzida que a VPS guarda (rápida e sempre no ar). Só cai na Wikipédia se a VPS não tiver.
        try { EscudoHelper.buscarEscudoVpsBitmap(nomeTime) } catch (e: Exception) { null }?.let {
            escudoBitmapCache[nomeTime] = it
            return it
        }
        val badgeUrl = try { EscudoHelper.buscarEscudoUrl(nomeTime) } catch (e: Exception) { null } ?: return null
        // 1ª tentativa: Glide (redimensiona e guarda em disco). Prazo maior (antes 4 s, curto demais em rede móvel).
        var bitmap: Bitmap? = try {
            withContext(Dispatchers.IO) {
                Glide.with(applicationContext)
                    .asBitmap()
                    .load(badgeUrl)
                    .diskCacheStrategy(DiskCacheStrategy.ALL)
                    .submit(tamanhoPx, tamanhoPx)
                    .get(12, TimeUnit.SECONDS)
            }
        } catch (e: Exception) { null }
        // 2ª tentativa: download direto (OkHttp, com User-Agent próprio, que a Wikimedia aceita melhor).
        if (bitmap == null) bitmap = try { EscudoHelper.buscarEscudoBitmap(nomeTime) } catch (e: Exception) { null }
        if (bitmap != null) escudoBitmapCache[nomeTime] = bitmap
        return bitmap
    }

    // Se algum escudo não veio (rede instável, Wikipédia lenta), tenta de novo em segundo plano (a cada 15 s, até
    // 5 vezes) e troca o círculo com a sigla pelo escudo assim que chegar — sem precisar reabrir o app.
    private fun reTentarEscudosFaltando(gamesJson: String) {
        if (gameRotationList.none { it.crestHome == null || it.crestAway == null }) return
        gameBannerCrestJob?.cancel()
        gameBannerCrestJob = lifecycleScope.launch(Dispatchers.IO) {
            val tamanhoPx = 96.dp
            for (rodada in 1..5) {
                delay(15_000L)
                val atual = withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed || ultimoGamesJsonAplicado != gamesJson) null else gameRotationList
                } ?: return@launch
                if (atual.none { it.crestHome == null || it.crestAway == null }) return@launch
                val novos = atual.map { j ->
                    val casa = j.crestHome ?: try { buscarEscudoBitmap(j.info.team_home, tamanhoPx) } catch (e: Exception) { null }
                    val fora = j.crestAway ?: try { buscarEscudoBitmap(j.info.team_away, tamanhoPx) } catch (e: Exception) { null }
                    j.copy(crestHome = casa, crestAway = fora)
                }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed || ultimoGamesJsonAplicado != gamesJson) return@withContext
                    gameRotationList = novos
                    if (gameRotationIndex in novos.indices) mostrarJogoRotacao(gameRotationIndex)
                }
            }
        }
    }

    private fun montarTituloComEscudos(
        timeCasa: String,
        timeFora: String,
        escudoCasa: Bitmap?,
        escudoFora: Bitmap?,
        tamanhoPx: Int,
        placar: String = ""
    ): CharSequence {
        val sb = SpannableStringBuilder()
        if (escudoCasa != null) {
            val start = sb.length
            sb.append("*")
            val drawable = BitmapDrawable(resources, escudoCasa)
            drawable.setBounds(0, 0, tamanhoPx, tamanhoPx)
            sb.setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(" ")
        }
        sb.append(timeCasa)
        // ✅ NOVO: com placar digitado no painel mostra "2 × 1" em negrito; sem placar fica só "×".
        val meio = formatarPlacar(placar)
        if (meio.isNotEmpty()) {
            val ini = sb.length
            sb.append("  $meio  ")
            sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), ini, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            sb.append("  ×  ")
        }
        if (escudoFora != null) {
            val start = sb.length
            sb.append("*")
            val drawable = BitmapDrawable(resources, escudoFora)
            drawable.setBounds(0, 0, tamanhoPx, tamanhoPx)
            sb.setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(" ")
        }
        sb.append(timeFora)
        return sb
    }

    // ───────────────────────────────────────────────────────────────────
    // ✅ NOVO: Banners da Home pelo painel ADM (mesma rota /lg/config do destaque).
    // ───────────────────────────────────────────────────────────────────
    private fun aplicarConfigBannersVps(j: JSONObject) {
        val modo = j.optString("banner_modo", "ambos").trim().lowercase()
        bannerModo = if (modo in listOf("ambos", "destaque", "placar", "intercalar")) modo else "ambos"

        // Placar vem SÓ da VPS. Sem a chave "placar_ativo" = placar desligado.
        val ativoTxt = j.optString("placar_ativo", "").trim().lowercase()
        placarAtivoVps = ativoTxt == "true" || ativoTxt == "1"
        // placar_jogos pode vir como lista JSON de verdade ou como texto com a lista dentro.
        placarJogosVps = when (val bruto = j.opt("placar_jogos")) {
            is org.json.JSONArray -> bruto.toString()
            is String -> bruto.trim()
            else -> ""
        }
        val mostrarPlacar = placarAtivoVps && bannerModo != "destaque"
        aplicarGameBannerRotacao(mostrarPlacar, placarJogosVps)
        aplicarModoBanners()
    }

    // Celular: destaque e placar dividem o MESMO espaço (bannerSlot, altura fixa) — por isso "ambos"
    // também reveza (igual à LG/Samsung). Sem o slot (layout de TV) o comportamento antigo continua.
    // Destaque e placar realmente se revezando (os dois prontos).
    private fun sequenciaIntercalada(): Boolean =
        alternaBanners() && destaqueAplicado != null && featuredBannerEncontrado &&
            gameRotationList.isNotEmpty() && placarAtivoVps && bannerModo != "destaque"

    private fun alternaBanners(): Boolean =
        bannerModo == "intercalar" || (binding.bannerSlot != null && bannerModo == "ambos")

    // Decide quem aparece: destaque, placar, os dois, ou um de cada vez (intercalar).
    private fun aplicarModoBanners() {
        if (isFinishing || isDestroyed) return
        val cardDest = binding.cardFeaturedBanner
        val cardJogo = binding.cardGameBanner
        val slot = binding.bannerSlot
        val destaquePronto = destaqueAplicado != null && featuredBannerEncontrado
        val placarPronto = gameRotationList.isNotEmpty() && cardJogo != null &&
            placarAtivoVps && bannerModo != "destaque"

        // Uma troca suave em andamento termina sozinha e chama esta função de novo.
        if (trocaSuaveEmAndamento) return

        if (alternaBanners() && destaquePronto && placarPronto) {
            // Garante só o card da vez visível (sem animar) — a animação é feita em agendarIntercalacao().
            val queroPlacar = vezDoPlacar
            cardDest?.let { it.alpha = 1f; it.visibility = if (queroPlacar) View.GONE else View.VISIBLE }
            cardJogo?.let { it.alpha = 1f; it.visibility = if (queroPlacar) View.VISIBLE else View.GONE }
            slot?.visibility = View.VISIBLE
            gameRotationHandler.removeCallbacksAndMessages(null)
            if (!intercalacaoAgendada) agendarIntercalacao()
            return
        }

        intercalarHandler.removeCallbacksAndMessages(null)
        intercalacaoAgendada = false
        cardDest?.alpha = 1f
        cardJogo?.alpha = 1f
        if (gameRotationList.size >= 2 && !gameRotationHandler.hasMessages(0)) iniciarRotacaoJogos()
        // Aqui só um dos dois está pronto (ou o modo mostra um só): cada card aparece se estiver pronto.
        cardDest?.visibility = if (destaquePronto && bannerModo != "placar") View.VISIBLE else View.GONE
        cardJogo?.visibility = if (placarPronto) View.VISIBLE else View.GONE
        slot?.visibility = if (cardDest?.visibility == View.VISIBLE || cardJogo?.visibility == View.VISIBLE)
            View.VISIBLE else View.GONE
    }

    private var trocaSuaveEmAndamento = false

    private fun agendarIntercalacao() {
        intercalarHandler.removeCallbacksAndMessages(null)
        intercalacaoAgendada = true
        intercalarHandler.postDelayed(object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || !alternaBanners()) {
                    intercalacaoAgendada = false
                    return
                }
                val proximoEPlacar = !vezDoPlacar
                val sai = if (proximoEPlacar) binding.cardFeaturedBanner else binding.cardGameBanner
                val entra = if (proximoEPlacar) binding.cardGameBanner else binding.cardFeaturedBanner
                // Não troca se o usuário está com o foco (controle da TV) no card que ia sumir.
                if (sai?.hasFocus() != true && sai != null && entra != null) {
                    vezDoPlacar = proximoEPlacar
                    // Sequência: jogo A → destaque → jogo B → destaque → jogo C → ...
                    // O jogo seguinte é preparado enquanto o card do placar ainda está invisível.
                    if (proximoEPlacar && gameRotationList.size >= 2) {
                        gameRotationIndex = (gameRotationIndex + 1) % gameRotationList.size
                        mostrarJogoRotacao(gameRotationIndex)
                    }
                    trocarBannersSuave(sai, entra)
                }
                intercalarHandler.postDelayed(this, INTERVALO_INTERCALAR_MS)
            }
        }, INTERVALO_INTERCALAR_MS)
    }

    /**
     * Troca suave entre os dois cards.
     *  • Com o bannerSlot (celular): os dois têm a MESMA altura e ficam sobrepostos — o que entra aparece
     *    por cima do que sai (cross-fade sem buraco). Nada se mexe, a tela não pula.
     *  • Sem o slot (TV): fade-out e depois fade-in, como antes, só que mais lento e com interpolador suave.
     */
    private fun trocarBannersSuave(sai: View, entra: View) {
        trocaSuaveEmAndamento = true
        val interpolador = android.view.animation.AccelerateDecelerateInterpolator()
        val duracao = TROCA_SUAVE_MS

        fun terminar() {
            sai.visibility = View.GONE
            sai.alpha = 1f
            entra.alpha = 1f
            trocaSuaveEmAndamento = false
            // Se algo mudou no meio da troca (painel desligou um dos banners), reconcilia.
            if (!isFinishing && !isDestroyed) aplicarModoBanners()
        }

        if (binding.bannerSlot != null) {
            // O card que entra fica POR CIMA e aparece (0 -> 1) enquanto o que sai continua inteiro por baixo;
            // só no fim o de baixo some. Assim não há instante "vazio" no meio (como acontecia quando os dois
            // ficavam semitransparentes ao mesmo tempo).
            entra.animate().cancel()
            sai.animate().cancel()
            sai.alpha = 1f
            entra.alpha = 0f
            entra.visibility = View.VISIBLE
            entra.bringToFront()
            entra.animate().alpha(1f).setDuration(duracao).setInterpolator(interpolador)
                .withEndAction { terminar() }.start()
        } else {
            sai.animate().cancel()
            entra.animate().cancel()
            sai.animate().alpha(0f).setDuration(duracao / 2).setInterpolator(interpolador).withEndAction {
                sai.visibility = View.GONE
                sai.alpha = 1f
                entra.alpha = 0f
                entra.visibility = View.VISIBLE
                entra.animate().alpha(1f).setDuration(duracao / 2).setInterpolator(interpolador)
                    .withEndAction { terminar() }.start()
            }.start()
        }
    }

    private fun formatarPlacar(bruto: String): String {
        val partes = bruto.trim().split(Regex("\\s*[xX×:\\-]\\s*"))
        if (partes.size != 2) return ""
        val a = partes[0].trim(); val b = partes[1].trim()
        if (a.isEmpty() || b.isEmpty() || !a.all { it.isDigit() } || !b.all { it.isDigit() }) return ""
        return "$a × $b"
    }

    private fun pararRotacaoJogos() {
        gameRotationHandler.removeCallbacksAndMessages(null)
        gameRotationFetchJob?.cancel()
        gameRotationList = emptyList()
        gameRotationIndex = 0
    }

    private fun aplicarGameBannerRotacao(
        show: Boolean,
        gamesJson: String
    ) {
        val card = binding.cardGameBanner ?: return

        if (!show || gamesJson.isBlank()) {
            card.visibility = View.GONE
            pararRotacaoJogos()
            ultimoGamesJsonAplicado = null
            aplicarModoBanners()
            return
        }

        // Nada mudou desde a última vez (a VPS é conferida a cada ~5 s): não refaz nada, evita piscar.
        if (gamesJson == ultimoGamesJsonAplicado && gameRotationList.isNotEmpty()) {
            if (gameRotationIndex !in gameRotationList.indices) gameRotationIndex = 0
            if (!gameRotationHandler.hasMessages(0) && gameRotationList.size >= 2) iniciarRotacaoJogos()
            aplicarModoBanners()
            return
        }
        // Já está montando essa mesma lista: não começa outra montagem por cima.
        if (gamesJson == montandoGamesJson && gameRotationFetchJob?.isActive == true) return
        montandoGamesJson = gamesJson

        gameRotationFetchJob?.cancel()
        gameRotationFetchJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val jogos = try {
                    parseJogosDoDia(gamesJson)
                } catch (e: Exception) {
                    e.printStackTrace()
                    emptyList()
                }

                if (jogos.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            pararRotacaoJogos()
                            ultimoGamesJsonAplicado = null
                            card.visibility = View.GONE
                            aplicarModoBanners()
                        }
                    }
                    return@launch
                }

                // Escudo carregado em tamanho de tela cheia (card novo usa 84dp) — nítido, sem redimensionar.
                val tamanhoPx = 96.dp

                val prontos = coroutineScope {
                    jogos.map { info ->
                        async {
                            val casa = try { buscarEscudoBitmap(info.team_home, tamanhoPx) } catch (e: Exception) { null }
                            val fora = try { buscarEscudoBitmap(info.team_away, tamanhoPx) } catch (e: Exception) { null }
                            GameDisplayReady(info, casa, fora)
                        }
                    }.awaitAll()
                }

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext

                    gameRotationList = prontos
                    gameRotationIndex = 0
                    mostrarJogoRotacao(0)
                    iniciarRotacaoJogos()
                    ultimoGamesJsonAplicado = gamesJson
                    aplicarModoBanners()
                    reTentarEscudosFaltando(gamesJson)

                    card.setOnClickListener {
                        val intent = Intent(this@HomeActivity, LiveTvActivity::class.java)
                        intent.putExtra("SHOW_PREVIEW", true)
                        intent.putExtra("PROFILE_NAME", currentProfile)
                        intent.putExtra("PROFILE_ICON", currentProfileIcon)
                        startActivity(intent)
                    }
                }
            } catch (e: Throwable) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) card.visibility = View.GONE
                }
            }
        }
    }

    private fun parseJogosDoDia(json: String): List<GameInfo> {
        val arr = org.json.JSONArray(json)
        val lista = mutableListOf<GameInfo>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            lista.add(
                GameInfo(
                    competition = obj.optString("competition", ""),
                    team_home   = obj.optString("team_home", ""),
                    team_away   = obj.optString("team_away", ""),
                    date        = obj.optString("date", ""),
                    time        = obj.optString("time", ""),
                    channel     = obj.optString("channel", ""),
                    image_url   = obj.optString("image_url", ""),
                    // aceita true/false de verdade ou "true"/"1" em texto (vindo do painel)
                    is_live     = obj.optString("is_live", "false").trim().lowercase().let { it == "true" || it == "1" },
                    score       = obj.optString("score", "")
                )
            )
        }
        return lista.filter { it.team_home.isNotBlank() && it.team_away.isNotBlank() }
    }

    private fun iniciarRotacaoJogos() {
        gameRotationHandler.removeCallbacksAndMessages(null)
        if (gameRotationList.size < 2) return
        // Intercalando com o destaque, quem avança o jogo é a sequência (agendarIntercalacao).
        if (sequenciaIntercalada()) return
        gameRotationHandler.postDelayed(object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                gameRotationIndex = (gameRotationIndex + 1) % gameRotationList.size
                mostrarJogoRotacao(gameRotationIndex)
                gameRotationHandler.postDelayed(this, GAME_ROTATION_INTERVALO_MS)
            }
        }, GAME_ROTATION_INTERVALO_MS)
    }

    private fun mostrarJogoRotacao(index: Int) {
        if (isFinishing || isDestroyed) return
        val card = binding.cardGameBanner ?: return
        if (index !in gameRotationList.indices) return
        val jogo = gameRotationList[index]
        val info = jogo.info

        // Card novo do celular (escudos em cima, informações embaixo). Na TV o layout antigo continua.
        val novoDesenho = card.findViewById<View>(R.id.ivGameCrestHome) != null

        if (novoDesenho) {
            card.findViewById<TextView>(R.id.tvGameTeamHome).text = info.team_home
            card.findViewById<TextView>(R.id.tvGameTeamAway).text = info.team_away
            preencherEscudo(
                card.findViewById(R.id.ivGameCrestHome), card.findViewById(R.id.tvGameSiglaHome),
                jogo.crestHome, info.team_home
            )
            preencherEscudo(
                card.findViewById(R.id.ivGameCrestAway), card.findViewById(R.id.tvGameSiglaAway),
                jogo.crestAway, info.team_away
            )
        }
        // Selo (Ao vivo / Em breve / Encerrado), minuto e placar do meio: automáticos. O vigia refaz só esta parte a cada ~20 s.
        desenharStatusJogo(card, jogo)

        val datetime = buildString {
            if (info.date.isNotBlank()) append(info.date)
            if (info.date.isNotBlank() && info.time.isNotBlank()) append("  •  ")
            if (info.time.isNotBlank()) append(info.time)
            if (info.time.isNotBlank()) append(" (Brasília)")
        }
        card.findViewById<TextView>(R.id.tvGameDatetime).text = datetime

        val tvChannel = card.findViewById<TextView>(R.id.tvGameChannel)
        if (info.channel.isNotBlank()) {
            tvChannel.text = "📺  ${info.channel}"
            tvChannel.visibility = View.VISIBLE
        } else {
            tvChannel.visibility = View.GONE
        }

        // Imagem de fundo: SÓ se o painel mandou uma (image_url). Sem ela o topo fica limpo (sem
        // imagem gerada, sem transparência) — igual ao placar da TV.
        val imgFundo = card.findViewById<ImageView>(R.id.imgGameBanner)
        val scrim = card.findViewById<View>(R.id.viewGameScrim)
        imgFundo.scaleType = ImageView.ScaleType.CENTER_CROP
        if (info.image_url.isNotBlank()) {
            try {
                if (novoDesenho) { imgFundo.visibility = View.VISIBLE; scrim?.visibility = View.VISIBLE }
                Glide.with(this).load(info.image_url).centerCrop()
                    .diskCacheStrategy(DiskCacheStrategy.ALL)
                    .dontAnimate()
                    .into(imgFundo)
            } catch (e: Exception) { e.printStackTrace() }
        } else {
            Glide.with(this).clear(imgFundo)
            imgFundo.setImageDrawable(null)
            if (novoDesenho) { imgFundo.visibility = View.GONE; scrim?.visibility = View.GONE }
        }
    }

    // ───────────────────────────────────────────────────────────────────
    // ✅ NOVO: Ao vivo automático + placar em tempo real.
    // O painel só precisa de times, data e hora (Brasília). Chegou a hora do jogo, o selo vira "Ao vivo" sozinho
    // (só se o placar estiver ativo no painel) e o app pergunta à VPS (a cada ~20 s) o placar e o minuto.
    // O "ao vivo" marcado à mão no painel continua valendo. Sem resposta da VPS: relógio + placar digitado no painel.
    // ───────────────────────────────────────────────────────────────────
    private fun situacaoDoJogo(info: GameInfo): PlacarAoVivo.Situacao {
        if (!PlacarAoVivo.AUTOMATICO) {
            return PlacarAoVivo.Situacao(info.is_live, "Em breve", "", PlacarAoVivo.formatarPlacar(info.score), 0L)
        }
        val ini = PlacarAoVivo.inicioDoJogo(info.date, info.time)
        val resp = if (ini != 0L) aoVivoResp[PlacarAoVivo.chave(info.team_home, info.team_away, ini)] else null
        return PlacarAoVivo.situacao(info.is_live, info.score, info.date, info.time, resp)
    }

    // Desenha só o que muda durante o jogo (selo, minuto e placar). Não mexe em escudos nem no fundo: não pisca.
    private fun desenharStatusJogo(card: View, jogo: GameDisplayReady) {
        if (isFinishing || isDestroyed) return
        val info = jogo.info
        val novoDesenho = card.findViewById<View>(R.id.ivGameCrestHome) != null
        val sit = situacaoDoJogo(info)
        val tvBadge = card.findViewById<TextView>(R.id.tvGameBadge) ?: return

        val statusTexto = if (sit.vivo) {
            if (sit.minuto.isNotBlank()) "Ao vivo  ·  ${sit.minuto}" else "Ao vivo"
        } else sit.rotulo
        tvBadge.text = if (info.competition.isNotBlank()) "⚽  ${info.competition}  •  $statusTexto" else "⚽  $statusTexto"

        if (sit.vivo) {
            if (novoDesenho) {
                tvBadge.setBackgroundResource(R.drawable.bg_game_badge_live)
                tvBadge.setTextColor(android.graphics.Color.WHITE)
            } else {
                tvBadge.setBackgroundColor(android.graphics.Color.parseColor("#CC1B5E20"))
                tvBadge.setTextColor(android.graphics.Color.parseColor("#00FF88"))
            }
            // Selo "Ao vivo" pulsando de leve (se já está pulsando, não reinicia).
            if (pulsoAoVivo?.isRunning != true) {
                pulsoAoVivo = android.animation.ObjectAnimator.ofFloat(tvBadge, "alpha", 1f, 0.45f).apply {
                    duration = 900
                    repeatMode = android.animation.ValueAnimator.REVERSE
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            pulsoAoVivo?.cancel()
            pulsoAoVivo = null
            tvBadge.alpha = 1f
            if (novoDesenho) {
                tvBadge.setBackgroundResource(R.drawable.bg_featured_tag_v2)
                tvBadge.setTextColor(android.graphics.Color.parseColor("#F5F3EF"))
            } else {
                tvBadge.setBackgroundColor(android.graphics.Color.parseColor("#402C2C2A"))
                tvBadge.setTextColor(android.graphics.Color.parseColor("#F5F3EF"))
            }
        }

        val placarFmt = sit.placar
        if (novoDesenho) {
            // Centro: placar, "×" (ao vivo/encerrado sem placar) ou o horário do jogo.
            val tvCentro = card.findViewById<TextView>(R.id.tvGameCenter)
            tvCentro.text = when {
                placarFmt.isNotEmpty() -> placarFmt
                sit.vivo -> "×"
                sit.rotulo == "Encerrado" || sit.rotulo == "Adiado" -> "×"
                info.time.isNotBlank() -> info.time
                else -> "×"
            }
            // Gol: o placar mudou durante o jogo -> o número dá uma "pulada" por alguns segundos.
            val chaveJogo = PlacarAoVivo.chave(info.team_home, info.team_away, sit.inicio)
            val antes = placarMostrado[chaveJogo]
            placarMostrado[chaveJogo] = placarFmt
            if (sit.vivo && placarFmt.isNotEmpty() && !antes.isNullOrEmpty() && antes != placarFmt) {
                android.animation.ObjectAnimator.ofPropertyValuesHolder(
                    tvCentro,
                    android.animation.PropertyValuesHolder.ofFloat("scaleX", 1f, 1.3f, 1f),
                    android.animation.PropertyValuesHolder.ofFloat("scaleY", 1f, 1.3f, 1f)
                ).apply { duration = 700; repeatCount = 2; start() }
            }
        } else {
            val tvGameTitle = card.findViewById<TextView>(R.id.tvGameTitle)
            val tamanhoPx = 28.dp
            tvGameTitle.text = if (jogo.crestHome != null || jogo.crestAway != null)
                montarTituloComEscudos(info.team_home, info.team_away, jogo.crestHome, jogo.crestAway, tamanhoPx, placarFmt)
            else if (placarFmt.isNotEmpty())
                "${info.team_home}  $placarFmt  ${info.team_away}"
            else
                "${info.team_home}  ×  ${info.team_away}"
        }
    }

    // Com a Home na tela: a cada ~20 s pergunta à VPS o placar dos jogos da lista e atualiza o card.
    private fun iniciarVigiaPlacar() {
        vigiaPlacarJob?.cancel()
        vigiaPlacarJob = lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                try {
                    cicloPlacarAoVivo()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    android.util.Log.w("VLTV_AoVivo", "ciclo do placar: ${e.message}")
                }
                delay(PlacarAoVivo.INTERVALO_CONSULTA_MS)
            }
        }
    }

    private fun pararVigiaPlacar() {
        vigiaPlacarJob?.cancel()
        vigiaPlacarJob = null
    }

    private suspend fun cicloPlacarAoVivo() {
        if (isFinishing || isDestroyed) return
        if (!placarAtivoVps || bannerModo == "destaque" || gameRotationList.isEmpty()) return
        if (PlacarAoVivo.AUTOMATICO) {
            for (jogo in gameRotationList.toList()) consultarJogoAoVivo(jogo.info)
        }
        // Reavalia o relógio (chegou a hora do jogo -> Ao vivo) e atualiza o jogo que está na tela.
        val card = binding.cardGameBanner ?: return
        if (gameRotationIndex in gameRotationList.indices) desenharStatusJogo(card, gameRotationList[gameRotationIndex])
    }

    private suspend fun consultarJogoAoVivo(info: GameInfo) {
        val ini = PlacarAoVivo.inicioDoJogo(info.date, info.time)
        if (!PlacarAoVivo.deveConsultar(ini)) return
        val chave = PlacarAoVivo.chave(info.team_home, info.team_away, ini)
        try {
            val url = PlacarAoVivo.montarUrl(info.team_home, info.team_away, ini)
            val bruto = withContext(Dispatchers.IO) { fetchUrlComTimeout(url, 6000) }
            val j = JSONObject(bruto)
            val agoraServidor = j.optLong("agora", 0L)
            if (agoraServidor > 0L) PlacarAoVivo.desvioRelogioMs = agoraServidor - System.currentTimeMillis()
            aoVivoResp[chave] = PlacarAoVivo.Resp(
                achou = j.optBoolean("achou", false),
                estado = j.optString("estado", ""),
                minuto = j.optString("minuto", ""),
                aviso = j.optString("aviso", ""),
                placarCasa = if (j.has("placar_casa")) j.optInt("placar_casa", -1) else -1,
                placarFora = if (j.has("placar_fora")) j.optInt("placar_fora", -1) else -1,
                recebidoEm = System.currentTimeMillis()
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            // Falhou (sem internet, VPS fora do ar): fica com o último estado; sem nenhum, vale o relógio + painel.
            android.util.Log.w("VLTV_AoVivo", "sem resposta da VPS: ${e.message}")
        }
    }

    // Escudo no card novo. Sem escudo encontrado: círculo colorido com a sigla do time (como na LG).
    private fun preencherEscudo(iv: ImageView, sigla: TextView, bmp: Bitmap?, nome: String) {
        if (bmp != null) {
            iv.setImageBitmap(bmp)
            iv.visibility = View.VISIBLE
            sigla.visibility = View.GONE
            return
        }
        iv.setImageDrawable(null)
        iv.visibility = View.INVISIBLE
        val partes = nome.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        sigla.text = (if (partes.size > 1) "${partes.first().first()}${partes.last().first()}"
                      else nome.trim().take(3)).uppercase()
        val hue = ((nome.trim().lowercase().hashCode().toLong() and 0xFFFFFFFFL) % 360L).toFloat()
        sigla.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.55f)))
            setStroke(2.dp, android.graphics.Color.parseColor("#D9FFFFFF"))
        }
        sigla.visibility = View.VISIBLE
    }

    // ───────────────────────────────────────────────────────────────────
    // ✅ Destaque da semana — vem da VPS (painel admin > aba "Destaque da semana"),
    // o MESMO destaque que aparece nas TVs LG e Samsung.
    // (chaves show_featured_banner / featured_* não são mais lidas).
    //   destaque_ativo   "true" | "false"      destaque_tipo   "filmes" | "series"
    //   destaque_nome    nome (igual ao TMDB)  destaque_sinopse texto opcional (vazio = sinopse do TMDB)
    //   destaque_tmdb    ID do TMDB opcional   destaque_imagem  JPEG opcional (só se o TMDB não tiver fundo)
    // ───────────────────────────────────────────────────────────────────
    private data class DestaqueVps(
        val ativo: Boolean,
        val isSeries: Boolean,
        val nome: String,
        val sinopse: String,
        val tmdbId: String,
        val imagem: String
    )

    private var destaqueAplicado: DestaqueVps? = null
    private var vigiaDestaqueJob: kotlinx.coroutines.Job? = null

    // Enquanto a Home está na tela, confere a VPS a cada ~5 s: mudou no painel, muda no app.
    // ✅ CORRIGIDO: a 1ª conferência agora é IMEDIATA ao voltar pra Home (antes só vinha depois
    // do 1º intervalo), e o intervalo caiu de 15 s pra 5 s.
    private fun iniciarVigiaDestaque() {
        vigiaDestaqueJob?.cancel()
        vigiaDestaqueJob = lifecycleScope.launch(Dispatchers.Main) {
            while (true) {
                if (isFinishing || isDestroyed) break
                atualizarDestaqueDaVps()
                delay(INTERVALO_VIGIA_DESTAQUE_MS)
            }
        }
    }

    private fun pararVigiaDestaque() {
        vigiaDestaqueJob?.cancel()
        vigiaDestaqueJob = null
    }
    private var idDestaque = 0
    private var ultimaBuscaDestaqueMs = 0L
    private var tentativasBuscaDestaque = 0

    // ✅ NOVO: repete a busca do título do destaque na lista da conta enquanto ele não for achado.
    // Na 1ª abertura o banco ainda está vazio/incompleto (o catálogo está sendo baixado), então a
    // primeira busca falha; sem repetir, o card só aparecia nas aberturas seguintes.
    private fun tentarAcharDestaqueDeNovo(card: View, d: DestaqueVps) {
        if (featuredBannerEncontrado) return
        if (tentativasBuscaDestaque >= 60) return
        val agora = System.currentTimeMillis()
        if (agora - ultimaBuscaDestaqueMs < 4_000L) return
        ultimaBuscaDestaqueMs = agora
        tentativasBuscaDestaque++
        buscarIdFeaturedBanner(card, d.nome, d.isSeries, "")
    }

    private fun destaqueDoJson(j: JSONObject): DestaqueVps {
        val ativoTxt = j.optString("destaque_ativo", "").trim().lowercase()
        return DestaqueVps(
            ativo    = ativoTxt == "true" || ativoTxt == "1",
            isSeries = j.optString("destaque_tipo", "filmes").trim().lowercase().startsWith("s"),
            nome     = j.optString("destaque_nome", "").trim(),
            sinopse  = j.optString("destaque_sinopse", "").trim(),
            tmdbId   = j.optString("destaque_tmdb", "").filter { it.isDigit() },
            imagem   = j.optString("destaque_imagem", "").trim()
        )
    }

    // Imagem própria: endereço completo (https://...) ou caminho da VPS (/arquivo.jpg).
    private fun urlImagemPropriaDestaque(u: String): String = when {
        u.startsWith("http://") || u.startsWith("https://") -> u
        u.startsWith("/") -> URL_BASE_VPS + u
        else -> ""
    }

    // ✅ TESTE Spotify pela VPS (mesma rota /lg/config). Chaves:
    //   spotify_ativo: "true"/"1" liga, "false"/"0"/"off" desliga. Sem a chave = ligado.
    //   spotify_mensagem: texto mostrado quando está desligado (ex.: "Spotify em atualização").
    // Desligado: o botão some da Home e qualquer música em andamento para.
    private fun aplicarSpotifyVps(j: JSONObject) {
        val ativoTxt = j.optString("spotify_ativo", "").trim().lowercase()
        val ativo = ativoTxt != "false" && ativoTxt != "0" && ativoTxt != "off"
        val mensagem = j.optString("spotify_mensagem", "").trim()
        SpotifyPlayer.desativadoMensagem =
            if (ativo) null else mensagem.ifBlank { "O Spotify está indisponível no momento." }
        // Desligado pela VPS: o botão some e a Home sobe para ocupar o espaço (igual ao destaque).
        binding.cardSpotifyHome?.let { c ->
            c.visibility = if (ativo) View.VISIBLE else View.GONE
            if (ativo) { c.alpha = 1f; c.isEnabled = true; c.requestLayout() }   // ligado: garante que reaparece inteiro
        }
        if (!ativo) {
            if (spotifyOverlayAberto) fecharSpotifyOverlay()
            SpotifyPlayer.pararTudo()
            mostrarIndicadorSpotify(false)
        }
    }

    // ✅ TESTE Spotify: alto-falante que vibra com ondas de som enquanto o Spotify está tocando.
    private val animacoesSpotify = mutableListOf<android.animation.ObjectAnimator>()

    private fun mostrarIndicadorSpotify(tocando: Boolean) {
        val caixa = binding.llSpotifyTocando ?: return
        if (!tocando) {
            animacoesSpotify.forEach { it.cancel() }
            animacoesSpotify.clear()
            caixa.visibility = View.GONE
            return
        }
        if (caixa.visibility == View.VISIBLE && animacoesSpotify.isNotEmpty()) return
        caixa.visibility = View.VISIBLE
        val corpo = binding.ivSpkCorpo
        val onda1 = binding.ivSpkOnda1
        val onda2 = binding.ivSpkOnda2
        animacoesSpotify.forEach { it.cancel() }
        animacoesSpotify.clear()

        fun repetir(a: android.animation.ObjectAnimator, atraso: Long = 0L) {
            a.repeatCount = android.animation.ValueAnimator.INFINITE
            a.repeatMode = android.animation.ValueAnimator.REVERSE
            a.startDelay = atraso
            animacoesSpotify.add(a)
            a.start()
        }
        // Corpo do alto-falante "vibrando"
        if (corpo != null) {
            val metade = 15f * resources.displayMetrics.density // centro de um ícone de 30dp
            corpo.pivotX = metade
            corpo.pivotY = metade
            repetir(android.animation.ObjectAnimator.ofFloat(corpo, View.SCALE_X, 1f, 1.14f).setDuration(260))
            repetir(android.animation.ObjectAnimator.ofFloat(corpo, View.SCALE_Y, 1f, 1.14f).setDuration(260))
        }
        // Ondas de som aparecendo e sumindo, uma depois da outra
        if (onda1 != null) repetir(android.animation.ObjectAnimator.ofFloat(onda1, View.ALPHA, 0.15f, 1f).setDuration(420))
        if (onda2 != null) repetir(android.animation.ObjectAnimator.ofFloat(onda2, View.ALPHA, 0.15f, 1f).setDuration(420), 210L)
    }

    private fun atualizarSpotifyNaHome() {
        SpotifyPlayer.aoMudarTocando = { tocando -> mostrarIndicadorSpotify(tocando) }
        mostrarIndicadorSpotify(SpotifyPlayer.tocando)
    }

    private fun atualizarDestaqueDaVps() {
        val prefs = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)

        // 1) Mostra na hora o último destaque guardado (a Home não espera a VPS).
        try {
            prefs.getString(PREF_DESTAQUE_JSON, null)?.let { aplicarJsonVps(JSONObject(it)) }
        } catch (e: Exception) { e.printStackTrace() }

        // 2) Pergunta à VPS (no máximo 1 vez a cada 12 s). Sem resposta: fica o último destaque guardado.
        val agora = System.currentTimeMillis()
        if (agora - ultimoFetchDestaqueMs < INTERVALO_MINIMO_DESTAQUE_MS) return
        ultimoFetchDestaqueMs = agora

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // "?_=" evita resposta velha guardada em cache no caminho.
                // device_id: a VPS reconhece aparelhos de teste cadastrados no painel (veem tudo ligado).
                val idAparelho = try { java.net.URLEncoder.encode(LicencaManager.deviceId(applicationContext), "UTF-8") } catch (e: Exception) { "" }
                // login: a VPS também libera botões pelo login cadastrado em "acessos liberados" (a senha não é enviada).
                val login = URLEncoder.encode(prefs.getString("username", "")?.trim() ?: "", "UTF-8")
                val bruto = fetchUrlComTimeout("$URL_BASE_VPS/lg/config?_=$agora" +
                    (if (idAparelho.isNotEmpty()) "&device_id=$idAparelho" else "") +
                    (if (login.isNotEmpty()) "&login=$login" else ""), 6000)
                val json = JSONObject(bruto)
                prefs.edit().putString(PREF_DESTAQUE_JSON, bruto).apply()
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) aplicarJsonVps(json)
                }
            } catch (e: Exception) {
                android.util.Log.w("VLTV_Destaque", "Sem resposta da VPS; fica o último destaque guardado: ${e.message}")
            }
        }
    }

    // ✅ NOVO: aplica tudo que vem da VPS de uma vez — modo dos banners, placar e destaque.
    // No modo "placar" o destaque fica escondido mesmo se estiver ligado no painel.
    private fun aplicarJsonVps(j: JSONObject) {
        aplicarSpotifyVps(j)
        aplicarConfigBannersVps(j)
        val d = destaqueDoJson(j)
        aplicarDestaqueVps(if (bannerModo == "placar") d.copy(ativo = false) else d)
    }

    private fun aplicarDestaqueVps(d: DestaqueVps) {
        val card = binding.cardFeaturedBanner ?: return

        if (!d.ativo || d.nome.isBlank()) {
            card.visibility = View.GONE
            destaqueAplicado = null
            ultimoFeaturedTitleAplicado = null
            featuredBannerEncontrado = false
            idDestaque++
            aplicarModoBanners()
            return
        }

        // Nada mudou desde a última vez: não mexe (evita piscar).
        if (d == destaqueAplicado) {
            if (featuredBannerEncontrado) {
                aplicarModoBanners()
            } else {
                // ✅ CORRIGIDO: se o título ainda não tinha sido achado (1ª abertura: o catálogo
                // ainda estava sendo gravado no banco), tenta de novo em vez de desistir.
                tentarAcharDestaqueDeNovo(card, d)
            }
            return
        }
        destaqueAplicado = d
        tentativasBuscaDestaque = 0
        ultimoFeaturedTitleAplicado = null
        featuredBannerEncontrado = false
        val meuId = ++idDestaque

        // Título e sinopse digitada no painel aparecem já.
        card.findViewById<TextView>(R.id.tvFeaturedTitle).text = d.nome
        val tvSynopsis = card.findViewById<TextView>(R.id.tvFeaturedSynopsis)
        if (d.sinopse.isNotBlank()) {
            tvSynopsis.text = d.sinopse
            tvSynopsis.visibility = View.VISIBLE
        } else {
            tvSynopsis.visibility = View.GONE
        }

        // Fundo (TMDB, ou o JPEG do painel) e sinopse do TMDB: se já foram resolvidos antes, entram na hora.
        val chave = "${d.isSeries}|${d.nome}|${d.tmdbId}|${d.imagem}"
        try {
            val prefs = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
            val guardado = prefs.getString(PREF_DESTAQUE_RESOLVIDO, null)?.let { JSONObject(it) }
            if (guardado != null && guardado.optString("chave") == chave) {
                aplicarVisualDestaque(card, d, guardado.optString("img"), guardado.optString("sin"))
            }
        } catch (e: Exception) { e.printStackTrace() }
        resolverVisualDestaque(d, card, chave, meuId)

        // Acha o título na lista da conta (para abrir os detalhes). Se a conta não tem, o card some.
        buscarIdFeaturedBanner(card, d.nome, d.isSeries, "")
        if (!ContentRepository.pronto) {
            ContentRepository.aoFicarPronto {
                // ✅ CORRIGIDO: se o destaque foi desligado/trocado enquanto esperava o
                // repositório ficar pronto, NÃO reaparece com o destaque velho.
                if (!isFinishing && !isDestroyed && meuId == idDestaque) {
                    buscarIdFeaturedBanner(card, d.nome, d.isSeries, "")
                }
            }
        }
    }

    // Fundo do destaque: 1) TMDB (pelo ID, ou pelo nome); 2) JPEG do painel; 3) nada (fica só o card escuro).
    private fun resolverVisualDestaque(d: DestaqueVps, card: View, chave: String, meuId: Int) {
        lifecycleScope.launch(Dispatchers.IO) {
            var backdropUrl: String? = null
            var overview = ""
            try {
                val tipo = if (d.isSeries) "tv" else "movie"
                if (d.tmdbId.isNotEmpty()) {
                    val j = JSONObject(fetchUrlComTimeout(
                        "https://api.themoviedb.org/3/$tipo/${d.tmdbId}?api_key=$TMDB_API_KEY&language=pt-BR"
                    ))
                    overview = j.optString("overview", "")
                    val bp = j.optString("backdrop_path", "")
                    if (bp.isNotEmpty() && bp != "null") backdropUrl = VpsConfig.tmdbImage(bp, "w780")
                } else {
                    val query = URLEncoder.encode(limparNomeParaTMDB(d.nome), "UTF-8")
                    val results = JSONObject(fetchUrlComTimeout(
                        "https://api.themoviedb.org/3/search/$tipo?api_key=$TMDB_API_KEY&query=$query&language=pt-BR&region=BR"
                    )).getJSONArray("results")
                    val obj = escolherMelhorResultadoTmdb(results, d.nome, d.isSeries)
                    if (obj != null) {
                        overview = obj.optString("overview", "")
                        val bp = obj.optString("backdrop_path", "")
                        if (bp.isNotEmpty() && bp != "null") backdropUrl = VpsConfig.tmdbImage(bp, "w780")
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("VLTV_Destaque", "TMDB sem resposta para o destaque: ${e.message}")
            }

            val imagemFinal = backdropUrl ?: urlImagemPropriaDestaque(d.imagem)

            // Guarda para a próxima abertura já mostrar tudo na hora.
            try {
                val j = JSONObject().put("chave", chave).put("img", imagemFinal).put("sin", overview)
                getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
                    .edit().putString(PREF_DESTAQUE_RESOLVIDO, j.toString()).apply()
            } catch (e: Exception) { /* ignora */ }

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (meuId != idDestaque) return@withContext      // o painel mudou nesse meio tempo
                aplicarVisualDestaque(card, d, imagemFinal, overview)
            }
        }
    }

    private fun aplicarVisualDestaque(card: View, d: DestaqueVps, imagemUrl: String, overview: String) {
        // Sinopse: a digitada no painel; se vazia, a do TMDB.
        val sinopseFinal = if (d.sinopse.isNotBlank()) d.sinopse else overview
        val tvSynopsis = card.findViewById<TextView>(R.id.tvFeaturedSynopsis)
        if (sinopseFinal.isNotBlank()) {
            tvSynopsis.text = sinopseFinal
            tvSynopsis.visibility = View.VISIBLE
        } else {
            tvSynopsis.visibility = View.GONE
        }

        if (imagemUrl.isNotBlank()) {
            try {
                Glide.with(this)
                    .load(imagemUrl)
                    .centerCrop()
                    .format(DecodeFormat.PREFER_RGB_565)
                    .diskCacheStrategy(DiskCacheStrategy.ALL)
                    .priority(com.bumptech.glide.Priority.IMMEDIATE)
                    .override(720, 405)
                    .dontAnimate()
                    .into(card.findViewById(R.id.imgFeaturedBanner))
            } catch (e: Exception) { e.printStackTrace() }
        }
    }

    private suspend fun buscarSeriePorId(id: Int): SeriesEntity? =
        withContext(Dispatchers.IO) {
            val cursor = database.openHelper.readableDatabase.query(
                "SELECT series_id, name, cover, rating, category_id, last_modified, " +
                "logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path FROM series_streams WHERE series_id = ? LIMIT 1",
                arrayOf(id.toString())
            )
            var resultado: SeriesEntity? = null
            if (cursor.moveToFirst()) {
                resultado = SeriesEntity(
                    series_id         = cursor.getInt(0),
                    name              = cursor.getString(1),
                    cover             = cursor.getString(2),
                    rating            = cursor.getString(3),
                    category_id       = cursor.getString(4),
                    last_modified     = cursor.getLong(5),
                    logo_url          = cursor.getString(6),
                    tmdb_rank         = cursor.getInt(7),
                    tmdb_release_date = cursor.getString(8),
                    is_top10          = cursor.getInt(9),
                    is_novidade       = cursor.getInt(10),
                    tmdb_id           = if (cursor.isNull(11)) null else cursor.getInt(11),
                    backdrop_path     = cursor.getString(12)
                )
            }
            cursor.close()
            resultado
        }

    private suspend fun buscarVodPorId(id: Int): VodEntity? =
        withContext(Dispatchers.IO) {
            val cursor = database.openHelper.readableDatabase.query(
                "SELECT stream_id, name, title, stream_icon, container_extension, rating, " +
                "category_id, added, logo_url, tmdb_rank, tmdb_release_date, is_top10, is_novidade, " +
                "tmdb_id, backdrop_path FROM vod_streams WHERE stream_id = ? LIMIT 1",
                arrayOf(id.toString())
            )
            var resultado: VodEntity? = null
            if (cursor.moveToFirst()) {
                resultado = VodEntity(
                    stream_id           = cursor.getInt(0),
                    name                = cursor.getString(1),
                    title               = cursor.getString(2),
                    stream_icon         = cursor.getString(3),
                    container_extension = cursor.getString(4),
                    rating              = cursor.getString(5),
                    category_id         = cursor.getString(6),
                    added               = cursor.getLong(7),
                    logo_url            = cursor.getString(8),
                    tmdb_rank           = cursor.getInt(9),
                    tmdb_release_date   = cursor.getString(10),
                    is_top10            = cursor.getInt(11),
                    is_novidade         = cursor.getInt(12),
                    tmdb_id             = if (cursor.isNull(13)) null else cursor.getInt(13),
                    backdrop_path       = cursor.getString(14)
                )
            }
            cursor.close()
            resultado
        }

    private fun buscarIdFeaturedBanner(
        card: View,
        title: String,
        isSeriesRC: Boolean,
        contentIdRC: String
    ) {
        // ✅ CORRIGIDO: guarda qual destaque era o atual quando a busca começou. Se o painel
        // desligar/trocar o destaque antes da busca terminar, o resultado velho é descartado
        // (antes ele podia religar o card que já tinha sido escondido).
        val idDaBusca = idDestaque
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                var streamId: Int? = null
                var seriesId: Int? = null
                var iconResolvido = ""

                val idForcado = contentIdRC.trim().toIntOrNull()?.takeIf { it > 0 }

                if (idForcado != null) {
                    if (isSeriesRC) {
                        val serie = buscarSeriePorId(idForcado)
                        seriesId = idForcado
                        iconResolvido = serie?.cover ?: ""
                    } else {
                        val vod = buscarVodPorId(idForcado)
                        streamId = idForcado
                        iconResolvido = vod?.stream_icon ?: ""
                    }
                } else if (isSeriesRC) {
                    val idCacheado = featuredResolvedIdCache[title]
                    val candidatos = buscarSeriesPorNomeTolerante(title)

                    val serieResolvida = when {
                        idCacheado != null -> candidatos.firstOrNull { it.series_id == idCacheado }
                            ?: candidatos.firstOrNull()
                        candidatos.size == 1 -> candidatos.first()
                        candidatos.size > 1 -> {
                            candidatos.firstOrNull { serieTemEpisodiosValidos(it.series_id) }
                                ?: candidatos.first()
                        }
                        else -> null
                    }

                    if (serieResolvida != null) {
                        seriesId = serieResolvida.series_id
                        iconResolvido = serieResolvida.cover ?: ""
                        featuredResolvedIdCache[title] = serieResolvida.series_id
                    }
                } else {
                    val candidatosVod = buscarVodsPorNomeTolerante(title)
                    val vod = candidatosVod.firstOrNull()
                    if (vod != null) {
                        streamId = vod.stream_id
                        iconResolvido = vod.stream_icon ?: ""
                    }
                }

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (idDaBusca != idDestaque) return@withContext // destaque mudou/desligou no meio da busca

                    val encontrado = idForcado != null || streamId != null || seriesId != null
                    if (!encontrado) {
                        if (ContentRepository.pronto) {
                            card.visibility = View.GONE
                        }
                        return@withContext
                    }

                    ultimoFeaturedTitleAplicado = title
                    featuredBannerEncontrado = true
                    card.visibility = View.VISIBLE
                    aplicarModoBanners() // no modo intercalar, pode ser a vez do placar

                    val launchDetail: () -> Unit = {
                        val intent = if (isSeriesRC)
                            Intent(this@HomeActivity, SeriesDetailsActivity::class.java).apply { putExtra("series_id", seriesId ?: 0) }
                        else
                            Intent(this@HomeActivity, DetailsActivity::class.java).apply { putExtra("stream_id", streamId ?: 0) }
                        intent.putExtra("name", title)
                        intent.putExtra("icon", iconResolvido)
                        intent.putExtra("PROFILE_NAME", currentProfile)
                        intent.putExtra("is_series", isSeriesRC)
                        startActivity(intent)
                    }

                    card.findViewById<View>(R.id.btnFeaturedAssistir).setOnClickListener { launchDetail() }
                    card.findViewById<View>(R.id.btnFeaturedDetalhes).setOnClickListener { launchDetail() }
                    card.setOnClickListener { launchDetail() }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed && ContentRepository.pronto) card.visibility = View.GONE
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // ✅ Licença do app (igual à LG): vigia a validade e mostra o aviso de
        // teste acabando / lista vencendo. Ver LicencaHomeHelper.kt.
        binding.headerLayout?.id?.let { LicencaHomeHelper.conferir(this, binding.root, it) }
        TvHomeChrome.aplicar(this, currentProfile, currentProfileIcon)
        atualizarConfigSelos()
        iniciarVigiaDestaque()
        iniciarVigiaPlacar()
        atualizarSpotifyNaHome()
        SpotifyPlayer.telaAberta = spotifyOverlayAberto
        try {
            val prefs = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
            currentProfile = prefs.getString("last_profile_name", currentProfile) ?: "Padrao"
            currentProfileIcon = prefs.getString("last_profile_icon", currentProfileIcon)
                ?.takeIf { it.isNotEmpty() } ?: currentProfileIcon

            // ✅ Sincroniza progresso e favoritos com os outros aparelhos (mesmo login + perfil).
            // Se veio algo novo, recarrega o "Continuar assistindo".
            CloudSync.sincronizar(this, currentProfile) { carregarContinuarAssistindoLocal() }

            if (bannerFila.size >= 2) {
                bannerFilaIndex = (bannerFilaIndex + 1) % bannerFila.size
                mostrarItemNoBanner(bannerFila[bannerFilaIndex])
                iniciarCarrosselBanner()
            } else if (bannerFila.size == 1) {
                iniciarCarrosselBanner()
            }

            if (gameRotationList.size >= 2) {
                iniciarRotacaoJogos()
            }
            // Religa o selo "Ao vivo" pulsando (é pausado no onPause).
            if (gameRotationIndex in gameRotationList.indices) mostrarJogoRotacao(gameRotationIndex)

            carregarContinuarAssistindoLocal()
            setupBottomNavigation()
            iniciarVigiaAtualizacaoSilenciosa()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onPause() {
        SpotifyPlayer.aoMudarTocando = null
        SpotifyPlayer.telaAberta = false
        animacoesSpotify.forEach { it.cancel() }
        animacoesSpotify.clear()
        vigiaAtualizacaoJob?.cancel()
        pararVigiaDestaque()
        pararVigiaPlacar()
        super.onPause()
        bannerHandler.removeCallbacksAndMessages(null)
        gameRotationHandler.removeCallbacksAndMessages(null)
        intercalarHandler.removeCallbacksAndMessages(null)
        intercalacaoAgendada = false
        // Se a tela foi pausada no meio de um cross-fade, não deixa a troca "presa" nem os cards meio transparentes.
        binding.cardFeaturedBanner?.animate()?.cancel()
        binding.cardGameBanner?.animate()?.cancel()
        trocaSuaveEmAndamento = false
        pulsoAoVivo?.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        SpotifyPlayer.overlayAtivoNaHome = false
        bannerHandler.removeCallbacksAndMessages(null)
        bannerBuscaJob?.cancel()
        gameBannerCrestJob?.cancel()
        gameRotationHandler.removeCallbacksAndMessages(null)
        gameRotationFetchJob?.cancel()
        top10FilmesJob?.cancel()
        top10SeriesJob?.cancel()
        top10FilmesBrasilJob?.cancel()
        top10SeriesBrasilJob?.cancel()
        removerOuvinteSync?.invoke()
        removerOuvinteSync = null
        wordmarkScrollListener?.let {
            binding.root.viewTreeObserver.removeOnScrollChangedListener(it)
        }
        wordmarkScrollListener = null
        wordmarkRef = null
    }

    // ✅ NOVO: observa a LiveData que já existe no StreamDao
    // (getDownloadsByProfile) pra manter o badge circular do botão de
    // Downloads sempre em dia — sem polling, sem consulta manual. O Room
    // já notifica essa LiveData sozinho toda vez que a tabela "downloads"
    // muda (novo download, progresso, pausa, exclusão, conclusão), e a
    // LiveData só entrega os valores quando a Home está em STARTED/RESUMED
    // — ou seja, nada é consultado à toa com a tela em segundo plano.
    //
    // Registrado uma única vez no onCreate, com o currentProfile já
    // resolvido; se o usuário trocar de perfil, a HomeActivity de hoje é
    // recriada (mesmo padrão já usado no resto do app), então não precisa
    // re-registrar em onResume.
    private fun observarBadgeDownloads() {
        database.streamDao().getDownloadsByProfile(currentProfile).observe(this) { lista ->
            atualizarBadgeDownloads(lista)
        }
    }

    // Conta só o que ainda não terminou (na fila + baixando + pausado) —
    // BAIXADO e ERRO não entram na contagem, então o número reflete
    // exatamente o que ainda está em andamento.
    private fun atualizarBadgeDownloads(lista: List<DownloadEntity>) {
        if (isFinishing || isDestroyed) return
        val total = lista.count {
            it.status == DownloadHelper.STATE_NA_FILA ||
                it.status == DownloadHelper.STATE_BAIXANDO ||
                it.status == DownloadHelper.STATE_PAUSADO
        }
        val badge = binding.root.findViewById<TextView>(R.id.tvDownloadsBadge) ?: return
        if (total > 0) {
            badge.text = if (total > 99) "99+" else total.toString()
            badge.visibility = View.VISIBLE
        } else {
            badge.visibility = View.GONE
        }
    }

    private fun setupClicks() {
        // ✅ TESTE: atalho do Spotify (uso próprio) — só existe no layout do celular em pé.
        // Se a VPS desligou o Spotify (spotify_ativo = false), mostra a mensagem do painel em vez de abrir.
        // Começa escondido: só aparece depois que a resposta da VPS (ou a última guardada) liberar este aparelho/login.
        binding.cardSpotifyHome?.visibility = View.GONE
        binding.cardSpotifyHome?.setOnClickListener {
            val aviso = SpotifyPlayer.desativadoMensagem
            if (aviso != null) {
                AlertDialog.Builder(this)
                    .setTitle("Spotify")
                    .setMessage(aviso)
                    .setPositiveButton("OK", null)
                    .show()
            } else {
                abrirSpotifyOverlay()
            }
        }
        // TV: Downloads não aparece (só no celular)
        if (isTelevisionDevice()) {
            binding.cardDownloads.visibility = View.GONE
            binding.cardDownloads.isFocusable = false
        }
        val cards = listOfNotNull(binding.cardLiveTv, binding.cardMovies, binding.cardSeries, binding.cardDownloads)
            .filter { !(isTelevisionDevice() && it.id == R.id.cardDownloads) }
        // TV (layout igual ao da LG): o botão cresce 3% junto com o anel de brilho que fica em volta dele.
        val layoutLg = TvHomeChrome.layoutDeTv(this)
        val escalaFoco = if (layoutLg) 1.03f else 1.08f
        cards.forEach { card ->
            card.isFocusable = true
            card.isClickable = true
            val alvoEscala: View = if (layoutLg) ((card.parent as? View) ?: card) else card
            card.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    alvoEscala.animate().scaleX(escalaFoco).scaleY(escalaFoco).translationZ(10f).setDuration(200).start()
                } else {
                    alvoEscala.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(200).start()
                }
            }
            card.setOnClickListener {
                when (card.id) {
                    R.id.cardLiveTv -> {
                        val intent = Intent(this, LiveTvActivity::class.java)
                        intent.putExtra("SHOW_PREVIEW", true)
                        intent.putExtra("PROFILE_NAME", currentProfile)
                        intent.putExtra("PROFILE_ICON", currentProfileIcon)
                        startActivity(intent)
                    }
                    R.id.cardMovies -> {
                        val intent = Intent(this, VodActivity::class.java)
                        intent.putExtra("SHOW_PREVIEW", false)
                        intent.putExtra("PROFILE_NAME", currentProfile)
                        intent.putExtra("PROFILE_ICON", currentProfileIcon)
                        startActivity(intent)
                    }
                    R.id.cardSeries -> {
                        val intent = Intent(this, SeriesActivity::class.java)
                        intent.putExtra("SHOW_PREVIEW", false)
                        intent.putExtra("PROFILE_NAME", currentProfile)
                        intent.putExtra("PROFILE_ICON", currentProfileIcon)
                        startActivity(intent)
                    }
                    R.id.cardDownloads -> {
                        startActivity(Intent(this, DownloadsActivity::class.java))
                    }
                }
            }
        }

        if (isTelevisionDevice()) {
            binding.cardLiveTv.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN) {
                    binding.cardMovies.requestFocus(); true
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    focarAcimaDosBotoesTv(); true
                } else false
            }
            binding.cardMovies.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN) {
                    binding.cardLiveTv.requestFocus(); true
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN) {
                    binding.cardSeries.requestFocus(); true
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    focarAcimaDosBotoesTv(); true
                } else false
            }
            binding.cardSeries.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN) {
                    binding.cardMovies.requestFocus(); true
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN) {
                    true // TV: sem Downloads à direita, o foco fica em Séries
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    focarAcimaDosBotoesTv(); true
                } else false
            }
        }

        setupBannerFocusParaTv()
    }

    // TV: ao apertar "para cima" nos botões grandes, tenta o banner; se ele não pegar o
    // foco, vai para o perfil/engrenagem do topo (igual à LG).
    private fun focarAcimaDosBotoesTv() {
        if (binding.bannerViewPager?.requestFocus() == true) return
        findViewById<View>(R.id.tvBtnPerfil)?.requestFocus()
    }

    private fun setupBannerFocusParaTv() {
        if (!isTelevisionDevice()) return

        // Layout igual ao da LG: banner e "Destaque da semana" ficam lado a lado, acima dos botões.
        // Aqui o Android acha o vizinho pela posição na tela (direita = destaque, baixo = botões),
        // então não forçamos nenhum destino nem aumentamos o card; o brilho vermelho do foco
        // é desenhado pelo TvHomeChrome.
        if (TvHomeChrome.layoutDeTv(this)) {
            binding.cardFeaturedBanner?.isFocusable = true
            binding.cardGameBanner?.isFocusable = true
            return
        }

        binding.cardFeaturedBanner?.let { featured ->
            featured.isFocusable = true
            featured.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    featured.animate().scaleX(1.04f).scaleY(1.04f).translationZ(10f).setDuration(200).start()
                } else {
                    featured.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(200).start()
                }
            }
            featured.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                    (binding.cardGameBanner ?: binding.cardLiveTv).requestFocus(); true
                } else false
            }
        }

        binding.cardGameBanner?.let { game ->
            game.isFocusable = true
            game.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    game.animate().scaleX(1.04f).scaleY(1.04f).translationZ(10f).setDuration(200).start()
                } else {
                    game.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(200).start()
                }
            }
            game.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        (binding.cardFeaturedBanner ?: binding.bannerViewPager)?.requestFocus(); true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        binding.cardLiveTv.requestFocus(); true
                    }
                    else -> false
                }
            }
        }

        binding.bannerViewPager?.let { pager ->
            val destinoAbaixo = binding.cardFeaturedBanner ?: binding.cardGameBanner ?: binding.cardLiveTv
            pager.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                    destinoAbaixo.requestFocus(); true
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    findViewById<View>(R.id.tvBtnPerfil)?.requestFocus() ?: false
                } else false
            }
        }
        if (binding.cardFeaturedBanner != null || binding.cardGameBanner != null) {
            val origemAcima = binding.cardFeaturedBanner ?: binding.cardGameBanner
            binding.cardLiveTv.setOnKeyListener { _, keyCode, event ->
                when {
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN -> {
                        binding.cardMovies.requestFocus(); true
                    }
                    keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN -> {
                        origemAcima?.requestFocus(); true
                    }
                    else -> false
                }
            }
        }
    }

    private fun mostrarDialogoSair() {
        AlertDialog.Builder(this)
            .setTitle("Sair")
            .setMessage("Deseja realmente sair e desconectar?")
            .setPositiveButton("Sim") { _, _ ->
                getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("vltv_home_prefs", Context.MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("vltv_favoritos", Context.MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("vltv_logos_cache", Context.MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("vltv_text_cache", Context.MODE_PRIVATE).edit().clear().apply()
                ContentRepository.limpar()
                SyncManager.resetarSessao()
                val intent = Intent(this, LoginActivity::class.java)
                intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                startActivity(intent)
                finish()
            }
            .setNegativeButton("Não", null)
            .show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (spotifyOverlayAberto) {
                SpotifyPlayer.recolherPlayerExpandido(comoVoltar = true) { fechou ->
                    if (!fechou) fecharSpotifyOverlay()
                }
                return true
            }
            mostrarDialogoSair()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun carregarContinuarAssistindoLocal() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val historyList = database.streamDao().getWatchHistory(currentProfile, 20)
                val vodItems = mutableListOf<VodItem>()
                val seriesMap = mutableMapOf<String, Boolean>()
                val seriesJaAdicionadas = mutableSetOf<String>()

                for (item in historyList) {
                    var finalId = item.stream_id.toString()
                    var finalName = limparNomeExibicao(item.name)
                    var finalIcon = item.icon ?: ""
                    val isSeries = item.is_series
                    var finalLogo: String? = null

                    val progresso = if (item.duration > 0) {
                        ((item.last_position * 100) / item.duration).toInt().coerceIn(0, 100)
                    } else -1

                    if (isSeries) {
                        try {
                            var cleanName = item.name.replace(Regex("(?i)^(S\\d+E\\d+|T\\d+E\\d+|\\d+x\\d+|E\\d+)\\s*(-|:)?\\s*"), "")
                            if (cleanName.contains(":")) cleanName = cleanName.substringBefore(":")
                            cleanName = cleanName.replace(Regex("(?i)\\s+(S\\d+|T\\d+|E\\d+|Ep\\d+|Temporada|Season|Episode|Capitulo|\\d+x\\d+).*"), "")
                            if (cleanName.contains(" - ")) cleanName = cleanName.substringBefore(" - ")
                            cleanName = cleanName.trim()

                            val semExclusao = emptySet<Int>()
                            val serieResolvida = querySerieEntityExato(cleanName, semExclusao)
                                ?: querySerieEntity(likeExato(cleanName), semExclusao)
                                ?: palavraMaisLonga(cleanName)?.let { querySerieEntity("%$it%", semExclusao) }

                            if (serieResolvida != null) {
                                val realSeriesId = serieResolvida.series_id.toString()
                                if (seriesJaAdicionadas.contains(realSeriesId)) {
                                    continue
                                }
                                finalId = realSeriesId
                                finalName = limparNomeExibicao(serieResolvida.name)
                                finalIcon = serieResolvida.cover ?: ""
                                finalLogo = serieResolvida.logo_url
                                seriesJaAdicionadas.add(realSeriesId)
                            }
                        } catch (e: Exception) { e.printStackTrace() }
                    } else {
                        try {
                            finalLogo = database.streamDao().getVodByStreamId(item.stream_id)?.logo_url
                        } catch (e: Exception) { e.printStackTrace() }
                    }

                    vodItems.add(
                        VodItem(
                            id = finalId,
                            name = finalName,
                            streamIcon = finalIcon,
                            isSerie = isSeries,
                            logoUrl = finalLogo,
                            progressoAssistido = progresso
                        )
                    )
                    seriesMap[finalId] = isSeries
                }

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    val tvTitle = binding.root.findViewById<TextView>(R.id.tvContinueWatching)
                    if (vodItems.isNotEmpty()) {
                        binding.layoutContinueHeader?.visibility = View.VISIBLE
                        tvTitle?.visibility = View.VISIBLE
                        binding.rvContinueWatching.visibility = View.VISIBLE
                        binding.rvContinueWatching.adapter = HomeRowAdapter(vodItems, useWideLayout = true) { selected ->
                            val isSeries = seriesMap[selected.id] ?: false
                            val intent = if (isSeries) {
                                Intent(this@HomeActivity, SeriesDetailsActivity::class.java).apply {
                                    putExtra("series_id", selected.id.toIntOrNull() ?: 0)
                                }
                            } else {
                                Intent(this@HomeActivity, DetailsActivity::class.java).apply {
                                    putExtra("stream_id", selected.id.toIntOrNull() ?: 0)
                                }
                            }
                            intent.putExtra("name", selected.name)
                            intent.putExtra("icon", selected.streamIcon)
                            intent.putExtra("PROFILE_NAME", currentProfile)
                            startActivity(intent)
                        }
                    } else {
                        binding.layoutContinueHeader?.visibility = View.GONE
                        tvTitle?.visibility = View.GONE
                        binding.rvContinueWatching.visibility = View.GONE
                    }
                }
            } catch (e: Exception) { e.printStackTrace() }
        }
    }

    inner class BannerAdapter(private var currentItem: Any?) : RecyclerView.Adapter<BannerAdapter.BannerViewHolder>() {

        fun updateItem(newItem: Any) {
            currentItem = newItem
            notifyItemChanged(0)
        }

        override fun getItemCount(): Int = 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BannerViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_banner_home, parent, false)
            return BannerViewHolder(view)
        }

        override fun onBindViewHolder(holder: BannerViewHolder, position: Int) {
            currentItem?.let { holder.bind(it) }
        }

        inner class BannerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val imgBanner: ImageView = itemView.findViewById(R.id.imgBanner)
            private val tvTitle: TextView    = itemView.findViewById(R.id.tvBannerTitle)
            private val imgLogo: ImageView   = itemView.findViewById(R.id.imgBannerLogo)
            private val btnPlay: View        = itemView.findViewById(R.id.btnBannerPlay)
            private val btnInfo: View?       = try { itemView.findViewById(R.id.btnBannerInfo) } catch (e: Exception) { null }

            init {
                // TV: tamanhos do texto/botão do banner nas medidas da LG (não faz nada no celular)
                TvHomeChrome.escalarItemBanner(itemView)
            }

            fun bind(item: Any) {
                bannerRequestId++
                val meuRequestId = bannerRequestId

                var title    = ""
                var icon     = ""
                var id       = 0
                var isSeries = false
                var logoSalva: String? = null
                var tmdbIdSalvo: Int? = null
                var backdropPathSalvo: String? = null

                when (item) {
                    is VodEntity    -> {
                        title = item.name; icon = item.stream_icon ?: ""; id = item.stream_id; isSeries = false
                        logoSalva = item.logo_url; tmdbIdSalvo = item.tmdb_id; backdropPathSalvo = item.backdrop_path
                    }
                    is SeriesEntity -> {
                        title = item.name; icon = item.cover ?: "";       id = item.series_id; isSeries = true
                        logoSalva = item.logo_url; tmdbIdSalvo = item.tmdb_id; backdropPathSalvo = item.backdrop_path
                    }
                }

                val cleanTitle = limparNomeExibicao(title)
                val chaveCache = "${if (isSeries) "tv" else "movie"}_$id"

                val launchDetail: () -> Unit = {
                    val intent = if (isSeries)
                        Intent(this@HomeActivity, SeriesDetailsActivity::class.java).apply { putExtra("series_id", id) }
                    else
                        Intent(this@HomeActivity, DetailsActivity::class.java).apply { putExtra("stream_id", id) }
                    intent.putExtra("name", title)
                    intent.putExtra("icon", icon)
                    intent.putExtra("PROFILE_NAME", currentProfile)
                    intent.putExtra("is_series", isSeries)
                    startActivity(intent)
                }
                btnPlay.setOnClickListener { launchDetail() }
                btnInfo?.setOnClickListener { launchDetail() }
                itemView.setOnClickListener { launchDetail() }

                val cacheado = bannerAssetsCache[chaveCache]
                if (cacheado != null) {
                    aplicarBannerCompleto(imgBanner, imgLogo, tvTitle, cacheado.backdropUrl ?: "", icon, cacheado.logoUrl, cacheado.cleanTitle)
                    return
                }

                // Já tem um banner na tela? Então NÃO mostra a capa vertical esticada como fundo (era o piscar):
                // mantém a imagem atual até o backdrop novo estar pronto e troca tudo junto, com crossfade.
                // Só o primeiríssimo banner (tela ainda vazia) usa a capa enquanto o backdrop não chega.
                if (imgBanner.drawable == null) {
                    aplicarBannerCompleto(imgBanner, imgLogo, tvTitle, icon, icon, null, cleanTitle)
                }

                resolverEAplicarBannerCompleto(
                    titulo = title, cleanTitle = cleanTitle, isSeries = isSeries, id = id,
                    fallbackIcon = icon, chaveCache = chaveCache, requestId = meuRequestId,
                    imgBanner = imgBanner, imgLogo = imgLogo, tvTitle = tvTitle,
                    logoSalvoNoBanco = logoSalva,
                    tmdbIdSalvo = tmdbIdSalvo,
                    backdropPathSalvo = backdropPathSalvo
                )
            }
        }
    }

    inner class Top10Adapter(
        private var list: List<VodItem>,
        private val onItemClick: (VodItem) -> Unit
    ) : RecyclerView.Adapter<Top10Adapter.ViewHolder>() {

        fun updateList(newList: List<VodItem>) {
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = list.size
                override fun getNewListSize() = newList.size
                override fun areItemsTheSame(oldPos: Int, newPos: Int) =
                    list[oldPos].id == newList[newPos].id
                override fun areContentsTheSame(oldPos: Int, newPos: Int) =
                    list[oldPos] == newList[newPos]
            })
            list = newList
            diff.dispatchUpdatesTo(this)
        }

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val ivPoster: ImageView = view.findViewById(R.id.ivPoster)
            val tvRank: TextView    = view.findViewById(R.id.tvRankNumber)
            val tvTitle: TextView   = view.findViewById(R.id.tvTitle)
            // ✅ NOVO: selo de status (Novidade/Nova Temporada/Novo
            // Episódio/Em Breve) — mesmas views/mesma lógica de
            // prioridade do HomeRowAdapter, pra este card bater com os
            // outros ("Filmes/Séries Para Você").
            val llBadgeStatus: LinearLayout? = view.findViewById(R.id.llBadgeStatus)
            val tvBadgeStatus: TextView?     = view.findViewById(R.id.tvBadgeNew)
            val tvBadgeStatusLine2: TextView? = view.findViewById(R.id.tvBadgeNewLine2)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_top10_card, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = list[position]
            holder.tvRank.text  = (position + 1).toString()
            holder.tvTitle.text = item.name

            // Mesma prioridade do HomeRowAdapter: Nova Temporada > Novo
            // Episódio > Nova Temporada Em Breve > Novo Episódio Em
            // Breve > Novidade > nenhum.
            val llBadge = holder.llBadgeStatus
            val tvBadge = holder.tvBadgeStatus
            val tvBadgeLinha2 = holder.tvBadgeStatusLine2
            if (llBadge != null && tvBadge != null && tvBadgeLinha2 != null) {
                when {
                    item.isNovaTemporada -> {
                        tvBadge.text = "NOVA TEMPORADA"
                        tvBadgeLinha2.visibility = View.GONE
                        llBadge.visibility = View.VISIBLE
                    }
                    item.isNovoEpisodio -> {
                        tvBadge.text = "NOVO EPISÓDIO"
                        tvBadgeLinha2.visibility = View.GONE
                        llBadge.visibility = View.VISIBLE
                    }
                    item.isNovaTemporadaEmBreve -> {
                        tvBadge.text = "NOVA TEMPORADA"
                        tvBadgeLinha2.visibility = View.VISIBLE
                        llBadge.visibility = View.VISIBLE
                    }
                    item.isNovoEpisodioEmBreve -> {
                        tvBadge.text = "NOVO EPISÓDIO"
                        tvBadgeLinha2.visibility = View.VISIBLE
                        llBadge.visibility = View.VISIBLE
                    }
                    item.isNovidade -> {
                        tvBadge.text = "NOVIDADE"
                        tvBadgeLinha2.visibility = View.GONE
                        llBadge.visibility = View.VISIBLE
                    }
                    else -> {
                        llBadge.visibility = View.GONE
                    }
                }
            }

            Glide.with(holder.itemView.context)
                .asBitmap()
                .load(item.streamIcon)
                .override(160, 240)
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .dontAnimate()
                .placeholder(R.mipmap.ic_launcher_vl)
                .into(holder.ivPoster)

            holder.itemView.setOnClickListener { onItemClick(item) }
            holder.itemView.setOnFocusChangeListener { v, hasFocus ->
                v.scaleX    = if (hasFocus) 1.08f else 1.0f
                v.scaleY    = if (hasFocus) 1.08f else 1.0f
                v.elevation = if (hasFocus) 12f else 0f
            }
        }

        override fun getItemCount() = list.size
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()
}
