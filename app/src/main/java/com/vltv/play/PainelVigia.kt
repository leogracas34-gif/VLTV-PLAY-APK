package com.vltv.play

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import com.vltv.play.data.AppDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PainelVigia — troca de lâmina (painel) em tempo real no Android (celular, TV e TV Box).
 *
 * Mesma lógica do painel.js da LG/Samsung (1.5.3). Quando o cliente é migrado de um painel
 * para outro (mesmo login e senha), a VPS (gateway) já passa a atender pelo painel novo na hora.
 * O que faltava no app: perceber a troca. Os IDs de canais, filmes e séries mudam de um painel
 * para o outro, então a lista guardada no aparelho (Room) vale só para o painel antigo.
 *
 * Como funciona:
 *  - Pergunta ao gateway "em qual painel este login está?" (player_api.php?action=vltv_painel).
 *  - Se a resposta for diferente do painel guardado: guarda o novo, apaga canais, filmes, séries,
 *    categorias e guia do painel antigo e baixa tudo de novo, sozinho, sem o cliente fazer nada.
 *  - Só roda com o app aberto (em primeiro plano), nunca em segundo plano.
 *
 * Quando confere:
 *  - Ao abrir cada tela (no máximo 1 vez a cada 2 s).
 *  - A cada 5 s com o app aberto; a cada 3 s enquanto está numa tela de vídeo (filme, série, canal).
 *  - aoFalhaDeVideo(): pode ser chamado quando um canal/filme der erro (confere em até 1 s, e o
 *    gateway confere o painel do cliente na mesma hora, sem esperar).
 *
 * Não mexe em: perfis, favoritos, histórico de assistir e downloads.
 * Só vale para a conta VLTV Play (modo "usuario", que passa pelo gateway). Xtream e parceiro
 * falam direto com o servidor escolhido e não têm troca de lâmina.
 */
object PainelVigia {

    private const val INTERVALO_MS = 5_000L           // conferência de rotina com o app aberto (era 30 s)
    private const val INTERVALO_VIDEO_MS = 3_000L     // idem, enquanto está numa tela de vídeo (era 10 s)
    private const val BATIDA_MS = 1_000L               // de quanto em quanto tempo o vigia olha o relógio
    private const val MINIMO_ROTINA_MS = 2_000L       // intervalo mínimo entre conferências (troca de tela)
    private const val MINIMO_FALHA_MS = 1_000L        // intervalo mínimo quando um canal/filme falha
    private const val MINIMO_ENTRE_TROCAS_MS = 60_000L // nunca refaz a lista duas vezes em seguida

    // Telas em que ainda não há lista aberta (ou que estão preparando a entrada): não conferem.
    private val TELAS_SEM_VIGIA = setOf(
        "SplashActivity", "LoginActivity", "ProfilesActivity", "AtivacaoActivity", "CrashActivity"
    )

    // Telas de vídeo: conferem com mais frequência.
    private val TELAS_DE_VIDEO = setOf("PlayerActivity", "LiveTvActivity")

    private val escopo = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var registrado = false
    private var iniciadas = 0
    private var app: Application? = null
    private var telaAtual: WeakReference<Activity>? = null

    private val ocupado = AtomicBoolean(false)

    // Telas que precisam refazer a lista na hora quando o login é migrado (canais, filmes e séries).
    private val ouvintesTroca = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Registra um aviso (Main thread) para quando o login migrar de painel. Devolve a função que remove o aviso: chame no onDestroy(). */
    fun registrarOuvinteTroca(callback: () -> Unit): () -> Unit {
        ouvintesTroca.add(callback)
        return { ouvintesTroca.remove(callback) }
    }

    private fun avisarTroca() {
        ouvintesTroca.forEach { try { it() } catch (e: Exception) { e.printStackTrace() } }
    }
    @Volatile private var ultimaConferencia = 0L
    @Volatile private var ultimaTroca = 0L

    /** Liga o vigia. Chamado uma vez, no VLTVApplication.onCreate(). É seguro chamar de novo. */
    fun iniciar(application: Application) {
        if (registrado) return
        registrado = true
        app = application
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                iniciadas++
                telaAtual = WeakReference(activity)
                rodar()
                conferir(false)   // abriu uma tela (ou voltou para o app): confere já
            }

            override fun onActivityResumed(activity: Activity) {
                telaAtual = WeakReference(activity)
                conferir(false)   // voltou para o app (ex.: depois de migrar no painel): confere já
            }

            override fun onActivityStopped(activity: Activity) {
                iniciadas = (iniciadas - 1).coerceAtLeast(0)
                if (iniciadas == 0) { job?.cancel(); job = null }   // app em segundo plano: para de conferir
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** Um canal, filme ou série acabou de dar erro: confere o painel do cliente agora. */
    fun aoFalhaDeVideo() {
        conferir(true)
    }

    private fun rodar() {
        if (job?.isActive == true) return
        job = escopo.launch {
            while (isActive) {
                delay(BATIDA_MS)
                conferir(false, if (emTelaDeVideo()) INTERVALO_VIDEO_MS else INTERVALO_MS)
            }
        }
    }

    private fun nomeDaTela(): String = telaAtual?.get()?.javaClass?.simpleName ?: ""

    private fun emTelaDeVideo(): Boolean = nomeDaTela() in TELAS_DE_VIDEO

    private fun conferir(falha: Boolean, minimoMs: Long = if (falha) MINIMO_FALHA_MS else MINIMO_ROTINA_MS) {
        val a = app ?: return
        if (nomeDaTela() in TELAS_SEM_VIGIA) return
        val agora = SystemClock.elapsedRealtime()
        if (agora - ultimaConferencia < minimoMs) return
        if (!ocupado.compareAndSet(false, true)) return
        ultimaConferencia = agora
        escopo.launch {
            try {
                executar(a, falha)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                ocupado.set(false)
            }
        }
    }

    private suspend fun executar(a: Application, falha: Boolean) {
        val prefs = a.getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
        val user = prefs.getString("username", "") ?: ""
        val pass = prefs.getString("password", "") ?: ""
        if (user.isBlank() || pass.isBlank() || prefs.getBoolean("logout_requested", false)) return
        if (XtreamApi.modoLogin(a) != XtreamApi.MODO_USUARIO) return

        val salvo = XtreamApi.painelSalvo(a)
        val novo = withContext(Dispatchers.IO) { perguntarPainel(user, pass, falha) } ?: return

        // Enquanto esperava a resposta, a conta pode ter mudado (sair, trocar de login): não faz nada.
        val agoraUser = a.getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).getString("username", "") ?: ""
        if (agoraUser != user) return
        if (XtreamApi.painelSalvo(a) != salvo) return

        if (salvo.isBlank()) {   // ainda não sabia o painel deste login: só aprende, não apaga nada
            XtreamApi.salvarPainel(a, novo)
            return
        }
        if (novo == salvo) return
        if (novo == "parceiro") return   // login ligado a código de parceiro: a VPS não tem "lâmina", não é migração
        trocar(a, user, novo)
    }

    /** Pergunta ao gateway em qual painel o login está agora. Devolve o código do painel, ou null se não souber. */
    private fun perguntarPainel(user: String, pass: String, falha: Boolean): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = XtreamApi.GATEWAY_BASE + "player_api.php?username=" + URLEncoder.encode(user, "UTF-8") +
                "&password=" + URLEncoder.encode(pass, "UTF-8") +
                "&action=vltv_painel" + (if (falha) "&falha=1" else "")
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 15_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "VLTV-Play-Android")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != 200) return null
            val corpo = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val j = JSONObject(corpo)
            if (!j.optBoolean("ok", false)) return null
            j.optString("painel", "").trim().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null   // sem rede ou gateway antigo (sem esta ação): ignora e tenta de novo na próxima
        } finally {
            conn?.disconnect()
        }
    }

    /** O cliente foi migrado para outro painel: guarda o novo, apaga o que era do antigo e baixa tudo de novo. */
    private suspend fun trocar(a: Application, user: String, novo: String) {
        val agora = SystemClock.elapsedRealtime()
        if (ultimaTroca != 0L && agora - ultimaTroca < MINIMO_ENTRE_TROCAS_MS) return
        ultimaTroca = agora

        // O painel novo precisa estar guardado ANTES da sincronização (o backend recebe "painel:ID").
        XtreamApi.salvarPainel(a, novo)
        try { Toast.makeText(a, "Atualizando a sua lista...", Toast.LENGTH_LONG).show() } catch (e: Exception) { /* sem aviso */ }

        withContext(Dispatchers.IO) {
            SyncManager.pararSyncPeriodica()   // uma sincronização do painel antigo não pode gravar depois da limpeza
            apagarCatalogoAntigo(a, user)
        }
        ContentRepository.limpar()        // nenhuma tela lê lista do painel antigo da memória
        ContentRepository.recarregar(a)   // a memória passa a refletir o banco já vazio
        avisarTroca()                     // canais ao vivo, filmes e séries refazem a lista agora, sem esperar a sincronização
        SyncManager.forcarResincronizacao(a) {
            ContentRepository.recarregar(a)
            SyncManager.iniciarSyncPeriodica(a)
        }
    }

    // Tudo que é ligado ao número (ID) dos canais, filmes e séries: no outro painel os números podem ser outros.
    // Perfis, favoritos, histórico de assistir e downloads ficam como estão.
    private fun apagarCatalogoAntigo(a: Application, user: String) {
        try {
            val bd = AppDatabase.getDatabase(a).openHelper.writableDatabase
            listOf("live_streams", "vod_streams", "series_streams", "categories", "epg_cache").forEach { tabela ->
                try { bd.execSQL("DELETE FROM $tabela") } catch (e: Exception) { e.printStackTrace() }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        // Sem isto a sincronização acharia que o catálogo local ainda está completo e recente.
        a.getSharedPreferences("vltv_sync_state", Context.MODE_PRIVATE)
            .edit().remove("ultima_sync_completa_" + user).commit()
    }
}
