package com.vltv.play

import java.net.URLEncoder
import java.util.Calendar
import java.util.TimeZone

// ────────────────────────────────────────────────────────────────────────────
// VLTV Play | Placar AO VIVO automático (mesma lógica do placar.js da TV LG/Samsung).
//
// O painel só precisa de times, data e hora (Brasília). Chegou a hora do jogo, o card passa sozinho para "Ao vivo"
// (só aparece se o placar estiver ativo no painel) e, durante o jogo, o app pergunta à VPS (serviço vltv-aovivo,
// dados da ESPN) a cada ~20 s o placar e o minuto. Terminou: "Encerrado". O "ao vivo" marcado à mão no painel continua
// valendo (força "Ao vivo"), exceto se a VPS disser que o jogo já acabou. Sem resposta da VPS: usa o relógio
// (ao vivo por até 3 h) e o placar digitado no painel, como sempre foi.
//
// Este arquivo é só lógica (sem tela, sem rede): quem desenha e quem pergunta à VPS é a HomeActivity.
// ────────────────────────────────────────────────────────────────────────────
object PlacarAoVivo {

    const val URL_AOVIVO = "https://tv.vltvplay.tech/aovivo/"
    // Troque para false para voltar ao modo antigo (valem só o "ao vivo" e o placar digitados no painel).
    const val AUTOMATICO = true

    const val INTERVALO_CONSULTA_MS = 20_000L                 // de quanto em quanto tempo pergunta o placar à VPS
    private const val JANELA_ANTES_MS = 30L * 60 * 1000       // começa a consultar 30 min antes do jogo
    private const val JANELA_DEPOIS_MS = 4L * 3600 * 1000     // e para 4 h depois do início
    private const val DURACAO_JOGO_MS = 3L * 3600 * 1000      // sem resposta da VPS: pelo relógio, fica ao vivo até 3 h
    private const val ATRASO_INICIO_MS = 15L * 60 * 1000      // a VPS ainda diz "não começou" 15 min depois: Atrasado
    private const val RESPOSTA_VELHA_MS = 2L * 60 * 1000      // resposta com mais de 2 min: o minuto não é confiável

    // Relógio do servidor - relógio do aparelho (o aparelho pode estar com a hora errada).
    @Volatile var desvioRelogioMs = 0L

    data class Resp(
        val achou: Boolean,
        val estado: String,        // "pre" | "in" | "post" | "adiado"
        val minuto: String,
        val aviso: String,         // "Atrasado" | "Interrompido" | ""
        val placarCasa: Int,       // -1 = a VPS não mandou placar
        val placarFora: Int,
        val recebidoEm: Long       // System.currentTimeMillis() de quando chegou
    )

    data class Situacao(
        val vivo: Boolean,
        val rotulo: String,        // "Em breve" | "Encerrado" | "Adiado" | "Atrasado" | "Interrompido"
        val minuto: String,
        val placar: String,        // "2 × 1" ou "" (sem placar)
        val inicio: Long           // 0 = não deu para entender data/hora
    )

    fun agora(): Long = System.currentTimeMillis() + desvioRelogioMs

    private fun brasilia(): TimeZone = TimeZone.getTimeZone("GMT-03:00")   // Brasília (sem horário de verão)

    fun chave(casa: String, fora: String, inicio: Long): String =
        casa.trim().lowercase() + "|" + fora.trim().lowercase() + "|" + inicio

    fun formatarPlacar(bruto: String): String {
        val partes = bruto.trim().split(Regex("\\s*[xX×:\\-]\\s*"))
        if (partes.size != 2) return ""
        val a = partes[0].trim(); val b = partes[1].trim()
        if (a.isEmpty() || b.isEmpty() || !a.all { it.isDigit() } || !b.all { it.isDigit() }) return ""
        return "$a × $b"
    }

    // Data (06/12, 06/12/2026, 2026-12-06, hoje, amanhã; vazio = hoje) + hora (21:30 ou 21h30) de Brasília -> instante em ms.
    // 0 = não deu para entender.
    fun inicioDoJogo(date: String, time: String, agoraMs: Long = agora()): Long {
        val mh = Regex("(\\d{1,2})\\s*[:hH]\\s*(\\d{2})?").find(time) ?: return 0L
        val hh = mh.groupValues[1].toInt()
        val mm = mh.groupValues[2].ifEmpty { "0" }.toInt()
        if (hh > 23 || mm > 59) return 0L
        val d = date.trim().lowercase()
        val hoje = Calendar.getInstance(brasilia()).apply { timeInMillis = agoraMs }
        var ano = hoje.get(Calendar.YEAR)
        var mes = hoje.get(Calendar.MONTH) + 1
        var dia = hoje.get(Calendar.DAY_OF_MONTH)
        var somarDias = 0
        var semAno = false
        val iso = Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})").find(d)
        val br = Regex("(\\d{1,2})\\s*/\\s*(\\d{1,2})(?:\\s*/\\s*(\\d{2,4}))?").find(d)
        when {
            iso != null -> { ano = iso.groupValues[1].toInt(); mes = iso.groupValues[2].toInt(); dia = iso.groupValues[3].toInt() }
            br != null -> {
                dia = br.groupValues[1].toInt(); mes = br.groupValues[2].toInt()
                val a = br.groupValues[3]
                if (a.isNotEmpty()) { ano = a.toInt(); if (ano < 100) ano += 2000 } else semAno = true
            }
            d.contains("amanh") -> somarDias = 1
            d.isNotEmpty() && !d.contains("hoje") -> return 0L
        }
        if (mes !in 1..12 || dia !in 1..31) return 0L
        fun montar(a: Int): Long {
            val c = Calendar.getInstance(brasilia())
            c.clear()
            c.set(a, mes - 1, dia + somarDias, hh, mm, 0)
            return c.timeInMillis
        }
        var ms = montar(ano)
        // "02/01" visto em dezembro = janeiro do ano que vem.
        if (semAno && ms < agoraMs - 180L * 24 * 3600 * 1000) ms = montar(ano + 1)
        return ms
    }

    // Vale a pena perguntar à VPS agora? (de 30 min antes até 4 h depois do início)
    fun deveConsultar(inicio: Long, agoraMs: Long = agora()): Boolean =
        inicio != 0L && agoraMs >= inicio - JANELA_ANTES_MS && agoraMs <= inicio + JANELA_DEPOIS_MS

    fun montarUrl(casa: String, fora: String, inicio: Long): String =
        URL_AOVIVO + "?casa=" + URLEncoder.encode(casa, "UTF-8") +
            "&fora=" + URLEncoder.encode(fora, "UTF-8") + "&inicio=" + inicio

    // Estado do jogo agora, juntando o painel, o relógio e a resposta da VPS.
    fun situacao(
        isLive: Boolean, scoreDoPainel: String, date: String, time: String, resp: Resp?,
        agoraMs: Long = agora(), localMs: Long = System.currentTimeMillis()
    ): Situacao {
        val ini = inicioDoJogo(date, time, agoraMs)
        val r = if (resp != null && resp.achou) resp else null
        val velha = resp != null && (localMs - resp.recebidoEm > RESPOSTA_VELHA_MS)
        val placarPainel = formatarPlacar(scoreDoPainel)
        val placarVps = if (r != null && r.placarCasa >= 0 && r.placarFora >= 0) "${r.placarCasa} × ${r.placarFora}" else ""

        if (r != null) {
            return when {
                r.estado == "in" -> Situacao(true, "Em breve", if (velha) "" else (r.aviso.ifBlank { r.minuto }), placarVps.ifEmpty { placarPainel }, ini)
                r.estado == "post" -> Situacao(false, "Encerrado", "", placarVps.ifEmpty { placarPainel }, ini)   // vale mesmo com o "ao vivo" esquecido ligado
                r.estado == "adiado" -> Situacao(false, "Adiado", "", "", ini)
                r.aviso.isNotBlank() -> Situacao(false, r.aviso, "", placarPainel, ini)
                isLive || (ini != 0L && agoraMs >= ini && agoraMs < ini + ATRASO_INICIO_MS) ->
                    Situacao(true, "Em breve", "", placarPainel, ini)                // a hora chegou e a ESPN ainda vai marcar o início
                ini != 0L && agoraMs >= ini + ATRASO_INICIO_MS && agoraMs < ini + DURACAO_JOGO_MS ->
                    Situacao(false, "Atrasado", "", placarPainel, ini)
                else -> Situacao(false, "Em breve", "", placarPainel, ini)
            }
        }
        // Sem resposta da VPS (fora do ar, jogo que a ESPN não tem, ou ainda não perguntou): painel + relógio.
        return when {
            isLive -> Situacao(true, "Em breve", "", placarPainel, ini)
            ini != 0L && agoraMs >= ini && agoraMs < ini + DURACAO_JOGO_MS -> Situacao(true, "Em breve", "", placarPainel, ini)
            ini != 0L && agoraMs >= ini + DURACAO_JOGO_MS -> Situacao(false, "Encerrado", "", placarPainel, ini)
            else -> Situacao(false, "Em breve", "", placarPainel, ini)
        }
    }
}
