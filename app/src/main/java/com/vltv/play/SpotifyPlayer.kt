package com.vltv.play

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener

/**
 * ✅ TESTE (só para uso próprio): "dono" do player do Spotify.
 *
 * A WebView do Spotify mora AQUI, e não dentro da SpotifyActivity. Assim, quando você sai da tela
 * do Spotify (seta de voltar) e vai navegar no VLTV Play, a música continua tocando: a tela some,
 * mas o player continua vivo. Ao abrir o Spotify de novo, a mesma WebView é colocada de volta na tela.
 *
 * - Também faz a leitura do que está tocando (a cada 1,5 s) e atende os botões da notificação.
 * - Quando uma tela de player de filme/série/canal (PlayerActivity) abre, o Spotify é pausado sozinho.
 * - Só para de vez com "Parar e sair" (ou se o Android matar o app).
 */
object SpotifyPlayer {

    const val CMD_PLAY_PAUSE = "playpause"
    const val CMD_AVANCAR = "next"
    const val CMD_VOLTAR = "prev"

    private const val URL_INICIAL = "https://open.spotify.com"

    // Modo celular: se identifica como Chrome de celular (sem o "; wv" que denuncia WebView).
    private const val USER_AGENT_CELULAR =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/139.0.0.0 Mobile Safari/537.36"

    // Modo PC: se identifica como Chrome de computador (site grande, com zoom). É o único modo em
    // que o Spotify libera "Sua Biblioteca" e criar playlist: no modo celular ele manda baixar o app.
    private const val USER_AGENT_DESKTOP =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/139.0.0.0 Safari/537.36"

    private const val PREFS = "vltv_spotify"
    private const val PREF_MODO_PC = "modo_pc"
    private const val INTERVALO_LEITURA_MS = 1500L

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

    private val JS_PAUSAR_SE_TOCANDO = """
        (function(){
          var b = document.querySelector('[data-testid="control-button-playpause"]');
          if (b) {
            var l = (b.getAttribute('aria-label') || '').toLowerCase();
            if (l.indexOf('paus') === 0) { b.click(); return 'pausou'; }
          }
          return 'nada';
        })()
    """.trimIndent()

    private fun jsClicar(testId: String) = """
        (function(){
          var b = document.querySelector('[data-testid="$testId"]');
          if (b) { b.click(); return 'ok'; }
          return 'nao';
        })()
    """.trimIndent()

    private val handler = Handler(Looper.getMainLooper())
    private var aplicacao: Application? = null
    private var contextoTroca: MutableContextWrapper? = null
    private var webView: WebView? = null
    private var monitorRegistrado = false

    var titulo = ""
        private set
    var artista = ""
        private set
    var tocando = false
        private set
    var modoPc = false
        private set

    /** A SpotifyActivity (se estiver na tela) escuta aqui para atualizar o texto do topo. */
    var aoAtualizarEstado: ((String, String, Boolean) -> Unit)? = null

    /** Chamado se o motor da WebView cair; a tela pede uma nova. */
    var aoReiniciar: (() -> Unit)? = null

    fun atual(): WebView? = webView

    private val leitor = object : Runnable {
        override fun run() {
            lerEstado()
            handler.postDelayed(this, INTERVALO_LEITURA_MS)
        }
    }

    /**
     * Devolve a WebView do Spotify (cria na primeira vez). Quem chama precisa colocá-la na tela.
     * Ela é tirada de qualquer tela anterior onde ainda estivesse.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun obter(activity: Activity): WebView {
        val app = activity.application
        aplicacao = app

        var wv = webView
        if (wv == null) {
            modoPc = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_MODO_PC, false)
            val troca = MutableContextWrapper(activity)
            contextoTroca = troca
            wv = WebView(troca)
            configurar(wv)
            webView = wv

            registrarMonitorDeTelas(app)
            SpotifyService.iniciar(app)
            handler.removeCallbacks(leitor)
            handler.postDelayed(leitor, INTERVALO_LEITURA_MS)
            wv.loadUrl(URL_INICIAL)
        }

        // Enquanto a tela está aberta, a WebView usa a Activity como contexto (precisa pra diálogos).
        contextoTroca?.baseContext = activity
        (wv.parent as? ViewGroup)?.removeView(wv)
        return wv
    }

    /** A tela do Spotify fechou: a WebView sai da tela mas continua viva (a música não para). */
    fun soltar() {
        val wv = webView ?: return
        (wv.parent as? ViewGroup)?.removeView(wv)
        aplicacao?.let { contextoTroca?.baseContext = it } // não deixa a Activity "presa" na memória
    }

    /** "Parar e sair": para a música, fecha o player e tira a notificação. */
    fun pararTudo() {
        handler.removeCallbacksAndMessages(null)
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.stopLoading()
            it.destroy()
        }
        webView = null
        contextoTroca = null
        titulo = ""
        artista = ""
        tocando = false
        aplicacao?.let { SpotifyService.parar(it) }
    }

    fun comando(comando: String) {
        val wv = webView ?: return
        val testId = when (comando) {
            CMD_PLAY_PAUSE -> "control-button-playpause"
            CMD_AVANCAR -> "control-button-skip-forward"
            CMD_VOLTAR -> "control-button-skip-back"
            else -> return
        }
        wv.evaluateJavascript(jsClicar(testId), null)
        handler.postDelayed({ lerEstado() }, 500L)
    }

    /** Pausa o Spotify só se estiver tocando (usado quando um filme/série/canal vai começar). */
    fun pausarSeTocando() {
        webView?.evaluateJavascript(JS_PAUSAR_SE_TOCANDO, null)
    }

    fun alternarModo() {
        val wv = webView ?: return
        modoPc = !modoPc
        aplicacao?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(PREF_MODO_PC, modoPc)?.apply()
        aplicarModo(wv)
        wv.loadUrl(URL_INICIAL)
    }

    fun salvarCookies() {
        CookieManager.getInstance().flush() // garante que o login não se perde
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurar(wv: WebView) {
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        aplicarModo(wv)

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(wv, true)

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val esquema = request.url.scheme?.lowercase() ?: ""
                // Páginas http/https carregam aqui dentro. Qualquer outra coisa (spotify:, intent:)
                // é bloqueada para não abrir o app do Spotify por fora.
                return esquema != "http" && esquema != "https"
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val aviso = aoReiniciar
                pararTudo()
                aviso?.invoke()
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            // O Spotify toca conteúdo protegido (DRM Widevine). A WebView só libera isso se a gente
            // aceitar esta permissão aqui.
            override fun onPermissionRequest(request: PermissionRequest) {
                handler.post {
                    val liberar = request.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
                    if (liberar.isNotEmpty()) request.grant(liberar.toTypedArray()) else request.deny()
                }
            }
        }
    }

    private fun aplicarModo(wv: WebView) {
        val s = wv.settings
        s.userAgentString = if (modoPc) USER_AGENT_DESKTOP else USER_AGENT_CELULAR
        s.useWideViewPort = modoPc
        s.loadWithOverviewMode = modoPc
    }

    private fun lerEstado() {
        val wv = webView ?: return
        wv.evaluateJavascript(JS_LER_ESTADO) { bruto ->
            try {
                val texto = JSONTokener(bruto ?: "").nextValue() as? String ?: return@evaluateJavascript
                val json = JSONObject(texto)
                titulo = json.optString("t", "")
                artista = json.optString("a", "")
                tocando = json.optBoolean("p", false)
                SpotifyService.atualizar(titulo, artista, tocando)
                aoAtualizarEstado?.invoke(titulo, artista, tocando)
            } catch (e: Exception) {
                // leitura falhou (página ainda carregando): tenta de novo no próximo ciclo
            }
        }
    }

    /** Quando abre um player de filme/série/canal, o Spotify pausa sozinho. */
    private fun registrarMonitorDeTelas(app: Application) {
        if (monitorRegistrado) return
        monitorRegistrado = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is PlayerActivity) pausarSeTocando()
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}
