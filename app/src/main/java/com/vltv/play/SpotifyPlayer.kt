package com.vltv.play

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.MutableContextWrapper
import android.media.AudioManager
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
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream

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

    private const val URL_INICIAL = "https://music.youtube.com"

    // TESTE: se a música/vídeo ainda travar ou der "Algo deu errado" depois destas correções, mude para false,
    // compile e teste de novo. O YouTube detecta bloqueio de anúncio (propaganda removida da resposta, pulo forçado
    // do anúncio, pedidos de anúncio bloqueados) e responde travando a reprodução ou dando erro.
    private const val BLOQUEAR_ANUNCIOS = true

    private val DOMINIOS_BLOQUEADOS = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "google-analytics.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "imasdk.googleapis.com",
        "youtube.com/api/stats/ads",
        "youtube.com/pagead/",
        "music.youtube.com/api/stats/ads",
        "music.youtube.com/pagead/"
    )

    private fun ehAnuncio(url: String): Boolean {
        if (!BLOQUEAR_ANUNCIOS) return false
        val u = url.lowercase()
        return DOMINIOS_BLOQUEADOS.any { u.contains(it) }
    }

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
    private const val INTERVALO_TELA_ABERTA_MS = 1500L
    private const val INTERVALO_TELA_FECHADA_MS = 1500L
    private const val MAX_TENTATIVAS_RETOMAR = 3

    // GANCHO: roda no começo de cada página do Spotify. O Spotify cria o elemento de áudio sem
    // colocá-lo na página (e registra os botões "próxima/anterior/play" só no Android via
    // mediaSession). Aqui a gente "escuta" essas duas coisas e guarda em window.__vltv:
    //   els = todos os elementos de áudio/vídeo que já tocaram (mesmo escondidos)
    //   h   = os comandos que o próprio Spotify registrou (play, pause, nexttrack, previoustrack, seekto)
    //   meta = título/artista da música atual
    private val JS_GANCHO = """
        (function(){
          if (window.__vltv) return;
          var V = window.__vltv = { els: [], h: {}, meta: null };
          var BLOQ = ${BLOQUEAR_ANUNCIOS};
          function reg(e){
            if (!e) return;
            if (V.els.indexOf(e) < 0) { V.els.push(e); if (V.els.length > 30) V.els.shift(); }
          }
          try {
            var P = window.HTMLMediaElement && HTMLMediaElement.prototype;
            if (P) {
              var opl = P.play;
              P.play = function(){ reg(this); return opl.apply(this, arguments); };
              var els0 = document.querySelectorAll('audio,video');
              for (var i = 0; i < els0.length; i++) reg(els0[i]);
            }
          } catch (x) {}
          try {
            var MP = window.MediaSession && MediaSession.prototype;
            if (MP) {
              var oah = MP.setActionHandler;
              MP.setActionHandler = function(a, f){ V.h[a] = f; return oah.apply(this, arguments); };
              var d = Object.getOwnPropertyDescriptor(MP, 'metadata');
              if (d && d.set) {
                Object.defineProperty(MP, 'metadata', {
                  configurable: true, enumerable: d.enumerable, get: d.get,
                  set: function(v){ V.meta = v; return d.set.call(this, v); }
                });
              }
              if (navigator.mediaSession && navigator.mediaSession.metadata) V.meta = navigator.mediaSession.metadata;
            }
          } catch (y) {}
          // TELA BLOQUEADA / SEGUNDO PLANO: mascara document.hidden e visibilityState para o
          // YouTube Music não pausar o áudio quando a tela apaga ou bloqueia.
          try {
            Object.defineProperty(document, 'hidden', { configurable: true, get: function(){ return false; } });
            Object.defineProperty(document, 'webkitHidden', { configurable: true, get: function(){ return false; } });
            Object.defineProperty(document, 'visibilityState', { configurable: true, get: function(){ return 'visible'; } });
            Object.defineProperty(document, 'webkitVisibilityState', { configurable: true, get: function(){ return 'visible'; } });
            document.addEventListener('visibilitychange', function(e){ e.stopImmediatePropagation(); }, true);
            document.addEventListener('webkitvisibilitychange', function(e){ e.stopImmediatePropagation(); }, true);
            window.addEventListener('visibilitychange', function(e){ e.stopImmediatePropagation(); }, true);
            window.addEventListener('blur', function(e){ e.stopImmediatePropagation(); }, true);
          } catch (bgErr) {}
          // NÃO SEGURAR A TELA LIGADA: o site não pode pedir "wake lock" de tela (a tela segue a configuração do celular).
          try {
            if (navigator.wakeLock && navigator.wakeLock.request) {
              navigator.wakeLock.request = function(){
                return Promise.reject(new DOMException('wake lock desativado', 'NotAllowedError'));
              };
            }
          } catch (wlErr) {}
          // INTERCEPTAÇÃO LEVE DE ANÚNCIOS: só altera o JSON se realmente houver anúncio.
          try {
            if (!BLOQ) throw 'sem-bloqueio';
            var AD_KEYS = ['adPlacements', 'playerAds', 'adSlots', 'adBreakHeartbeatParams'];
            function limparAnuncios(obj){
              if (!obj || typeof obj !== 'object') return false;
              var mudou = false;
              for (var k = 0; k < AD_KEYS.length; k++) {
                if (AD_KEYS[k] in obj) {
                  if (Array.isArray(obj[AD_KEYS[k]]) && obj[AD_KEYS[k]].length > 0) {
                    obj[AD_KEYS[k]] = [];
                    mudou = true;
                  } else if (!Array.isArray(obj[AD_KEYS[k]])) {
                    delete obj[AD_KEYS[k]];
                    mudou = true;
                  }
                }
              }
              if (obj.playerResponse && limparAnuncios(obj.playerResponse)) mudou = true;
              return mudou;
            }
            if (window.ytInitialPlayerResponse) limparAnuncios(window.ytInitialPlayerResponse);
            // Só mexe na resposta quando ela traz anúncio de verdade (lista não vazia). Antes bastava a
            // palavra aparecer, mesmo vazia, e a página fazia leitura/cópia de respostas enormes a cada
            // música, o que travava os botões logo depois de tocar.
            var TEM_ANUNCIO = /"(adPlacements|playerAds|adSlots)"\s*:\s*\[\s*\{/;
            var origFetch = window.fetch;
            if (origFetch) {
              window.fetch = function(input, init){
                var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                var p = origFetch.apply(this, arguments);
                if (url.indexOf('/youtubei/v1/player') >= 0 || url.indexOf('/youtubei/v1/next') >= 0) {
                  return p.then(function(resp){
                    try {
                      var ct = resp.headers && resp.headers.get ? (resp.headers.get('content-type') || '') : '';
                      if (ct && ct.indexOf('json') < 0) return resp;
                      return resp.clone().text().then(function(txt){
                        if (!TEM_ANUNCIO.test(txt)) return resp;
                        var data = JSON.parse(txt);
                        if (!limparAnuncios(data)) return resp;
                        return new Response(JSON.stringify(data), {
                          status: resp.status,
                          statusText: resp.statusText,
                          headers: resp.headers
                        });
                      }).catch(function(){ return resp; });
                    } catch (e) { return resp; }
                  });
                }
                return p;
              };
            }
            var origOpen = XMLHttpRequest.prototype.open;
            var origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url){
              this.__vltv_url = String(url || '');
              return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function(){
              var xhr = this;
              var u = xhr.__vltv_url || '';
              if (u.indexOf('/youtubei/v1/player') >= 0 || u.indexOf('/youtubei/v1/next') >= 0) {
                xhr.addEventListener('readystatechange', function(){
                  if (xhr.readyState === 4 && xhr.responseText) {
                    try {
                      if (!TEM_ANUNCIO.test(xhr.responseText)) return;
                      var data = JSON.parse(xhr.responseText);
                      if (!limparAnuncios(data)) return;
                      var limpo = JSON.stringify(data);
                      Object.defineProperty(xhr, 'responseText', { configurable: true, get: function(){ return limpo; } });
                      Object.defineProperty(xhr, 'response', { configurable: true, get: function(){ return xhr.responseType === 'json' ? data : limpo; } });
                    } catch (e) {}
                  }
                });
              }
              return origSend.apply(this, arguments);
            };
          } catch (adIntErr) {}
          // PRÉ-CARREGAMENTO LEVE DE IMAGENS: apenas troca lazy -> eager sem travar a thread de toque.
          try {
            // Desligado de propósito: forçar todas as imagens a carregarem de uma vez deixava
            // a página (e os toques) lentos. O YouTube Music carrega as imagens sozinho, quando precisa.
            window.__vltvPreload = function(){};
          } catch (preErr) {}
          // TOPO IMEDIATO: assim que o Spotify troca de página (pushState), segura a rolagem em zero
          // a cada quadro, por até 1,5 s, até o usuário encostar na tela. A nova página já nasce no topo.
          try {
            // Só no Spotify: no YouTube Music essa varredura da página deixava abrir o player lento (~10 s).
            if (location.hostname.indexOf('spotify') < 0) throw 'so-spotify';
            var travado = false, fim = 0, conts = [], quadro = 0;
            function achar(){
              conts = [];
              var l = document.querySelectorAll('main,[data-overlayscrollbars-viewport],div,section');
              for (var i = 0; i < l.length; i++) {
                if (l[i].clientHeight > 200 && l[i].scrollHeight > l[i].clientHeight + 50) conts.push(l[i]);
              }
            }
            function passo(){
              if (!travado) return;
              if (Date.now() > fim) { travado = false; return; }
              if (quadro++ % 8 === 0) achar();
              for (var i = 0; i < conts.length; i++) { if (conts[i].scrollTop > 0) conts[i].scrollTop = 0; }
              if (window.scrollY > 0) window.scrollTo(0, 0);
              requestAnimationFrame(passo);
            }
            function travar(){
              travado = true; fim = Date.now() + 1500; quadro = 0;
              achar();
              for (var i = 0; i < conts.length; i++) conts[i].scrollTop = 0;
              requestAnimationFrame(passo);
            }
            ['touchstart','wheel','keydown'].forEach(function(n){
              window.addEventListener(n, function(){ travado = false; }, {passive: true, capture: true});
            });
            var H = window.History && History.prototype;
            if (H) {
              var op = H.pushState;
              H.pushState = function(){
                var r = op.apply(this, arguments);
                try { travar(); } catch (e) {}
                return r;
              };
            }
          } catch (z) {}
          // FOCO PRESO: tira apenas o destaque cinza persistente em botões de controle,
          // mantendo feedback instantâneo nas linhas de música.
          try {
            var st = document.createElement('style');
            st.textContent =
              '*{-webkit-tap-highlight-color:transparent!important} ' +
              'ytmusic-nav-bar, ytmusic-app-layout[is-bauhaus-sidenav-enabled] #nav-bar-background, #nav-bar-background { background: #030303 !important; background-color: #030303 !important; background-image: none !important; border: none !important; border-bottom: none !important; box-shadow: none !important; opacity: 1 !important; } ' +
              'ytmusic-player-bar { position: fixed !important; bottom: 0 !important; left: 0 !important; right: 0 !important; width: 100% !important; z-index: 9999 !important; transform: translateZ(0) !important; will-change: transform !important; } ' +
              '.background-gradient, ytmusic-browse-response #header-background { transition-duration: 0.08s !important; transition-property: opacity, background-color, background-image !important; will-change: opacity, background-image !important; transform: translateZ(0) !important; } ' +
              'ytmusic-nav-bar::before, ytmusic-nav-bar::after { display: none !important; background: none !important; } ' +
              'ytmusic-guide-signin-promo-renderer{display:none!important;} ' +
              'button:focus,[role="button"]:focus,a:focus{outline:none!important} ' +
              'tp-yt-paper-icon-button:hover,yt-icon-button:hover{background:transparent!important} ' +
              'ytmusic-player-bar tp-yt-paper-ripple,ytmusic-player-page tp-yt-paper-ripple{display:none!important} ' +
              'ytmusic-responsive-list-item-renderer:active{background:rgba(255,255,255,0.16)!important;} ' +
              'video::-webkit-media-controls,video::-webkit-media-controls-overlay-play-button,video::-webkit-media-controls-panel,video::-webkit-media-controls-start-playback-button{display:none!important;-webkit-appearance:none!important;opacity:0!important;} ' +
              '.ytp-large-play-button,.ytp-spinner,.ytp-cued-thumbnail-overlay,.ytp-ad-player-overlay,.ytp-ad-image-overlay{display:none!important;} ' +
              'ytmusic-player-bar tp-yt-paper-icon-button,ytmusic-player-page tp-yt-paper-icon-button,ytmusic-player-bar yt-icon-button,ytmusic-player-page yt-icon-button,ytmusic-player-bar button,ytmusic-player-page button{border-radius:50%!important;} ' +
              'tp-yt-paper-icon-button:focus,yt-icon-button:focus,ytmusic-player-bar button:focus,ytmusic-player-page button:focus{outline:none!important;box-shadow:none!important;} ' +
              'ytmusic-player-page .collapse-button, ytmusic-player-page tp-yt-paper-icon-button[aria-label*="Fechar" i], ytmusic-player-page tp-yt-paper-icon-button[aria-label*="Minimizar" i], ytmusic-player-page tp-yt-paper-icon-button[aria-label*="Recolher" i] { min-width: 48px !important; min-height: 48px !important; padding: 10px !important; }';
            (document.head || document.documentElement).appendChild(st);
          } catch (w) {}
          // MINI PLAYER (YouTube Music): tocar no nome da música/artista abria a página do artista.
          // Aqui, tocar no texto do mini player expande o player (como o botão de expandir faria).
          try {
            document.addEventListener('click', function(ev){
              var t = ev.target;
              if (!t || !t.closest) return;
              if (t.closest('ytmusic-player-page')) return;
              var barra = t.closest('ytmusic-player-bar');
              if (!barra) return;
              if (t.closest('button,tp-yt-paper-icon-button,yt-icon-button,tp-yt-paper-slider,#progress-bar,ytmusic-like-button-renderer,ytmusic-menu-renderer,#play-pause-button,.play-pause-button')) return;
              if (!t.closest('a')) return;
              ev.preventDefault(); ev.stopImmediatePropagation();
              var abrir = barra.querySelector('.toggle-player-page-button');
              if (abrir) abrir.click(); else barra.click();
            }, true);
          } catch (v) {}
          // LISTA DE MÚSICAS (YouTube Music): só redireciona se o usuário tocar EXATAMENTE
          // em cima de um link de artista/álbum fora do player expandido.
          // Tocar no restante da linha segue o clique nativo do YouTube Music (sem travar).
          try {
            document.addEventListener('click', function(ev){
              var t = ev.target;
              if (!t || !t.closest) return;
              if (t.closest('ytmusic-player-page,ytmusic-player-bar')) return;
              if (t.closest('ytmusic-menu-renderer,ytmusic-like-button-renderer,button,tp-yt-paper-icon-button,yt-icon-button,ytmusic-play-button-renderer')) return;
              var row = t.closest('ytmusic-responsive-list-item-renderer');
              if (!row) return;
              var linkArtista = t.closest('a');
              if (!linkArtista) return;
              var href = linkArtista.getAttribute('href') || '';
              if (href.indexOf('channel/') < 0 && href.indexOf('browse/') < 0) return;
              var playTarget = row.querySelector('ytmusic-play-button-renderer') || row.querySelector('a[href*="watch"]');
              if (playTarget && playTarget !== linkArtista) {
                ev.preventDefault();
                ev.stopPropagation();
                playTarget.click();
              }
            }, true);
          } catch (rowErr) {}
          // Fecha pop-ups promocionais ("Agora não" / "no thanks" / "dispensar") sem mexer no <video>.
          try {
            setInterval(function(){
              var botoes = document.querySelectorAll('ytmusic-popup-container button, ytmusic-popup-container yt-button-renderer, ytmusic-mealbar-promo-renderer button, ytmusic-mealbar-promo-renderer yt-button-renderer, tp-yt-paper-dialog button, tp-yt-paper-dialog yt-button-renderer');
              for (var i = 0; i < botoes.length; i++) {
                var txt = (botoes[i].textContent || '').trim().toLowerCase();
                if (txt === 'agora não' || txt === 'no thanks' || txt === 'dispensar') {
                  botoes[i].click();
                }
              }
            }, 4000);
          } catch (popErr) {}
          // Esconde "Abrir app" e "Fazer login" do topo. Fica invisível (não preto), ocupando o mesmo lugar,
          // então o fundo de cada tela aparece normalmente. O login continua no menu lateral (hambúrguer).
          try {
            var ocultarTopo = function(){
              try {
                var nav = document.querySelector('ytmusic-nav-bar');
                if (!nav) return;
                // Hambúrguer, os três pontos e a foto/boneco de perfil: tudo do login fica invisível.
                var gb = nav.querySelector('#guide-button');
                if (gb) gb.style.setProperty('display', 'none', 'important');
                var bs = nav.querySelectorAll('button, tp-yt-paper-icon-button, yt-icon-button');
                for (var b = 0; b < bs.length; b++) {
                  var al = (bs[b].getAttribute('aria-label') || '').trim().toLowerCase();
                  if (al === 'menu principal' || al === 'main menu' || al === 'menu de navegação' || al === 'guide') {
                    bs[b].style.setProperty('display', 'none', 'important');
                  }
                }
                // Três pontos do topo: invisíveis na tela inicial. Com o player expandido (/watch) eles
                // voltam ao normal, para não esconder os três pontos de dentro do player.
                var emPlayer = location.pathname.indexOf('/watch') === 0;
                var tratarPontos = function(el){
                  if (emPlayer) {
                    if (el.getAttribute('data-vltv-k') === '1') {
                      el.style.removeProperty('visibility');
                      el.style.removeProperty('pointer-events');
                      el.removeAttribute('data-vltv-k');
                    }
                  } else {
                    el.style.setProperty('visibility', 'hidden', 'important');
                    el.style.setProperty('pointer-events', 'none', 'important');
                    el.setAttribute('data-vltv-k', '1');
                  }
                };
                for (var m = 0; m < bs.length; m++) {
                  var lm = (bs[m].getAttribute('aria-label') || '').trim().toLowerCase();
                  if (lm === 'menu' || lm === 'mais' || lm === 'more' || lm === 'mais opções' || lm === 'more options' || lm === 'configurações' || lm === 'settings') {
                    tratarPontos(bs[m]);
                  }
                }
                var sb = nav.querySelector('ytmusic-settings-button');
                if (sb) tratarPontos(sb);
                var els = nav.querySelectorAll('a, button, yt-button-renderer, tp-yt-paper-button');
                for (var i = 0; i < els.length; i++) {
                  var t = (els[i].textContent || '').trim().toLowerCase();
                  if (t === 'abrir app' || t === 'open app' || t === 'fazer login' || t === 'sign in') {
                    els[i].style.setProperty('visibility', 'hidden', 'important');
                    els[i].style.setProperty('pointer-events', 'none', 'important');
                  }
                }
              } catch (oe) {}
            };
            setTimeout(ocultarTopo, 300);
            setInterval(ocultarTopo, 1500);
            // "Fazer login" dentro do menu dos três pontos (só existe enquanto o menu está aberto).
            var ocultarMenu = function(){
              try {
                var itens = document.querySelectorAll('ytmusic-popup-container tp-yt-paper-item, ytmusic-popup-container ytmusic-menu-navigation-item-renderer, ytmusic-popup-container ytmusic-menu-service-item-renderer, ytmusic-popup-container a');
                for (var j = 0; j < itens.length; j++) {
                  var tm = (itens[j].textContent || '').trim().toLowerCase();
                  if (tm === 'fazer login' || tm === 'sign in') {
                    itens[j].style.setProperty('display', 'none', 'important');
                  }
                }
              } catch (me) {}
            };
            // "Fazer login" e o texto de convite dentro do menu lateral (hambúrguer).
            var ocultarGuia = function(){
              try {
                var gs = document.querySelectorAll('tp-yt-app-drawer a, tp-yt-app-drawer button, tp-yt-app-drawer yt-button-renderer, ytmusic-guide-renderer a, ytmusic-guide-renderer button, ytmusic-guide-renderer yt-button-renderer');
                for (var g = 0; g < gs.length; g++) {
                  var tg = (gs[g].textContent || '').trim().toLowerCase();
                  if (tg === 'fazer login' || tg === 'sign in') {
                    var promo = gs[g].closest ? gs[g].closest('ytmusic-guide-signin-promo-renderer') : null;
                    (promo || gs[g]).style.setProperty('display', 'none', 'important');
                  }
                }
                var ts = document.querySelectorAll('tp-yt-app-drawer yt-formatted-string, tp-yt-app-drawer span, tp-yt-app-drawer p, ytmusic-guide-renderer yt-formatted-string, ytmusic-guide-renderer span, ytmusic-guide-renderer p');
                for (var q = 0; q < ts.length; q++) {
                  var tq = (ts[q].textContent || '').trim().toLowerCase();
                  if (tq.indexOf('faça login para') === 0 || tq.indexOf('sign in to create') === 0) {
                    ts[q].style.setProperty('display', 'none', 'important');
                  }
                }
              } catch (ge) {}
            };
            setInterval(ocultarGuia, 1000);
            setInterval(ocultarMenu, 500);
          } catch (topoErr) {}
          // INIBIDOR DE TELA CINZA / ANÚNCIO AO PASSAR FAIXAS (YouTube Music)
          try {
            if (!BLOQ) throw 'sem-bloqueio';
            var adLoop = function() {
              try {
                var player = document.querySelector('.html5-video-player');
                var isAd = player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'));
                if (isAd) {
                  var skipBtn = document.querySelector('.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern');
                  if (skipBtn) skipBtn.click();
                  var v = document.querySelector('video');
                  if (v && isFinite(v.duration) && v.duration > 0) {
                    if (!v.muted) {
                      v.muted = true;
                      if (v.dataset) v.dataset.vltvMuted = '1';
                    }
                    v.currentTime = v.duration;
                  }
                } else {
                  var v2 = document.querySelector('video');
                  if (v2 && v2.muted && v2.dataset && v2.dataset.vltvMuted === '1') {
                    v2.muted = false;
                    delete v2.dataset.vltvMuted;
                  }
                }
              } catch (e) {}
            };
            setInterval(adLoop, 800);
          } catch (adErr) {}
          // VIGIA DE TRAVAMENTO E DE ERRO: faz sozinho o que você fazia na mão (voltar uns segundos e dar play).
          //  - música parada no "carregando" por mais de 7 s: volta 2 s; depois pausa/toca; depois pula a faixa
          //  - mensagem "Algo deu errado": recarrega a faixa uma vez; se repetir, pula para a próxima
          try {
            var W = { vid: '', t: -1, desde: Date.now(), n: 0, erroDesde: 0 };
            var temMsgErro = function(){
              var pl = document.querySelector('ytmusic-player, #player, ytmusic-player-page');
              var e = document.querySelector('yt-player-error-message-renderer, .ytp-error');
              if (e && e.getClientRects().length > 0) return true;
              if (!pl) return false;
              var tx = (pl.innerText || '').toLowerCase();
              return tx.indexOf('algo deu errado') >= 0 || tx.indexOf('something went wrong') >= 0;
            };
            var pularFaixa = function(){
              try {
                if (V.h && V.h.nexttrack) { V.h.nexttrack(); return; }
                var b = document.querySelector('.next-button, ytmusic-player-bar tp-yt-paper-icon-button.next-button');
                if (b) b.click();
              } catch (e) {}
            };
            setInterval(function(){
              try {
                var v = document.querySelector('video');
                if (!v) return;
                var agora = Date.now();
                var m = /[?&]v=([^&]+)/.exec(location.href);
                var vid = m ? m[1] : '';
                if (vid !== W.vid) { W.vid = vid; W.n = 0; W.erroDesde = 0; W.t = -1; W.desde = agora; }
                // 1) mensagem de erro
                if (temMsgErro()) {
                  if (!W.erroDesde) W.erroDesde = agora;
                  if (agora - W.erroDesde > 3000) {
                    W.erroDesde = 0;
                    var chave = 'vltv_rl_' + vid;
                    var ult = 0;
                    try { ult = parseInt(sessionStorage.getItem(chave) || '0', 10); } catch (e1) {}
                    if (vid && (!ult || agora - ult > 120000)) {
                      try { sessionStorage.setItem(chave, String(agora)); } catch (e2) {}
                      location.reload();
                    } else {
                      pularFaixa();
                    }
                  }
                  return;
                }
                W.erroDesde = 0;
                // 2) parada no meio da música (não está pausada, mas o tempo não anda)
                var parado = !v.paused && !v.ended && v.readyState < 4 && Math.abs(v.currentTime - W.t) < 0.05;
                if (!parado) { W.t = v.currentTime; W.desde = agora; if (!v.paused && v.currentTime > 1) W.n = 0; return; }
                if (agora - W.desde > 7000) {
                  W.desde = agora;
                  W.n++;
                  if (W.n === 1) { v.currentTime = Math.max(0, v.currentTime - 2); v.play(); }
                  else if (W.n === 2) { v.pause(); v.play(); }
                  else if (W.n === 3) { pularFaixa(); }
                }
              } catch (eV) {}
            }, 1500);
          } catch (vigErr) {}
        })()
    """.trimIndent()

    // Lê o que está tocando. Junta os elementos "escondidos" capturados pelo gancho com os que
    // estão na página. Título e artista: tenta vários lugares.
    private val JS_LER_ESTADO = """
        (function(){
          try {
            var V = window.__vltv;
            if (!V) return '{"x":1}';
            var lista = V.els.slice();
            var doc = document.querySelectorAll('audio,video');
            for (var k = 0; k < doc.length; k++) { if (lista.indexOf(doc[k]) < 0) lista.push(doc[k]); }
            var tocando = false, temMidia = false, terminou = false, pos = 0, dur = 0;
            for (var i = 0; i < lista.length; i++) {
              var e = lista[i];
              if (e.currentSrc || e.src || e.srcObject || e.readyState > 0) {
                temMidia = true;
                var ativo = !e.paused && !e.ended;
                if (ativo) tocando = true;
                if (e.ended) terminou = true;
                if (isFinite(e.duration) && e.duration > 1 && (ativo || dur === 0)) {
                  dur = e.duration * 1000; pos = e.currentTime * 1000;
                }
              }
            }
            if (!temMidia && navigator.mediaSession) {
              tocando = navigator.mediaSession.playbackState === 'playing';
            }
            var m = V.meta || (navigator.mediaSession && navigator.mediaSession.metadata);
            var t = m ? (m.title || '') : '';
            var a = m ? (m.artist || '') : '';
            var art = '';
            if (m && m.artwork && m.artwork.length) {
              var maior = m.artwork[m.artwork.length - 1];
              art = (maior && maior.src) || '';
            }
            if (!t) { var e1 = document.querySelector('[data-testid="context-item-info-title"]'); if (e1) t = e1.innerText; }
            if (!a) { var e2 = document.querySelector('[data-testid="context-item-info-artist"]'); if (e2) a = e2.innerText; }
            if (!t) { var ytT = document.querySelector('ytmusic-player-bar .title'); if (ytT) t = (ytT.innerText || '').trim(); }
            if (!a) { var ytA = document.querySelector('ytmusic-player-bar .byline'); if (ytA) a = (ytA.innerText || '').split('•')[0].trim(); }
            if (!art) { var ytI = document.querySelector('ytmusic-player-bar img.image'); if (ytI && (ytI.currentSrc || ytI.src)) art = ytI.currentSrc || ytI.src; }
            // Melhora a nitidez da capa na tela de bloqueio (evita imagem minúscula embaçada).
            if (art && art.indexOf('googleusercontent.com') >= 0) {
              art = art.replace(/=w\d+-h\d+[^&]*/i, '=w544-h544-l90-rj');
            }

            // Plano B (só fora do YouTube Music): acha o player do Spotify pela POSIÇÃO na tela.
            // No YouTube Music, o mediaSession já entrega título, artista e capa sem precisar varrer a página.
            var ehYoutube = location.hostname.indexOf('youtube') >= 0;
            var ctl = true;
            if (!ehYoutube) {
            var H = window.innerHeight, W = window.innerWidth;
            var proprio = function(n){
              var s = '';
              for (var q = 0; q < n.childNodes.length; q++) { if (n.childNodes[q].nodeType === 3) s += n.childNodes[q].nodeValue; }
              return s.replace(/\s+/g, ' ').trim();
            };
            var textos = function(box){
              var out = [], todos = box.querySelectorAll('*');
              for (var q = 0; q < todos.length; q++) {
                var n = todos[q];
                if (n.tagName === 'SCRIPT' || n.tagName === 'STYLE') continue;
                var tx = proprio(n);
                if (tx && tx.length <= 120 && !/^-?\d{1,2}:\d{2}$/.test(tx)) out.push({el: n, tx: tx});
              }
              return out;
            };
            // A busca do "bloco do player" é pesada (percorre a página inteira). Só roda se faltar
            // título/capa, ou a cada 5 s.
            var agoraMs = Date.now();
            var pesado = (!t || !art || !V.cT || agoraMs - V.cT > 5000);
            var bloco = null;
            if (pesado) {
            try {
              var imgs0 = document.querySelectorAll('img'), melhorBottom = -1;
              for (var i0 = 0; i0 < imgs0.length; i0++) {
                var ri = imgs0[i0].getBoundingClientRect();
                if (ri.width < 20 || ri.height < 20 || ri.top < 0 || ri.bottom > H + 2) continue;
                var el0 = imgs0[i0];
                for (var up0 = 0; up0 < 9; up0++) {
                  el0 = el0.parentElement;
                  if (!el0) break;
                  var cs0 = getComputedStyle(el0);
                  if (cs0.position === 'fixed' || cs0.position === 'sticky') {
                    var rr = el0.getBoundingClientRect();
                    if (rr.top >= H * 0.55 && rr.height <= H * 0.25 && rr.bottom <= H + 2 &&
                        el0.querySelector('button,[role="button"]') && textos(el0).length >= 2 && rr.bottom > melhorBottom) {
                      melhorBottom = rr.bottom; bloco = el0;
                    }
                    break;
                  }
                }
              }
            } catch (x1) {}
            if (!bloco) {
              try {
                var cand0 = document.querySelectorAll('[data-testid="control-button-playpause"],button[aria-label],[role="button"][aria-label]');
                for (var c0 = 0; c0 < cand0.length && !bloco; c0++) {
                  var b0 = cand0[c0];
                  var lab0 = (b0.getAttribute('aria-label') || '').toLowerCase().trim();
                  if (b0.getAttribute('data-testid') === 'control-button-playpause' || /^(pausar|pause|tocar|reproduzir|play)$/.test(lab0)) {
                    var r0 = b0.getBoundingClientRect();
                    if (r0.width >= 100 && r0.height >= 100 && r0.top >= H * 0.5 && r0.bottom <= H + 2) {
                      var box = b0;
                      for (var up = 0; up < 12 && box; up++) {
                        box = box.parentElement;
                        if (!box) break;
                        if (box.querySelectorAll('img').length > 0 && textos(box).length >= 2) { bloco = box; break; }
                      }
                    }
                  }
                }
              } catch (x2) {}
            }
            if (bloco) {
              if (!t) {
                var tl = textos(bloco), melhorT = -1, tam = 0;
                for (var k = 0; k < tl.length; k++) {
                  var fs = parseFloat(getComputedStyle(tl[k].el).fontSize) || 0;
                  if (fs > tam + 0.5) { tam = fs; melhorT = k; }
                }
                if (melhorT >= 0) {
                  t = tl[melhorT].tx;
                  for (var k2 = melhorT + 1; k2 < tl.length; k2++) {
                    if (tl[k2].tx !== t && tl[k2].tx.length > 1) { if (!a) a = tl[k2].tx; break; }
                  }
                }
              }
              if (!art) {
                var ims = bloco.querySelectorAll('img'), area = 0;
                for (var q2 = 0; q2 < ims.length; q2++) {
                  var sr = ims[q2].currentSrc || ims[q2].src || '';
                  var rr2 = ims[q2].getBoundingClientRect();
                  if (sr.indexOf('http') === 0 && rr2.width * rr2.height > area) { area = rr2.width * rr2.height; art = sr; }
                }
              }
            }
            }
            // O site está mostrando os controles dele quando o mini player ou o player expandido aparece.
            ctl = pesado ? !!bloco : !!V.cC;
            if (pesado) { V.cT = agoraMs; V.cC = ctl; }
            }
            return JSON.stringify({t: t || '', c: ctl, a: a || '', p: tocando, m: temMidia, f: terminou,
                                   pos: Math.round(pos), dur: Math.round(dur), art: art});
          } catch (err) { return '{}'; }
        })()
    """.trimIndent()

    // Leva para o topo qualquer área rolável grande da página (a rolagem do Spotify não é a da janela).
    private val JS_TOPO = """
        (function(){
          try {
            window.scrollTo(0, 0);
            var els = document.querySelectorAll('main,[data-overlayscrollbars-viewport],div,section');
            for (var i = 0; i < els.length; i++) {
              var e = els[i];
              if (e.scrollTop > 0 && e.clientHeight > 200 && e.scrollHeight > e.clientHeight + 50) e.scrollTop = 0;
            }
          } catch (x) {}
        })()
    """.trimIndent()

    // Se o player expandido está aberto (YouTube Music ou Spotify), recolhe ele e devolve "fechou".
    // Senão devolve "nao".
    private val JS_FECHAR_PLAYER = """
        (function(){
          try {
            // YouTube Music: o player expandido só conta como aberto se o endereço for /watch
            // E a página do player estiver mesmo ocupando a tela. Antes, qualquer sinal bastava e o
            // botão voltar ficava preso na tela inicial, "fechando" um player que já estava fechado.
            var ytPage = document.querySelector('ytmusic-player-page');
            var ehYt = location.hostname.indexOf('youtube') >= 0;
            var aberta = false;
            if (ytPage && location.pathname.indexOf('/watch') === 0 && ytPage.getBoundingClientRect) {
              var rp = ytPage.getBoundingClientRect();
              aberta = rp.top < 80 && rp.height > 300 && rp.bottom > window.innerHeight * 0.5;
            }
            if (ehYt && !aberta) return 'nao';
            if (aberta) {
              var btnMin = document.querySelector('ytmusic-player-page .collapse-button') ||
                           document.querySelector('ytmusic-player-bar .toggle-player-page-button') ||
                           document.querySelector('ytmusic-player-page tp-yt-paper-icon-button[aria-label*="Fechar" i], ytmusic-player-page tp-yt-paper-icon-button[aria-label*="Minimizar" i], ytmusic-player-page tp-yt-paper-icon-button[aria-label*="Recolher" i], ytmusic-player-page tp-yt-paper-icon-button[aria-label*="Close" i], ytmusic-player-page button[aria-label*="Fechar" i]');
              if (btnMin) { btnMin.click(); return 'fechou'; }
            }

            if (ehYt) return 'nao';
            // Fallback (Spotify / layout antigo)
            var H = window.innerHeight, W = window.innerWidth, grande = false;
            var bs = document.querySelectorAll('[data-testid="control-button-playpause"],button[aria-label],[role="button"][aria-label]');
            for (var i = 0; i < bs.length; i++) {
              var lab = (bs[i].getAttribute('aria-label') || '').toLowerCase().trim();
              if (bs[i].getAttribute('data-testid') === 'control-button-playpause' || /^(pausar|pause|tocar|reproduzir|play)$/.test(lab)) {
                var r = bs[i].getBoundingClientRect();
                if (r.width >= 100 && r.height >= 100 && r.top >= H * 0.5 && r.bottom <= H + 2) { grande = true; break; }
              }
            }
            if (!grande) return 'nao';
            var cs = document.querySelectorAll('button,[role="button"]');
            for (var j = 0; j < cs.length; j++) {
              var q = cs[j].getBoundingClientRect();
              if (q.width > 8 && q.top >= 0 && q.top < H * 0.2 && q.left < W * 0.25) { cs[j].click(); return 'fechou'; }
            }
          } catch (e) {}
          return 'nao';
        })()
    """.trimIndent()

    /** Voltar: se o player expandido está aberto, recolhe ele (callback true); senão callback false. */
    private var ultimoFechou = 0L

    fun recolherPlayerExpandido(comoVoltar: Boolean = false, aoTerminar: (Boolean) -> Unit) {
        val wv = webView
        if (wv == null) { aoTerminar(false); return }
        wv.evaluateJavascript(JS_FECHAR_PLAYER) { r ->
            var fechou = (r ?: "").contains("fechou")
            if (comoVoltar && fechou) {
                val agora = System.currentTimeMillis()
                if (agora - ultimoFechou < 600L) fechou = false
                ultimoFechou = if (fechou) agora else 0L
            }
            aoTerminar(fechou)
        }
    }

    // Clica num botão pelo nome (aria-label). Usado quando o Spotify não registrou o comando.
    private fun jsBotao(testId: String, regex: String) = """
        (function(){
          var b = document.querySelector('[data-testid="$testId"]');
          if (!b) {
            var rx = $regex;
            var bs = document.querySelectorAll('button[aria-label],[role="button"][aria-label]');
            for (var i = 0; i < bs.length; i++) {
              if (rx.test((bs[i].getAttribute('aria-label') || '').toLowerCase())) { b = bs[i]; break; }
            }
          }
          if (b) { b.click(); return 'botao'; }
          return 'nao';
        })()
    """.trimIndent()

    // Comando registrado pelo próprio Spotify (mediaSession): é o jeito mais confiável.
    private fun jsComando(nome: String, fallback: String) = """
        (function(){
          var V = window.__vltv;
          if (V && typeof V.h['$nome'] === 'function') {
            try { V.h['$nome']({action: '$nome'}); return 'handler'; } catch (e) {}
          }
          $fallback
        })()
    """.trimIndent()

    private val JS_TOCAR = jsComando(
        "play",
        """
          var V2 = window.__vltv, els = V2 ? V2.els : [];
          for (var i = 0; i < els.length; i++) {
            var e = els[i];
            if ((e.currentSrc || e.src || e.srcObject || e.readyState > 0) && !e.ended) {
              var p = e.play(); if (p && p.catch) p.catch(function(){}); return 'tocou';
            }
          }
          var bs = document.querySelectorAll('button[aria-label],[role="button"][aria-label]');
          for (var j = 0; j < bs.length; j++) {
            var l = (bs[j].getAttribute('aria-label') || '').toLowerCase();
            if (/^(tocar|reproduzir|play)/.test(l)) { bs[j].click(); return 'botao'; }
          }
          var b = document.querySelector('[data-testid="control-button-playpause"]');
          if (b) { b.click(); return 'clicou'; }
          return 'nada';
        """.trimIndent()
    )

    private val JS_PAUSAR = jsComando(
        "pause",
        """
          var V2 = window.__vltv, els = V2 ? V2.els : [], fez = false;
          for (var i = 0; i < els.length; i++) { if (!els[i].paused) { els[i].pause(); fez = true; } }
          if (!fez) {
            var bs = document.querySelectorAll('button[aria-label],[role="button"][aria-label]');
            for (var j = 0; j < bs.length; j++) {
              var l = (bs[j].getAttribute('aria-label') || '').toLowerCase();
              if (/^(pausar|pause)/.test(l)) { bs[j].click(); fez = true; break; }
            }
          }
          return fez ? 'pausou' : 'nada';
        """.trimIndent()
    )

    // Pular faixa (próxima / anterior).
    private fun jsPular(avancar: Boolean, jeito: Int): String {
        val testId = if (avancar) "control-button-skip-forward" else "control-button-skip-back"
        val classe = if (avancar) ".next-button" else ".previous-button"
        val regex = if (avancar) {
            "/^(próxima|proxima|próximo|proximo|faixa seguinte|seguinte|next|skip forward|siguiente|avançar)/"
        } else {
            "/^(anterior|previous|skip back|faixa anterior|música anterior|musica anterior|previous track)/"
        }
        val nomeHandler = if (avancar) "nexttrack" else "previoustrack"
        val tecla = if (avancar) "ArrowRight" else "ArrowLeft"
        val codigo = if (avancar) 39 else 37
        return when (jeito) {
            1 -> """
                (function(){
                  var oculta = document.hidden ? 'oculta' : 'visivel';
                  try {
                    var b = document.querySelector('[data-testid="$testId"]') ||
                            document.querySelector('ytmusic-player-bar $classe') ||
                            document.querySelector('$classe');
                    if (!b) {
                      var rx = $regex;
                      var bs = document.querySelectorAll('button,[role="button"],tp-yt-paper-icon-button,yt-icon-button');
                      for (var i = 0; i < bs.length; i++) {
                        var nome = (bs[i].getAttribute('aria-label') || bs[i].getAttribute('title') || '').toLowerCase().trim();
                        if (nome && rx.test(nome)) { b = bs[i]; break; }
                      }
                    }
                    if (b) { b.click(); return 'ok:botao:' + oculta; }
                  } catch (e) {}
                  return 'nao:botao:' + oculta;
                })()
            """.trimIndent()
            2 -> """
                (function(){
                  var oculta = document.hidden ? 'oculta' : 'visivel';
                  try {
                    var V = window.__vltv;
                    if (V && typeof V.h['$nomeHandler'] === 'function') {
                      V.h['$nomeHandler']({action: '$nomeHandler'});
                      return 'ok:handler:' + oculta;
                    }
                  } catch (e) {}
                  return 'nao:handler:' + oculta;
                })()
            """.trimIndent()
            else -> """
                (function(){
                  try {
                    var mk = function(tipo){
                      return new KeyboardEvent(tipo, {key: '$tecla', code: '$tecla', keyCode: $codigo, which: $codigo,
                                                      ctrlKey: true, bubbles: true, cancelable: true});
                    };
                    var alvo = document.activeElement || document.body;
                    alvo.dispatchEvent(mk('keydown'));
                    alvo.dispatchEvent(mk('keyup'));
                    return 'ok:tecla';
                  } catch (e) {}
                  return 'nao:tecla';
                })()
            """.trimIndent()
        }
    }

    private fun jsBuscar(ms: Long) = """
        (function(){
          var V = window.__vltv, seg = $ms / 1000;
          if (V && typeof V.h['seekto'] === 'function') {
            try { V.h['seekto']({action: 'seekto', seekTime: seg}); return 'handler'; } catch (e) {}
          }
          var els = V ? V.els : [];
          for (var i = 0; i < els.length; i++) {
            if (!els[i].paused && isFinite(els[i].duration)) { els[i].currentTime = seg; return 'el'; }
          }
          return 'nada';
        })()
    """.trimIndent()

    private val handler = Handler(Looper.getMainLooper())
    private var aplicacao: Application? = null
    private var contextoTroca: MutableContextWrapper? = null
    private var webView: WebView? = null
    private var monitorRegistrado = false
    private var telaAtual: Activity? = null
    private var audioManager: AudioManager? = null

    // Quantos players de filme/série/canal estão abertos (o áudio deles não é do Spotify).
    private var playersAbertos = 0

    // O Android confirmou música tocando enquanto a tela do Spotify estava aberta (plano B).
    private var viuTocar = false

    // Vontade do usuário: "quero que esteja tocando". Só muda por ação direta dele.
    private var querTocar = false
    private var tentativasRetomar = 0

    /** Indica se a primeira carga da página já ficou visível (evita mostrar tela preta). */
    var paginaPronta = false
        private set

    var titulo = ""
        private set
    var artista = ""
        private set
    var tocando = false
        private set
    var modoPc = false
        private set

    /** true = casca visual do Spotify por cima do motor de áudio do YouTube Music. */
    var modoSpotify = false
        private set

    fun definirModoSpotify(ativo: Boolean) {
        if (modoSpotify == ativo) return
        modoSpotify = ativo
        aplicarTemaSpotify()
    }

    private val JS_TEMA_SPOTIFY = """
        (function(ativo){
          try {
            var id = 'vltv-spotify-skin';
            var existente = document.getElementById(id);
            if (!ativo) {
              if (existente) existente.remove();
              return;
            }
            if (!existente) {
              existente = document.createElement('style');
              existente.id = id;
              (document.head || document.documentElement).appendChild(existente);
            }
            existente.textContent =
              'html, body, ytmusic-app, ytmusic-app-layout, ytmusic-browse-response, ytmusic-search-page, ytmusic-player-page {' +
              '  background: #121212 !important;' +
              '  background-color: #121212 !important;' +
              '  --ytmusic-background: #121212 !important;' +
              '  --ytmusic-brand-background-solid: #121212 !important;' +
              '  --ytmusic-brand-background-primary: #121212 !important;' +
              '  --ytmusic-general-background-a: #121212 !important;' +
              '  --ytmusic-general-background-b: #181818 !important;' +
              '  --ytmusic-general-background-c: #282828 !important;' +
              '  --ytmusic-color-white1: #FFFFFF !important;' +
              '  --ytmusic-text-primary: #FFFFFF !important;' +
              '  --ytmusic-text-secondary: #B3B3B3 !important;' +
              '  --ytmusic-seekbar-color: #1DB954 !important;' +
              '}' +
              'ytmusic-nav-bar, ytmusic-app-layout[is-bauhaus-sidenav-enabled] #nav-bar-background, #nav-bar-background { background: #121212 !important; background-color: #121212 !important; background-image: none !important; border: none !important; border-bottom: none !important; box-shadow: none !important; opacity: 1 !important; }' +
              'ytmusic-nav-bar::before, ytmusic-nav-bar::after { display: none !important; background: none !important; }' +
              'ytmusic-chip-cloud-chip-renderer a { background: #232323 !important; color: #FFFFFF !important; border-radius: 999px !important; }' +
              'ytmusic-chip-cloud-chip-renderer[is-selected] a { background: #1DB954 !important; color: #000000 !important; font-weight: 700 !important; }' +
              'ytmusic-two-row-item-renderer, ytmusic-responsive-list-item-renderer { border-radius: 8px !important; }' +
              'ytmusic-two-row-item-renderer { background: #181818 !important; padding: 8px !important; }' +
              'ytmusic-player-bar { background: #282828 !important; border-radius: 10px 10px 0 0 !important; }' +
              '#play-pause-button, .play-pause-button, ytmusic-play-button-renderer#play-button {' +
              '  --ytmusic-play-button-background-color: #1DB954 !important;' +
              '  --ytmusic-play-button-icon-color: #000000 !important;' +
              '}' +
              '#progress-bar, tp-yt-paper-slider#progress-bar {' +
              '  --paper-slider-active-color: #1DB954 !important;' +
              '  --paper-slider-knob-color: #1DB954 !important;' +
              '}';
          } catch (e) {}
        })(""".trimIndent()

    fun aplicarTemaSpotify() {
        val wv = webView ?: return
        wv.evaluateJavascript("$JS_TEMA_SPOTIFY$modoSpotify)", null)
    }

    /** Posição e duração da música em milissegundos (0 = não sei). Alimenta a barra de progresso. */
    var posicaoMs = 0L
        private set
    var arte = ""
        private set

    /** true quando o próprio site do Spotify está mostrando botões de play/pause na tela. */
    var controlesDoSiteVisiveis = false
        private set
    private var votosControles = 0

    /** A SpotifyActivity escuta aqui para esconder a barra nativa quando o site já mostra os botões. */
    var aoMudarControlesSite: ((Boolean) -> Unit)? = null
    var duracaoMs = 0L
        private set

    /** true enquanto a tela do Spotify está aparecendo (a SpotifyActivity ou o overlay da Home liga e desliga). */
    var telaAberta = false

    /** true quando a WebView está anexada no overlay da HomeActivity (evita removeView no hospedar). */
    var overlayAtivoNaHome = false

    /** Se não for nulo, o Spotify foi desligado pela VPS e este é o aviso para mostrar. */
    var desativadoMensagem: String? = null

    /** A SpotifyActivity (se estiver na tela) escuta aqui para atualizar o texto do topo. */
    var aoAtualizarEstado: ((String, String, Boolean) -> Unit)? = null

    /** Avisa a tela quando a página do YouTube Music muda (para marcar Início/Explorar no rodapé). */
    var aoMudarPagina: ((String) -> Unit)? = null

    fun urlAtual(): String = webView?.url ?: ""

    // Vai para Início ou Explorar clicando no link do próprio site (a música continua tocando).
    // Se não achar o link, carrega o endereço (a página recarrega).
    private val JS_NAV_BASE = """
        (function(explorar){
          try {
            var links = document.querySelectorAll('a[href]');
            var alvo = null;
            for (var i = 0; i < links.length; i++) {
              var h = links[i].getAttribute('href') || '';
              var ok = explorar
                ? (h === '/explore' || h === 'explore' || h.indexOf('/explore?') === 0)
                : (h === '/' || h === './' || h === 'https://music.youtube.com/' || h === 'https://music.youtube.com');
              if (!ok) continue;
              if (!alvo) alvo = links[i];
              if (links[i].closest && links[i].closest('tp-yt-app-drawer, ytmusic-guide-renderer')) { alvo = links[i]; break; }
            }
            if (alvo) { alvo.click(); return 'ok'; }
            return 'nao';
          } catch (e) { return 'erro'; }
        })(""".trimIndent()

    fun irPara(explorar: Boolean) {
        val wv = webView ?: return
        wv.evaluateJavascript(JS_NAV_BASE + explorar.toString() + ")") { r ->
            if (!(r ?: "").contains("ok")) {
                wv.loadUrl(if (explorar) "https://music.youtube.com/explore" else "https://music.youtube.com/")
            }
        }
    }

    /** A Home escuta aqui para mostrar/esconder o alto-falante animado. */
    var aoMudarTocando: ((Boolean) -> Unit)? = null

    /** Chamado se o motor da WebView cair; a tela pede uma nova. */
    var aoReiniciar: (() -> Unit)? = null

    /** Chamado quando a página começa/termina de ficar visível (para esconder indicador de carregamento). */
    var aoCarregarPagina: ((Boolean) -> Unit)? = null

    fun atual(): WebView? = webView

    // ── Diagnóstico: últimas ações (botões da notificação / tela de bloqueio / barra do app) ────
    private val registro = ArrayList<String>()
    private val formatoHora = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())

    fun log(msg: String) {
        synchronized(registro) {
            registro.add(formatoHora.format(java.util.Date()) + "  " + msg)
            while (registro.size > 40) registro.removeAt(0)
        }
    }

    fun diagnostico(): String = synchronized(registro) {
        if (registro.isEmpty()) "(nada registrado ainda)" else registro.joinToString("\n")
    }

    private val leitor = object : Runnable {
        override fun run() {
            lerEstado()
            val espera = if (telaAberta) INTERVALO_TELA_ABERTA_MS else INTERVALO_TELA_FECHADA_MS
            handler.postDelayed(this, espera)
        }
    }

    /**
     * Pré-carrega a WebView do YouTube Music em segundo plano (chamado na Home do VLTV Play).
     * Assim, quando o usuário clicar no botão de música, a tela Home já abre instantaneamente.
     */
    fun preCarregar(activity: Activity) {
        if (desativadoMensagem != null || webView != null) return
        if (activity.isFinishing || activity.isDestroyed) return
        obter(activity)
        hospedar(activity)
    }

    private const val PREF_ULTIMA_LIMPEZA = "ultima_limpeza_cache"
    private const val INTERVALO_LIMPEZA_MS = 24L * 60L * 60L * 1000L

    /**
     * Limpa só o CACHE (arquivos velhos do YouTube) no máximo 1 vez a cada 24 horas.
     * Cookies e login ficam intactos. Roda só quando a WebView acabou de ser criada (nada tocando).
     */
    private fun limparCacheVelho(wv: WebView, app: Application) {
        try {
            if (tocando) return
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val agora = System.currentTimeMillis()
            val ultima = prefs.getLong(PREF_ULTIMA_LIMPEZA, 0L)
            if (agora - ultima < INTERVALO_LIMPEZA_MS) return
            wv.clearCache(true)
            prefs.edit().putLong(PREF_ULTIMA_LIMPEZA, agora).apply()
            log("cache velho limpo")
        } catch (e: Exception) {
            log("limpeza de cache: erro " + e.message)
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
        if (audioManager == null) audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        var wv = webView
        if (wv == null) {
            // Celular: sempre modo celular (o botão de modo foi desativado). TV: site de computador,
            // que é mais adequado para tela grande e controle remoto.
            modoPc = (activity.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager)
                ?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
            val troca = MutableContextWrapper(activity)
            contextoTroca = troca
            wv = WebViewSempreVisivel(troca)
            configurar(wv)
            instalarGanchoNoInicio(wv)
            webView = wv
            limparCacheVelho(wv, app)

            registrarMonitorDeTelas(app)
            SpotifyService.iniciar(app)
            handler.removeCallbacks(leitor)
            handler.postDelayed(leitor, INTERVALO_TELA_ABERTA_MS)
            paginaPronta = false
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

    /**
     * Redimensiona a WebView dentro do overlay da HomeActivity sem nunca chamar removeView/addView.
     * Isso elimina 100% do corte/pique de áudio na abertura e no fechamento do player.
     */
    fun expandirOuEncolherNoOverlay(wv: WebView, expandir: Boolean) {
        val lp = wv.layoutParams
        if (lp is android.widget.LinearLayout.LayoutParams) {
            val w = if (expandir) ViewGroup.LayoutParams.MATCH_PARENT else 1
            val h = if (expandir) 0 else 1
            val weight = if (expandir) 1f else 0f
            if (lp.width != w || lp.height != h || lp.weight != weight) {
                lp.width = w
                lp.height = h
                lp.weight = weight
                wv.layoutParams = lp
            }
        } else {
            val size = if (expandir) ViewGroup.LayoutParams.MATCH_PARENT else 1
            if (lp == null || lp.width != size || lp.height != size) {
                wv.layoutParams = FrameLayout.LayoutParams(size, size)
            }
        }
        wv.isFocusable = expandir
        wv.isFocusableInTouchMode = expandir
        wv.isClickable = expandir
        wv.importantForAccessibility = if (expandir) {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        if (expandir) {
            wv.visibility = View.VISIBLE
            wv.requestLayout()
            wv.invalidate()
        }
    }

    /** Chamado depois de colocar a WebView na tela cheia: evita a tela preta ao voltar. */
    fun prepararParaTela(wv: WebView, forcarRedesenho: Boolean = false) {
        wv.visibility = View.VISIBLE
        if (!tocando) {
            wv.onResume()
            wv.resumeTimers()
        }
        wv.requestLayout()
        wv.invalidate()
        if (!tocando) {
            wv.postDelayed({
                if (tocando) return@postDelayed
                wv.requestLayout()
                wv.invalidate()
                wv.evaluateJavascript("window.dispatchEvent(new Event('resize')); if (window.__vltvPreload) window.__vltvPreload();", null)
            }, 250L)
        }
        // Segundo empurrão: ao desdobrar o aparelho a primeira tentativa às vezes chega cedo demais.
        // Só ao dobrar/desdobrar: trocar a visibilidade à toa ao voltar para o app fazia o som falhar.
        if (forcarRedesenho) {
            wv.postDelayed({
                wv.visibility = View.INVISIBLE
                wv.visibility = View.VISIBLE
                wv.invalidate()
            }, 700L)
        }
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
        overlayAtivoNaHome = false
        paginaPronta = false
        titulo = ""
        artista = ""
        tocando = false
        querTocar = false
        viuTocar = false
        posicaoMs = 0L
        duracaoMs = 0L
        arte = ""
        controlesDoSiteVisiveis = false
        votosControles = 0
        tentativasRetomar = 0
        aplicacao?.let { SpotifyService.parar(it) }
        if (estavaTocando) aoMudarTocando?.invoke(false)
    }

    fun comando(comando: String) {
        log("comando recebido: $comando (tela aberta=$telaAberta, tocando=$tocando)")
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
            CMD_AVANCAR -> pular(true, 0, if (telaAberta) "app" else "fora")
            CMD_VOLTAR -> pular(false, 0, if (telaAberta) "app" else "fora")
            else -> return
        }
        handler.postDelayed({ lerEstado() }, 600L)
        handler.postDelayed({ lerEstado() }, 1800L)
    }

    /**
     * Próxima / anterior. Sem KeyboardEvent (que travava o foco da WebView ao voltar).
     */
    private fun pular(avancar: Boolean, posicao: Int, origem: String) {
        val wv = webView
        if (wv == null) {
            log("$origem: sem player (WebView nula)")
            return
        }
        val ordem = if (telaAberta) intArrayOf(1, 2) else intArrayOf(2, 1)
        val jeito = ordem[posicao]
        wv.evaluateJavascript(jsPular(avancar, jeito)) { r ->
            val txt = (r ?: "null").trim('"')
            log("$origem " + (if (avancar) "PRÓXIMA" else "ANTERIOR") + " -> " + txt)
            if (!txt.startsWith("ok") && posicao < ordem.size - 1) pular(avancar, posicao + 1, origem)
        }
    }

    /** Arrastar a barra de progresso da notificação / tela de bloqueio. */
    fun buscar(ms: Long) {
        val wv = webView ?: return
        wv.evaluateJavascript(jsBuscar(ms.coerceAtLeast(0L)), null)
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
        paginaPronta = false
        aoCarregarPagina?.invoke(false)
        wv.loadUrl(URL_INICIAL)
    }

    fun salvarCookies() {
        // Em segundo plano: gravar no disco na thread principal travava a volta da tela do Spotify.
        Thread { try { CookieManager.getInstance().flush() } catch (e: Exception) { } }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurar(wv: WebView) {
        wv.setBackgroundColor(android.graphics.Color.parseColor("#030303"))
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        // LOAD_CACHE_ELSE_NETWORK servia pedaços/arquivos velhos do YouTube (até vencidos), causando "Algo deu errado" e paradas.
        s.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        s.mediaPlaybackRequiresUserGesture = false
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        // Mantém a WebView "ativa" mesmo com a tela apagada ou bloqueada: é o que deixa o vídeo e a música
        // continuando, como se a tela não tivesse apagado.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            s.offscreenPreRaster = true
        }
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

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (ehAnuncio(url)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }

            private var ultimoCaminho = ""

            // O Spotify é um site que troca de página sem recarregar e mantém a rolagem da página
            // anterior (a playlist abria lá embaixo). Ao mudar de página, volta tudo para o topo.
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                aoMudarPagina?.invoke(url ?: "")
                val caminho = (url ?: "").substringBefore('#').substringBefore('?')
                if (isReload || caminho == ultimoCaminho) return
                ultimoCaminho = caminho
                // Voltar ao topo foi feito para o Spotify; no YouTube Music só atrapalhava.
                if (url?.contains("spotify") != true) return
                val topo = JS_TOPO
                view.postDelayed({ view.evaluateJavascript(topo, null) }, 250L)
                view.postDelayed({ view.evaluateJavascript(topo, null) }, 800L)
                view.postDelayed({ view.evaluateJavascript(topo, null) }, 1600L)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view.evaluateJavascript(JS_GANCHO, null)
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                super.onPageCommitVisible(view, url)
                view.evaluateJavascript(JS_GANCHO, null)
                paginaPronta = true
                aoCarregarPagina?.invoke(true)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                view.evaluateJavascript(JS_GANCHO, null)
                view.evaluateJavascript(
                    """
                    (function(){
                      if (window.__vltvPreload) window.__vltvPreload();
                      if (document.getElementById('__vltv_adblock')) return;
                      var s = document.createElement('style');
                      s.id = '__vltv_adblock';
                      s.textContent = 'ytmusic-mealbar-promo-renderer, ytmusic-statement-banner-renderer, ytmusic-banner-promo-renderer, .ytp-ad-module, .ytp-ad-overlay-container, #player-ads, ytd-ad-slot-renderer { display: none !important; }';
                      document.head.appendChild(s);
                    })();
                    """.trimIndent(),
                    null
                )
                aplicarTemaSpotify()
                paginaPronta = true
                aoCarregarPagina?.invoke(true)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val aviso = aoReiniciar
                pararTudo()
                aviso?.invoke()
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            // A WebView desenha um "play" sobre fundo cinza em todo vídeo que ainda não carregou
            // (ao passar de música, nas buscas, etc.). Devolvendo uma imagem transparente, some.
            private val posterVazio: android.graphics.Bitmap by lazy {
                android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            }

            override fun getDefaultVideoPoster(): android.graphics.Bitmap? = posterVazio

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

    private fun definirEstado(
        novoTitulo: String,
        novoArtista: String,
        novoTocando: Boolean,
        pos: Long = posicaoMs,
        dur: Long = duracaoMs,
        capa: String = arte
    ) {
        val mudouTocando = novoTocando != tocando
        val mudouTexto = novoTitulo != titulo || novoArtista != artista || novoTocando != tocando
        titulo = novoTitulo
        artista = novoArtista
        tocando = novoTocando
        posicaoMs = pos
        duracaoMs = dur
        arte = capa
        SpotifyService.atualizar(titulo, artista, tocando, posicaoMs, duracaoMs, arte)
        // Só mexe na tela quando algo mudou (a cada 1,5 s fazia o Android refazer o layout à toa).
        if (mudouTexto) aoAtualizarEstado?.invoke(titulo, artista, tocando)
        if (mudouTocando) aoMudarTocando?.invoke(tocando)
    }

    private fun lerEstado() {
        val wv = webView ?: return
        wv.evaluateJavascript(JS_LER_ESTADO) { bruto ->
            try {
                val texto = JSONTokener(bruto ?: "").nextValue() as? String ?: return@evaluateJavascript
                val json = JSONObject(texto)

                // Página nova ainda sem o gancho: instala e lê no próximo ciclo.
                if (json.has("x")) {
                    webView?.evaluateJavascript(JS_GANCHO, null)
                    return@evaluateJavascript
                }

                val t = json.optString("t", "")
                val a = json.optString("a", "")
                var p = json.optBoolean("p", false)
                val temMidia = json.optBoolean("m", false)
                val terminou = json.optBoolean("f", false)
                val pos = json.optLong("pos", 0L)
                val dur = json.optLong("dur", 0L)
                val capa = json.optString("art", "")

                // Esconde/mostra a barra nativa: só muda depois de 2 leituras iguais (evita piscar).
                val ctl = json.optBoolean("c", false)
                if (ctl != controlesDoSiteVisiveis) {
                    votosControles++
                    if (votosControles >= 2) {
                        controlesDoSiteVisiveis = ctl
                        votosControles = 0
                        aoMudarControlesSite?.invoke(ctl)
                    }
                } else {
                    votosControles = 0
                }

                // PLANO B: se a página não mostra nenhum elemento de áudio, pergunta ao Android se há
                // música tocando. Só vale com a tela do Spotify aberta (para não confundir com outro app)
                // e sem um filme/canal do próprio VLTV Play aberto.
                if (!temMidia && !p) {
                    val ativa = playersAbertos == 0 && (audioManager?.isMusicActive == true)
                    if (ativa && telaAberta) viuTocar = true
                    p = ativa && viuTocar
                } else if (temMidia) {
                    viuTocar = false
                }

                // Se uma leitura não achou o título/capa (a página estava mudando), mantém os da música atual.
                val manter = p && titulo.isNotBlank()
                definirEstado(
                    if (t.isBlank() && manter) titulo else t,
                    if (a.isBlank() && manter) artista else a,
                    p, pos, dur,
                    if (capa.isBlank() && manter) arte else capa
                )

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
        if (activity is HomeActivity && overlayAtivoNaHome) return
        val raiz = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (wv.parent === raiz) return
        overlayAtivoNaHome = false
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
        if (activity is HomeActivity) overlayAtivoNaHome = false
        val raiz = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (wv.parent === raiz) {
            raiz.removeView(wv)
            aplicacao?.let { contextoTroca?.baseContext = it }
        }
    }

    // Instala o gancho no INÍCIO de cada carregamento do YouTube Music, antes de qualquer script da página.
    // Antes ele entrava só depois de a página começar; às vezes tarde demais (principalmente logo depois de
    // abrir o app), e aí a página não acreditava que a tela continuava ligada e parava o vídeo.
    private fun instalarGanchoNoInicio(wv: WebView) {
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(wv, JS_GANCHO, setOf("https://music.youtube.com"))
                log("gancho no início da página: ligado")
            } else {
                log("gancho no início da página: não suportado nesta WebView")
            }
        } catch (e: Exception) {
            log("gancho no início da página: erro " + e.message)
        }
    }

    private fun registrarMonitorDeTelas(app: Application) {
        if (monitorRegistrado) return
        monitorRegistrado = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // Quando abre um player de filme/série/canal, o Spotify pausa sozinho.
                if (activity is PlayerActivity) {
                    playersAbertos++
                    pausarSeTocando()
                }
            }

            override fun onActivityResumed(activity: Activity) {
                // Adiado: pendurar a WebView pesada do Spotify na hora atrasava a animação de voltar.
                telaAtual = activity
                handler.postDelayed({
                    if (telaAtual === activity && !activity.isFinishing && !activity.isDestroyed) hospedar(activity)
                }, 350L)
            }

            override fun onActivityDestroyed(activity: Activity) {
                if (activity is PlayerActivity && playersAbertos > 0) playersAbertos--
                if (activity !is SpotifyActivity) liberarSeEstiverNaTela(activity)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {
                if (telaAtual === activity) telaAtual = null
            }
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }
}

/**
 * WebView que finge que a janela continua visível quando a tela apaga ou bloqueia.
 * Assim o YouTube Music não "esconde" o player e o vídeo e a música continuam tocando.
 */
private class WebViewSempreVisivel(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }

    // Quando há vídeo tocando, a WebView pede "manter a tela ligada" sozinha (o YouTube Music usa um elemento
    // de vídeo até para tocar só música). Aqui esse pedido é ignorado: a tela segue a configuração normal do
    // celular (apaga/bloqueia no tempo definido), e a música continua tocando.
    override fun setKeepScreenOn(keepScreenOn: Boolean) {
        super.setKeepScreenOn(false)
    }
}
