package com.vltv.play

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * ✅ TESTE (só para uso próprio): tela do Spotify dentro do VLTV Play.
 *
 * Esta tela é só a "janela". O player (WebView), a leitura da música e os botões da notificação
 * moram no SpotifyPlayer, que continua vivo quando esta tela fecha. Por isso:
 *  - Seta de voltar (ou o "‹" do topo): volta para a tela anterior do VLTV Play e a música continua.
 *  - "Parar e sair": para a música de vez.
 *  - Quando um filme, série ou canal começa a tocar, o Spotify pausa sozinho.
 *
 * O login (e-mail e senha) é feito na página do próprio Spotify; o app não guarda nem lê a senha.
 * Os botões da notificação dependem dos seletores (data-testid) do site do Spotify; se ele mudar,
 * podem parar de funcionar.
 */
class SpotifyActivity : AppCompatActivity() {

    private lateinit var container: FrameLayout
    private lateinit var tvStatus: TextView
    private lateinit var btnModo: TextView
    private lateinit var btnPlay: ImageView
    private var acabouDeAnexar = false

    private val pedirPermissaoNotificacao =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* o serviço roda de qualquer jeito */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Garante que esta tela nunca segure a tela ligada: segue a configuração normal do celular.
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Desligado pela VPS (ex.: "Spotify em atualização"): não abre, nem pela notificação.
        SpotifyPlayer.desativadoMensagem?.let { aviso ->
            Toast.makeText(this, aviso, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        setContentView(R.layout.activity_spotify)

        // O Android 15 desenha o app por baixo das barras do sistema (relógio, bateria, botões).
        // Aqui empurramos a tela para dentro da área livre; o teclado também entra na conta,
        // para a caixa de login não ficar escondida atrás dele.
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.spotifyRoot)) { v, insets ->
            val area = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(area.left, area.top, area.right, area.bottom)
            WindowInsetsCompat.CONSUMED
        }

        container = findViewById(R.id.spotifyContainer)
        tvStatus = findViewById(R.id.tvSpotifyStatus)
        btnModo = findViewById(R.id.btnSpotifyModo)
        btnModo.visibility = View.GONE // só modo celular
        btnPlay = findViewById(R.id.btnSpotifyPlay)

        // Controles nativos (o site do Spotify esconde os dele em telas pequenas, como a mini tela do flip).
        findViewById<View>(R.id.btnSpotifyAnterior).setOnClickListener { SpotifyPlayer.comando(SpotifyPlayer.CMD_VOLTAR) }
        findViewById<View>(R.id.btnSpotifyProxima).setOnClickListener { SpotifyPlayer.comando(SpotifyPlayer.CMD_AVANCAR) }
        btnPlay.setOnClickListener { SpotifyPlayer.comando(SpotifyPlayer.CMD_PLAY_PAUSE) }

        findViewById<View>(R.id.btnSpotifyVoltar).setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        // Segurar o dedo no título do topo mostra o diagnóstico (últimos comandos recebidos).
        tvStatus.setOnLongClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Diagnóstico")
                .setMessage(SpotifyPlayer.diagnostico())
                .setPositiveButton("Fechar", null)
                .show()
            true
        }
        findViewById<View>(R.id.btnSpotifySair).setOnClickListener {
            SpotifyPlayer.pararTudo()
            finish()
        }
        btnModo.setOnClickListener {
            SpotifyPlayer.alternarModo()
            atualizarTextoModo()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pedirPermissaoNotificacao.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        findViewById<View>(R.id.navInicio).setOnClickListener { navegar(false) }
        SpotifyPlayer.aoMudarPagina = { url -> runOnUiThread { marcarNav(url) } }
        marcarNav(SpotifyPlayer.urlAtual())

        SpotifyPlayer.aoAtualizarEstado = { titulo, artista, tocando ->
            mostrarMusica(titulo, artista)
            mostrarIconePlay(tocando)
        }
        // Se o próprio Spotify já mostra play/pause na tela, esconde a barra nativa (não ficam 2 players).
        SpotifyPlayer.aoMudarControlesSite = { visiveis -> aplicarBarra(visiveis) }
        aplicarBarra(SpotifyPlayer.controlesDoSiteVisiveis)

        SpotifyPlayer.aoReiniciar = {
            runOnUiThread {
                Toast.makeText(this, "O Spotify reiniciou. Recarregando...", Toast.LENGTH_SHORT).show()
                anexarWebView()
            }
        }

        anexarWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 1º: se o player expandido está aberto, só minimiza e continua na tela atual.
                SpotifyPlayer.recolherPlayerExpandido(true) { recolheu ->
                    if (!recolheu) voltarInteligente()
                }
            }
        })
    }

    private fun anexarWebView() {
        val wv = SpotifyPlayer.obter(this)
        container.removeAllViews()
        container.addView(
            wv,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        // Sem forçar INVISIBLE/VISIBLE na abertura normal (evita piscar tela preta ao abrir).
        SpotifyPlayer.prepararParaTela(wv, false)
        acabouDeAnexar = true
        // Se o player expandido ficou aberto antes de sair do app, minimiza para abrir na Home do YouTube Music.
        wv.post { SpotifyPlayer.recolherPlayerExpandido { } }
        atualizarTextoModo()
        mostrarMusica(SpotifyPlayer.titulo, SpotifyPlayer.artista)
        mostrarIconePlay(SpotifyPlayer.tocando)
        marcarNav(SpotifyPlayer.urlAtual())
    }

    // Início / Explorar do rodapé: se o player grande estiver aberto, fecha primeiro e depois navega.
    private fun navegar(explorar: Boolean) {
        SpotifyPlayer.recolherPlayerExpandido { fechou ->
            if (fechou) container.postDelayed({ SpotifyPlayer.irPara(explorar) }, 350L)
            else SpotifyPlayer.irPara(explorar)
        }
    }

    // Pinta de verde o item da página atual e de cinza o outro.
    private fun marcarNav(url: String?) {
        val caminho = (url ?: "").substringAfter("://").substringAfter('/', "")
            .substringBefore('#').substringBefore('?').trimEnd('/')
        pintarNav(R.id.navInicio, caminho.isEmpty())
    }

    // Botão vermelho com letra branca = página atual; cinza com letra branca = o outro.
    private fun pintarNav(id: Int, ativo: Boolean) {
        val chip = findViewById<TextView>(id) ?: return
        chip.setBackgroundResource(if (ativo) R.drawable.bg_chip_nav_ativo else R.drawable.bg_chip_nav)
        chip.setTextColor(0xFFFFFFFF.toInt())
        chip.setTypeface(null, if (ativo) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun caminhoDe(url: String?): String =
        (url ?: "").substringBefore('#').substringBefore('?').trimEnd('/')

    private fun ehBusca(caminho: String) = caminho.contains("/search")

    private fun ehPlayerExpandido(url: String?): Boolean =
        (url ?: "").contains("/watch")

    // Volta pelas telas internas (playlists, artista, etc.) pulando entradas repetidas e
    // ignorando "/watch" (player expandido) para não reabrir a tela cheia.
    // Quando chega na tela inicial da música, sai com finish().
    private fun voltarInteligente() {
        val wv = SpotifyPlayer.atual()
        val lista = wv?.copyBackForwardList()
        if (wv == null || lista == null || lista.currentIndex <= 0) {
            finish()
            return
        }
        val atual = caminhoDe(lista.currentItem?.url)
        // Se já está na raiz (tela Home do YouTube Music), sai da aba de música.
        if (atual == "https://music.youtube.com" || atual == "https://music.youtube.com/") {
            finish()
            return
        }
        var i = lista.currentIndex - 1
        while (i >= 0) {
            val urlItem = lista.getItemAtIndex(i)?.url
            val c = caminhoDe(urlItem)
            val repetida = c == atual || (ehBusca(c) && ehBusca(atual)) || ehPlayerExpandido(urlItem)
            if (!repetida) break
            i--
        }
        if (i >= 0) wv.goBackOrForward(i - lista.currentIndex) else finish()
    }

    private fun aplicarBarra(controlesDoSite: Boolean) {
        runOnUiThread {
            // A barra nativa fica sempre escondida (os botões são os do site, da notificação e da tela de bloqueio).
            findViewById<View>(R.id.barraControlesSpotify)?.visibility = View.GONE
        }
    }

    private fun mostrarIconePlay(tocando: Boolean) {
        btnPlay.setImageResource(if (tocando) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
    }

    private fun atualizarTextoModo() {
        btnModo.text = if (SpotifyPlayer.modoPc) "Modo: PC" else "Modo: celular"
    }

    private fun mostrarMusica(titulo: String, artista: String) {
        tvStatus.text = when {
            titulo.isNotBlank() && artista.isNotBlank() -> "$titulo · $artista"
            titulo.isNotBlank() -> titulo
            else -> "Spotify (teste)"
        }
    }

    // IMPORTANTE: de propósito NÃO pausamos a WebView aqui nem ao sair da tela.
    // A música tem que continuar com a tela bloqueada e enquanto você navega no VLTV Play.

    override fun onStart() {
        super.onStart()
        SpotifyPlayer.telaAberta = true
    }

    // Dobrar/desdobrar o aparelho ou bloquear/desbloquear faz a WebView perder a imagem (tela preta).
    // Ao voltar, recolocamos a WebView e forçamos o desenho de novo.
    override fun onResume() {
        super.onResume()
        reavivarWebView()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        reavivarWebView(true)
    }

    private fun reavivarWebView(redesenhar: Boolean = false) {
        if (!::container.isInitialized) return
        val wv = SpotifyPlayer.atual() ?: return
        if (wv.parent !== container) {
            anexarWebView()
        } else if (acabouDeAnexar && !redesenhar) {
            acabouDeAnexar = false
        } else if (!SpotifyPlayer.tocando || redesenhar) {
            SpotifyPlayer.prepararParaTela(wv, redesenhar)
        }
        mostrarIconePlay(SpotifyPlayer.tocando)
    }

    override fun onStop() {
        SpotifyPlayer.telaAberta = false
        super.onStop()
        SpotifyPlayer.salvarCookies()
    }

    override fun onDestroy() {
        SpotifyPlayer.aoAtualizarEstado = null
        SpotifyPlayer.aoReiniciar = null
        SpotifyPlayer.aoMudarControlesSite = null
        SpotifyPlayer.telaAberta = false
        if (::container.isInitialized) SpotifyPlayer.soltar(container) // a WebView sai da tela, mas continua viva
        super.onDestroy()
    }
}
