package com.sergio.pimonitor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.util.Base64
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors

/**
 * Pi Monitor: la misma página que sirve el agente de las Pi, pero metida en la app (assets/index.html).
 * La página habla con Android a través de "PiNative": guarda aquí la lista de Pi (para el servicio de avisos)
 * y las peticiones HTTP las hace Android, así no hay problemas de CORS ni de red local en el WebView.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var swipe: SwipeRefreshLayout
    private val red = Executors.newCachedThreadPool()
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val uiCache by lazy { File(filesDir, "ui.html") }
    @Volatile private var uiOk = false
    private val iconos = HashMap<String, String>()

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)
        swipe = findViewById(R.id.swipe)
        val raiz: View = findViewById(R.id.raiz)

        // Márgenes del sistema (barra de estado, teclado, barra de navegación)
        ViewCompat.setOnApplyWindowInsetsListener(raiz) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        web.setBackgroundColor(0xFF0F1412.toInt())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Puente(), "PiNative")

        web.webViewClient = object : WebViewClient() {
            // Los enlaces externos (p. ej. healthchecks.io) se abren en el navegador
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return false
                if (u.scheme == "file") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) { }
                return true
            }
        }

        // Sin esto, los avisos y confirmaciones de la página (¿Seguro?) no se muestran
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("Sí") { _, _ -> result?.confirm() }
                    .setNegativeButton("No") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }

        // Deslizar hacia abajo = actualizar
        swipe.setColorSchemeColors(0xFF4ADE80.toInt())
        swipe.setProgressBackgroundColorSchemeColor(0xFF18201C.toInt())
        swipe.setOnChildScrollUpCallback { _, _ -> web.scrollY > 0 }
        swipe.setOnRefreshListener {
            web.evaluateJavascript("if(typeof refreshAll==='function'){refreshAll()}", null)
            swipe.postDelayed({ swipe.isRefreshing = false }, 1200)
        }

        // Botón atrás: primero cierra la hoja abierta o vuelve a la lista
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(typeof goBack==='function'&&goBack())?1:0") { r ->
                    if (r != "1") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        pedirPermisoAvisos()
        cargarPagina()
        gestionarAvisos(this)
    }

    /** Fecha de la interfaz que trae la APK (meta pimon-ui que pone GitHub al compilar). */
    private fun tsAsset(): Long = try {
        val t = assets.open("index.html").bufferedReader().use { it.readText() }
        Regex("name=\"pimon-ui\" content=\"(\\d+)\"").find(t)?.groupValues?.get(1)?.toLong() ?: 0L
    } catch (e: Exception) { 0L }

    /** Usa la interfaz descargada de una Pi si es más nueva que la de la APK; si no, la de la APK. */
    private fun cargarPagina() {
        uiOk = false
        val ts = prefs.getLong("ui_ts", 0L)
        if (uiCache.isFile && ts > tsAsset()) {
            web.loadDataWithBaseURL("file:///android_asset/index.html", uiCache.readText(), "text/html", "utf-8", null)
            // red de seguridad: si la página descargada no arranca en 15 s, se borra y se vuelve a la de la APK
            web.postDelayed({
                if (!uiOk) {
                    uiCache.delete(); prefs.edit().remove("ui_ts").apply()
                    web.loadUrl("file:///android_asset/index.html")
                }
            }, 15_000)
        } else {
            if (uiCache.isFile) { uiCache.delete(); prefs.edit().remove("ui_ts").apply() }
            web.loadUrl("file:///android_asset/index.html")
        }
    }

    private fun estadoApk(txt: String, fin: Boolean = false) {
        val js = "window.__apkEstado&&window.__apkEstado(${JSONObject.quote(txt)},$fin)"
        web.post { web.evaluateJavascript(js, null) }
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) web.evaluateJavascript("if(typeof refreshAll==='function'){refreshAll()}", null)
    }

    override fun onDestroy() {
        red.shutdownNow()
        super.onDestroy()
    }

    /** Android 13+ exige permiso para mostrar notificaciones. */
    private fun pedirPermisoAvisos() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    /** Lo que la página puede pedir a Android. */
    inner class Puente {
        @JavascriptInterface
        fun getPis(): String = prefs.getString("pis", "[]") ?: "[]"

        @JavascriptInterface
        fun setPis(json: String) {
            prefs.edit().putString("pis", json).apply()
            runOnUiThread { gestionarAvisos(this@MainActivity) }
        }

        @JavascriptInterface
        fun getAjustes(): String = JSONObject()
            .put("avisos", prefs.getBoolean("avisos", true))
            .put("caida_min", prefs.getInt("caida_min", 3))
            .toString()

        @JavascriptInterface
        fun setAjustes(json: String) {
            try {
                val j = JSONObject(json)
                prefs.edit()
                    .putBoolean("avisos", j.optBoolean("avisos", true))
                    .putInt("caida_min", j.optInt("caida_min", 3).coerceIn(1, 120))
                    .apply()
            } catch (e: Exception) { }
            runOnUiThread { gestionarAvisos(this@MainActivity) }
        }

        @JavascriptInterface
        fun uiOk() { uiOk = true }

        // ---- alarma para avisos clave
        @JavascriptInterface
        fun getAlarma(): String = JSONObject()
            .put("on", Alarma.activada(this@MainActivity))
            .put("pantalla", Alarma.pantallaCompletaPermitida(this@MainActivity))
            .put("pausa_hasta", if (Alarma.enPausa(this@MainActivity)) Alarma.pausaHasta(this@MainActivity) else 0L).toString()

        /** Pausa la alarma hasta ese momento (epoch en ms); 0 = reanudar ya. */
        @JavascriptInterface
        fun pausarAlarma(hasta: String) {
            val ms = hasta.toDoubleOrNull()?.toLong() ?: return
            Alarma.pausar(this@MainActivity, ms)
            if (ms == 0L) Alarma.revisarFinPausa(this@MainActivity)
        }

        @JavascriptInterface
        fun setAlarma(on: Boolean) { prefs.edit().putBoolean("alarma_on", on).apply() }

        @JavascriptInterface
        fun probarAlarma() {
            Alarma.sonar(this@MainActivity, "🧪 Prueba de alarma",
                "Así sonará cuando salgan las notas u otro aviso clave, aunque el móvil esté en silencio.")
        }

        @JavascriptInterface
        fun permisoPantallaCompleta() {
            if (android.os.Build.VERSION.SDK_INT < 34) return
            runOnUiThread {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
                } catch (e: Exception) { }
            }
        }

        /** Apps instaladas que se pueden abrir (para asociar cada bot con su app). */
        @JavascriptInterface
        fun appsInstaladas(): String {
            val pm = packageManager
            val l = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            val vistos = HashSet<String>()
            val arr = JSONArray()
            l.sortedBy { it.loadLabel(pm).toString().lowercase() }.forEach {
                val pkg = it.activityInfo.packageName
                if (pkg != packageName && vistos.add(pkg))
                    arr.put(JSONObject().put("pkg", pkg).put("nombre", it.loadLabel(pm).toString()))
            }
            return arr.toString()
        }

        /** Icono real de una app instalada, como imagen PNG (data:...). */
        @JavascriptInterface
        fun iconoApp(pkg: String): String = synchronized(iconos) {
            iconos.getOrPut(pkg) {
                try {
                    val d = packageManager.getApplicationIcon(pkg)
                    val bmp = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888)
                    d.setBounds(0, 0, 144, 144); d.draw(Canvas(bmp))
                    val out = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                } catch (e: Exception) { "" }
            }
        }

        @JavascriptInterface
        fun abrirApp(pkg: String): Boolean {
            val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
            runOnUiThread { try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { } }
            return true
        }

        @JavascriptInterface
        fun abrirUrl(url: String) {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return
            runOnUiThread { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { } }
        }

        /** Guarda la interfaz más nueva que ha traído una Pi y recarga la página con ella. */
        @JavascriptInterface
        fun guardarUI(html: String, ts: String) {
            val n = ts.toLongOrNull() ?: return
            if (n <= tsAsset() || !html.contains("</html>")) return
            uiCache.writeText(html)
            prefs.edit().putLong("ui_ts", n).apply()
            runOnUiThread { cargarPagina() }
        }

        @JavascriptInterface
        fun appVersion(): String {
            val i = packageManager.getPackageInfo(packageName, 0)
            @Suppress("DEPRECATION")
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) i.longVersionCode else i.versionCode.toLong()
            return JSONObject().put("code", code).put("name", i.versionName ?: "?").toString()
        }

        /** Versión instalada de otra app (p. ej. com.sergio.cartera); "" si no está instalada. */
        @JavascriptInterface
        fun versionDe(pkg: String): String = try {
            val i = packageManager.getPackageInfo(pkg, 0)
            @Suppress("DEPRECATION")
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) i.longVersionCode else i.versionCode.toLong()
            JSONObject().put("code", code).put("name", i.versionName ?: "?").toString()
        } catch (e: Exception) { "" }

        /** Descarga la APK nueva de GitHub y abre el instalador de Android. */
        @JavascriptInterface
        fun instalarApk(url: String) {
            // Solo APKs de tus repos de GitHub (Pi Monitor y las apps de tus bots, p. ej. Cartera)
            if (!url.startsWith("https://github.com/svaronam/") || !url.contains("/releases/download/"))
                return estadoApk("Enlace no válido", true)
            if (!packageManager.canRequestPackageInstalls()) {
                estadoApk("Activa «Permitir de esta fuente» para Pi Monitor, vuelve y pulsa Instalar otra vez.", true)
                runOnUiThread {
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    } catch (e: Exception) { }
                }
                return
            }
            red.execute {
                try {
                    val dir = File(cacheDir, "apk").apply { mkdirs() }
                    val nombre = url.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "")
                    val f = File(dir, if (nombre.endsWith(".apk")) nombre else "app.apk")
                    val con = URL(url).openConnection() as HttpURLConnection
                    con.instanceFollowRedirects = true
                    con.connectTimeout = 20_000; con.readTimeout = 60_000
                    val total = con.contentLengthLong
                    var hecho = 0L; var ultimo = -1L
                    con.inputStream.use { ins ->
                        f.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf); if (n < 0) break
                                out.write(buf, 0, n); hecho += n
                                val pc = if (total > 0) hecho * 100 / total else -1
                                if (pc != ultimo && pc % 10 == 0L) { ultimo = pc; estadoApk("Descargando… $pc %") }
                            }
                        }
                    }
                    con.disconnect()
                    estadoApk("Abriendo el instalador…", true)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.archivos", f)
                    runOnUiThread {
                        startActivity(Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                } catch (e: Exception) {
                    estadoApk("Error al descargar: ${e.javaClass.simpleName}", true)
                }
            }
        }

        /** Pide al servicio que consulte ya (para la notificación de prueba). */
        @JavascriptInterface
        fun revisarYa() {
            runOnUiThread {
                try {
                    if (prefs.getBoolean("avisos", true)) {
                        ContextCompat.startForegroundService(
                            this@MainActivity,
                            Intent(this@MainActivity, AvisosService::class.java).setAction(AvisosService.ACCION_REVISAR)
                        )
                    }
                } catch (e: Exception) { }
            }
        }

        /** Petición HTTP hecha por Android. Responde llamando a window.__piResolve(id, estado, texto).
         *  estado: código HTTP, 0 = no se pudo conectar, -1 = sin respuesta a tiempo. */
        @JavascriptInterface
        fun http(id: Int, method: String, url: String, headers: String, body: String, timeout: Int) {
            red.execute {
                var estado = 0
                var texto = ""
                var con: HttpURLConnection? = null
                try {
                    con = URL(url).openConnection() as HttpURLConnection
                    con.requestMethod = method
                    con.connectTimeout = timeout.coerceIn(1000, 120_000)
                    con.readTimeout = timeout.coerceIn(1000, 120_000)
                    val h = JSONObject(headers)
                    for (k in h.keys()) con.setRequestProperty(k, h.getString(k))
                    if (method == "POST") {
                        con.doOutput = true
                        con.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    }
                    estado = con.responseCode
                    val flujo = if (estado >= 400) con.errorStream else con.inputStream
                    texto = flujo?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (e: SocketTimeoutException) {
                    estado = -1; texto = ""
                } catch (e: Exception) {
                    estado = 0; texto = e.javaClass.simpleName
                } finally {
                    con?.disconnect()
                }
                val js = "window.__piResolve&&window.__piResolve($id,$estado,${JSONObject.quote(texto)})"
                web.post { web.evaluateJavascript(js, null) }
            }
        }
    }

    companion object {
        const val PREFS = "pimon"

        /** Arranca o para el servicio de avisos según los ajustes y si hay alguna Pi. */
        fun gestionarAvisos(ctx: Context) {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val hayPis = (p.getString("pis", "[]") ?: "[]").trim().length > 2
            val intent = Intent(ctx, AvisosService::class.java)
            try {
                if (p.getBoolean("avisos", true) && hayPis) {
                    ContextCompat.startForegroundService(ctx, intent)
                } else {
                    ctx.stopService(intent)
                }
            } catch (e: Exception) {
                // si Android no lo permite ahora, se reintenta la próxima vez que se abra la app
            }
        }
    }
}
