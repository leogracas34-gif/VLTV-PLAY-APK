package com.vltv.play

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import okhttp3.Request
import org.json.JSONObject
import java.util.WeakHashMap
import kotlin.concurrent.thread

/** Aplica o visual da aba "App APK" do painel (/lg/apk-config). */
object ApkVisual : Application.ActivityLifecycleCallbacks {
    private const val URL = "https://api.vltvplay.tech/lg/apk-config"
    private const val TAG_AVISO = "apk_aviso"
    private val FUNDOS = listOf("#0A0A0C", "#0B0B0C", "#000000", "#141414").map { Color.parseColor(it) }
    private val DESTAQUES = listOf("#2563EB", "#C1443B", "#E50914").map { Color.parseColor(it) }

    private var config = JSONObject()
    private var ultimaBusca = 0L
    private val ouvintes = WeakHashMap<Activity, ViewTreeObserver.OnGlobalLayoutListener>()

    fun iniciar(app: Application) {
        val salvo = app.getSharedPreferences("apk_visual", Context.MODE_PRIVATE).getString("json", "{}")
        config = runCatching { JSONObject(salvo ?: "{}") }.getOrDefault(JSONObject())
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is PlayerActivity) return
        val raiz = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (!ouvintes.containsKey(activity)) {
            // Listas carregam depois da tela abrir: reaplica quando o layout muda.
            var agendado = false
            val ouvinte = ViewTreeObserver.OnGlobalLayoutListener {
                if (!agendado) {
                    agendado = true
                    raiz.postDelayed({ agendado = false; aplicar(activity, raiz) }, 300)
                }
            }
            raiz.viewTreeObserver.addOnGlobalLayoutListener(ouvinte)
            ouvintes[activity] = ouvinte
        }
        aplicar(activity, raiz)
        buscar(activity, raiz)
    }

    private fun buscar(activity: Activity, raiz: ViewGroup) {
        val agora = System.currentTimeMillis()
        if (agora - ultimaBusca < 30_000) return
        ultimaBusca = agora
        thread {
            runCatching {
                val pedido = Request.Builder().url("$URL?_=$agora").build()
                SharedHttpClient.client.newCall(pedido).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val texto = r.body?.string() ?: return@use
                    val novo = JSONObject(texto)
                    activity.runOnUiThread {
                        config = novo
                        activity.getSharedPreferences("apk_visual", Context.MODE_PRIVATE)
                            .edit().putString("json", texto).apply()
                        if (!activity.isFinishing && !activity.isDestroyed) aplicar(activity, raiz)
                    }
                }
            }
        }
    }

    private fun cor(chave: String): Int? =
        config.optString(chave).takeIf { it.isNotBlank() }?.let { runCatching { Color.parseColor(it) }.getOrNull() }

    private fun aplicar(activity: Activity, raiz: ViewGroup) {
        if (activity.isFinishing || activity.isDestroyed) return
        percorrer(activity, raiz, cor("cor_fundo"), cor("cor_botao"))
        imagemDeFundo(activity)
        recado(activity, raiz)
    }

    private fun percorrer(activity: Activity, v: View, fundo: Int?, botao: Int?) {
        val tela = activity.resources.displayMetrics
        val grande = v.width >= tela.widthPixels * 0.9 && v.height >= tela.heightPixels * 0.6
        val bg: Drawable? = v.background
        if (fundo != null && grande && bg is ColorDrawable && bg.color in FUNDOS) v.setBackgroundColor(fundo)
        if (botao != null) {
            if (v.backgroundTintList?.defaultColor in DESTAQUES) v.backgroundTintList = ColorStateList.valueOf(botao)
            if (bg is ColorDrawable && bg.color in DESTAQUES) v.setBackgroundColor(botao)
            if (Build.VERSION.SDK_INT >= 24 && bg is GradientDrawable && bg.color?.defaultColor in DESTAQUES) {
                (bg.mutate() as GradientDrawable).setColor(botao)
            }
            if (v is TextView && v.currentTextColor in DESTAQUES) v.setTextColor(botao)
        }
        val logo = config.optString("logo_url")
        if (logo.isNotBlank() && v is ImageView && v.id == R.id.tvLogoVl && v.contentDescription != logo) {
            v.contentDescription = logo
            Glide.with(activity).load(logo).into(v)
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) percorrer(activity, v.getChildAt(i), fundo, botao)
    }

    private fun imagemDeFundo(activity: Activity) {
        val url = config.optString("fundo_url")
        val raiz = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val tela = raiz.getChildAt(0) ?: return
        if (url.isBlank() || raiz.contentDescription == url) return
        raiz.contentDescription = url
        Glide.with(activity).load(url).centerCrop()
            .into(object : CustomTarget<Drawable>(1280, 720) {
                override fun onResourceReady(r: Drawable, t: Transition<in Drawable>?) { tela.background = r }
                override fun onLoadCleared(p: Drawable?) {}
            })
    }

    private fun recado(activity: Activity, raiz: ViewGroup) {
        val texto = config.optString("aviso_texto")
        val ehTv = (activity.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
            .currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val onde = config.optString("aviso_onde", "ambos")
        val mostrar = texto.isNotBlank() && (onde == "ambos" || onde.isBlank() || (onde == "tv") == ehTv)
        var faixa = raiz.findViewWithTag<TextView>(TAG_AVISO)
        if (!mostrar) { faixa?.let { raiz.removeView(it) }; return }
        if (faixa == null) {
            faixa = TextView(activity).apply {
                tag = TAG_AVISO
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#CC000000"))
                gravity = Gravity.CENTER
                maxLines = 2
                textSize = if (ehTv) 16f else 13f
                setPadding(24, 12, 24, 12)
            }
            raiz.addView(faixa, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        }
        if (faixa.text.toString() != texto) faixa.text = texto
    }

    override fun onActivityDestroyed(activity: Activity) { ouvintes.remove(activity) }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
}
