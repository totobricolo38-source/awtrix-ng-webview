package com.local.awtrixweb

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(16)

    private val targetPath = "/#/scripts"
    private val prefsName = "awtrix_prefs"
    private val keyLastIp = "last_ip"

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var discoveryStarted = false
    private var discoveryDone = false
    private var scanStarted = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        )

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    extractIpFromUrl(url)?.let { saveLastIp(it) }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        discoverClockAndLoad()
                    }
                }
            }
        }

        setContentView(webView)

        val savedIp = getLastIp()
        if (!savedIp.isNullOrBlank()) {
            loadClockIp(savedIp)
            mainHandler.postDelayed({
                if (webView.progress < 100) {
                    discoverClockAndLoad()
                }
            }, 3500)
        } else {
            discoverClockAndLoad()
        }
    }

    private fun loadClockIp(ip: String) {
        saveLastIp(ip)
        mainHandler.post {
            webView.loadUrl("http://$ip$targetPath")
        }
    }

    private fun discoverClockAndLoad() {
        startNsdDiscovery()
        if (!scanStarted) {
            scanStarted = true
            scanSubnetForAwtrix()
        }
    }

    private fun startNsdDiscovery() {
        if (discoveryStarted) return
        discoveryStarted = true

        val manager = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = manager

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}

            override fun onServiceFound(service: NsdServiceInfo) {
                if (discoveryDone) return
                val name = service.serviceName.lowercase()
                if (name.contains("awtrix") || name.contains("tc002")) {
                    manager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            if (discoveryDone) return
                            val host = serviceInfo.host?.hostAddress ?: return
                            discoveryDone = true
                            stopNsdDiscovery()
                            loadClockIp(host)
                        }
                    })
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(regType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                discoveryStarted = false
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        discoveryListener = listener
        try {
            manager.discoverServices("_http._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            discoveryStarted = false
        }
    }

    private fun stopNsdDiscovery() {
        val listener = discoveryListener ?: return
        try {
            nsdManager?.stopServiceDiscovery(listener)
        } catch (_: Exception) {
        }
        discoveryListener = null
    }

    private fun scanSubnetForAwtrix() {
        val localIp = getLocalIpv4() ?: return
        val prefix = localIp.substringBeforeLast(".")
        val candidates = buildList {
            getLastIp()?.let { add(it) }
            for (i in 1..254) {
                val ip = "$prefix.$i"
                if (ip != localIp && !contains(ip)) add(ip)
            }
        }

        for (ip in candidates) {
            executor.execute {
                if (discoveryDone) return@execute
                if (isAwtrixClock(ip)) {
                    discoveryDone = true
                    stopNsdDiscovery()
                    loadClockIp(ip)
                }
            }
        }
    }

    private fun isAwtrixClock(ip: String): Boolean {
        return try {
            val conn = (URL("http://$ip/api/stats").openConnection() as HttpURLConnection).apply {
                connectTimeout = 450
                readTimeout = 450
                requestMethod = "GET"
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return false
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            body.contains("awtrix", ignoreCase = true) ||
                body.contains("matrix", ignoreCase = true) ||
                body.contains("uid", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun getLocalIpv4(): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val active = cm.activeNetwork ?: return null
        val props: LinkProperties = cm.getLinkProperties(active) ?: return null
        return props.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    }

    private fun saveLastIp(ip: String) {
        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(keyLastIp, ip)
            .apply()
    }

    private fun getLastIp(): String? {
        return getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(keyLastIp, null)
    }

    private fun extractIpFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val withoutScheme = url.removePrefix("http://").removePrefix("https://")
        val host = withoutScheme.substringBefore("/").substringBefore(":")
        return if (host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) host else null
    }

    override fun onDestroy() {
        stopNsdDiscovery()
        executor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
