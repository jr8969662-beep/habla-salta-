package ar.hablasalta.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        // La web se sirve desde los assets con una dirección https "falsa",
        // así funcionan el service worker, el caché y la ubicación.
        private const val HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$HOST/assets/www/index.html"
        private const val REQ_MIC = 1
        private const val REQ_LOCATION = 2
        private const val REQ_NOTIF = 3
        @Volatile var enPantalla = false
    }

    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader

    private val offlineTranslator = OfflineTranslator()

    private var speechRecognizer: SpeechRecognizer? = null
    private var pendingListenLang: String? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeak: Pair<String, String>? = null

    private var geoOrigin: String? = null
    private var geoCallback: GeolocationPermissions.Callback? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        assetLoader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", LiveWebHandler(WebViewAssetLoader.AssetsPathHandler(this)) { isOnline() })
            .build()

        webView = WebView(this)
        val root = FrameLayout(this)
        root.addView(webView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // Android 15+ dibuja la app debajo de las barras del sistema: se compensa con márgenes
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                        or android.view.WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(root)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setGeolocationEnabled(true)
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
        }

        webView.addJavascriptInterface(AndroidBridge(), "HablaAndroid")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == HOST) return false
                // Teléfonos, Google Maps y otros enlaces: abrir con la app que corresponda
                openExternal(url)
                return true
            }
        }

        // El service worker (mapa sin internet) también tiene que leer los archivos de la app
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                        assetLoader.shouldInterceptRequest(request.url)
                })
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String, callback: GeolocationPermissions.Callback
            ) {
                if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                    callback.invoke(origin, true, true)
                } else {
                    geoOrigin = origin
                    geoCallback = callback
                    requestPermissions(arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
                }
            }
        }

        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            pendingSpeak?.let { (t, l) -> speakNow(t, l) }
            pendingSpeak = null
        }

        // Revisar actualizaciones en segundo plano cuando haya Wi-Fi
        try { AppUpdater.programar(this) } catch (e: Exception) {}

        if (savedInstanceState != null) webView.restoreState(savedInstanceState)
        else webView.loadUrl(START_URL)
    }

    // ---------- Puente con la web ----------
    inner class AndroidBridge {
        @JavascriptInterface
        fun startListening(lang: String?) = runOnUiThread { startListeningNow(lang ?: "es-AR") }

        @JavascriptInterface
        fun stopListening() = runOnUiThread { speechRecognizer?.stopListening() }

        @JavascriptInterface
        fun speak(text: String?, lang: String?) = runOnUiThread {
            if (text.isNullOrBlank()) return@runOnUiThread
            if (ttsReady) speakNow(text, lang ?: "es-AR") else pendingSpeak = text to (lang ?: "es-AR")
        }

        // Versión instalada, por ejemplo "1.1 (2)"
        @JavascriptInterface
        fun appVersion(): String = try {
            val info = packageManager.getPackageInfo(packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toString()
                       else @Suppress("DEPRECATION") info.versionCode.toString()
            "${info.versionName} ($code)"
        } catch (e: Exception) { "?" }

        // true si el teléfono está conectado por Wi-Fi (o cable): ahí se pide actualizar la app
        @JavascriptInterface
        fun isWifi(): Boolean = try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                 caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        } catch (e: Exception) { false }

        // ----- Actualización automática -----
        @JavascriptInterface
        fun updateStatus(): String = JSONObject()
            .put("auto", true)
            .put("puedeInstalar", AppUpdater.puedeInstalar(this@MainActivity))
            .put("notificaciones", AppUpdater.puedeNotificar(this@MainActivity))
            .put("silenciosa", Build.VERSION.SDK_INT >= 31)
            .put("instalada", AppUpdater.versionInstalada(this@MainActivity))
            .toString()

        @JavascriptInterface
        fun openInstallPermission() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Buscá en Ajustes: Instalar apps desconocidas > Hablá Salta",
                        Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun requestNotifications() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 33 && !AppUpdater.puedeNotificar(this@MainActivity)) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }

        // Actualizar ya (desde el cartel). Avisa el avance con window.__androidUpdate.progreso(n)
        @JavascriptInterface
        fun updateNow(id: String) {
            Thread {
                val r = AppUpdater(this@MainActivity).revisarEInstalar { p ->
                    webView.post { webView.evaluateJavascript(
                        "window.__androidUpdate && window.__androidUpdate.progreso($p)", null) }
                }
                when (r) {
                    AppUpdater.Resultado.ERROR -> nativeResult(id, false, AppUpdater.ultimoError)
                    else -> nativeResult(id, true, r.name)
                }
            }.start()
        }

        @JavascriptInterface
        fun stopSpeaking() = runOnUiThread { tts?.stop() }

        // ----- Traductor sin internet (cada llamada responde con resolve(id, ok, texto)) -----
        @JavascriptInterface
        fun translateOffline(id: String, text: String, from: String, to: String) {
            offlineTranslator.translate(text, from, to,
                { nativeResult(id, true, it) }, { nativeResult(id, false, it) })
        }

        @JavascriptInterface
        fun detectLanguage(id: String, text: String) {
            offlineTranslator.detect(text) { nativeResult(id, true, it) }
        }

        @JavascriptInterface
        fun downloadModels(id: String, langsCsv: String) {
            offlineTranslator.download(csv(langsCsv),
                { nativeResult(id, true, it) }, { nativeResult(id, false, it) })
        }

        @JavascriptInterface
        fun modelsDownloaded(id: String, langsCsv: String) {
            offlineTranslator.downloaded(csv(langsCsv)) { nativeResult(id, true, it) }
        }

        @JavascriptInterface
        fun deleteModels(id: String, langsCsv: String) {
            offlineTranslator.delete(csv(langsCsv)) { nativeResult(id, true, "") }
        }
    }

    private fun csv(s: String) = s.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    // Responde a window.__androidNative.resolve(id, ok, payload) en la web
    private fun nativeResult(id: String, ok: Boolean, payload: String) {
        webView.post {
            webView.evaluateJavascript(
                "window.__androidNative && window.__androidNative.resolve(" +
                    "${JSONObject.quote(id)}, $ok, ${JSONObject.quote(payload)})", null)
        }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // ---------- Voz a texto ----------
    private fun startListeningNow(lang: String) {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            pendingListenLang = lang
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val online = isOnline()
        // Sin internet: usar el reconocedor que viene dentro del teléfono (Android 13+) si existe
        val useOnDevice = !online && Build.VERSION.SDK_INT >= 33 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        if (!useOnDevice && !SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Este teléfono no tiene reconocimiento de voz (instalá la app de Google).",
                Toast.LENGTH_LONG).show()
            js("onError", "not-supported")
            return
        }
        speechRecognizer?.destroy()
        speechRecognizer = (if (useOnDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                            else SpeechRecognizer.createSpeechRecognizer(this)).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = js("onStart")
                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (text.isNotEmpty()) js("onResult", text) else js("onError", "no-speech")
                    js("onEnd")
                }
                override fun onError(error: Int) {
                    val code = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not-allowed"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                        SpeechRecognizer.ERROR_SERVER -> "network"
                        // 12 y 13: el idioma no está descargado para usar sin internet
                        12, 13 -> "language-unavailable"
                        else -> "error-$error"
                    }
                    js("onError", code)
                    js("onEnd")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Si no hay internet, que use el idioma guardado en el teléfono
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, !online)
        }
        speechRecognizer?.startListening(intent)
    }

    // ---------- Texto a voz ----------
    private fun speakNow(text: String, lang: String) {
        val engine = tts ?: return
        val result = engine.setLanguage(Locale.forLanguageTag(lang))
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Toast.makeText(this, "Falta la voz de este idioma en el teléfono. " +
                "Se puede bajar en Ajustes > Texto a voz.", Toast.LENGTH_LONG).show()
        }
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "habla")
    }

    // Llama a window.__androidSpeech.<fn>(arg) en la web
    private fun js(fn: String, arg: String? = null) {
        val a = if (arg == null) "" else JSONObject.quote(arg)
        webView.post {
            webView.evaluateJavascript(
                "window.__androidSpeech && window.__androidSpeech.$fn($a)", null)
        }
    }

    // ---------- Utilidades ----------
    private fun hasPermission(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No hay una app para abrir este enlace.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQ_MIC -> {
                val lang = pendingListenLang
                pendingListenLang = null
                if (granted && lang != null) startListeningNow(lang) else js("onError", "not-allowed")
            }
            REQ_LOCATION -> {
                geoCallback?.invoke(geoOrigin, granted, granted)
                geoCallback = null
                geoOrigin = null
            }
        }
    }

    @Deprecated("Botón atrás")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        enPantalla = true
        // Al volver de Ajustes (permiso de instalar), avisar a la página
        if (::webView.isInitialized) webView.evaluateJavascript(
            "window.__androidUpdate && window.__androidUpdate.volvio && window.__androidUpdate.volvio()", null)
    }

    override fun onPause() {
        super.onPause()
        enPantalla = false
        tts?.stop()
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        offlineTranslator.close()
        tts?.shutdown()
        webView.destroy()
        super.onDestroy()
    }
}
