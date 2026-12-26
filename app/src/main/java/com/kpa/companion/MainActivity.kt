package com.kpa.companion

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.integration.android.IntentIntegrator
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** KPA Mobile : affiche l'interface fournie par le PC et la garde pour le mode hors ligne. */
class MainActivity : AppCompatActivity() {
    private val prefs by lazy { getSharedPreferences("kpa_mobile", MODE_PRIVATE) }
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var web: WebView
    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var pending = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true
            useWideViewPort = true; loadWithOverviewMode = true
            builtInZoomControls = true; displayZoomControls = false
        }
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient() // nécessaire pour alert() et confirm()
        web.addJavascriptInterface(Bridge(), "KpaNative")
        setContentView(web)
        loadApp()
        startDiscovery()
        scope.launch { while (isActive) { checkUpdate(); delay(30000) } }
    }

    private fun loadApp() {
        pending = false
        val saved = File(filesDir, "app.html")
        val html = if (saved.exists()) saved.readText() else assets.open("app.html").bufferedReader().use { it.readText() }
        web.loadDataWithBaseURL("https://kpa.local/", html, "text/html", "utf-8", null)
    }

    private fun request(path: String): Request.Builder? {
        val host = prefs.getString("host", "").orEmpty()
        val token = prefs.getString("token", "").orEmpty()
        if (host.isEmpty() || token.isEmpty()) return null
        return Request.Builder().url("http://$host:${prefs.getInt("port", 47831)}$path").header("Authorization", "Bearer $token")
    }

    private fun js(code: String) = web.evaluateJavascript(code, null)

    private suspend fun checkUpdate() {
        try {
            val downloaded = withContext(Dispatchers.IO) {
                val check = request("/app/version")?.build() ?: return@withContext false
                val version = http.newCall(check).execute().use { if (!it.isSuccessful) return@withContext false; JSONObject(it.body!!.string()).getString("version") }
                if (version == prefs.getString("version", "")) return@withContext false
                http.newCall(request("/app/bundle")!!.build()).execute().use {
                    if (!it.isSuccessful) return@withContext false
                    val html = it.body!!.string()
                    if (!html.trimEnd().endsWith("</html>")) return@withContext false
                    val tmp = File(filesDir, "app.tmp"); tmp.writeText(html)
                    if (!tmp.renameTo(File(filesDir, "app.html"))) return@withContext false
                    prefs.edit().putString("version", it.header("X-KPA-Version", version)).apply()
                }
                true
            }
            if (downloaded) pending = true
            if (pending) web.evaluateJavascript("window.kpaCanReload && kpaCanReload()") { if (it == "true") loadApp() }
        } catch (_: Exception) { }
    }

    inner class Bridge {
        @JavascriptInterface
        fun scan() = runOnUiThread { IntentIntegrator(this@MainActivity).setPrompt("Scannez le QR affiché dans KPA sur Windows").setBeepEnabled(false).initiateScan(); Unit }

        @JavascriptInterface
        fun openUrl(url: String) = runOnUiThread { if (url.startsWith("https://")) try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { } }

        @JavascriptInterface
        fun sync(payload: String) {
            scope.launch(Dispatchers.IO) {
                try {
                    val req = request("/api/sync")?.post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))?.build() ?: return@launch
                    val result = http.newCall(req).execute().use { if (!it.isSuccessful) throw Exception("HTTP ${it.code}"); JSONObject(it.body!!.string()) }
                    withContext(Dispatchers.Main) { js("window.kpaSynced && kpaSynced($result)") }
                } catch (_: Exception) { withContext(Dispatchers.Main) { js("window.kpaStatus && kpaStatus('Hors ligne')") } }
            }
        }
    }

    private fun startDiscovery() {
        nsd = getSystemService(NSD_SERVICE) as NsdManager
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { }
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains("_kpa._tcp")) nsd?.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) { }
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        val host = (if (Build.VERSION.SDK_INT >= 34) s.host?.hostAddress else @Suppress("DEPRECATION") s.host?.hostAddress) ?: return
                        prefs.edit().putString("host", host).apply()
                    }
                })
            }
            override fun onServiceLost(service: NsdServiceInfo) { }
            override fun onDiscoveryStopped(serviceType: String) { }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { }
        }
        discovery = listener
        try { nsd?.discoverServices("_kpa._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) } catch (_: Exception) { }
    }

    @Deprecated("Résultat du scanner QR")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result == null) { super.onActivityResult(requestCode, resultCode, data); return }
        val raw = result.contents ?: return
        try {
            val pair = JSONObject(raw)
            if (pair.getString("service") != "kpa-lan-sync") throw Exception("QR KPA non reconnu")
            prefs.edit().putString("host", pair.getString("host")).putInt("port", pair.optInt("port", 47831)).putString("token", pair.getString("token")).apply()
            js("kpaStatus('Jumelé au PC')")
            scope.launch { checkUpdate() }
        } catch (_: Exception) { js("kpaStatus('QR invalide')") }
    }

    override fun onDestroy() {
        try { discovery?.let { nsd?.stopServiceDiscovery(it) } } catch (_: Exception) { }
        scope.cancel(); web.destroy(); super.onDestroy()
    }
}
