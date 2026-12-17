package com.vltv.play

import android.content.Context
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Pular abertura / pular resumo (igual ao abertura.js da LG/Samsung).
 *
 * Os pontos exatos vêm do TheIntroDB (banco comunitário aberto), pelo ID do TMDB + temporada + episódio.
 * Sem dado do episódio, devolve lista vazia e o botão simplesmente não aparece.
 * Falha de rede nunca atrapalha o episódio: buscar() nunca lança erro.
 */
object AberturaHelper {

    data class Trecho(val iniSeg: Double, val fimSeg: Double, val tipo: String)   // tipo: "intro" ou "recap"

    private const val MIN_S = 5.0
    private const val MAX_S = 300.0
    private const val VALIDADE_ACHOU_MS = 14L * 24 * 3600 * 1000   // episódio com dados: guarda 14 dias
    private const val VALIDADE_VAZIO_MS = 2L * 24 * 3600 * 1000    // sem dados: tenta de novo em 2 dias
    private const val PREFS = "vltv_abertura_cache"
    private val BASES = listOf("https://api.theintrodb.org/v4", "https://api.theintrodb.org/v3")

    private fun valido(ini: Double, fim: Double) = ini >= 0 && (fim - ini) >= MIN_S && (fim - ini) <= MAX_S

    private fun numero(o: JSONObject, a: String, b: String): Double? {
        val k = when { o.has(a) -> a; o.has(b) -> b; else -> return null }
        if (o.isNull(k)) return null
        val v = o.optDouble(k, Double.NaN)
        return if (v.isNaN()) null else v
    }

    private fun segmentos(valor: Any?, tipo: String): List<Trecho> {
        val itens = ArrayList<JSONObject>()
        when (valor) {
            is JSONArray -> for (i in 0 until valor.length()) valor.optJSONObject(i)?.let { itens.add(it) }
            is JSONObject -> itens.add(valor)
        }
        val saida = ArrayList<Trecho>()
        for (x in itens) {
            val temIni = x.has("start_ms") || x.has("startMs")
            val temFim = x.has("end_ms") || x.has("endMs")
            if (!temIni || !temFim) continue
            val fim = numero(x, "end_ms", "endMs") ?: continue   // fim nulo = vai até o fim do vídeo: não serve para pular
            val ini = numero(x, "start_ms", "startMs") ?: 0.0
            val a = ini / 1000.0
            val b = fim / 1000.0
            if (valido(a, b)) saida.add(Trecho(a, b, tipo))
        }
        return saida
    }

    private fun extrair(corpo: String): List<Trecho> {
        return try {
            val json = JSONObject(corpo)
            val raiz: JSONObject = json.optJSONObject("data") ?: json.optJSONObject("media")
                ?: json.optJSONArray("data")?.optJSONObject(0)
                ?: json.optJSONArray("media")?.optJSONObject(0)
                ?: json
            (segmentos(raiz.opt("recap"), "recap") + segmentos(raiz.opt("intro"), "intro")).sortedBy { it.iniSeg }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Lista de trechos ([] = sem dados) ou null (falha de rede: tenta de novo depois). */
    private fun consultar(tmdbId: Int, temp: Int, ep: Int): List<Trecho>? {
        for (base in BASES) {
            try {
                val url = "$base/media?tmdb_id=$tmdbId&season=$temp&episode=$ep"
                SharedHttpClient.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (r.code == 404) return emptyList()
                    if (!r.isSuccessful) return@use
                    return extrair(r.body?.string().orEmpty())
                }
            } catch (e: Exception) { /* tenta a próxima */ }
        }
        return null
    }

    private fun tmdbIdDaSerie(context: Context, nomeSerie: String): Int {
        val limpo = TituloCleaner.limparParaBusca(nomeSerie)
        if (limpo.isBlank() || TmdbConfig.API_KEY.isBlank()) return 0
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val chave = "tmdb_" + limpo.lowercase()
        val guardado = prefs.getInt(chave, 0)
        if (guardado > 0) return guardado
        return try {
            val q = URLEncoder.encode(limpo, "UTF-8")
            val url = "${TmdbConfig.BASE_URL}search/tv?api_key=${TmdbConfig.API_KEY}&query=$q&language=pt-BR"
            SharedHttpClient.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) return 0
                val id = JSONObject(r.body?.string().orEmpty()).optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0) ?: 0
                if (id > 0) prefs.edit().putInt(chave, id).apply()
                id
            }
        } catch (e: Exception) { 0 }
    }

    private fun lerCache(context: Context, chave: String): List<Trecho>? {
        return try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val c = JSONObject(prefs.getString(chave, null) ?: return null)
            val lista = ArrayList<Trecho>()
            val arr = c.getJSONArray("s")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                lista.add(Trecho(o.getDouble("i"), o.getDouble("f"), o.getString("t")))
            }
            val validade = if (lista.isNotEmpty()) VALIDADE_ACHOU_MS else VALIDADE_VAZIO_MS
            if (System.currentTimeMillis() - c.getLong("ts") < validade) lista else null
        } catch (e: Exception) { null }
    }

    private fun gravarCache(context: Context, chave: String, lista: List<Trecho>) {
        try {
            val arr = JSONArray()
            lista.forEach { arr.put(JSONObject().put("i", it.iniSeg).put("f", it.fimSeg).put("t", it.tipo)) }
            val c = JSONObject().put("s", arr).put("ts", System.currentTimeMillis())
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(chave, c.toString()).apply()
        } catch (e: Exception) { /* sem espaço */ }
    }

    /** Chamar em segundo plano (Dispatchers.IO). Nunca lança erro. */
    fun buscar(context: Context, nomeSerie: String, temporada: Int, episodio: Int): List<Trecho> {
        return try {
            if (nomeSerie.isBlank() || temporada < 0 || episodio <= 0) return emptyList()
            val tmdbId = tmdbIdDaSerie(context, nomeSerie)
            if (tmdbId <= 0) return emptyList()
            val chave = "db_${tmdbId}_${temporada}_$episodio"
            lerCache(context, chave)?.let { return it }
            val lista = consultar(tmdbId, temporada, episodio) ?: return emptyList()
            gravarCache(context, chave, lista)
            lista
        } catch (e: Exception) {
            emptyList()
        }
    }
}
