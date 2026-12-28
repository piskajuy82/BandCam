package com.bandcam.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.xiaomi.xms.wearable.Wearable
import com.xiaomi.xms.wearable.auth.Permission
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener
import org.json.JSONObject

class Transport(private val context: Context, private val status: (String) -> Unit, private val command: (JSONObject) -> Unit): Link {
    private val main = Handler(Looper.getMainLooper())
    private val nodes by lazy { Wearable.getNodeApi(context) }
    private val auth by lazy { Wearable.getAuthApi(context) }
    private val messages by lazy { Wearable.getMessageApi(context) }
    private val service by lazy { Wearable.getServiceApi(context) }
    private var running = false
    private var generation = 0
    private var node: String? = null
    private var nodeName: String? = null
    private var prompt = true
    private val retry = Runnable { connect() }
    private val receiver = OnMessageReceivedListener { from, bytes ->
        main.post {
            if (running && from == node && bytes.size < 512) {
                val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
                if (json?.optString("path") == PATH && json.optString("t") == "cmd") command(json)
            }
        }
    }
    private val listener = object : OnServiceConnectionListener {
        override fun onServiceConnected() { main.post { if (running) connect() } }
        override fun onServiceDisconnected() { main.post { if (running) failed("Mi Fitness отключён") } }
    }
    override fun start() {
        running = true
        runCatching { service.registerServiceConnectionListener(listener) }
        connect()
    }
    private fun detach() {
        node?.let { runCatching { messages.removeListener(it) } }
        node = null
    }
    private fun failed(text: String) {
        generation++
        detach()
        command(packet("cmd").put("a","stop_stream"))
        status(text)
        main.removeCallbacks(retry)
        if (running) main.postDelayed(retry, 15000)
    }
    private fun current(token: Int, block: () -> Unit) {
        main.post { if (running && token == generation) runCatching(block).onFailure { failed(it.localizedMessage ?: "Ошибка SDK") } }
    }
    private fun connect() {
        if (!running) return
        status("Поиск браслета…")
        main.removeCallbacks(retry)
        detach()
        val token = ++generation
        val error: (Throwable) -> Unit = { current(token) { failed(it.localizedMessage ?: "Ошибка Interconnect") } }
        runCatching {
            nodes.connectedNodes.addOnFailureListener { error(it) }.addOnSuccessListener { list -> current(token) {
                val target = list.firstOrNull()
                if (target == null) failed("Браслет не подключён") else {
                    val id = target.id
                    fun attach() {
                        nodes.isWearAppInstalled(id).addOnFailureListener { error(it) }.addOnSuccessListener { installed -> current(token) {
                            if (!installed) failed("Установите BandCam на браслет") else {
                                node = id
                                nodeName = target.name
                                messages.addListener(id, receiver).addOnFailureListener { error(it) }.addOnSuccessListener { current(token) {
                                    status("Подключён · " + target.name)
                                    send(packet("ready"))
                                } }
                            }
                        } }
                    }
                    auth.checkPermission(id, Permission.DEVICE_MANAGER).addOnFailureListener { error(it) }.addOnSuccessListener { granted -> current(token) {
                        if (granted) attach() else if (prompt) {
                            prompt = false
                            auth.requestPermission(id, Permission.DEVICE_MANAGER).addOnFailureListener { error(it) }
                                .addOnSuccessListener { current(token) { connect() } }
                        } else failed("Разрешите связь в Mi Fitness")
                    } }
                }
            } }
        }.onFailure(error)
    }
    override fun send(message: JSONObject, done: (Boolean)->Unit) {
        val id = node
        if (id == null) { done(false); return }
        val token = generation
        runCatching {
            messages.sendMessage(id,message.toString().toByteArray())
                .addOnSuccessListener { main.post { done(running && generation==token) } }
                .addOnFailureListener { current(token) { done(false); failed("Ошибка передачи") } }
        }.onFailure { done(false); failed("Ошибка SDK") }
    }
    override fun reconnect() {
        if (!running) return
        val id = node
        if (id == null) {
            connect()
            return
        }
        status("Синхронизация с браслетом…")
        send(packet("ready")) { ok ->
            if (ok && running && node == id) status("Подключён · " + (nodeName ?: "браслет"))
        }
    }
    override fun stop() {
        running = false
        generation++
        main.removeCallbacksAndMessages(null)
        detach()
        runCatching { service.unregisterServiceConnectionListener(listener) }
    }
}
