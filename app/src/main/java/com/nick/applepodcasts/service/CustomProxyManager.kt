package com.nick.applepodcasts.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.nick.applepodcasts.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

enum class ProxyProtocol(val scheme: String, val displayName: String) {
    HTTP("http", "HTTP"),
    SOCKS5("socks5", "SOCKS5");

    companion object {
        fun fromScheme(value: String?): ProxyProtocol {
            return entries.firstOrNull { it.scheme.equals(value, ignoreCase = true) } ?: HTTP
        }
    }
}

data class CustomProxyConfig(
    val enabled: Boolean = false,
    val protocol: ProxyProtocol = ProxyProtocol.HTTP,
    val host: String = "",
    val port: Int = DEFAULT_HTTP_PORT
) {
    val cleanHost: String
        get() = host.trim().removeSurrounding("[", "]")

    val isActive: Boolean
        get() = enabled && cleanHost.isNotEmpty() && port in 1..65535

    fun toProxyRule(): String {
        val normalizedHost = cleanHost
        val bracketedHost = if (normalizedHost.contains(':')) {
            "[$normalizedHost]"
        } else {
            normalizedHost
        }
        return "${protocol.scheme}://$bracketedHost:$port"
    }

    fun toSummaryText(): String {
        return "${protocol.displayName} $cleanHost:$port"
    }

    fun toJavaProxy(): Proxy {
        if (!isActive) return Proxy.NO_PROXY
        val type = when (protocol) {
            ProxyProtocol.HTTP -> Proxy.Type.HTTP
            ProxyProtocol.SOCKS5 -> Proxy.Type.SOCKS
        }
        return Proxy(type, InetSocketAddress(cleanHost, port))
    }

    companion object {
        const val DEFAULT_HTTP_PORT = 7890
        const val DEFAULT_SOCKS_PORT = 1080
    }
}

object CustomProxyManager {

    private const val TAG = "CustomProxyManager"
    private const val PREFS_NAME = "custom_proxy_prefs"
    private const val KEY_ENABLED = "proxy_enabled"
    private const val KEY_PROTOCOL = "proxy_protocol"
    private const val KEY_HOST = "proxy_host"
    private const val KEY_PORT = "proxy_port"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = java.util.concurrent.Executor { command ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            command.run()
        } else {
            mainHandler.post(command)
        }
    }

    @Volatile
    private var initialized = false

    private val _config = MutableStateFlow(CustomProxyConfig())
    val config: StateFlow<CustomProxyConfig> = _config.asStateFlow()

    val isActive: Boolean
        get() = _config.value.isActive

    fun isWebViewProxySupported(): Boolean {
        return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            val saved = readConfig(appCtx)
            _config.value = saved
            initialized = true
            if (saved.isActive) {
                applyToWebView(appCtx, saved, onComplete = null)
            }
        }
    }

    fun updateConfig(
        context: Context,
        newConfig: CustomProxyConfig,
        onComplete: ((applied: Boolean, errorMessage: String?) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val sanitized = newConfig.copy(host = newConfig.cleanHost)
        saveConfig(appCtx, sanitized)
        _config.value = sanitized
        initialized = true
        applyToWebView(appCtx, sanitized, onComplete)
    }

    fun openHttpConnection(url: URL): HttpURLConnection {
        val current = _config.value
        val connection = if (current.isActive) {
            url.openConnection(current.toJavaProxy())
        } else {
            url.openConnection()
        }
        return connection as HttpURLConnection
    }

    private fun applyToWebView(
        context: Context,
        cfg: CustomProxyConfig,
        onComplete: ((applied: Boolean, errorMessage: String?) -> Unit)?
    ) {
        val task = Runnable {
            if (!isWebViewProxySupported()) {
                Log.w(TAG, "WebView PROXY_OVERRIDE is not supported on this device")
                onComplete?.invoke(false, context.getString(R.string.proxy_unsupported))
                return@Runnable
            }
            try {
                if (cfg.isActive) {
                    val proxyConfig = ProxyConfig.Builder()
                        .addProxyRule(cfg.toProxyRule())
                        .build()
                    ProxyController.getInstance().setProxyOverride(
                        proxyConfig,
                        mainExecutor
                    ) {
                        Log.i(TAG, "Applied WebView proxy: ${cfg.toProxyRule()}")
                        onComplete?.invoke(true, null)
                    }
                } else {
                    ProxyController.getInstance().clearProxyOverride(
                        mainExecutor
                    ) {
                        Log.i(TAG, "Cleared WebView proxy override")
                        onComplete?.invoke(true, null)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to apply WebView proxy: ${e.message}", e)
                onComplete?.invoke(false, e.message)
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    private fun readConfig(context: Context): CustomProxyConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val protocol = ProxyProtocol.fromScheme(prefs.getString(KEY_PROTOCOL, ProxyProtocol.HTTP.scheme))
        val defaultPort = if (protocol == ProxyProtocol.SOCKS5) {
            CustomProxyConfig.DEFAULT_SOCKS_PORT
        } else {
            CustomProxyConfig.DEFAULT_HTTP_PORT
        }
        return CustomProxyConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            protocol = protocol,
            host = prefs.getString(KEY_HOST, "").orEmpty().trim(),
            port = prefs.getInt(KEY_PORT, defaultPort)
        )
    }

    private fun saveConfig(context: Context, cfg: CustomProxyConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, cfg.enabled)
            .putString(KEY_PROTOCOL, cfg.protocol.scheme)
            .putString(KEY_HOST, cfg.cleanHost)
            .putInt(KEY_PORT, cfg.port)
            .apply()
    }
}
