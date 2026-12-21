package com.vltv.play

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.net.HttpURLConnection
import java.net.URL

/**
 * ✅ TESTE (só para uso próprio): serviço em primeiro plano do Spotify.
 *
 * O que faz:
 *  - Mantém o app vivo com a tela bloqueada / no bolso (serviço mediaPlayback + WakeLock parcial).
 *  - Mostra a notificação de mídia (nome do app, título, artista e botões voltar / pausar / avançar),
 *    que também aparece na tela de bloqueio.
 *  - Os botões não tocam nada aqui: mandam o comando para o SpotifyPlayer, que clica nos botões
 *    do player web do Spotify que está dentro da WebView.
 */
class SpotifyService : Service() {

    companion object {
        private const val CANAL = "spotify_teste"
        private const val NOTIF_ID = 7301

        private const val ACAO_VOLTAR = "com.vltv.play.spotify.VOLTAR"
        private const val ACAO_PLAY_PAUSE = "com.vltv.play.spotify.PLAY_PAUSE"
        private const val ACAO_AVANCAR = "com.vltv.play.spotify.AVANCAR"

        @Volatile
        private var instancia: SpotifyService? = null

        fun iniciar(contexto: Context) {
            val intent = Intent(contexto, SpotifyService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                contexto.startForegroundService(intent)
            } else {
                contexto.startService(intent)
            }
        }

        fun parar(contexto: Context) {
            contexto.stopService(Intent(contexto, SpotifyService::class.java))
        }

        /** Chamado pela SpotifyActivity a cada leitura do player web. */
        fun atualizar(titulo: String, artista: String, tocando: Boolean, posicaoMs: Long = 0L, duracaoMs: Long = 0L, arte: String = "") {
            instancia?.aplicarEstado(titulo, artista, tocando, posicaoMs, duracaoMs, arte)
        }
    }

    private var sessao: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var emPrimeiroPlano = false

    private var titulo = ""
    private var artista = ""
    private var tocando = false
    private var posicaoMs = 0L
    private var duracaoMs = 0L
    private var arteUrl = ""
    private var capa: Bitmap? = null
    private val principal = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instancia = this
        criarCanal()

        sessao = MediaSession(this, "VltvSpotify").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { SpotifyPlayer.log("sessão: onPlay"); if (!tocando) SpotifyPlayer.comando(SpotifyPlayer.CMD_PLAY_PAUSE) }
                override fun onPause() { SpotifyPlayer.log("sessão: onPause"); if (tocando) SpotifyPlayer.comando(SpotifyPlayer.CMD_PLAY_PAUSE) }
                override fun onSkipToNext() { SpotifyPlayer.log("sessão: onSkipToNext"); SpotifyPlayer.comando(SpotifyPlayer.CMD_AVANCAR) }
                override fun onSkipToPrevious() { SpotifyPlayer.log("sessão: onSkipToPrevious"); SpotifyPlayer.comando(SpotifyPlayer.CMD_VOLTAR) }
                override fun onSeekTo(pos: Long) { SpotifyPlayer.buscar(pos) }
            })
            // Alguns aparelhos só mostram/ativam os botões se a sessão avisar que trata os controles.
            @Suppress("DEPRECATION")
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            isActive = true
        }
        atualizarSessao()

        // Mantém o processador acordado com a tela apagada, senão o som corta depois de um tempo.
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vltv:spotify").apply {
                setReferenceCounted(false)
                acquire(8 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Mantém o Wi-Fi ativo com a tela bloqueada para evitar cortes no streaming.
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val modoWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(modoWifi, "vltv:spotify_wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        garantirPrimeiroPlano()
        intent?.action?.let { SpotifyPlayer.log("notificação: " + it.substringAfterLast('.')) }
        when (intent?.action) {
            ACAO_VOLTAR -> SpotifyPlayer.comando(SpotifyPlayer.CMD_VOLTAR)
            ACAO_PLAY_PAUSE -> SpotifyPlayer.comando(SpotifyPlayer.CMD_PLAY_PAUSE)
            ACAO_AVANCAR -> SpotifyPlayer.comando(SpotifyPlayer.CMD_AVANCAR)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instancia = null
        try { sessao?.isActive = false; sessao?.release() } catch (e: Exception) { e.printStackTrace() }
        sessao = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { e.printStackTrace() }
        wakeLock = null
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) { e.printStackTrace() }
        wifiLock = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        emPrimeiroPlano = false
        super.onDestroy()
    }

    private fun criarCanal() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val canal = NotificationChannel(CANAL, "YouTube Music", NotificationManager.IMPORTANCE_LOW)
            canal.setShowBadge(false)
            nm.createNotificationChannel(canal)
        }
    }

    private fun garantirPrimeiroPlano() {
        val notificacao = montarNotificacao()
        if (!emPrimeiroPlano) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notificacao, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notificacao)
            }
            emPrimeiroPlano = true
        } else {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, notificacao)
        }
    }

    private fun aplicarEstado(
        novoTitulo: String,
        novoArtista: String,
        novoTocando: Boolean,
        novaPosicao: Long,
        novaDuracao: Long,
        novaArte: String
    ) {
        val mudouBase = novoTitulo != titulo || novoArtista != artista || novoTocando != tocando
        val mudouDuracao = Math.abs(novaDuracao - duracaoMs) > 1000L
        val desvio = Math.abs(novaPosicao - posicaoMs)

        titulo = novoTitulo
        artista = novoArtista
        tocando = novoTocando
        duracaoMs = novaDuracao
        posicaoMs = novaPosicao
        if (novaArte != arteUrl) {
            arteUrl = novaArte
            baixarCapa(novaArte)
        }

        if (mudouBase || mudouDuracao) {
            atualizarSessao()
            garantirPrimeiroPlano()
        } else if (desvio > 3000L || !tocando) {
            // Só reajusta a barra de progresso (não precisa refazer a notificação).
            atualizarEstadoSessao()
        }
    }

    // Baixa a capa do álbum (fora da thread principal) e atualiza a sessão e a notificação.
    // É ela que vira o fundo do player na tela de bloqueio e na mini tela do flip.
    private fun baixarCapa(url: String) {
        if (url.isBlank()) {
            capa = null
            return
        }
        Thread {
            var bmp: Bitmap? = null
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.inputStream.use { bmp = BitmapFactory.decodeStream(it) }
                c.disconnect()
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val pronto = bmp
            if (pronto != null) {
                principal.post {
                    if (url == arteUrl && instancia === this) {
                        capa = pronto
                        atualizarSessao()
                        garantirPrimeiroPlano()
                    }
                }
            }
        }.start()
    }

    private fun atualizarSessao() {
        val s = sessao ?: return
        val md = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, titulo.ifBlank { "YouTube Music" })
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artista.ifBlank { "VLTV Play" })
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "YouTube Music")
        if (duracaoMs > 0L) md.putLong(MediaMetadata.METADATA_KEY_DURATION, duracaoMs)
        capa?.let {
            md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
            md.putBitmap(MediaMetadata.METADATA_KEY_ART, it)
            md.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, it)
        }
        s.setMetadata(md.build())
        atualizarEstadoSessao()
    }

    private fun atualizarEstadoSessao() {
        val s = sessao ?: return
        val temBarra = duracaoMs > 0L
        var acoes = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (temBarra) acoes = acoes or PlaybackState.ACTION_SEEK_TO
        s.setPlaybackState(
            PlaybackState.Builder()
                .setActions(acoes)
                .setState(
                    if (tocando) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    if (temBarra) posicaoMs else PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (tocando) 1f else 0f
                )
                .build()
        )
    }

    private fun acao(icone: Int, rotulo: String, acao: String, codigo: Int): Notification.Action {
        val pi = PendingIntent.getService(
            this, codigo,
            Intent(this, SpotifyService::class.java).setAction(acao),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icone), rotulo, pi).build()
    }

    @Suppress("DEPRECATION")
    private fun montarNotificacao(): Notification {
        val abrir = PendingIntent.getActivity(
            this, 0,
            Intent(this, SpotifyActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CANAL)
        } else {
            Notification.Builder(this)
        }

        b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(titulo.ifBlank { "YouTube Music" })
            .setContentText(artista.ifBlank { "VLTV Play" })
            .setSubText("YouTube Music")
            .setContentIntent(abrir)
            .apply { capa?.let { setLargeIcon(it) } }
            .setOngoing(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(acao(android.R.drawable.ic_media_previous, "Anterior", ACAO_VOLTAR, 1))
            .addAction(
                if (tocando) acao(android.R.drawable.ic_media_pause, "Pausar", ACAO_PLAY_PAUSE, 2)
                else acao(android.R.drawable.ic_media_play, "Tocar", ACAO_PLAY_PAUSE, 2)
            )
            .addAction(acao(android.R.drawable.ic_media_next, "Próxima", ACAO_AVANCAR, 3))

        val estilo = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        sessao?.let { estilo.setMediaSession(it.sessionToken) }
        b.setStyle(estilo)

        return b.build()
    }
}
