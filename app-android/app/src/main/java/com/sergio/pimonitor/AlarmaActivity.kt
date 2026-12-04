package com.sergio.pimonitor

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Pantalla de alarma (también con el móvil bloqueado): título del aviso, «Parar» y «Abrir». */
class AlarmaActivity : Activity() {

    private val cerrar = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) = finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true); setTurnScreenOn(true)
            (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!Alarma.sonando()) { finish(); return }

        val dp = { v: Int -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt() }
        fun boton(txt: String, fondo: Int, color: Int, accion: () -> Unit) = Button(this).apply {
            text = txt; isAllCaps = false; setTextColor(color); textSize = 20f; typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { setColor(fondo); cornerRadius = dp(18).toFloat() }
            setOnClickListener { accion() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(64)).apply { topMargin = dp(14) }
        }
        val raiz = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0F1412"))
            setPadding(dp(28), dp(40), dp(28), dp(40))
            addView(TextView(context).apply {
                text = "⏰"; textSize = 64f; gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = Alarma.titulo; textSize = 26f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, dp(18), 0, dp(10))
            })
            addView(TextView(context).apply {
                text = Alarma.texto.substringBefore("\nhttp"); textSize = 17f
                setTextColor(Color.parseColor("#9CA3AF")); gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(36))
            })
            addView(boton("Parar", Color.parseColor("#4ADE80"), Color.parseColor("#0F1412")) {
                Alarma.parar(this@AlarmaActivity); finish()
            })
            addView(boton("Parar y pausar 2 h", Color.parseColor("#1C2420"), Color.WHITE) {
                Alarma.pausar(this@AlarmaActivity, System.currentTimeMillis() + 2 * 3600_000L); finish()
            })
            addView(boton("Parar y abrir Pi Monitor", Color.parseColor("#1C2420"), Color.WHITE) {
                Alarma.parar(this@AlarmaActivity)
                startActivity(Intent(this@AlarmaActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            })
        }
        setContentView(raiz)
        val f = IntentFilter(CERRAR)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(cerrar, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(cerrar, f)
    }

    override fun onDestroy() {
        try { unregisterReceiver(cerrar) } catch (e: Exception) { }
        super.onDestroy()
    }

    @Deprecated("Atrás no para la alarma: hay que pulsar «Parar»")
    override fun onBackPressed() { }

    companion object { const val CERRAR = "com.sergio.pimonitor.CERRAR_ALARMA" }
}
