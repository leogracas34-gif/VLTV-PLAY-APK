package com.vltv.play

import android.graphics.drawable.Drawable
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * CapaVps — capas reduzidas pela VPS (o mesmo serviço "vltv-capas" que a LG/Samsung já usa).
 *
 * A VPS baixa a capa original uma vez, reduz para 280 px de largura, guarda e entrega
 * para todos os aparelhos. Resultado: a imagem é bem menor e a grade carrega mais rápido.
 *
 *   https://tv.vltvplay.tech/capa/?u=<endereço original da capa>
 *
 * Regras (as mesmas da LG):
 *  - se a miniatura falhar, o app busca a capa no endereço original;
 *  - depois de 6 falhas seguidas (VPS fora do ar), por 5 minutos vai direto no original.
 *
 * Uso: troque  `.load(url)`  por  `.loadCapa(url)`  SÓ para capas de filmes/séries
 * (pôsteres em grade). Fundos grandes, logos e avatares continuam com `.load(...)`.
 */
object CapaVps {
    const val BASE = "https://tv.vltvplay.tech/capa/"
    private const val FALHAS_PARA_PAUSAR = 6
    private const val PAUSA_MS = 5 * 60 * 1000L

    private val falhasSeguidas = AtomicInteger(0)
    @Volatile private var pausadoAte = 0L

    /** Endereço da miniatura, ou o próprio endereço quando não dá para usar a VPS. */
    fun url(original: String?): String? {
        if (original.isNullOrBlank()) return original
        val http = original.startsWith("http://", ignoreCase = true) ||
                   original.startsWith("https://", ignoreCase = true)
        if (!http || original.startsWith(BASE)) return original
        if (System.currentTimeMillis() < pausadoAte) return original
        return BASE + "?u=" + URLEncoder.encode(original, "UTF-8").replace("+", "%20")
    }

    internal fun deuCerto() { falhasSeguidas.set(0) }

    internal fun deuErrado() {
        if (falhasSeguidas.incrementAndGet() >= FALHAS_PARA_PAUSAR) {
            falhasSeguidas.set(0)
            pausadoAte = System.currentTimeMillis() + PAUSA_MS
        }
    }
}

/** Carrega a capa pela miniatura da VPS; se falhar, carrega a original. */
@Suppress("UNCHECKED_CAST")
fun <T> RequestBuilder<T>.loadCapa(original: String?): RequestBuilder<T> {
    val miniatura = CapaVps.url(original)
    if (miniatura == null || miniatura == original) return load(original)
    val reserva = clone().load(original)
    val ouvinte = object : RequestListener<Any> {
        override fun onLoadFailed(
            e: GlideException?, model: Any?, target: Target<Any>?, isFirstResource: Boolean
        ): Boolean {
            CapaVps.deuErrado()
            return false
        }

        override fun onResourceReady(
            resource: Any?, model: Any?, target: Target<Any>?, dataSource: DataSource?, isFirstResource: Boolean
        ): Boolean {
            CapaVps.deuCerto()
            return false
        }
    } as RequestListener<T>
    return load(miniatura).listener(ouvinte).error(reserva)
}

fun RequestManager.loadCapa(original: String?): RequestBuilder<Drawable> =
    asDrawable().loadCapa(original)
