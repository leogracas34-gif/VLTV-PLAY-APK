package com.vltv.play

/**
 * Nome de categoria em escrita normal — igual ao app da LG/Samsung (i18n.js › escritaNormal).
 *
 * O painel manda os nomes TODOS EM CAIXA ALTA ("FILMES | LANÇAMENTO", "TELECINE ACTION"). Na tela viram
 * "Filmes | Lançamento" e "Telecine Action": primeira letra maiúscula, o resto minúscula. Siglas (HD, TV, HBO...)
 * e números (4K, 24H) continuam em maiúscula, e ligações (de, da, e...) ficam minúsculas, menos no começo.
 * Nome que já vem misturado (maiúsculas e minúsculas) é respeitado como está.
 *
 * Só muda o que aparece na tela; o nome original continua o mesmo para filtros e buscas.
 */
object NomeCategoria {

    private val SIGLAS = setOf(
        "hd", "fhd", "uhd", "tv", "dc", "hbo", "nba", "nfl", "ufc", "wwe", "vod", "br", "eua", "usa", "uk",
        "cnn", "espn", "sbt", "bbc", "rj", "sp", "mtv", "tnt", "amc", "axn", "fx", "ii", "iii", "iv"
    )
    private val LIGACOES = setOf(
        "de", "da", "do", "das", "dos", "e", "em", "a", "o", "as", "os", "para", "com", "por", "no", "na", "nos", "nas", "ou"
    )
    private val PALAVRA = Regex("[a-z0-9\\u00e0-\\u00ff]+")
    private val cache = HashMap<String, String>()

    fun escritaNormal(texto: String?): String {
        if (texto == null) return ""
        if (texto.isEmpty() || texto.length > 200) return texto
        cache[texto]?.let { return it }
        val r = converter(texto)
        if (cache.size < 2000) cache[texto] = r
        return r
    }

    private fun converter(texto: String): String {
        // já misturado, ou sem letras: não mexe
        if (texto != texto.uppercase() || texto == texto.lowercase()) return texto
        val baixo = texto.lowercase()
        var primeira = true
        return PALAVRA.replace(baixo) { m ->
            val w = m.value
            val eprimeira = primeira
            primeira = false
            val pos = m.range.first
            when {
                w.any { it.isDigit() } || w in SIGLAS -> w.uppercase()              // 4K, 24H, HD, TV...
                w.length == 1 && vizinhoTemE(baixo, pos, w.length) -> w.uppercase()  // A&E
                !eprimeira && w in LIGACOES -> w                                     // de, da, e...
                else -> w.substring(0, 1).uppercase() + w.substring(1)
            }
        }
    }

    private fun vizinhoTemE(tudo: String, pos: Int, tam: Int): Boolean {
        val antes = if (pos > 0) tudo[pos - 1] else ' '
        val depois = if (pos + tam < tudo.length) tudo[pos + tam] else ' '
        return antes == '&' || depois == '&'
    }
}
