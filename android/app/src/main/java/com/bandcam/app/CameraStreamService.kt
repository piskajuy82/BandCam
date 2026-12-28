package com.bandcam.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import android.widget.Toast
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/** Foreground service that owns CameraX, video recording, the frame pump and the Interconnect link. */
class CameraStreamService : Service(), LifecycleOwner {
    companion object {
        const val ACTION_START = "com.bandcam.app.action.START_STREAM"
        const val ACTION_STOP = "com.bandcam.app.action.STOP_STREAM"
        private const val CHANNEL_ID = "bandcam_capture"
        private const val NOTIFICATION_ID = 4242
    }

    data class Snapshot(val status: String, val cfg: Config, val connection: String)
    fun interface Listener { fun onState(state: Snapshot) }
    inner class LocalBinder : Binder() { fun service(): CameraStreamService = this@CameraStreamService }

    private val binder = LocalBinder()
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("camera", MODE_PRIVATE) }

    private lateinit var link: Link
    private lateinit var pump: FramePump
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var stoppingVideo = false
    private var previewProvider: Preview.SurfaceProvider? = null
    @Volatile private var rotation = Surface.ROTATION_0
    @Volatile private var cfg = Config()
    @Volatile private var running = false
    private var foreground = false
    private var capturing = false
    private var status = "Запуск камеры"
    private var connection = "Поиск браслета…"
    private var listener: Listener? = null

    override fun onCreate() {
        super.onCreate()
        registry.currentState = Lifecycle.State.CREATED
        createChannel()
        runCatching { cfg = Config.read(JSONObject(prefs.getString("cfg", "{}") ?: "{}")) }
        link = Transport(this, ::onLinkStatus, ::command)
        pump = FramePump(link) {}
    }

    private fun onLinkStatus(text: String) {
        connection = text
        publish()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            return START_NOT_STICKY
        }
        if (!enterForeground()) return START_NOT_STICKY
        startEngine()
        return START_NOT_STICKY
    }

    private fun enterForeground(): Boolean {
        val notification = buildNotification()
        val candidates = mutableListOf<Int>()
        val connected = if (canUseConnectedDevice()) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        val microphone = if (canUseMicrophone()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or connected
        if (microphone != 0) candidates.add(base or microphone)
        candidates.add(base)
        if (base != ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) {
            candidates.add(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        }
        for (types in candidates.distinct()) {
            try {
                startForeground(NOTIFICATION_ID, notification, types)
                foreground = true
                return true
            } catch (e: SecurityException) {
                Log.w("BandCam", "FGS types $types rejected", e)
            }
        }
        status = "Нет разрешения на фоновую камеру"
        publish()
        stopSelf()
        return false
    }

    private fun canUseConnectedDevice(): Boolean {
        if (!declaresPermission(Manifest.permission.BLUETOOTH_CONNECT)) return false
        if (Build.VERSION.SDK_INT < 31) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun canUseMicrophone(): Boolean =
        declaresPermission(Manifest.permission.RECORD_AUDIO) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun declaresPermission(permission: String): Boolean = runCatching {
        packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().contains(permission)
    }.getOrDefault(false)

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "Трансляция камеры", NotificationManager.IMPORTANCE_LOW).apply {
            description = "BandCam · видоискатель, запись видео и дистанционный затвор"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPending = PendingIntent.getActivity(this, 1, open, flags)
        val stopIntent = Intent(this, CameraStreamService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, 2, stopIntent, flags)
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_camera), "Остановить", stopPending
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_camera)
            .setContentTitle("Камера активна")
            .setContentText("Трансляция и запись в фоне · нажмите «Остановить», чтобы завершить")
            .setContentIntent(openPending)
            .addAction(stopAction)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
    }

    fun setListener(value: Listener?) {
        listener = value
        if (value != null) publish()
    }

    private fun publish() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { publish() }
            return
        }
        listener?.onState(Snapshot(status, cfg, connection))
    }

    private fun startEngine() {
        if (running) return
        running = true
        status = "Запуск камеры"
        registry.currentState = Lifecycle.State.RESUMED
        link.start()
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!running) return@addListener
            runCatching {
                val cameras = future.get()
                provider = cameras
                val alternate = if (cfg.facing == "back") "front" else "back"
                if (!cameras.hasCamera(selector(cfg.facing)) && cameras.hasCamera(selector(alternate))) {
                    updateConfig(cfg.copy(facing = alternate, zoom = 0f))
                }
                if (bind(cfg.facing) && (status == "Запуск камеры" || status == "Камера недоступна" ||
                        status.startsWith("Ошибка камеры"))) status = "Камера активна"
            }.onFailure { status = "Ошибка камеры: ${it.localizedMessage}" }
            publish()
        }, mainExecutor)
    }

    private fun selector(facing: String) =
        if (facing == "front") CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    private fun newRecorder(): Recorder = Recorder.Builder()
        .setQualitySelector(
            QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))
        )
        .build()

    /** Binds analysis + capture, or analysis + video while recording. ImageCapture is omitted during video. */
    private fun bind(facing: String, withVideo: Boolean = false): Boolean {
        val cameras = provider ?: return false
        capture = null
        return runCatching {
            cameras.unbindAll()
            camera = null
            videoCapture = null
            val target = rotation
            val analysis = ImageAnalysis.Builder().setTargetRotation(target)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(320, 240), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(worker) { pump.analyze(it, cfg) }
            val useCases = mutableListOf<UseCase>(analysis)
            var shutter: ImageCapture? = null
            var video: VideoCapture<Recorder>? = null
            if (withVideo) {
                val recorder = newRecorder()
                val captureVideo = VideoCapture.Builder(recorder).setTargetRotation(target).build()
                video = captureVideo
                useCases.add(captureVideo)
            } else {
                shutter = ImageCapture.Builder().setTargetRotation(target)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
                useCases.add(shutter)
            }
            previewProvider?.let { surface ->
                val preview = Preview.Builder().setTargetRotation(target).build()
                preview.setSurfaceProvider(surface)
                useCases.add(preview)
            }
            camera = cameras.bindToLifecycle(this, selector(facing), *useCases.toTypedArray())
            capture = shutter
            videoCapture = video
            applyZoom(cfg.zoom)
        }.onFailure {
            camera = null
            capture = null
            videoCapture = null
            status = "Ошибка камеры: ${it.localizedMessage}"
        }.isSuccess
    }

    private fun applyZoom(value: Float) {
        val cam = camera ?: return
        runCatching { cam.cameraControl.setLinearZoom(value.coerceIn(0f, 1f)) }
            .onFailure { Log.w("BandCam", "Zoom failed", it) }
    }

    fun attachPreview(view: PreviewView?) {
        if (!running) return
        rotation = view?.display?.rotation ?: rotation
        previewProvider = view?.surfaceProvider
        if (recording != null || cfg.recording) {
            publish()
            return
        }
        if (provider == null) { publish(); return }
        if (bind(cfg.facing) && (status == "Запуск камеры" || status == "Камера недоступна" ||
                status.startsWith("Ошибка камеры"))) status = "Камера активна"
        publish()
    }

    /** Drops only the UI preview surface so streaming and video recording continue in the background. */
    fun detachPreview() {
        previewProvider = null
        if (!running || recording != null || cfg.recording || provider == null) return
        bind(cfg.facing)
    }

    fun focus(point: MeteringPoint) {
        val cam = camera ?: return
        runCatching {
            cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
        }.onFailure { Log.w("BandCam", "Focus failed", it) }
    }

    private fun persistConfig() {
        prefs.edit().putString("cfg", cfg.copy(recording = false).json().toString()).apply()
    }

    fun updateConfig(new: Config) {
        val clean = new.copy(
            preset = if (new.preset in PRESETS) new.preset else cfg.preset,
            facing = if (new.facing == "front") "front" else "back",
            zoom = new.zoom.coerceIn(0f, 1f),
            recording = cfg.recording
        )
        val zoomChanged = clean.zoom != cfg.zoom || clean.facing != cfg.facing
        val streamChanged = clean.preset != cfg.preset || clean.facing != cfg.facing
        cfg = clean
        persistConfig()
        if (streamChanged) pump.resetKey()
        if (zoomChanged) applyZoom(cfg.zoom)
        publish()
        link.send(cfg.json())
    }

    fun flip() {
        if (recording != null || cfg.recording) {
            status = "Остановите запись, чтобы сменить камеру"
            publish()
            return
        }
        val next = if (cfg.facing == "front") "back" else "front"
        if (provider?.hasCamera(selector(next)) != true) {
            status = "Эта камера недоступна"
            publish()
            return
        }
        if (bind(next)) updateConfig(cfg.copy(facing = next, zoom = 0f)) else bind(cfg.facing)
    }

    private fun setRecordingState(active: Boolean) {
        cfg = cfg.copy(recording = active)
        persistConfig()
        publish()
        link.send(cfg.json())
    }

    private fun failVideo(message: String) {
        recording = null
        stoppingVideo = false
        if (cfg.recording) setRecordingState(false)
        status = message
        publish()
        if (running) bind(cfg.facing)
    }

    fun startVideo() {
        if (!running || recording != null || cfg.recording || stoppingVideo) return
        if (capturing) {
            status = "Подождите: идёт снимок"
            publish()
            return
        }
        if (!bind(cfg.facing, withVideo = true)) {
            failVideo("Не удалось включить запись видео")
            return
        }
        val video = videoCapture ?: run {
            failVideo("Видео недоступно на этой камере")
            return
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "BandCam-" + System.currentTimeMillis() + ".mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/BandCam")
        }
        val options = MediaStoreOutputOptions.Builder(
            contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()
        var pending: PendingRecording = video.output.prepareRecording(this, options)
        if (canUseMicrophone()) {
            pending = runCatching { pending.withAudioEnabled() }.getOrElse { pending }
        }
        try {
            recording = pending.start(mainExecutor) { event -> onVideoEvent(event) }
            stoppingVideo = false
            status = "Запись видео"
            setRecordingState(true)
        } catch (e: Exception) {
            Log.w("BandCam", "Video start failed", e)
            failVideo("Ошибка записи видео: ${e.localizedMessage}")
        }
    }

    fun stopVideo() {
        val active = recording
        if (active == null) {
            if (cfg.recording) setRecordingState(false)
            return
        }
        if (stoppingVideo) return
        stoppingVideo = true
        status = "Сохранение видео…"
        setRecordingState(false)
        try {
            active.stop()
        } catch (e: Exception) {
            Log.w("BandCam", "Video stop failed", e)
            failVideo("Ошибка остановки видео: ${e.localizedMessage}")
        }
    }

    fun toggleVideo() {
        if (recording != null || cfg.recording) stopVideo() else startVideo()
    }

    /** Re-sends the handshake / cfg so the companion refreshes stream state and settings. */
    fun syncBand() {
        if (!running) {
            publish()
            return
        }
        connection = "Синхронизация с браслетом…"
        publish()
        link.reconnect()
        // If the node is already known, push the current cfg immediately as well; a visible
        // companion will also request start_stream after receiving ready.
        link.send(cfg.json())
    }

    private fun onVideoEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Start -> {
                if (running) {
                    status = "Запись видео"
                    publish()
                }
            }
            is VideoRecordEvent.Finalize -> {
                val wasRunning = running
                recording = null
                stoppingVideo = false
                if (cfg.recording) {
                    cfg = cfg.copy(recording = false)
                    persistConfig()
                }
                if (!wasRunning) return
                if (event.hasError()) {
                    status = "Ошибка видео (${event.error})"
                    Toast.makeText(this, "Не удалось сохранить видео", Toast.LENGTH_SHORT).show()
                } else {
                    status = "Видео сохранено"
                    Toast.makeText(this, "Видео сохранено", Toast.LENGTH_SHORT).show()
                }
                publish()
                link.send(cfg.json())
                bind(cfg.facing)
            }
            is VideoRecordEvent.Status -> Unit
        }
    }

    fun capturePhoto(request: String) {
        val shutter = capture
        if (!running || shutter == null || capturing) {
            if (running && (recording != null || cfg.recording)) {
                status = "Фото недоступно во время записи"
                publish()
            }
            link.send(packet("photo_error").put("request", request))
            return
        }
        capturing = true
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "BandCam-" + System.currentTimeMillis() + ".jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BandCam")
        }
        val dest = ImageCapture.OutputFileOptions.Builder(
            contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ).build()
        shutter.takePicture(dest, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                capturing = false
                if (running) {
                    link.send(packet("photo_ok").put("request", request))
                    Toast.makeText(this@CameraStreamService, "Фото сохранено", Toast.LENGTH_SHORT).show()
                }
            }

            override fun onError(error: ImageCaptureException) {
                capturing = false
                if (running) {
                    link.send(packet("photo_error").put("request", request))
                    status = error.localizedMessage ?: "Ошибка фото"
                    publish()
                }
            }
        })
    }

    private fun command(j: JSONObject) {
        if (!running) return
        when (j.optString("a")) {
            "start_stream" -> {
                pump.setPlayout(j.optInt("buffer", 200))
                pump.compact(j.optBoolean("batch"))
                pump.negotiate(j.optInt("part", 2048), j.optBoolean("fast"), j.optInt("window", 1))
                pump.enable(true)
                link.send(cfg.json())
            }
            "set_buffer" -> pump.setPlayout(j.optInt("ms", 200))
            "stop_stream" -> pump.enable(false)
            "report" -> pump.feedback(j.optLong("id"))
            "ack", "drop" -> pump.ack(j.optLong("id"), j.optString("a") == "ack")
            "flip_camera" -> flip()
            "set_preset" -> updateConfig(cfg.select(j.optString("preset")))
            "set_zoom" -> updateConfig(
                cfg.copy(zoom = j.optDouble("value", cfg.zoom.toDouble()).toFloat().coerceIn(0f, 1f))
            )
            "start_video" -> startVideo()
            "stop_video" -> stopVideo()
            "toggle_video" -> toggleVideo()
            "take_photo" -> capturePhoto(j.optString("request"))
        }
    }

    /** Synchronously releases CameraX, an active recording and Interconnect; safe to call more than once. */
    fun releaseNow() {
        running = false
        val active = recording
        recording = null
        stoppingVideo = false
        if (active != null) runCatching { active.stop() }
        if (cfg.recording) {
            cfg = cfg.copy(recording = false)
            persistConfig()
        }
        if (::pump.isInitialized) runCatching { pump.enable(false) }
        if (::link.isInitialized) runCatching { link.stop() }
        provider?.unbindAll()
        provider = null
        camera = null
        capture = null
        videoCapture = null
        previewProvider = null
        connection = "Не подключено"
        if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            registry.currentState = Lifecycle.State.CREATED
        }
    }

    private fun stopCapture() {
        releaseNow()
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        status = "Остановлено"
        publish()
        stopSelf()
    }

    override fun onDestroy() {
        releaseNow()
        worker.shutdown()
        registry.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }
}
