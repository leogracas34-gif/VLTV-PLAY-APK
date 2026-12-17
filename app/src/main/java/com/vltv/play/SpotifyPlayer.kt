package com.vltv.play

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.MutableContextWrapper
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
import android.widget.FrameLayout
import org.json.JSONObject
import org.json.JSONTokener

/**
 * ✅ TESTE (só para uso próprio): "dono" do player do Spotify.
 *
 * A WebView do Spotify mora AQUI, e não dentro da SpotifyActivity. Assim, quando você sai da tela
 * do Spotify (seta de voltar) e vai navegar no VLTV Play, a música continua tocando.
 *
 * Como a música é mantida viva:
 *  1) Fora da tela do Spotify, a WebView fica "pendurada" num quadradinho de 1 pixel dentro da tela
 *     que estiver aberta (Home, Filmes etc.). Uma WebView solta, sem janela, é tratada pelo Android
 *     como escondida e o áudio podia parar. Presa a uma janela, ela continua "viva".
 *  2) Se mesmo assim o áudio pausar sozinho enquanto você NÃO está na tela do Spotify, o app manda
 *     tocar de novo (no máximo 3 tentativas seguidas, para não brigar com ligação ou outro app).
 *  3) Pausar de propósito (botão da notificação, tela de bloqueio ou abrir um filme) desliga essa
 *     retomada automática.
 *
 * Os comandos (tocar/pausar/próxima/anterior) controlam o elemento de áudio da página direto, sem
 * depender dos botões do site, que são diferentes no modo celular e no modo PC.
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
    private const val INTERVALO_TELA_ABERTA_MS = 800L
    private const val INTERVALO_TELA_FECHADA_MS = 1500L
    private const val MAX_TENTATIVAS_RETOMAR = 3

    // Lê o que está tocando. Usa os elementos de áudio/vídeo da página (existem nos dois modos,
    // porque o DRM do Spotify exige um). Título e artista: tenta vários lugares.
    private val JS_LER_ESTADO = """
        (function(){
          try {
            var els = document.querySelectorAll('audio,video');
            var tocando = false, temMidia = false, terminou = false;
            for (var i = 0; i < els.length; i++) {
              var e = els[i];
              if (e.currentSrc || e.src || e.srcObject || e.readyState > 0) {
                temMidia = true;
                if (!e.paused && !e.ended) tocando = true;
                if (e.ended) terminou = true;
              }
            }
            if (!temMidia && navigator.mediaSession) {
              tocando = navigator.mediaSession.playbackState === 'playing';
            }
            var m = navigator.mediaSession && navigator.mediaSession.metadata;
            var t = m ? (m.title || '') : '';
            var a = m ? (m.artist || '') : '';
            if (!t) { var e1 = document.querySelector('[data-testid="context-item-info-title"]'); if (e1) t = e1.innerText; }
            if (!a) { var e2 = document.querySelector('[data-testid="context-item-info-artist"]'); if (e2) a = e2.innerText; }
            if (!t) {
              var np = document.querySelector('[data-testid="now-playing-widget"]');
              if (np) {
                var lb = np.getAttribute('aria-label') || '';
                var r = lb.match(/:\s*(.+?)\s+(?:de|by|por)\s+(.+)$/i);
                if (r) { t = r[1]; if (!a) a = r[2]; }
              }
            }
            if (!t && document.title && document.title.indexOf('Spotify') !== 0) {
              var d = document.title.match(/^(.+?)\s*[•·]\s*(.+)$/);
              if (d) { t = d[1]; if (!a) a = d[2]; }
            }
            return JSON.stringify({t: t || '', a: a || '', p: tocando, m: temMidia, f: terminou});
          } catch (err) { return '{}'; }
        })()
    """.trimIndent()

    private val JS_TOCAR = """
        (function(){
          var els = document.querySelectorAll('audio,video');
          for (var i = 0; i < els.length; i++) {
            var e = els[i];
            if ((e.currentSrc || e.src || e.srcObject || e.readyState > 0) && !e.ended) {
              var p = e.play(); if (p && p.catch) p.catch(function(){});
              return 'tocou';
            }
          }
          var b = document.querySelector('[data-testid="control-button-playpause"]');
          if (b) { b.click(); return 'clicou'; }
          return 'nada';
        })()
    """.trimIndent()

    private val JS_PAUSAR = """
        (function(){
          var els = document.querySelectorAll('audio,video');
          var fez = false;
          for (var i = 0; i < els.length; i++) {
            if (!els[i].paused) { els[i].pause(); fez = true; }
          }
          if (!fez) {
            var b = document.querySelector('[data-testid="control-button-playpause"]');
            if (b) {
              var l = (b.getAttribute('aria-label') || '').toLowerCase();
              if (l.indexOf('paus') === 0) { b.click(); fez = true; }
            }
          }
          return fez ? 'pausou' : 'nada';
        })()
    """.trimIndent()

    // Próxima / anterior: tenta o botão do player de computador e depois qualquer botão com esse nome.
    private fun jsPular(testId: String, regex: String) = """
        (function(){
          var b = document.querySelector('[data-testid="$testId"]');
          if (!b) {
            var rx = $regex;
            var bs = document.querySelectorAll('button[aria-label],[role="button"][aria-label]');
            for (var i = 0; i < bs.length; i++) {
              if (rx.test((bs[i].getAttribute('aria-label') || '').toLowerCase())) { b = bs[i]; break; }
            }
          }
          if (b) { b.click(); return 'ok'; }
          return 'nao';
        })()
    """.trimIndent()

    private val handler = Handler(Looper.getMainLooper())
    private var aplicacao: Application? = null
    private var contextoTroca: MutableContextWrapper? = null
    private var webView: WebView? = null
    private var monitorRegistrado = false

    // Vontade do usuário: "quero que esteja tocando". Só muda por ação direta dele.
    private var querTocar = false
    private var tentativasRetomar = 0

    var titulo = ""
        private set
    var artista = ""
        private set
    var tocando = false
        private set
    var modoPc = false
        private set

    /** true enquanto a tela do Spotify está aparecendo (a SpotifyActivity liga e desliga). */
    var telaAberta = false

    /** Se não for nulo, o Spotify foi desligado pela VPS e este é o aviso para mostrar. */
    var desativadoMensagem: String? = null

    /** A SpotifyActivity (se estiver na tela) escuta aqui para atualizar o texto do topo. */
    var aoAtualizarEstado: ((String, String, Boolean) -> Unit)? = null

    /** A Home escuta aqui para mostrar/esconder o alto-falante animado. */
    var aoMudarTocando: ((Boolean) -> Unit)? = null

    /** Chamado se o motor da WebView cair; a tela pede uma nova. */
    var aoReiniciar: (() -> Unit)? = null

    fun atual(): WebView? = webView

    private val leitor = object : Runnable {
        override fun run() {
            lerEstado()
            val espera = if (telaAberta) INTERVALO_TELA_ABERTA_MS else INTERVALO_TELA_FECHADA_MS
            handler.postDelayed(this, espera)
        }
    }

    /**
     * Devolve a WebView do Spotify (cria na primeira vez). Quem chama precisa colocá-la na tela.
     * Ela é tirada de onde estivesse (inclusive do quadradinho de 1 pixel).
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
            handler.postDelayed(leitor, INTERVALO_TELA_ABERTA_MS)
            wv.loadUrl(URL_INICIAL)
        }

        // Enquanto a tela está aberta, a WebView usa a Activity como contexto (precisa pra diálogos).
        contextoTroca?.baseContext = activity
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.isClickable = true
        return wv
    }

    /** Chamado depois de colocar a WebView na tela cheia: evita a tela preta ao voltar. */
    fun prepararParaTela(wv: WebView) {
        wv.visibility = View.VISIBLE
        wv.onResume()
        wv.resumeTimers()
        wv.requestLayout()
        wv.invalidate()
        wv.postDelayed({
            wv.requestLayout()
            wv.invalidate()
            wv.evaluateJavascript("window.dispatchEvent(new Event('resize'));", null)
        }, 250L)
    }

    /** A tela do Spotify fechou: se a WebView ainda estiver nela, solta (a música não para). */
    fun soltar(container: ViewGroup) {
        val wv = webView ?: return
        if (wv.parent === container) {
            container.removeView(wv)
            aplicacao?.let { contextoTroca?.baseContext = it } // não deixa a Activity "presa" na memória
        }
    }

    /** "Parar e sair" (ou desligado pela VPS): para a música, fecha o player e tira a notificação. */
    fun pararTudo() {
        val estavaTocando = tocando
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
        querTocar = false
        tentativasRetomar = 0
        aplicacao?.let { SpotifyService.parar(it) }
        if (estavaTocando) aoMudarTocando?.invoke(false)
    }

    fun comando(comando: String) {
        val wv = webView ?: return
        when (comando) {
            CMD_PLAY_PAUSE -> {
                val vaiTocar = !tocando
                querTocar = vaiTocar
                tentativasRetomar = 0
                wv.evaluateJavascript(if (vaiTocar) JS_TOCAR else JS_PAUSAR, null)
                // Mostra o novo estado na hora; a leitura seguinte confirma.
                definirEstado(titulo, artista, vaiTocar)
            }
            CMD_AVANCAR -> wv.evaluateJavascript(
                jsPular("control-button-skip-forward", "/^(próxima|proxima|próximo|proximo|next|siguiente|avançar)/"), null
            )
            CMD_VOLTAR -> wv.evaluateJavascript(
                jsPular("control-button-skip-back", "/^(anterior|previous|faixa anterior|anterior)/"), null
            )
            else -> return
        }
        handler.postDelayed({ lerEstado() }, 600L)
    }

    /** Pausa o Spotify e desliga a retomada automática (usado quando um filme/série/canal vai começar). */
    fun pausarSeTocando() {
        querTocar = false
        webView?.evaluateJavascript(JS_PAUSAR, null)
        if (tocando) definirEstado(titulo, artista, false)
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

    private fun definirEstado(novoTitulo: String, novoArtista: String, novoTocando: Boolean) {
        val mudouTocando = novoTocando != tocando
        titulo = novoTitulo
        artista = novoArtista
        tocando = novoTocando
        SpotifyService.atualizar(titulo, artista, tocando)
        aoAtualizarEstado?.invoke(titulo, artista, tocando)
        if (mudouTocando) aoMudarTocando?.invoke(tocando)
    }

    private fun lerEstado() {
        val wv = webView ?: return
        wv.evaluateJavascript(JS_LER_ESTADO) { bruto ->
            try {
                val texto = JSONTokener(bruto ?: "").nextValue() as? String ?: return@evaluateJavascript
                val json = JSONObject(texto)
                val t = json.optString("t", "")
                val a = json.optString("a", "")
                val p = json.optBoolean("p", false)
                val temMidia = json.optBoolean("m", false)
                val terminou = json.optBoolean("f", false)

                definirEstado(t, a, p)

                if (p) {
                    tentativasRetomar = 0
                    if (telaAberta) querTocar = true
                } else if (telaAberta) {
                    // Com a tela do Spotify aberta, tudo que acontece é ação do próprio usuário.
                    querTocar = false
                } else if (querTocar && temMidia && !terminou && tentativasRetomar < MAX_TENTATIVAS_RETOMAR) {
                    // Fora da tela do Spotify o áudio pausou sozinho: manda tocar de novo.
                    tentativasRetomar++
                    webView?.evaluateJavascript(JS_TOCAR, null)
                }
            } catch (e: Exception) {
                // leitura falhou (página ainda carregando): tenta de novo no próximo ciclo
            }
        }
    }

    // ── Hospedagem em 1 pixel + pausa ao abrir filme/série ──────────────────────────────────────

    private fun hospedar(activity: Activity) {
        val wv = webView ?: return
        if (activity is SpotifyActivity || activity is PlayerActivity) return
        val raiz = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (wv.parent === raiz) return
        (wv.parent as? ViewGroup)?.removeView(wv)
        contextoTroca?.baseContext = activity
        // Quadradinho de 1 pixel, sem foco e sem toque: não atrapalha a tela nem o controle remoto da TV.
        wv.isFocusable = false
        wv.isFocusableInTouchMode = false
        wv.isClickable = false
        wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        raiz.addView(wv, FrameLayout.LayoutParams(1, 1))
    }

    private fun liberarSeEstiverNaTela(activity: Activity) {
        val wv = webView ?: return
        val raiz = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (wv.parent === raiz) {
            raiz.removeView(wv)
            aplicacao?.let { contextoTroca?.baseContext = it }
        }
    }

    private fun registrarMonitorDeTelas(app: Application) {
        if (monitorRegistrado) return
        monitorRegistrado = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // Quando abre um player de filme/série/canal, o Spotify pausa sozinho.
                if (activity is PlayerActivity) pausarSeTocando()
            }

            override fun onActivityResumed(activity: Activity) {
                hospedar(activity)
            }

            override fun onActivityDestroyed(activity: Activity) {
                if (activity !is SpotifyActivity) liberarSeEstiverNaTela(activity)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }
}
