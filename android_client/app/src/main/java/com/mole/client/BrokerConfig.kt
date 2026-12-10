package com.mole.client

import android.annotation.SuppressLint
import android.content.Context
import androidx.preference.PreferenceManager
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Broker settings, persisted in SharedPreferences by the Settings screen. */
data class BrokerConfig(
    val host: String,
    val port: Int,
    val tls: Boolean,
    val tlsInsecure: Boolean,
    val username: String,
    val password: String,
    val fontSize: Int,
    val setPs1: Boolean,
) {
    val isConfigured get() = host.isNotBlank()
    val uri get() = "${if (tls) "ssl" else "tcp"}://${host.trim()}:$port"
    val label get() = "${host.trim()}:$port${if (tls) " (TLS)" else ""}"

    /** Creates an (unconnected) client and the matching connect options. */
    fun newClient(clientId: String): Pair<MqttAsyncClient, MqttConnectOptions> {
        val client = MqttAsyncClient(uri, clientId, MemoryPersistence())
        val opts = MqttConnectOptions().apply {
            isCleanSession = true
            keepAliveInterval = 30
            connectionTimeout = 10
            isAutomaticReconnect = true
            if (username.isNotBlank()) {
                userName = username
                password = this@BrokerConfig.password.toCharArray()
            }
            if (tls && tlsInsecure) {
                socketFactory = insecureSslContext().socketFactory
                isHttpsHostnameVerificationEnabled = false
            }
        }
        return client to opts
    }

    companion object {
        fun load(ctx: Context): BrokerConfig {
            val p = PreferenceManager.getDefaultSharedPreferences(ctx)
            val tls = p.getBoolean("tls", false)
            return BrokerConfig(
                host = p.getString("host", "") ?: "",
                port = p.getString("port", null)?.trim()?.toIntOrNull() ?: if (tls) 8883 else 1883,
                tls = tls,
                tlsInsecure = p.getBoolean("tls_insecure", false),
                username = p.getString("username", "") ?: "",
                password = p.getString("password", "") ?: "",
                fontSize = p.getString("font_size", null)?.trim()?.toIntOrNull()?.coerceIn(6, 40) ?: 13,
                setPs1 = p.getBoolean("set_ps1", true),
            )
        }

        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private fun insecureSslContext(): SSLContext {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }
        }
    }
}
