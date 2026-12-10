package com.mole.client

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.json.JSONObject
import java.util.UUID

/**
 * Interactive shell on a remote mole server. Same protocol as client.py:
 * subscribe out + announce, publish control/new, wait for announce, then
 * stream in/out and forward resizes.
 */
class TerminalActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DEVICE_ID = "device_id"
        private const val SESSION_TIMEOUT_MS = 15_000L
        private const val CLOSED_MARKER = "[mole: session closed]"
    }

    private lateinit var web: WebView
    private lateinit var cfg: BrokerConfig
    private lateinit var deviceId: String
    private val sessionId = UUID.randomUUID().toString().replace("-", "").take(8)
    private val main = Handler(Looper.getMainLooper())

    private var client: MqttAsyncClient? = null
    private var cols = 80
    private var rows = 24
    @Volatile private var sessionReady = false
    @Volatile private var sessionClosed = false
    private var sessionRequested = false

    private val topicIn get() = "shell/$deviceId/session/$sessionId/in"
    private val topicOut get() = "shell/$deviceId/session/$sessionId/out"
    private val topicResize get() = "shell/$deviceId/session/$sessionId/resize"
    private val topicAnnounce get() = "shell/$deviceId/control/announce/$sessionId"

    private val timeout = Runnable {
        if (!sessionReady) {
            local(
                "\r\n\u001b[31mmole: sem resposta. O dispositivo '$deviceId' está online?\u001b[0m\r\n"
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deviceId = intent.getStringExtra(EXTRA_DEVICE_ID) ?: run { finish(); return }
        cfg = BrokerConfig.load(this)
        title = deviceId
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = true
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(0xFF0D0F14.toInt())
            addJavascriptInterface(Bridge(), "Android")
            loadUrl("file:///android_asset/terminal.html?font=${cfg.fontSize}")
        }
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(0xFF0D0F14.toInt())
            addView(web)
        }
        setContentView(root)
        // edge-to-edge (Android 15+): keep the terminal clear of system bars and the keyboard
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmLeave()
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        val c = client ?: return
        client = null
        Thread {
            try {
                if (c.isConnected) c.disconnect().waitForCompletion(2000)
            } catch (_: Exception) {
            }
            try {
                c.close(true)
            } catch (_: Exception) {
            }
        }.start()
    }

    // ── JS bridge (called on a WebView background thread) ─────────────────────

    inner class Bridge {
        @JavascriptInterface
        fun ready(c: Int, r: Int) {
            main.post {
                cols = c; rows = r
                connect()
            }
        }

        @JavascriptInterface
        fun onInput(data: String) {
            if (!sessionReady || sessionClosed) return
            publish(topicIn, data.toByteArray(Charsets.UTF_8))
        }

        @JavascriptInterface
        fun onResize(c: Int, r: Int) {
            cols = c; rows = r
            if (sessionReady) sendResize()
        }

        @JavascriptInterface
        fun onFontSize(size: Int) {
            PreferenceManager.getDefaultSharedPreferences(this@TerminalActivity).edit()
                .putString("font_size", size.toString()).apply()
        }

        @JavascriptInterface
        fun toggleKeyboard() {
            main.post {
                web.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                @Suppress("DEPRECATION")
                imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
            }
        }
    }

    // ── MQTT ──────────────────────────────────────────────────────────────────

    private fun connect() {
        if (client != null) return
        local("\u001b[90mmole: a ligar a ${cfg.label} …\u001b[0m\r\n")
        try {
            val (c, opts) = cfg.newClient("mole-client-$sessionId")
            client = c
            c.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                    if (reconnect) {
                        local("\r\n\u001b[33m[mole: religado ao broker]\u001b[0m\r\n")
                    }
                    subscribeAndRequest(c)
                }

                override fun connectionLost(cause: Throwable?) {
                    if (!sessionClosed) {
                        local("\r\n\u001b[31m[mole: ligação ao broker perdida — a religar…]\u001b[0m\r\n")
                    }
                }

                override fun messageArrived(topic: String, message: MqttMessage) {
                    when (topic) {
                        topicOut -> onOutput(message.payload)
                        topicAnnounce -> onAnnounce(message.payload)
                    }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })
            c.connect(opts, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {}
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    local("\u001b[31mmole: falha ao ligar ao broker: ${describe(exception)}\u001b[0m\r\n")
                }
            })
        } catch (e: Exception) {
            local("\u001b[31mmole: erro: ${describe(e)}\u001b[0m\r\n")
        }
    }

    /** Clean session, so subscriptions are redone on every (re)connect. */
    private fun subscribeAndRequest(c: MqttAsyncClient) {
        try {
            c.subscribe(arrayOf(topicOut, topicAnnounce), intArrayOf(0, 1), null,
                object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) {
                        main.post { requestSession(c) }
                    }

                    override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                        local("\u001b[31mmole: falha na subscrição: ${describe(exception)}\u001b[0m\r\n")
                    }
                })
        } catch (e: Exception) {
            local("\u001b[31mmole: erro: ${describe(e)}\u001b[0m\r\n")
        }
    }

    private fun requestSession(c: MqttAsyncClient) {
        if (sessionRequested) return
        sessionRequested = true
        local("\u001b[90mmole: ligado. A pedir sessão $sessionId ao dispositivo $deviceId …\u001b[0m\r\n")
        try {
            c.publish(
                "shell/$deviceId/control/new",
                JSONObject().put("session_id", sessionId).toString().toByteArray(),
                1, false
            )
        } catch (e: Exception) {
            local("\u001b[31mmole: erro: ${describe(e)}\u001b[0m\r\n")
        }
        main.postDelayed(timeout, SESSION_TIMEOUT_MS)
    }

    private fun onAnnounce(payload: ByteArray) {
        val sid = try {
            JSONObject(String(payload, Charsets.UTF_8)).optString("session_id")
        } catch (_: Exception) {
            return
        }
        if (sid != sessionId || sessionReady) return
        sessionReady = true
        main.post {
            main.removeCallbacks(timeout)
            val bar = "─".repeat(minOf(cols, 60))
            local(
                "\r\n\u001b[1;32m$bar\u001b[0m\r\n" +
                    "\u001b[1;32m  mole ligado\u001b[0m  \u001b[90mdispositivo:\u001b[0m $deviceId  " +
                    "\u001b[90msessão:\u001b[0m $sessionId\r\n" +
                    "\u001b[1;32m$bar\u001b[0m\r\n\r\n"
            )
            sendResize()
            if (cfg.setPs1) {
                main.postDelayed({
                    val esc = "\u001b"
                    val ps1 = "export PS1=\"\\[$esc[1;33m\\][mole:$deviceId]\\[$esc[0m\\] \\w \\$ \"\n"
                    publish(topicIn, ps1.toByteArray(Charsets.UTF_8))
                }, 200)
            }
            web.evaluateJavascript("termFocus()", null)
        }
    }

    private fun onOutput(payload: ByteArray) {
        val b64 = Base64.encodeToString(payload, Base64.NO_WRAP)
        main.post { web.evaluateJavascript("termWrite('$b64')", null) }
        if (String(payload, Charsets.UTF_8).contains(CLOSED_MARKER)) {
            sessionClosed = true
            local("\u001b[90m  (prima voltar para sair)\u001b[0m\r\n")
        }
    }

    private fun sendResize() {
        publish(topicResize, JSONObject().put("rows", rows).put("cols", cols).toString().toByteArray())
    }

    private fun publish(topic: String, data: ByteArray) {
        val c = client ?: return
        try {
            if (c.isConnected) c.publish(topic, data, 0, false)
        } catch (_: Exception) {
        }
    }

    /** Writes a local (not from the server) message into the terminal. */
    private fun local(text: String) {
        val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        main.post { web.evaluateJavascript("termWrite('$b64')", null) }
    }

    // ── leaving ───────────────────────────────────────────────────────────────

    private fun confirmLeave() {
        if (!sessionReady || sessionClosed) {
            finish(); return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.leave_title)
            .setMessage(R.string.leave_msg)
            .setPositiveButton(R.string.leave_exit) { _, _ ->
                publish(topicIn, "exit\n".toByteArray())
                main.postDelayed({ finish() }, 400)
            }
            .setNeutralButton(R.string.leave_disconnect) { _, _ -> finish() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
