package com.vltv.play

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.vltv.play.data.AppDatabase
import com.vltv.play.data.ProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SettingsTvActivity — Configurações da TV, com a mesma estrutura da LG/Samsung:
 * menu à esquerda, conteúdo à direita. Tela SÓ da TV; o celular continua com a
 * SettingsActivity de sempre (nada dela foi alterado).
 */
class SettingsTvActivity : AppCompatActivity() {

    private data class Item(val id: String, val nome: String)

    private val itens = listOf(
        Item("info", "Informação geral"),
        Item("perfil", "Perfil"),
        Item("sono", "Temporizador para dormir"),
        Item("parental", "Controle parental"),
        Item("cache", "Limpar cache"),
        Item("recarregar", "Atualizar o aplicativo"),
        Item("sobre", "Sobre o aplicativo")
    )

    private val database by lazy { AppDatabase.getDatabase(this) }
    private lateinit var menu: LinearLayout
    private lateinit var conteudo: LinearLayout
    private lateinit var titulo: TextView
    private lateinit var scroll: ScrollView
    private val menuViews = mutableListOf<TextView>()
    private var idx = 0
    private var parentalAberto = false

    private fun Int.dp() = (this * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings_tv)
        menu = findViewById(R.id.tvSetMenu)
        conteudo = findViewById(R.id.tvSetConteudo)
        titulo = findViewById(R.id.tvSetTitulo)
        scroll = findViewById(R.id.tvSetScroll)

        itens.forEachIndexed { i, item ->
            val tv = TextView(this).apply {
                text = item.nome
                textSize = 16f
                setTextColor(Color.parseColor("#F5F5F7"))
                setPadding(16.dp(), 12.dp(), 16.dp(), 12.dp())
                isFocusable = true
                isClickable = true
                background = AppCompatResources.getDrawable(this@SettingsTvActivity, R.drawable.bg_tv_menu_item)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 4.dp() }
                setOnFocusChangeListener { _, tem -> if (tem) selecionar(i) }
                setOnClickListener { aoOk(i) }
                setOnKeyListener { _, keyCode, ev ->
                    if (ev.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) focarConteudo() else false
                }
            }
            menu.addView(tv)
            menuViews.add(tv)
        }

        scroll.setOnKeyListener { _, keyCode, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                menuViews[idx].requestFocus(); true
            } else false
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val foco = currentFocus
                if (foco != null && menuViews.none { it === foco }) {
                    menuViews[idx].requestFocus()
                } else {
                    finish()
                }
            }
        })

        menuViews[0].requestFocus()
        selecionar(0)
    }

    // ── Navegação ────────────────────────────────────────────────────────────
    private fun selecionar(i: Int) {
        idx = i
        parentalAberto = false
        menuViews.forEachIndexed { j, v -> v.isActivated = (j == i) }
        desenhar()
    }

    private fun aoOk(i: Int) {
        when (itens[i].id) {
            "parental" -> if (!parentalAberto) pedirPinParaAbrir() else focarConteudo()
            "cache" -> limparCache()
            "recarregar" -> atualizarAplicativo()
            else -> focarConteudo()
        }
    }

    private fun focarConteudo(): Boolean {
        for (k in 0 until conteudo.childCount) {
            val c = conteudo.getChildAt(k)
            if (c.isFocusable) return c.requestFocus()
        }
        // Sem linhas de opção (Informação geral, Sobre): o foco vai para a rolagem.
        scroll.isFocusable = true
        return scroll.requestFocus()
    }

    private fun voltarAoMenu() { menuViews[idx].requestFocus() }

    private fun redesenharComFoco(indiceLinha: Int) {
        desenhar()
        conteudo.getChildAt(indiceLinha)?.requestFocus()
    }

    // ── Peças de tela ────────────────────────────────────────────────────────
    private fun linhaInfo(rotulo: String, valor: String, cor: String = "#FFFFFF") {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
        }
        l.addView(TextView(this).apply {
            text = rotulo; textSize = 15f; setTextColor(Color.parseColor("#C9C9D0"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 16.dp() }
        })
        l.addView(TextView(this).apply {
            text = valor; textSize = 15f; setTextColor(Color.parseColor(cor)); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.END
        })
        conteudo.addView(l, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun linhaOpcao(rotulo: String, valor: String, aoOk: () -> Unit): View {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp(), 12.dp(), 12.dp(), 12.dp())
            isFocusable = true
            isClickable = true
            background = AppCompatResources.getDrawable(this@SettingsTvActivity, R.drawable.bg_tv_row)
            setOnClickListener { aoOk() }
            setOnKeyListener { _, keyCode, ev ->
                if (ev.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) { voltarAoMenu(); true } else false
            }
        }
        l.addView(TextView(this).apply {
            text = rotulo; textSize = 16f; setTextColor(Color.parseColor("#F5F5F7"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 16.dp() }
        })
        l.addView(TextView(this).apply {
            text = valor; textSize = 16f; setTextColor(Color.parseColor("#5BE3A4")); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.END
        })
        conteudo.addView(l, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 4.dp() })
        return l
    }

    private fun texto(t: String) {
        conteudo.addView(TextView(this).apply {
            text = t; textSize = 13.5f; setTextColor(Color.parseColor("#9C9CA8")); setLineSpacing(0f, 1.3f)
            setPadding(12.dp(), 14.dp(), 12.dp(), 0)
        })
    }

    // ── Conteúdo da direita ──────────────────────────────────────────────────
    private fun desenhar() {
        val item = itens[idx]
        titulo.text = item.nome
        conteudo.removeAllViews()
        scroll.isFocusable = false
        scroll.scrollTo(0, 0)
        when (item.id) {
            "info" -> desenharInfo()
            "perfil" -> desenharPerfil()
            "sono" -> desenharSono()
            "parental" -> desenharParental()
            "cache" -> desenharCache()
            "recarregar" -> desenharAtualizar()
            else -> desenharSobre()
        }
    }

    private fun versaoApp(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    private fun aparelho(): String = ((Build.MANUFACTURER ?: "") + " " + (Build.MODEL ?: "")).trim()

    private fun corLicenca(): String {
        val r = LicencaManager.resumo(this)
        return r.corHex
    }

    private fun desenharInfo() {
        val prefs = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
        val exp = prefs.getString("exp_date", null)
        if (exp != null) {
            val p = PlanoUtils.classificarPlano(exp)
            val ativo = !p.isExpirado
            linhaInfo("Canais, filmes e séries", if (ativo) "Ativo" else "Expirado", if (ativo) "#5BE3A4" else "#FF6B6B")
            if (p.isVitalicio) {
                linhaInfo("Plano de canais, filmes e séries vence em", "Sem vencimento")
            } else {
                val dias = if (p.diasRestantes >= 0) " (${p.diasRestantes} ${if (p.diasRestantes == 1L) "dia" else "dias"})" else ""
                linhaInfo("Plano de canais, filmes e séries vence em", p.dataFormatada + dias)
            }
        } else {
            linhaInfo("Canais, filmes e séries", "Ativo", "#5BE3A4")
        }
        if (LicencaManager.ehParceiro(this)) linhaInfo("Parceiro", LicencaManager.parceiroAtual(this))
        val usuario = prefs.getString("username", "").orEmpty()
        if (usuario.isNotBlank()) linhaInfo("Usuário", usuario)
        linhaInfo("Versão do produto", versaoApp())
        linhaInfo("Idioma", "Português (Brasil)")
        val tmdbOk = TmdbConfig.API_KEY.isNotBlank()
        linhaInfo("Títulos e sinopses (TMDB)", if (tmdbOk) "Conectado" else "Sem chave", if (tmdbOk) "#5BE3A4" else "#FF6B6B")
        linhaInfo("Aparelho", aparelho())
        val r = LicencaManager.resumo(this)
        if (r.codigo.isNotBlank()) linhaInfo("Código da TV (ativação)", r.codigo)
        linhaInfo("Licença do aplicativo", LicencaManager.textoCurto(this), r.corHex)
    }

    private fun desenharPerfil() {
        texto("Carregando...")
        lifecycleScope.launch(Dispatchers.IO) {
            val perfis = try { database.streamDao().getAllProfiles() } catch (e: Exception) { emptyList() }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed || itens[idx].id != "perfil") return@withContext
                conteudo.removeAllViews()
                val atual = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).getString("last_profile_name", "")
                perfis.forEach { p ->
                    linhaOpcao(p.name, if (p.name == atual) "✓" else "") { trocarPerfil(p) }
                }
                linhaOpcao("Gerenciar perfis", "›") {
                    startActivity(Intent(this@SettingsTvActivity, ProfilesActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    })
                    finish()
                }
                texto("Escolha o perfil que vai assistir. OK troca de perfil na hora.")
            }
        }
    }

    private fun trocarPerfil(perfil: ProfileEntity) {
        getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).edit()
            .putString("last_profile_name", perfil.name)
            .putString("last_profile_icon", perfil.imageUrl ?: "")
            .apply()
        SessionManager.marcarSessaoAtiva()
        toast("Perfil alterado para ${perfil.name}")
        val destino = if (perfil.isKids) KidsActivity::class.java else HomeActivity::class.java
        startActivity(Intent(this, destino).apply {
            putExtra("PROFILE_NAME", perfil.name)
            putExtra("PROFILE_ICON", perfil.imageUrl ?: "")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        finish()
    }

    private fun rotuloTempo(min: Int): String = when {
        min == 0 -> "Desligado"
        min < 60 -> "$min minutos"
        min == 60 -> "1 hora"
        min % 60 == 0 -> "${min / 60} horas"
        else -> "${min / 60} hora e ${min % 60} minutos"
    }

    private fun desenharSono() {
        val atual = SonoTimer.minutos
        SonoTimer.OPCOES.forEachIndexed { i, m ->
            linhaOpcao(rotuloTempo(m), if (m == atual) "✓" else "") {
                SonoTimer.definir(application, m)
                redesenharComFoco(i)
            }
        }
        if (atual > 0) {
            texto("O aplicativo fecha às ${SonoTimer.horaFim()}. Um minuto antes aparece um aviso. Se você escolher continuar assistindo, o temporizador desliga.")
        } else {
            texto("Escolha em quanto tempo o aplicativo deve fechar sozinho. A imagem para e o aplicativo fecha no fim do tempo.")
        }
    }

    // ── Controle parental (mesma regra do celular: ParentalControlManager) ───
    private fun desenharParental() {
        if (!parentalAberto) {
            texto("Bloqueia canais, filmes e séries adultos (+18) com uma senha de 4 dígitos. A senha padrão é 0000: crie a sua e escolha uma pergunta secreta para recuperar. Pressione OK para abrir.")
            return
        }
        val ligado = ParentalControlManager.isEnabled(this)
        linhaOpcao("Bloqueio de conteúdo adulto", if (ligado) "Ligado" else "Desligado") {
            ParentalControlManager.setEnabled(this, !ligado)
            redesenharComFoco(0)
        }
        linhaInfo("Conteúdo bloqueado", "Adulto (+18)")
        linhaOpcao("Senha", if (ParentalControlManager.hasCustomPin(this)) "Personalizada" else "Padrão (0000)") {
            pedirNovaSenha { redesenharComFoco(2) }
        }
        linhaOpcao("Pergunta secreta", if (ParentalControlManager.hasSecretQuestion(this)) "Definida" else "Não definida") {
            definirPerguntaSecreta { redesenharComFoco(3) }
        }
    }

    private fun campoNumerico(dica: String): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        filters = arrayOf(InputFilter.LengthFilter(4))
        hint = dica
    }

    private fun comMargem(vararg views: View): FrameLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        views.forEach { col.addView(it) }
        return FrameLayout(this).apply { setPadding(24.dp(), 8.dp(), 24.dp(), 0); addView(col) }
    }

    private fun pedirPinParaAbrir() {
        val campo = campoNumerico("Senha")
        val b = AlertDialog.Builder(this)
            .setTitle("Controle parental")
            .setMessage("Digite a senha para abrir.")
            .setView(comMargem(campo))
            .setPositiveButton("OK") { _, _ ->
                if (ParentalControlManager.verifyPin(this, campo.text.toString())) {
                    parentalAberto = true
                    desenhar()
                    focarConteudo()
                } else toast("Senha incorreta")
            }
            .setNegativeButton("Cancelar", null)
        if (ParentalControlManager.hasSecretQuestion(this)) {
            b.setNeutralButton("Esqueci a senha") { _, _ -> recuperarSenha() }
        }
        b.show()
    }

    private fun recuperarSenha() {
        val pergunta = ParentalControlManager.getSecretQuestion(this).orEmpty()
        val campo = EditText(this).apply { hint = "Resposta" }
        AlertDialog.Builder(this)
            .setTitle("Recuperar senha")
            .setMessage(pergunta)
            .setView(comMargem(campo))
            .setPositiveButton("OK") { _, _ ->
                if (ParentalControlManager.verifySecretAnswer(this, campo.text.toString())) {
                    pedirNovaSenha {
                        parentalAberto = true
                        desenhar()
                        focarConteudo()
                    }
                } else toast("Resposta incorreta")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun pedirNovaSenha(aoConcluir: () -> Unit) {
        val nova = campoNumerico("Nova senha (4 dígitos)")
        val confirma = campoNumerico("Repita a nova senha")
        AlertDialog.Builder(this)
            .setTitle("Nova senha")
            .setView(comMargem(nova, confirma))
            .setPositiveButton("Salvar") { _, _ ->
                val a = nova.text.toString()
                if (a.length != 4) toast("A senha precisa ter 4 dígitos")
                else if (a != confirma.text.toString()) toast("As senhas não são iguais")
                else {
                    ParentalControlManager.setPin(this, a)
                    toast("Senha alterada")
                    aoConcluir()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun definirPerguntaSecreta(aoConcluir: () -> Unit) {
        val pergunta = EditText(this).apply { hint = "Pergunta (ex.: nome do primeiro pet)" }
        val resposta = EditText(this).apply { hint = "Resposta" }
        AlertDialog.Builder(this)
            .setTitle("Pergunta secreta")
            .setView(comMargem(pergunta, resposta))
            .setPositiveButton("Salvar") { _, _ ->
                val p = pergunta.text.toString().trim()
                val r = resposta.text.toString().trim()
                if (p.isEmpty() || r.isEmpty()) toast("Preencha a pergunta e a resposta")
                else {
                    ParentalControlManager.setSecretQuestion(this, p, r)
                    toast("Pergunta secreta salva")
                    aoConcluir()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ── Limpar cache / Atualizar ─────────────────────────────────────────────
    private fun desenharCache() {
        linhaInfo("O que será apagado", "Imagens, logos e textos guardados")
        linhaInfo("O que continua salvo", "Login, favoritos e \"continuar assistindo\"")
        texto("Use quando algo estiver desatualizado ou lento. Pressione OK para limpar.")
    }

    private fun limparCache() {
        Thread { Glide.get(applicationContext).clearDiskCache() }.start()
        Glide.get(this).clearMemory()
        getSharedPreferences("vltv_logos_cache", Context.MODE_PRIVATE).edit().clear().apply()
        getSharedPreferences("vltv_text_cache", Context.MODE_PRIVATE).edit().clear().apply()
        toast("Cache limpo")
    }

    private fun desenharAtualizar() {
        linhaInfo("Versão instalada", versaoApp())
        linhaInfo("Licença do aplicativo", LicencaManager.textoCurto(this), corLicenca())
        linhaInfo("Seu login e seus favoritos", "Continuam salvos", "#5BE3A4")
        texto("Reinicia o aplicativo e carrega tudo de novo (lista, categorias e licença). Novas versões do aplicativo chegam pela loja de aplicativos da TV. Pressione OK para atualizar.")
    }

    private fun atualizarAplicativo() {
        toast("Atualizando...")
        ContentRepository.recarregar(applicationContext)
        val prefs = getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE)
        startActivity(Intent(this, HomeActivity::class.java).apply {
            putExtra("PROFILE_NAME", prefs.getString("last_profile_name", null))
            putExtra("PROFILE_ICON", prefs.getString("last_profile_icon", null))
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        finish()
    }

    // ── Sobre ────────────────────────────────────────────────────────────────
    private fun desenharSobre() {
        val r = LicencaManager.resumo(this)
        linhaInfo("Aplicativo", "VLTV Play")
        linhaInfo("Tipo", "Reprodutor de mídia")
        linhaInfo("Versão", versaoApp())
        if (r.codigo.isNotBlank()) linhaInfo("Código da TV", r.codigo)
        linhaInfo("Licença", LicencaManager.textoCurto(this), r.corHex)
        linhaInfo("Aparelho", aparelho())
        linhaInfo("Suporte", "leandro_gracas@yahoo.com.br")
        linhaInfo("WhatsApp", "+55 31 99849-1711")
        linhaInfo("Política de privacidade", "https://vltvplay.tech/privacidade/")
        texto("O VLTV Play é apenas um reprodutor de mídia. Ele não vende, não comercializa e não oferece canais, filmes, séries ou listas, e em hipótese alguma pratica ou incentiva pirataria. Para usar o aplicativo, você precisa ter um serviço contratado por conta própria com um provedor da sua preferência. O aplicativo apenas reproduz esse conteúdo.")
    }
}
