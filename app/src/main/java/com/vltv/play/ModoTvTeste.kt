package com.vltv.play

import android.content.Context
import java.security.MessageDigest

/**
 * Modo de teste: faz o celular fingir que é uma TV (layouts de layout-television,
 * paisagem automática, foco de D-pad, sem bottom nav etc.).
 *
 * Liga/desliga em Configurações: 5 toques seguidos em "Versão". Para LIGAR pede uma
 * senha (só o dono sabe); para DESLIGAR não pede nada. Ao trocar, o app fecha sozinho
 * — é só abrir de novo. Fica salvo até você desligar do mesmo jeito.
 *
 * Quando está ligado, o app mostra "MODO TV DE TESTE ATIVO" ao abrir.
 */
object ModoTvTeste {

    private const val PREFS = "vltv_dev"
    private const val KEY = "modo_tv_teste"

    // A senha NÃO fica escrita no código: só o hash dela (SHA-256).
    private const val SAL = "vltv_tv_teste:"
    private const val SENHA_HASH = "5fbbc17fa8a4536e7f79482cb04c23f5ba877c10a6421b20122611b73e5dc72f"

    @Volatile
    private var cache: Boolean? = null

    fun ativo(context: Context): Boolean {
        cache?.let { return it }
        val valor = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)
        cache = valor
        return valor
    }

    fun definir(context: Context, ligado: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY, ligado)
            .commit()
        cache = ligado
    }

    fun senhaCorreta(digitada: String): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest((SAL + digitada.trim()).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return hash == SENHA_HASH
    }
}
