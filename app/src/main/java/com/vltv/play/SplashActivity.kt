package com.vltv.play

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.os.Bundle
import android.os.Handler
import android.graphics.drawable.Drawable
import android.os.Looper
import android.util.Log
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.vltv.play.databinding.ActivitySplashBinding
import java.io.PrintWriter
import java.io.StringWriter

// ✅ NOVO: Splash própria e animada, substituindo a splash "crua" (ícone
// parado no centro) que vinha só do tema Theme.VLTVPlay.Splash.
//
// Agora ELA é o launcher de fato (ver AndroidManifest.xml — os
// activity-aliases LauncherNormal/LauncherCopa passaram a apontar pra cá em
// vez de para a LoginActivity). O tema Theme.VLTVPlay.Splash continua
// existindo e aplicado nesta Activity só para cobrir o instante de
// carregamento do processo (splash nativa do sistema, bem curta) — assim
// que esta tela desenha, ela assume e a animação de verdade começa.
//
// Fluxo: letras "V L T V" entram uma a uma (fade + sobe de baixo pra cima
// com leve "overshoot") → triângulo de play aparece com um pequeno pop →
// "PLAY" surge com o letter-spacing se abrindo → um brilho (shimmer) passa
// uma vez por cima do wordmark → tela inteira dá fade-out e abre a
// LoginActivity.
//
// ✅ CORREÇÃO (aparelhos Samsung/Motorola de entrada): em aparelhos com a
// escala de animação do sistema reduzida a 0 — o que acontece
// automaticamente quando o usuário liga "Remover animações"
// (Acessibilidade, comum em Samsung) ou modos de economia de
// bateria/performance (comum em Motorola) — o ViewPropertyAnimator pode não
// aplicar o valor final da animação corretamente, sobretudo combinado com
// OvershootInterpolator (que ultrapassa 1.0 e volta). Resultado: a view
// fica travada no estado inicial invisível (alpha = 0) e o app já segue pro
// Login, dando a impressão de que "o efeito não aparece". A correção tem
// duas camadas: (1) cada animate() agora força o estado final via
// withEndAction, e (2) garantirEstadoFinal() roda como rede de segurança
// logo antes de ir pro Login, cobrindo qualquer animação que tenha sido
// pulada por outro motivo.
class SplashActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySplashBinding
    private val handler = Handler(Looper.getMainLooper())

    // Tempo total (ms) que a splash fica na tela antes de ir pro Login.
    // Ajuste este número se quiser a animação mais rápida ou mais lenta.
    private val DURACAO_TOTAL_MS = 1800L

    override fun onCreate(savedInstanceState: Bundle?) {
        // ✅ NOVO (temporário, pra debug): captura QUALQUER crash não
        // tratado no app inteiro — não só aqui na splash — e abre a
        // CrashActivity mostrando o erro completo em vez do app simplesmente
        // fechar sem explicação. Instalado logo no início porque a
        // SplashActivity é sempre a primeira tela a abrir.
        instalarCapturadorDeCrash()

        // ✅ CORREÇÃO DO CRASH: essa chamada precisa vir ANTES do
        // super.onCreate(). É ela quem consome o tema Theme.VLTVPlay.Splash
        // (que não é AppCompat, é Theme.SplashScreen) e troca
        // automaticamente para o postSplashScreenTheme (Theme.VLTVPlay, que
        // aí sim é AppCompat) antes de qualquer setContentView() rodar. Sem
        // essa linha, o AppCompatActivity tenta montar a tela ainda com o
        // tema de splash "cru" e quebra com IllegalStateException.
        installSplashScreen()

        super.onCreate(savedInstanceState)
        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        aplicarModoImersivo()
        prepararEstadoInicial()
        animarEntrada()
        mostrarLogoDoPainel()

        handler.postDelayed({
            // ✅ Rede de segurança: garante que tudo esteja no estado
            // visível final antes de sair da tela, mesmo que alguma
            // animação individual não tenha completado corretamente.
            garantirEstadoFinal()
            irParaLogin()
        }, DURACAO_TOTAL_MS)
    }

    private fun instalarCapturadorDeCrash() {
        val handlerPadrao = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val trace = sw.toString()
                Log.e("VLTV_CRASH", trace)

                val intent = Intent(applicationContext, CrashActivity::class.java).apply {
                    putExtra("stacktrace", trace)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                }
                applicationContext.startActivity(intent)
            } catch (e: Exception) {
                Log.e("VLTV_CRASH", "Falha ao mostrar CrashActivity", e)
            }

            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(1)
        }
    }

    private fun aplicarModoImersivo() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
    }

    // Logo + nome entram juntos (fade + leve zoom), como uma abertura simples e limpa.
    // A imagem padrão e a logo do painel (quando houver) entram com a mesma animação.
    private fun imagensDaAbertura() = listOf(binding.ivSplashVltv, binding.ivSplashLogoPainel)

    // Logo escolhida no painel (aba App APK), igual à tela de carregando da LG/Samsung. Só usa se JÁ estiver guardada no
    // aparelho (a busca anterior guarda): assim a abertura nunca espera a internet. Na primeira vez após trocar a logo no
    // painel ainda aparece a imagem padrão; a partir da abertura seguinte aparece a nova. Painel sem logo / fora do período:
    // fica a imagem padrão.
    private fun mostrarLogoDoPainel() {
        val url = ApkVisual.logoDoPainel()
        if (url.isBlank()) return
        Glide.with(this)
            .load(url)
            .onlyRetrieveFromCache(true)
            .listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(e: GlideException?, model: Any?, target: Target<Drawable>?, isFirstResource: Boolean): Boolean = false
                override fun onResourceReady(resource: Drawable?, model: Any?, target: Target<Drawable>?, dataSource: DataSource?, isFirstResource: Boolean): Boolean {
                    binding.ivSplashVltv.visibility = android.view.View.INVISIBLE
                    binding.ivSplashLogoPainel.visibility = android.view.View.VISIBLE
                    return false
                }
            })
            .into(binding.ivSplashLogoPainel)
    }

    private fun prepararEstadoInicial() {
        imagensDaAbertura().forEach { it.alpha = 0f; it.scaleX = 1.06f; it.scaleY = 1.06f }
    }

    private fun animarEntrada() {
        imagensDaAbertura().forEach { animarEntradaDe(it) }
    }

    private fun animarEntradaDe(vista: android.view.View) {
        vista.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(700)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                // Força o estado final (aparelhos com a escala de animação desligada)
                vista.alpha = 1f
                vista.scaleX = 1f
                vista.scaleY = 1f
            }
            .start()
    }

    // Rede de segurança: antes de sair, a imagem tem que estar visível, mesmo se a animação foi pulada.
    private fun garantirEstadoFinal() {
        imagensDaAbertura().forEach { it.alpha = 1f; it.scaleX = 1f; it.scaleY = 1f }
    }

    // ✅ LICENÇA (igual à LG): antes de seguir para o login, confere se o aparelho
    // pode usar o app. Se já há um estado guardado que vale (teste ou ativa, visto
    // há menos de 3 dias), abre na hora e a Home confere por trás. Senão espera a
    // VPS: teste/ativa → login; vencida/bloqueada/sem conexão → tela de ativação.
    private fun irParaLogin() {
        if (LicencaManager.estadoRapido(this) != null) {
            transicionarPara(LoginActivity::class.java)
            return
        }
        lifecycleScope.launch {
            val lic = LicencaManager.verificar(this@SplashActivity)
            val bloqueia = lic.estado == "erro" || LicencaManager.precisaAtivar(this@SplashActivity, lic)
            transicionarPara(if (bloqueia) AtivacaoActivity::class.java else LoginActivity::class.java)
        }
    }

    private fun transicionarPara(destino: Class<*>) {
        binding.root.animate()
            .alpha(0f)
            .setDuration(280)
            .withEndAction {
                startActivity(Intent(this, destino))
                overridePendingTransition(0, 0)
                finish()
            }
            .start()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
