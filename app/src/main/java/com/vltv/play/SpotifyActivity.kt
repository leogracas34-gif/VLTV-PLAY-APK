package com.vltv.play

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import org.json.JSONTokener
import java.lang.ref.WeakReference

/**
 * ✅ TESTE (só para uso próprio): Spotify dentro do app, usando o player web (open.spotify.com)
 * numa WebView.
 *
 * - O login (e-mail e senha) é feito na própria página do Spotify, dentro da WebView. O app NÃO
 *   guarda nem lê a senha; só o cookie de sessão fica na WebView, como num navegador.
 * - O som continua com a tela bloqueada: a WebView nunca é pausada aqui e o SpotifyService mantém o
 *   app vivo e mostra a notificação de mídia (nome do app, "Spotify" e os botões).
 * - Dois modos de visual (botão no topo): "celular" (padrão, igual ao site do Spotify no navegador do
 *   celular) e "PC" (site de computador, com zoom). A escolha fica salva.
 * - Os botões da notificação clicam nos botões do player web (data-testid do Spotify). Se o Spotify
 *   mudar o site, esses seletores podem parar de funcionar.
 * - Botão voltar: volta nas páginas; sem histórico, manda o app pro fundo SEM parar a música.
 *   Para parar de vez: botão "Parar e sair" no topo.
 */
class SpotifyActivity : AppCompatActivity() {

    companion object {
        const val CMD_PLAY_PAUSE = "playpause"
        const val CMD_AVANCAR = "next"
        const val CMD_VOLTAR = "prev"

        private const val URL_INICIAL = "https://open.spotify.com"

        // Modo celular: se identifica como Chrome de celular (sem o "; wv" que denuncia WebView).
        private const val USER_AGENT_CELULAR =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/139.0.0.0 Mobile Safari/537.36"

        // Modo PC: se identifica como Chrome de computador (site grande, com zoom).
        private const val USER_AGENT_DESKTOP =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/139.0.0.0 Safari/537.36"

        private const val PREFS = "vltv_spotify"
        private const val PREF_MODO_PC = "modo_pc"

        private const val INTERVALO_LEITURA_MS = 1500L

        private var atual: WeakReference<SpotifyActivity>? = null

        /** Chamado pelo SpotifyService (botões da notificação / tela de bloqueio). */
        fun enviarComando(comando: String) {
            atual?.get()?.executarComando(comando)
        }

        private val JS_LER_ESTADO = """
            (function(){
              try {
                var m = navigator.mediaSession && navigator.mediaSession.metadata;
                var t = m ? (m.title || '') : '';
                var a = m ? (m.artist || '') : '';
                if (!t) { var e = document.querySelector('[data-testid="context-item-info-title"]'); if (e) t = e.innerText; }
                if (!a) { var f = document.querySelector('[data-testid="context-item-info-artist"]'); if (f) a = f.innerText; }
                var p = document.querySelector('[data-testid="control-button-playpause"]');
                var tocando = false;
                if (p) {
                  var l = (p.getAttribute('aria-label') || '').toLowerCase();
                  tocando = l.indexOf('paus') === 0;
                } else if (navigator.mediaSession) {
                  tocando = navigator.mediaSession.playbackState === 'playing';
                }
                return JSON.stringify({t: t || '', a: a || '', p: tocando});
              } catch (err) { return '{}'; }
            })()
        """.trimIndent()

        private fun jsClicar(testId: String) = """
            (function(){
              var b = document.querySelector('[data-testid="$testId"]');
              if (b) { b.click(); return 'ok'; }
              return 'nao';
            })()
        """.trimIndent()
    }

    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private lateinit var btnModo: TextView
    private var modoPc = false
    private val handler = Handler(Looper.getMainLooper())

    private val leitor = object : Runnable {
        override fun run() {
            lerEstadoDoPlayer()
            handler.postDelayed(this, INTERVALO_LEITURA_MS)
        }
    }

    private val pedirPermissaoNotificacao =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* o serviço roda de qualquer jeito */ }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

        webView = findViewById(R.id.spotifyWebView)
        tvStatus = findViewById(R.id.tvSpotifyStatus)
        btnModo = findViewById(R.id.btnSpotifyModo)
        findViewById<View>(R.id.btnSpotifySair).setOnClickListener { pararESair() }

        modoPc = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_MODO_PC, false)
        btnModo.setOnClickListener {
            modoPc = !modoPc
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_MODO_PC, modoPc).apply()
            aplicarModo()
            webView.loadUrl(URL_INICIAL)
        }

        atual = WeakReference(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pedirPermissaoNotificacao.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        configurarWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    // Sem página para voltar: vai pro fundo e a música continua tocando.
                    moveTaskToBack(true)
                }
            }
        })

        SpotifyService.iniciar(this)

        if (savedInstanceState == null) {
            webView.loadUrl(URL_INICIAL)
        } else {
            webView.restoreState(savedInstanceState)
        }

        handler.postDelayed(leitor, INTERVALO_LEITURA_MS)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurarWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        aplicarModo()

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val esquema = request.url.scheme?.lowercase() ?: ""
                // Páginas http/https carregam aqui dentro. Qualquer outra coisa (spotify:, intent:)
                // é bloqueada para não abrir o app do Spotify por fora.
                return esquema != "http" && esquema != "https"
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Toast.makeText(this@SpotifyActivity, "O Spotify reiniciou. Recarregando...", Toast.LENGTH_SHORT).show()
                recreate()
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // O Spotify toca conteúdo protegido (DRM Widevine). A WebView só libera isso se a gente
            // aceitar esta permissão aqui.
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val liberar = request.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
                    if (liberar.isNotEmpty()) request.grant(liberar.toTypedArray()) else request.deny()
                }
            }
        }
    }

    /** Liga o visual de celular (padrão) ou de PC: muda o user agent e como a página usa a largura. */
    private fun aplicarModo() {
        val s = webView.settings
        s.userAgentString = if (modoPc) USER_AGENT_DESKTOP else USER_AGENT_CELULAR
        s.useWideViewPort = modoPc
        s.loadWithOverviewMode = modoPc
        btnModo.text = if (modoPc) "Modo: PC" else "Modo: celular"
    }

    private fun lerEstadoDoPlayer() {
        webView.evaluateJavascript(JS_LER_ESTADO) { bruto ->
            try {
                val texto = JSONTokener(bruto ?: "").nextValue() as? String ?: return@evaluateJavascript
                val json = JSONObject(texto)
                val titulo = json.optString("t", "")
                val artista = json.optString("a", "")
                val tocando = json.optBoolean("p", false)

                tvStatus.text = when {
                    titulo.isNotBlank() && artista.isNotBlank() -> "$titulo · $artista"
                    titulo.isNotBlank() -> titulo
                    else -> "Spotify (teste)"
                }
                SpotifyService.atualizar(titulo, artista, tocando)
            } catch (e: Exception) {
                // leitura falhou (página ainda carregando): tenta de novo no próximo ciclo
            }
        }
    }

    fun executarComando(comando: String) {
        val testId = when (comando) {
            CMD_PLAY_PAUSE -> "control-button-playpause"
            CMD_AVANCAR -> "control-button-skip-forward"
            CMD_VOLTAR -> "control-button-skip-back"
            else -> return
        }
        webView.evaluateJavascript(jsClicar(testId), null)
        handler.postDelayed({ lerEstadoDoPlayer() }, 500L)
    }

    private fun pararESair() {
        // Pausa o player web antes de fechar, pra não ficar som preso.
        webView.evaluateJavascript(
            "(function(){var b=document.querySelector('[data-testid=\"control-button-playpause\"]');" +
                "if(b){var l=(b.getAttribute('aria-label')||'').toLowerCase();if(l.indexOf('paus')===0){b.click();}}})()",
            null
        )
        finish()
    }

    // IMPORTANTE: de propósito NÃO chamamos webView.onPause() / pauseTimers() aqui.
    // Se pausar a WebView quando a tela bloqueia, a música para.

    override fun onStop() {
        super.onStop()
        CookieManager.getInstance().flush() // garante que o login não se perde
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (atual?.get() === this) atual = null
        SpotifyService.parar(this)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }
}
