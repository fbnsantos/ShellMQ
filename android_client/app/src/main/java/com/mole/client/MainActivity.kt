package com.mole.client

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class Device(
    val id: String,
    val online: Boolean,
    val shell: String?,
    val sessions: Int,
    val timestamp: Double?,
)

/** Shows devices discovered live through the retained `shell/+/presence` topics. */
class MainActivity : AppCompatActivity() {

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var emptyView: View
    private lateinit var emptyText: TextView
    private lateinit var emptyButton: MaterialButton
    private val adapter = DeviceAdapter { onDeviceClicked(it) }

    private val devices = linkedMapOf<String, Device>()
    private var client: MqttAsyncClient? = null
    private var config: BrokerConfig? = null
    private var showOffline = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setSupportActionBar(findViewById<MaterialToolbar>(R.id.toolbar))

        statusDot = findViewById(R.id.status_dot)
        statusText = findViewById(R.id.status_text)
        emptyView = findViewById(R.id.empty)
        emptyText = findViewById(R.id.empty_text)
        emptyButton = findViewById(R.id.empty_button)
        emptyButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }

        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
        }
        showOffline = PreferenceManager.getDefaultSharedPreferences(this)
            .getBoolean("show_offline", false)
    }

    override fun onStart() {
        super.onStart()
        startDiscovery()
    }

    override fun onStop() {
        super.onStop()
        stopDiscovery()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        menu.findItem(R.id.action_show_offline).isChecked = showOffline
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_settings -> {
            startActivity(Intent(this, SettingsActivity::class.java)); true
        }
        R.id.action_connect_id -> {
            promptDeviceId(); true
        }
        R.id.action_show_offline -> {
            showOffline = !showOffline
            item.isChecked = showOffline
            PreferenceManager.getDefaultSharedPreferences(this).edit()
                .putBoolean("show_offline", showOffline).apply()
            refreshList(); true
        }
        else -> super.onOptionsItemSelected(item)
    }

    // ── discovery ─────────────────────────────────────────────────────────────

    private fun startDiscovery() {
        val cfg = BrokerConfig.load(this)
        // a change in settings invalidates what we knew about the old broker
        if (cfg != config) devices.clear()
        config = cfg
        refreshList()

        if (!cfg.isConfigured) {
            setStatus(R.color.muted, "sem broker configurado")
            return
        }

        setStatus(R.color.yellow, "a ligar a ${cfg.label} …")
        try {
            val (c, opts) = cfg.newClient("mole-list-${UUID.randomUUID().toString().take(8)}")
            client = c
            c.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                    runOnUiThread { setStatus(R.color.accent, "ligado a ${cfg.label}") }
                    // clean session: (re)subscribe on every connect; retained presence is replayed
                    c.subscribe("shell/+/presence", 1)
                }

                override fun connectionLost(cause: Throwable?) {
                    runOnUiThread {
                        setStatus(R.color.red, "ligação perdida — a religar… ${cause?.message ?: ""}")
                    }
                }

                override fun messageArrived(topic: String, message: MqttMessage) {
                    val parts = topic.split("/")
                    if (parts.size != 3) return
                    val dev = parseDevice(parts[1], message.payload)
                    runOnUiThread {
                        if (dev == null) devices.remove(parts[1]) else devices[dev.id] = dev
                        refreshList()
                    }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })
            c.connect(opts, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {}
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    runOnUiThread {
                        setStatus(R.color.red, "falha ao ligar: ${describe(exception)}")
                    }
                }
            })
        } catch (e: Exception) {
            setStatus(R.color.red, "erro: ${describe(e)}")
        }
    }

    private fun stopDiscovery() {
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

    private fun parseDevice(topicId: String, payload: ByteArray): Device? {
        if (payload.isEmpty()) return null // retained message cleared
        return try {
            val j = JSONObject(String(payload, Charsets.UTF_8))
            Device(
                id = topicId,
                online = j.optBoolean("online", false),
                shell = j.optString("shell").ifEmpty { null },
                sessions = j.optInt("active_sessions", 0),
                timestamp = if (j.has("timestamp")) j.optDouble("timestamp") else null,
            )
        } catch (_: Exception) {
            null
        }
    }

    // ── UI ────────────────────────────────────────────────────────────────────

    private fun refreshList() {
        val cfg = config
        val visible = devices.values
            .filter { showOffline || it.online }
            .sortedWith(compareBy<Device>({ !it.online }, { it.id.lowercase() }))
        adapter.submit(visible)

        val empty = visible.isEmpty()
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        if (cfg == null || !cfg.isConfigured) {
            emptyText.setText(R.string.no_broker)
            emptyButton.visibility = View.VISIBLE
        } else {
            emptyText.setText(R.string.no_devices)
            emptyButton.visibility = View.GONE
        }
    }

    private fun setStatus(colorRes: Int, text: String) {
        statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        statusText.text = text
    }

    private fun onDeviceClicked(d: Device) {
        if (!d.online) {
            Toast.makeText(this, R.string.device_offline, Toast.LENGTH_SHORT).show()
            return
        }
        openTerminal(d.id)
    }

    private fun openTerminal(deviceId: String) {
        if (config?.isConfigured != true) {
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        startActivity(
            Intent(this, TerminalActivity::class.java)
                .putExtra(TerminalActivity.EXTRA_DEVICE_ID, deviceId)
        )
    }

    private fun promptDeviceId() {
        val input = EditText(this).apply {
            hint = getString(R.string.device_id)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.connect_by_id)
            .setView(box)
            .setPositiveButton(R.string.connect) { _, _ ->
                val id = input.text.toString().trim()
                if (id.isNotEmpty()) openTerminal(id)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ── adapter ───────────────────────────────────────────────────────────────

    class DeviceAdapter(private val onClick: (Device) -> Unit) :
        RecyclerView.Adapter<DeviceAdapter.VH>() {

        private var items: List<Device> = emptyList()
        private val timeFmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun submit(list: List<Device>) {
            items = list
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val dot: View = v.findViewById(R.id.dot)
            val name: TextView = v.findViewById(R.id.name)
            val details: TextView = v.findViewById(R.id.details)
            val sessions: TextView = v.findViewById(R.id.sessions)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_device, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val d = items[position]
            val ctx = h.itemView.context
            h.name.text = d.id
            h.dot.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, if (d.online) R.color.accent else R.color.muted)
            )
            h.itemView.alpha = if (d.online) 1f else 0.5f
            h.details.text = if (d.online) {
                buildString {
                    append(d.shell ?: "?")
                    d.timestamp?.let { append("  ·  atualizado ${timeFmt.format(Date((it * 1000).toLong()))}") }
                }
            } else "offline"
            h.sessions.text = if (d.online && d.sessions > 0)
                "${d.sessions} sess${if (d.sessions == 1) "ão" else "ões"}" else ""
            h.itemView.setOnClickListener { onClick(d) }
        }
    }
}

internal fun describe(e: Throwable?): String {
    if (e == null) return "erro desconhecido"
    val cause = generateSequence(e) { it.cause }.last()
    return cause.message ?: e.message ?: e.javaClass.simpleName
}
