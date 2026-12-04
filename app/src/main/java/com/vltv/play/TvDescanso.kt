package com.vltv.play

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL

/**
 * Telas que só aceitam o descanso de tela em certas condições (ex.: o player só com o vídeo PAUSADO).
 * Quem não implementa isto aceita o descanso sempre (menos as telas da lista de exclusão em [TvDescanso]).
 */
interface DescansoAware {
    fun descansoPermitido(): Boolean
}

/**
 * Descanso de tela da TV — igual ao protetor.js da LG/Samsung.
 *
 * Só liga em TV (celular não usa). Depois de 2 minutos sem mexer no controle, em QUALQUER tela do app,
 * cobre tudo com capas de filmes e séries em alta (TMDB) trocando devagar. Qualquer tecla fecha, e essa
 * primeira tecla NÃO aciona nada por baixo. Fica de fora: TV ao vivo, e o player com o vídeo tocando
 * (pausado ele aparece).
 *
 * Como funciona sem mexer em cada tela: um Application.ActivityLifecycleCallbacks troca o Window.Callback
 * de cada Activity por um "espião" que só anota a última atividade (tecla/toque) e, com o descanso aberto,
 * consome o evento que o fecha.
 */
object TvDescanso {

    private const val IDLE_MS = 120_000L          // 2 minutos parado
    private const val PRE_BUSCA_MS = 15_000L      // começa a buscar as capas antes de precisar
    private const val TROCA_MS = 9_000L           // troca de capa
    private const val FADE_MS = 1_600L
    private const val CACHE_MS = 12 * 60 * 60 * 1000L
    private const val RETENTAR_MS = 10 * 60 * 1000L
    private const val MIN_ITENS = 4
    private const val PREFS = "vltv_descanso"
    private const val IMG = "https://image.tmdb.org/t/p/w1280"

    /** Telas onde o descanso nunca aparece. */
    private val EXCLUIDAS = setOf("SplashActivity", "LiveTvActivity")

    private class Item(val titulo: String, val ano: String, val fundo: String)

    private class Tela(
        val raiz: FrameLayout,
        val a: ImageView,
        val b: ImageView,
        val titulo: TextView,
        val act: Activity
    )

    private val main = Handler(Looper.getMainLooper())
    private var itens: List<Item> = emptyList()
    private var buscando = false
    private var proximaBusca = 0L
    private var ultimaAtividade = System.currentTimeMillis()
    private var atual: WeakReference<Activity>? = null
    private var tela: Tela? = null
    private var engolirTecla = -1
    private var pos = 0
    private var vez = 0
    private var iniciado = false

    // ── liga ────────────────────────────────────────────────────────────────────────────────────
    fun iniciar(app: Application) {
        if (iniciado) return
        if (!app.isTelevisionDevice()) return     // celular: sem descanso
        iniciado = true
        carregarCache(app)

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                atual = WeakReference(activity)
                ultimaAtividade = System.currentTimeMillis()
                val w = activity.window
                val cb = w.callback
                if (cb != null && cb !is Espiao) w.callback = Espiao(cb)
            }
            override fun onActivityPaused(activity: Activity) {
                if (atual?.get() === activity) esconder(false)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        main.postDelayed(object : Runnable {
            override fun run() {
                try { verificar(app) } catch (e: Exception) { /* nunca derruba o app */ }
                main.postDelayed(this, 2_000L)
            }
        }, 2_000L)
    }

    // ── espião das teclas/toques ────────────────────────────────────────────────────────────────
    private class Espiao(private val base: Window.Callback) : Window.Callback by base {
        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            if (!deixarPassar(event)) return true
            return base.dispatchKeyEvent(event)
        }
        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            if (!deixarPassarToque(event)) return true
            return base.dispatchTouchEvent(event)
        }
        override fun dispatchGenericMotionEvent(event: MotionEvent?): Boolean {
            if (!deixarPassarToque(event)) return true
            return base.dispatchGenericMotionEvent(event)
        }
    }

    /** true = a tela recebe o evento; false = o descanso engoliu (era a tecla que o fecha). */
    private fun deixarPassar(e: KeyEvent?): Boolean {
        if (e == null) return true
        ultimaAtividade = System.currentTimeMillis()
        if (engolirTecla == e.keyCode) {
            if (e.action == KeyEvent.ACTION_UP) engolirTecla = -1
            return false
        }
        if (tela != null) {
            if (e.action == KeyEvent.ACTION_DOWN) { engolirTecla = e.keyCode; esconder(true) }
            return false
        }
        return true
    }

    private fun deixarPassarToque(e: MotionEvent?): Boolean {
        if (e == null) return true
        ultimaAtividade = System.currentTimeMillis()
        if (tela != null) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_HOVER_MOVE) esconder(true)
            return false
        }
        return true
    }

    // ── regra: quando mostrar ───────────────────────────────────────────────────────────────────
    private fun permitido(act: Activity): Boolean {
        if (act.isFinishing || act.isDestroyed) return false
        if (act.javaClass.simpleName in EXCLUIDAS) return false
        if (act is DescansoAware) return act.descansoPermitido()
        return true
    }

    private fun verificar(app: Application) {
        val act = atual?.get() ?: return
        val agora = System.currentTimeMillis()
        if (tela != null) {
            if (!permitido(act)) esconder(false)
            return
        }
        if (!permitido(act)) { ultimaAtividade = agora; return }
        val parado = agora - ultimaAtividade
        if (parado >= PRE_BUSCA_MS && itens.size < MIN_ITENS) buscar(app)
        if (parado >= IDLE_MS && itens.size >= MIN_ITENS) mostrar(act)
    }

    // ── capas (TMDB: filmes e séries em alta na semana) ─────────────────────────────────────────
    private fun carregarCache(ctx: Context) {
        try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val quando = sp.getLong("quando", 0L)
            val json = sp.getString("itens", null) ?: return
            if (System.currentTimeMillis() - quando > CACHE_MS) return
            itens = lerItens(JSONArray(json))
        } catch (e: Exception) { /* sem cache, busca de novo */ }
    }

    private fun lerItens(arr: JSONArray): List<Item> {
        val r = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val fundo = o.optString("backdrop_path", "")
            if (fundo.isBlank() || fundo == "null") continue
            val titulo = o.optString("title", "").ifBlank { o.optString("name", "") }
            val data = o.optString("release_date", "").ifBlank { o.optString("first_air_date", "") }
            r.add(Item(titulo, if (data.length >= 4) data.substring(0, 4) else "", IMG + fundo))
        }
        return r
    }

    private fun buscar(ctx: Context) {
        val chave = TmdbConfig.API_KEY
        if (buscando || chave.isBlank() || System.currentTimeMillis() < proximaBusca) return
        buscando = true
        Thread {
            var ok = false
            try {
                val url = URL("https://api.themoviedb.org/3/trending/all/week?api_key=$chave&language=${TmdbConfig.LANGUAGE}")
                val con = url.openConnection() as HttpURLConnection
                con.connectTimeout = 10_000
                con.readTimeout = 10_000
                val corpo = con.inputStream.bufferedReader().use { it.readText() }
                con.disconnect()
                val arr = JSONObject(corpo).optJSONArray("results") ?: JSONArray()
                val lista = lerItens(arr).take(20)
                if (lista.size >= MIN_ITENS) {
                    val salvar = JSONArray()
                    for (i in 0 until arr.length()) salvar.put(arr.get(i))
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString("itens", salvar.toString()).putLong("quando", System.currentTimeMillis()).apply()
                    main.post { itens = lista }
                    ok = true
                }
            } catch (e: Exception) { /* tenta de novo mais tarde */ }
            if (!ok) proximaBusca = System.currentTimeMillis() + RETENTAR_MS
            buscando = false
        }.start()
    }

    // ── a tela ──────────────────────────────────────────────────────────────────────────────────
    private fun mostrar(act: Activity) {
        if (tela != null) return
        val decor = act.window.decorView as? ViewGroup ?: return
        val d = act.resources.displayMetrics.density

        val raiz = FrameLayout(act)
        raiz.setBackgroundColor(Color.BLACK)
        raiz.alpha = 0f

        fun camada(): ImageView {
            val iv = ImageView(act)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.alpha = 0f
            raiz.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return iv
        }
        val a = camada()
        val b = camada()

        // véu escuro (mais forte embaixo, onde fica o título)
        val veu = View(act)
        veu.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#66000000"), Color.parseColor("#00000000"), Color.parseColor("#E6000000"))
        )
        raiz.addView(veu, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // marca VL no canto
        val logo = ImageView(act)
        logo.setImageResource(R.drawable.ic_logo_vl)
        val lp = FrameLayout.LayoutParams((56 * d).toInt(), (56 * d).toInt(), Gravity.TOP or Gravity.START)
        lp.setMargins((48 * d).toInt(), (36 * d).toInt(), 0, 0)
        raiz.addView(logo, lp)

        val titulo = TextView(act)
        titulo.setTextColor(Color.WHITE)
        titulo.textSize = 34f
        titulo.setShadowLayer(8f, 0f, 2f, Color.BLACK)
        titulo.typeface = android.graphics.Typeface.DEFAULT_BOLD
        val tp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START)
        tp.setMargins((64 * d).toInt(), 0, (64 * d).toInt(), (56 * d).toInt())
        raiz.addView(titulo, tp)

        decor.addView(raiz, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        raiz.animate().alpha(1f).setDuration(700L).start()

        val t = Tela(raiz, a, b, titulo, act)
        tela = t
        pos = 0
        vez = 0
        proximaCapa(t, 0)
    }

    private val trocar = Runnable { tela?.let { proximaCapa(it, 0) } }

    private fun proximaCapa(t: Tela, tentativa: Int) {
        if (tela !== t || itens.isEmpty() || tentativa > 4) return
        val item = itens[pos % itens.size]
        pos++
        val destino = if (vez == 0) t.a else t.b
        val origem = if (vez == 0) t.b else t.a
        try {
            Glide.with(t.act).load(item.fundo).into(object : CustomTarget<Drawable>() {
                override fun onResourceReady(resource: Drawable, transition: Transition<in Drawable>?) {
                    if (tela !== t) return
                    destino.setImageDrawable(resource)
                    destino.scaleX = 1f
                    destino.scaleY = 1f
                    destino.animate().alpha(1f).setDuration(FADE_MS).start()
                    destino.animate().scaleX(1.08f).scaleY(1.08f).setDuration(TROCA_MS + FADE_MS).start()
                    origem.animate().alpha(0f).setDuration(FADE_MS).start()
                    t.titulo.text = if (item.ano.isNotEmpty()) "${item.titulo}  ·  ${item.ano}" else item.titulo
                    vez = if (vez == 0) 1 else 0
                    main.removeCallbacks(trocar)
                    main.postDelayed(trocar, TROCA_MS)
                }
                override fun onLoadFailed(errorDrawable: Drawable?) {
                    if (tela === t) main.post { proximaCapa(t, tentativa + 1) }
                }
                override fun onLoadCleared(placeholder: Drawable?) {}
            })
        } catch (e: Exception) { /* activity já fechou */ }
    }

    private fun esconder(animar: Boolean) {
        val t = tela ?: return
        tela = null
        main.removeCallbacks(trocar)
        ultimaAtividade = System.currentTimeMillis()
        val remover = Runnable {
            try { (t.raiz.parent as? ViewGroup)?.removeView(t.raiz) } catch (e: Exception) { }
        }
        if (animar) t.raiz.animate().alpha(0f).setDuration(250L).withEndAction(remover).start()
        else remover.run()
    }
}
