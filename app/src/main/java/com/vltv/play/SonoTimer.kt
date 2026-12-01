package com.vltv.play

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SonoTimer — "Temporizador para dormir" (igual ao da LG/Samsung).
 *
 * Escolhendo um tempo nas Configurações da TV, o aplicativo fecha sozinho quando ele acaba.
 * Um minuto antes aparece um aviso; se a pessoa escolher "Continuar assistindo", o
 * temporizador desliga. Vive só na memória do aplicativo (se o app for fechado, zera).
 */
object SonoTimer {

    val OPCOES = listOf(0, 15, 30, 45, 60, 90, 120)   // minutos; 0 = desligado

    var minutos: Int = 0
        private set
    private var fimMs = 0L
    private var topo: Activity? = null
    private var registrado = false
    private var aviso: AlertDialog? = null
    private val handler = Handler(Looper.getMainLooper())

    private val rodarAviso = Runnable { mostrarAviso() }
    private val rodarFim = Runnable { encerrar() }

    fun definir(app: Application, min: Int) {
        handler.removeCallbacks(rodarAviso)
        handler.removeCallbacks(rodarFim)
        try { aviso?.dismiss() } catch (_: Exception) {}
        aviso = null
        minutos = min
        if (min <= 0) { fimMs = 0L; return }
        registrar(app)
        val total = min * 60_000L
        fimMs = System.currentTimeMillis() + total
        if (min > 1) handler.postDelayed(rodarAviso, total - 60_000L)
        handler.postDelayed(rodarFim, total)
    }

    fun horaFim(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(fimMs))

    private fun registrar(app: Application) {
        if (registrado) return
        registrado = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { topo = activity }
            override fun onActivityPaused(activity: Activity) { if (topo === activity) topo = null }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun mostrarAviso() {
        val a = topo ?: return
        if (a.isFinishing || a.isDestroyed) return
        aviso = AlertDialog.Builder(a)
            .setTitle("Temporizador para dormir")
            .setMessage("O aplicativo vai fechar em 1 minuto.")
            .setCancelable(false)
            .setPositiveButton("Continuar assistindo") { _, _ -> definir(a.application, 0) }
            .show()
    }

    private fun encerrar() {
        minutos = 0
        fimMs = 0L
        try { topo?.finishAffinity() } catch (_: Exception) {}
        handler.postDelayed({ Process.killProcess(Process.myPid()) }, 600)
    }
}
