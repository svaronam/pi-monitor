package com.sergio.pimonitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat

/**
 * Alarma para los avisos clave (p. ej. que salgan las notas en gsi-alerta).
 * Suena por el canal de ALARMA de Android: se oye aunque el móvil esté en silencio o vibración,
 * igual que el despertador. Sube de volumen poco a poco y sigue sonando hasta que pulsas «Parar»
 * (o 5 minutos como mucho).
 */
object Alarma {
    const val CANAL = "alarma"
    const val ID_NOTI = 0x5A1A
    const val ACCION_PARAR = "com.sergio.pimonitor.PARAR_ALARMA"
    private const val MAX_MS = 5 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var vibrador: Vibrator? = null
    private var volumenAntes = -1
    var titulo = ""; private set
    var texto = ""; private set

    fun activada(ctx: Context) =
        ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getBoolean("alarma_on", true)

    // ---- pausa (cine, reunión…): mientras dura, los avisos clave llegan como notificación normal,
    // y si llegó alguno, la alarma suena al acabar la pausa para que no se te pase.
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
    fun pausaHasta(ctx: Context): Long = prefs(ctx).getLong("alarma_pausa_hasta", 0L)
    fun enPausa(ctx: Context) = pausaHasta(ctx) > System.currentTimeMillis()
    fun pausar(ctx: Context, hasta: Long) {
        prefs(ctx).edit().putLong("alarma_pausa_hasta", hasta).apply()
        if (sonando()) parar(ctx)
    }
    fun guardarPendiente(ctx: Context, tit: String, msg: String) {
        prefs(ctx).edit().putString("alarma_pendiente_t", tit).putString("alarma_pendiente_m", msg).apply()
    }

    /** Si la pausa ya ha terminado y llegó un aviso clave durante ella, suena ahora. */
    fun revisarFinPausa(ctx: Context) {
        val p = prefs(ctx)
        if (p.getLong("alarma_pausa_hasta", 0L) == 0L || enPausa(ctx)) return
        val t = p.getString("alarma_pendiente_t", null)
        val m = p.getString("alarma_pendiente_m", "") ?: ""
        p.edit().remove("alarma_pausa_hasta").remove("alarma_pendiente_t").remove("alarma_pendiente_m").apply()
        if (t != null && activada(ctx)) sonar(ctx, t, "Llegó mientras la alarma estaba en pausa.\n$m")
    }

    fun sonando() = player != null

    fun sonar(ctx: Context, tit: String, msg: String) = main.post {
        val app = ctx.applicationContext
        titulo = tit; texto = msg
        pararSonido(app)
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // Si el volumen de alarma está muy bajo (o a 0), se sube al 80 % mientras suena y luego se deja como estaba
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val vol = am.getStreamVolume(AudioManager.STREAM_ALARM)
        if (vol < max * 8 / 10) {
            volumenAntes = vol
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, max * 8 / 10, 0) } catch (e: Exception) { volumenAntes = -1 }
        }
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        player = try {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(app, uri)
                isLooping = true
                setVolume(0.25f, 0.25f)
                prepare()
                start()
            }
        } catch (e: Exception) { null }
        // sube de 25 % a 100 % en unos 20 s
        var paso = 0
        val subir = object : Runnable {
            override fun run() {
                val p = player ?: return
                paso++
                val v = (0.25f + paso * 0.0375f).coerceAtMost(1f)
                try { p.setVolume(v, v) } catch (e: Exception) { }
                if (v < 1f) main.postDelayed(this, 1000)
            }
        }
        main.postDelayed(subir, 1000)
        vibrar(app)
        notificar(app)
        main.postDelayed({ parar(app) }, MAX_MS)
    }

    @Suppress("DEPRECATION")
    private fun vibrar(ctx: Context) {
        val v = if (Build.VERSION.SDK_INT >= 31)
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        vibrador = v
        val patron = longArrayOf(0, 800, 600, 800, 600)
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        try { v.vibrate(VibrationEffect.createWaveform(patron, 1), attrs) } catch (e: Exception) { }
    }

    private fun notificar(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CANAL, "Alarma de avisos clave", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)          // el sonido lo pone la propia alarma
            enableVibration(false)
            description = "Suena aunque el móvil esté en silencio (p. ej. cuando salen las notas)"
        })
        val pantalla = PendingIntent.getActivity(ctx, 1,
            Intent(ctx, AlarmaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val parar = PendingIntent.getBroadcast(ctx, 2,
            Intent(ctx, PararAlarmaReceiver::class.java).setAction(ACCION_PARAR), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CANAL)
            .setSmallIcon(R.drawable.ic_notificacion)
            .setColor(AvisosService.COLOR_APP)
            .setContentTitle(titulo)
            .setContentText(texto)
            .setStyle(NotificationCompat.BigTextStyle().bigText(texto))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setFullScreenIntent(pantalla, true)
            .setContentIntent(pantalla)
            .setOngoing(true)
            .addAction(0, "Parar", parar)
            .build()
        try { nm.notify(ID_NOTI, n) } catch (e: SecurityException) { }
        // Con la app abierta (o con permiso de pantalla completa) se enseña la pantalla de alarma directamente
        try { ctx.startActivity(Intent(ctx, AlarmaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) } catch (e: Exception) { }
    }

    private fun pararSonido(ctx: Context) {
        main.removeCallbacksAndMessages(null)
        player?.let { try { it.stop(); it.release() } catch (e: Exception) { } }
        player = null
        try { vibrador?.cancel() } catch (e: Exception) { }
        vibrador = null
        if (volumenAntes >= 0) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, volumenAntes, 0) } catch (e: Exception) { }
            volumenAntes = -1
        }
    }

    fun parar(ctx: Context) = main.post {
        val app = ctx.applicationContext
        pararSonido(app)
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ID_NOTI)
        app.sendBroadcast(Intent(AlarmaActivity.CERRAR).setPackage(app.packageName))
    }

    /** ¿Puede Android enseñar la alarma a pantalla completa con el móvil bloqueado? (Android 14+ lo pide aparte) */
    fun pantallaCompletaPermitida(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 34 ||
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).canUseFullScreenIntent()
}

class PararAlarmaReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) { Alarma.parar(ctx) }
}
