package com.vltv.play

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.vltv.play.data.AppDatabase
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TvHomeChrome — topo e rodapé da Home da TV, iguais ao app da LG/Samsung:
 *  - topo (direita): hora/data, vencimento, perfil e engrenagem de configurações;
 *  - rodapé: "Listas" (esquerda) e "Sair" (direita).
 *
 * Só funciona nos layouts de TV (res/layout e res/layout-television), que têm os ids
 * tvBtnConfig, tvBtnPerfil, tvBtnListas e tvBtnSair. No celular (layout-port) esses
 * ids não existem e a função devolve false sem fazer nada — o celular não muda.
 */
object TvHomeChrome {

    private const val TAG_RELOGIO = "tv_home_relogio_ativo"
    private var iconeAplicado: String? = null

    /** Devolve true se o layout atual é o da TV (tem o topo/rodapé estilo LG). */
    fun layoutDeTv(activity: AppCompatActivity): Boolean =
        activity.findViewById<View>(R.id.tvBtnConfig) != null

    /** Pode ser chamada quantas vezes quiser (onResume): é idempotente. */
    fun aplicar(activity: AppCompatActivity, nomePerfil: String?, iconePerfil: String?): Boolean {
        val btnConfig = activity.findViewById<View>(R.id.tvBtnConfig) ?: return false
        val btnPerfil = activity.findViewById<View>(R.id.tvBtnPerfil)
        val btnListas = activity.findViewById<View>(R.id.tvBtnListas)
        val btnSair = activity.findViewById<View>(R.id.tvBtnSair)

        // Engrenagem: Configurações da TV (menu à esquerda, conteúdo à direita, como na LG).
        btnConfig.setOnClickListener {
            activity.startActivity(Intent(activity, SettingsTvActivity::class.java).apply {
                putExtra("PROFILE_NAME", nomePerfil)
                putExtra("PROFILE_ICON", iconePerfil)
            })
        }

        // Perfil: abre a seleção de perfis (mesmo caminho usado ao sair do perfil Infantil).
        btnPerfil?.setOnClickListener {
            activity.startActivity(Intent(activity, ProfilesActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            })
            activity.finish()
        }

        // Listas: por enquanto abre a tela de usuário/senha/servidor ("Trocar Credenciais").
        btnListas?.setOnClickListener {
            activity.startActivity(Intent(activity, SettingsActivity::class.java).apply {
                putExtra("PROFILE_NAME", nomePerfil)
                putExtra("PROFILE_ICON", iconePerfil)
            })
        }

        btnSair?.setOnClickListener { confirmarSaida(activity) }

        iniciarRelogio(activity)
        atualizarVencimento(activity)
        atualizarAvatar(activity, nomePerfil, iconePerfil)
        return true
    }

    // ── Hora e data (atualiza a cada 20 s enquanto a tela existir) ───────────────
    private fun iniciarRelogio(activity: AppCompatActivity) {
        val tv = activity.findViewById<TextView>(R.id.tvHoraHome) ?: return
        if (tv.getTag(R.id.tvHoraHome) == TAG_RELOGIO) return
        tv.setTag(R.id.tvHoraHome, TAG_RELOGIO)
        val fmt = SimpleDateFormat("EEE, d MMM  •  HH:mm", Locale("pt", "BR"))
        activity.lifecycleScope.launch {
            while (isActive) {
                tv.text = fmt.format(Date())
                delay(20_000)
            }
        }
    }

    // ── Vencimento da lista (mesmo exp_date que a LicencaHomeHelper mantém atualizado) ──
    fun atualizarVencimento(activity: AppCompatActivity) {
        val tv = activity.findViewById<TextView>(R.id.tvVencimentoHome) ?: return
        val exp = activity.getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).getString("exp_date", null)
        if (exp == null) { tv.text = "-"; return }
        val info = PlanoUtils.classificarPlano(exp)
        tv.text = when {
            info.isVitalicio -> "Sem vencimento"
            info.tempoRestante.isNotBlank() -> info.tempoRestante
            else -> info.dataFormatada
        }
    }

    // ── Avatar do perfil (mesma regra que o menu de baixo usava) ─────────────────
    private fun atualizarAvatar(activity: AppCompatActivity, nome: String?, icone: String?) {
        val img = activity.findViewById<ImageView>(R.id.ivPerfilMini) ?: return
        val bruto = icone?.takeIf { it.isNotEmpty() } ?: return
        if (bruto == iconeAplicado) return
        val valor = if (bruto.startsWith("http://") || bruto.startsWith("https://")) bruto
                    else AvatarHelper.resolver(activity, bruto, nome)
        val remoto = valor.startsWith("http://") || valor.startsWith("https://")
        val resId = if (!remoto) activity.resources.getIdentifier(valor, "drawable", activity.packageName) else 0
        val req = if (resId != 0) Glide.with(activity).asBitmap().load(resId)
                  else Glide.with(activity).asBitmap().load(valor)
        req.circleCrop()
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .into(object : CustomTarget<Bitmap>(96, 96) {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        img.setImageBitmap(resource)
                        iconeAplicado = bruto
                    }
                }
                override fun onLoadCleared(placeholder: Drawable?) {}
            })
    }

    // ── Sair: mesma limpeza completa do "Sair da Conta" das Configurações ────────
    private fun confirmarSaida(activity: AppCompatActivity) {
        AlertDialog.Builder(activity)
            .setTitle("Sair da Conta")
            .setMessage("Você será desconectado e redirecionado para a tela de login. Perfis, favoritos, downloads e histórico deste usuário serão apagados deste aparelho.")
            .setPositiveButton("Sair") { _, _ -> sairDaConta(activity) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun sairDaConta(activity: AppCompatActivity) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val db = AppDatabase.getDatabase(activity)
                val dao = db.streamDao()
                dao.deleteAllProfiles()
                dao.deleteAllDownloads()
                dao.clearLive()
                db.openHelper.writableDatabase.execSQL("DELETE FROM vod_streams")
                db.openHelper.writableDatabase.execSQL("DELETE FROM series_streams")
                db.openHelper.writableDatabase.execSQL("DELETE FROM watch_history")
            } catch (e: Exception) {
                Log.e("VLTV_TV_HOME", "Erro ao limpar dados no logout: ${e.message}")
            }
            withContext(Dispatchers.Main) {
                activity.getSharedPreferences("vltv_favoritos", Context.MODE_PRIVATE).edit().clear().apply()
                activity.getSharedPreferences("vltv_logos_cache", Context.MODE_PRIVATE).edit().clear().apply()
                activity.getSharedPreferences("vltv_text_cache", Context.MODE_PRIVATE).edit().clear().apply()
                Thread { Glide.get(activity).clearDiskCache() }.start()
                Glide.get(activity).clearMemory()
                activity.getSharedPreferences("vltv_prefs", Context.MODE_PRIVATE).edit()
                    .clear()
                    .putBoolean("logout_requested", true)
                    .commit()
                SessionManager.encerrarSessao()
                activity.startActivity(Intent(activity, LoginActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                })
                activity.finish()
            }
        }
    }
}
