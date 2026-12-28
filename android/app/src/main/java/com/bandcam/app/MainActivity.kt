package com.bandcam.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import org.json.JSONObject

class MainActivity : ComponentActivity(), CameraStreamService.Listener {
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var connectionView: TextView
    private lateinit var settings: TextView
    private lateinit var zoomBar: SeekBar
    private lateinit var flipButton: Button
    private lateinit var shutterButton: Button
    private lateinit var lockButton: Button
    private lateinit var syncButton: Button
    private val presetButtons = mutableMapOf<String, Button>()
    private val prefs by lazy { getSharedPreferences("camera", MODE_PRIVATE) }
    private val names = mapOf("smooth" to "Плавно", "balance" to "Баланс", "quality" to "Качество")
    private var stream: CameraStreamService? = null
    private var bound = false
    private var live = false
    private var backgroundEnabled = true
    private var cfg = Config()
    private var lastCfg: Config? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val connected = (service as? CameraStreamService.LocalBinder)?.service() ?: return
            stream = connected
            connected.setListener(this@MainActivity)
            if (live) connected.attachPreview(preview)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            stream?.setListener(null)
            stream = null
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        cfg = Config.read(JSONObject(prefs.getString("cfg", "{}") ?: "{}"))
        lastCfg = cfg
        backgroundEnabled = prefs.getBoolean("backgroundEnabled", true)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(16))
            setBackgroundColor(Color.BLACK)
        }
        val scroll = ScrollView(this).apply { addView(page) }
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 30) scroll.setOnApplyWindowInsetsListener { v, ins ->
            val bars = ins.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            ins
        }
        fun label(size: Float) = TextView(this).apply { textSize = size; setTextColor(Color.WHITE); page.addView(this) }
        label(30f).text = "BandCam"
        status = label(15f)
        connectionView = label(15f)
        preview = PreviewView(this).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
        page.addView(preview, LinearLayout.LayoutParams(-1, dp(380)))
        preview.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> preview.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP -> {
                    runCatching {
                        val point = preview.meteringPointFactory.createPoint(event.x, event.y)
                        stream?.focus(point)
                    }
                    preview.parent?.requestDisallowInterceptTouchEvent(false)
                }
                MotionEvent.ACTION_CANCEL -> preview.parent?.requestDisallowInterceptTouchEvent(false)
            }
            true
        }
        fun row() = LinearLayout(this).also { page.addView(it) }
        fun button(parent: LinearLayout, title: String, action: () -> Unit): Button {
            val b = Button(this).apply {
                text = title
                isAllCaps = false
                textSize = 14f
                setPadding(0, 0, 0, 0)
                background = GradientDrawable().apply { setColor(0xff243433.toInt()); cornerRadius = dp(24).toFloat() }
                setOnClickListener { action() }
            }
            parent.addView(b, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(2), dp(5), dp(2), dp(5)) })
            return b
        }
        val actions = row()
        shutterButton = button(actions, "Фото · видео") { onShutterTap() }
        shutterButton.setOnLongClickListener { onShutterHold(); true }
        flipButton = button(actions, "Камера") { stream?.flip() }
        val lockRow = row()
        lockButton = button(lockRow, "") { toggleBackground() }
        drawBackground()
        val syncRow = row()
        syncButton = button(syncRow, "Синхронизировать с браслетом") { syncWithBand() }
        drawConnection("Подключение…")
        val presets = row()
        for (name in listOf("smooth", "balance", "quality")) {
            presetButtons[name] = button(presets, names.getValue(name)) { applyConfig(cfg.select(name)) }
        }
        settings = label(16f)
        fun slider(title: String, maximum: Int, update: (Int) -> Unit): SeekBar {
            label(15f).text = title
            return SeekBar(this).apply {
                max = maximum
                page.addView(this, LinearLayout.LayoutParams(-1, dp(40)))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                        if (user) settings.text = names[cfg.preset] + " · Зум · " + value + "%"
                    }

                    override fun onStopTrackingTouch(bar: SeekBar) {
                        update(bar.progress)
                    }
                })
            }
        }
        zoomBar = slider("Зум", 100) { applyConfig(cfg.copy(zoom = (it / 100f).coerceIn(0f, 1f))) }
        drawSettings()
        status.text = "Ожидание разрешений"
        val wanted = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31 && declares(Manifest.permission.BLUETOOTH_CONNECT)) {
            wanted.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 10)
    }

    private fun declares(permission: String): Boolean = runCatching {
        packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().contains(permission)
    }.getOrDefault(false)

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun drawSettings() {
        settings.text = names[cfg.preset] + " · Зум " + Math.round(cfg.zoom * 100) + "%"
        if (cfg.recording) settings.append(" · ● ЗАПИСЬ")
        zoomBar.progress = Math.round(cfg.zoom * 100)
        flipButton.text = if (cfg.facing == "back") "На фронтальную" else "На основную"
        shutterButton.text = if (cfg.recording) "Стоп видео" else "Фото · видео"
        shutterButton.setTextColor(if (cfg.recording) 0xffff6b6b.toInt() else Color.WHITE)
        presetButtons.forEach { (key, b) -> b.setTextColor(if (key == cfg.preset) 0xff81efd0.toInt() else Color.WHITE) }
    }

    private fun onShutterTap() {
        val service = stream ?: return
        if (cfg.recording) service.stopVideo()
        else service.capturePhoto(System.currentTimeMillis().toString())
    }

    private fun onShutterHold() {
        val service = stream ?: return
        if (!cfg.recording) service.startVideo()
    }

    private fun drawConnection(value: String) {
        connectionView.text = "Связь: $value"
        val online = value.startsWith("Подключён") || value.startsWith("Mock · локальный")
        connectionView.setTextColor(if (online) 0xff81efd0.toInt() else 0xffffc857.toInt())
        syncButton.text = if (value.startsWith("Синхронизация")) "Синхронизация…" else "Синхронизировать с браслетом"
        syncButton.isEnabled = !value.startsWith("Синхронизация")
    }

    private fun syncWithBand() {
        val service = stream
        if (service != null) {
            service.syncBand()
        } else if (live) {
            startStreaming()
        }
    }

    private fun applyConfig(new: Config) {
        val service = stream
        if (service != null) {
            service.updateConfig(new)
        } else {
            cfg = new
            lastCfg = new
            prefs.edit().putString("cfg", new.json().toString()).apply()
            drawSettings()
        }
    }

    private fun drawBackground() {
        lockButton.text = if (backgroundEnabled) "Снимать при блокировке: вкл" else "Снимать при блокировке: выкл"
        lockButton.setTextColor(if (backgroundEnabled) 0xff81efd0.toInt() else Color.WHITE)
    }

    private fun toggleBackground() {
        backgroundEnabled = !backgroundEnabled
        prefs.edit().putBoolean("backgroundEnabled", backgroundEnabled).apply()
        drawBackground()
    }

    private fun startStreaming() {
        if (!live) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Ожидание разрешения камеры"
            return
        }
        val intent = Intent(this, CameraStreamService::class.java).setAction(CameraStreamService.ACTION_START)
        try {
            startForegroundService(intent)
        } catch (e: Exception) {
            status.text = "Не удалось запустить службу: ${e.localizedMessage}"
            return
        }
        if (!bound) {
            bound = bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (!bound) status.text = "Не удалось подключиться к службе"
        }
    }

    private fun detach() {
        if (bound) {
            stream?.setListener(null)
            runCatching { unbindService(connection) }
            bound = false
        }
        stream = null
    }

    private fun stopStreaming() {
        stream?.let {
            it.setListener(null)
            it.releaseNow()
        }
        detach()
        stopService(Intent(this, CameraStreamService::class.java))
    }

    override fun onState(state: CameraStreamService.Snapshot) {
        status.text = state.status
        drawConnection(state.connection)
        if (state.cfg != lastCfg) {
            cfg = state.cfg
            lastCfg = state.cfg
            drawSettings()
        }
    }

    override fun onStart() {
        super.onStart()
        live = true
        startStreaming()
    }

    override fun onStop() {
        live = false
        if (backgroundEnabled) {
            stream?.detachPreview()
            detach()
        } else {
            stopStreaming()
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (bound) detach()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 10) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Проверьте разрешение камеры в настройках Android"
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Без уведомлений кнопка «Остановить» не будет видна на экране блокировки", Toast.LENGTH_LONG).show()
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Без доступа к микрофону видео будет записываться без звука", Toast.LENGTH_LONG).show()
        }
        startStreaming()
    }
}
