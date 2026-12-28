package com.bandcam.app

import org.json.JSONObject

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.camera.core.ImageProxy
import java.util.concurrent.atomic.AtomicLong

class FramePump(private val link: Link, private val delivered: (Int) -> Unit) {
    private companion object {
        const val MAX_BATCH_FRAMES = 6
        const val BATCH_ID_STRIDE = 6L
        const val MAX_PRIOR_FRAMES = 5
        // Delta key prefix; both sender and band keep and skip at most this many bytes.
        const val KEY_PREFIX = 1024
        const val MIN_SKIP = 128
        // Raw frames larger than this are not kept as prepared prior frames.
        const val MAX_PRIOR_BYTES = 4096
        // Keep every real JSON message well below the Interconnect packet ceiling.
        const val MAX_BATCH_BYTES = 3900
        const val MAX_FRAME_DATA = 3800
        const val MAX_DELTA_DATA = 3780
        const val MAX_MULTI_DATA = 2800
    }
    private data class Prepared(val jpeg: ByteArray, val cfg: Config, val at: Long)
    private val main = Handler(Looper.getMainLooper())
    private val slot = AtomicLong(0)
    private val extra = AtomicLong(0)
    @Volatile private var overlap = false
    private val sequence = AtomicLong(SystemClock.elapsedRealtime())
    @Volatile private var enabled = false
    @Volatile private var partSize = 2048
    var roundTripMs = 0L
        private set
    var parts = 0
        private set
    @Volatile var batchFrames = 0
        private set
    @Volatile var lastMessageChars = 0
        private set
    @Volatile var lastJpegBytes = 0
        private set
    @Volatile var lastSkipBytes = 0
        private set
    private data class Sample(val at: Long, val encoding: Long, val sdk: Long)
    private val samples = java.util.ArrayDeque<Sample>()
    private var measuredConfig: Config? = null
    fun timings(now: Long): String {
        while (samples.isNotEmpty() && samples.first.at < now - 15000) samples.removeFirst()
        if (samples.isEmpty()) return "Замер: ожидание кадров"
        return "За 15 с · "+samples.size+" отправок\nКодирование "+samples.sumOf { it.encoding } / samples.size+
            " мс · SDK "+samples.sumOf { it.sdk } / samples.size+" мс"
    }
    private var began = 0L
    @Volatile var pipelined = false
        private set
    @Volatile private var lastSeen = 0L
    @Volatile private var lastSent = 0L
    @Volatile private var lastProbe = 0L
    fun feedback(id: Long) { lastSeen = maxOf(lastSeen,id.coerceAtMost(lastSent)) }
    fun negotiate(maxPart: Int, fast: Boolean, window: Int) {
        overlap = fast && window >= 2
        pipelined = fast
        lastSeen = lastSent
        partSize = if (maxPart >= 4096) 4096 else 2048
    }

    @Volatile private var packing = false
    @Volatile private var generation = 0
    @Volatile private var playoutMs = 200
    fun setPlayout(ms: Int) { playoutMs = ms.coerceIn(0, 1000) }
    private var key = ByteArray(0)
    private var keyId = 0L
    private val preparedFrames = java.util.ArrayDeque<Prepared>()
    private var encoderGeneration = -1
    fun compact(value: Boolean) { packing=value; generation++ }
    /** Preset/facing change: the next analysis frame drops the old delta key and prepared frames. */
    fun resetKey() { generation++; nextAt = 0.0 }

    private fun installKey(jpeg: ByteArray, id: Long) {
        key = jpeg.copyOfRange(0, minOf(KEY_PREFIX, jpeg.size))
        keyId = id
    }
    private fun compactFrame(jpeg: ByteArray, id: Long): JSONObject {
        var prefix=0
        while(prefix<key.size && prefix<jpeg.size-1 && key[prefix]==jpeg[prefix]) prefix++
        val full=prefix<MIN_SKIP
        if(full) {
            installKey(jpeg,id)
            prefix=0
        }
        return JSONObject().put("id",id).put("base",keyId).put("skip",prefix)
            .put("data",Base64.encodeToString(jpeg,prefix,jpeg.size-prefix,Base64.NO_WRAP))
    }
    @Volatile private var nextAt = 0.0 // analysis executor only, reset on config changes
    private var jpegSize = 0
    private var sent = false
    private var acknowledged = false
    fun enable(value: Boolean) {
        enabled = value
        nextAt = 0.0
        if (!value) {
            generation++
            extra.set(0)
            samples.clear()
            slot.set(0)
            main.removeCallbacksAndMessages(null)
        }
    }
    private fun advance(now: Long, fps: Int) {
        val interval = 1000.0 / fps
        nextAt += interval
        // After a real stall skip the backlog; otherwise keep the absolute cadence without drift.
        if (nextAt < now - interval) nextAt = now + interval
    }
    fun analyze(image: ImageProxy, cfg: Config) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (!enabled || now.toDouble() < nextAt) return
            val epoch=generation
            if (encoderGeneration!=epoch) { key=ByteArray(0); preparedFrames.clear(); encoderGeneration=epoch }
            if (slot.get()!=0L) {
                if (packing && cfg.fps>=8) {
                    advance(now, cfg.fps)
                    val jpeg=encode(image,cfg)
                    if (jpeg.size<=MAX_PRIOR_BYTES) {
                        preparedFrames.addLast(Prepared(jpeg,cfg,now))
                        while (preparedFrames.size>MAX_PRIOR_FRAMES) preparedFrames.removeFirst()
                    } else {
                        // A heavy frame cannot be batched, so older prepared frames are already stale.
                        preparedFrames.clear()
                    }
                }
                return
            }
            // Allow up to 16 frames of feedback lag: with 6-frame batches, a 450 ms playout queue
            // and reports every fourth shown frame, a smaller threshold would throttle normal streaming.
            if (pipelined && lastSent-lastSeen >= (if(packing) BATCH_ID_STRIDE * 16 else 4L) && now-lastProbe<1200) return
            val id = sequence.addAndGet(if(packing) BATCH_ID_STRIDE else 1L)
            if (!slot.compareAndSet(0,id)) return
            advance(now, cfg.fps)
            try {
                val jpeg = encode(image,cfg)
                val priorFrames = preparedFrames.toList()
                preparedFrames.clear()
                // With a larger playout buffer the band can show frames captured while the SDK was busy.
                // With buffer=0 only the freshest prepared frame is worth sending.
                val maxPriorAge = (playoutMs + 80).coerceAtLeast(120).toLong()
                var bundle: JSONObject? = null
                var skipBytes = 0
                var baseId = 0L
                if (packing) {
                    val objects = ArrayList<JSONObject>()
                    // Older frames go first and reference the current key. The current frame may rotate
                    // the key afterwards without invalidating these already-built deltas.
                    for (i in priorFrames.indices) {
                        val prior = priorFrames[i]
                        if (prior.cfg == cfg && now - prior.at in 0L..maxPriorAge && prior.jpeg.size <= MAX_PRIOR_BYTES) {
                            var skip = 0
                            while (skip < key.size && skip < prior.jpeg.size - 1 && key[skip] == prior.jpeg[skip]) skip++
                            if (skip >= MIN_SKIP) {
                                objects.add(
                                    JSONObject().put("id", id - (priorFrames.size - i)).put("base", keyId)
                                        .put("skip", skip).put("at", prior.at)
                                        .put("data", Base64.encodeToString(prior.jpeg, skip, prior.jpeg.size - skip, Base64.NO_WRAP))
                                )
                            }
                        }
                    }
                    val current = compactFrame(jpeg, id).put("at", now)
                    skipBytes = current.optInt("skip", 0)
                    baseId = current.optLong("base", 0L)
                    objects.add(current)
                    // Measure item lengths once instead of re-serializing the whole batch in the loop.
                    val lengths = IntArray(objects.size) { objects[it].toString().length }
                    val overhead = packet("batch").put("items", org.json.JSONArray()).toString().length
                    var total = overhead
                    for (i in lengths.indices) {
                        total += lengths[i]
                        if (i > 0) total += 1
                    }
                    var first = 0
                    while (first < objects.size - 1 && total > MAX_BATCH_BYTES) {
                        total -= lengths[first] + 1
                        first++
                    }
                    if (total <= MAX_BATCH_BYTES) {
                        val items = org.json.JSONArray()
                        for (i in first until objects.size) items.put(objects[i])
                        bundle = packet("batch").put("items", items)
                    }
                }
                var deltaPayload = false
                if (bundle == null) {
                    if (skipBytes > 0) {
                        // Too large for one batch: keep the delta and send its compact payload in chunks.
                        deltaPayload = true
                    } else {
                        // Full/chunked frame; the band also installs a completed full frame as the new key.
                        installKey(jpeg, id)
                    }
                }
                val chunks: List<String> = if (bundle != null) listOf("") else {
                    val payload = if (deltaPayload) jpeg.copyOfRange(skipBytes, jpeg.size) else jpeg
                    val data = Base64.encodeToString(payload, Base64.NO_WRAP)
                    val single = if (deltaPayload) MAX_DELTA_DATA else MAX_FRAME_DATA
                    if (data.length <= single && data.length <= partSize) listOf(data)
                    else data.chunked(minOf(partSize, MAX_MULTI_DATA))
                }
                val batchCount = bundle?.optJSONArray("items")?.length() ?: 1
                val messageChars = bundle?.toString()?.length ?: run {
                    val probe = packet("frame").put("id", id).put("i", 0).put("n", chunks.size).put("data", chunks[0])
                    if (pipelined) probe.put("fast", true)
                    if (deltaPayload) probe.put("base", baseId).put("skip", skipBytes)
                    probe.toString().length
                }
                val encodingMs = SystemClock.elapsedRealtime() - now
                if (jpeg.size > 98304 || chunks.size > 64) { slot.compareAndSet(id,0); return }
                main.post {
                    if (!enabled || slot.get()!=id) { slot.compareAndSet(id,0); return@post }
                    began = now
                    parts = chunks.size
                    batchFrames = batchCount
                    lastMessageChars = messageChars
                    lastJpegBytes = jpeg.size
                    lastSkipBytes = skipBytes
                    lastSent=id
                    lastProbe=now
                    jpegSize = jpeg.size
                    sent = false
                    acknowledged = false
                    if (measuredConfig != cfg) { samples.clear(); measuredConfig = cfg }
                    val sdkStart = SystemClock.elapsedRealtime()
                    val idToken = Any()
                    if (bundle==null && overlap && chunks.size==1 && extra.compareAndSet(0,id)) {
                        slot.compareAndSet(id,0)
                        val message=packet("frame").put("id",id).put("i",0).put("n",1)
                            .put("fast",true).put("data",chunks[0])
                        if (deltaPayload) message.put("base",baseId).put("skip",skipBytes)
                        main.postAtTime({ extra.compareAndSet(id,0) },idToken,SystemClock.uptimeMillis()+3000)
                        link.send(message) { ok ->
                            main.removeCallbacksAndMessages(idToken)
                            if (extra.compareAndSet(id,0)) {
                                if (ok) {
                                    val end=SystemClock.elapsedRealtime()
                                    samples.addLast(Sample(end,encodingMs,end-sdkStart))
                                    roundTripMs=end-now
                                    delivered(jpeg.size)
                                } else {
                                    overlap=false
                                }
                            }
                        }
                        return@post
                    }
                    fun sendPart(i: Int) {
                        val msg = packet("frame").put("id",id).put("i",i).put("n",chunks.size).put("data",chunks[i])
                        if (pipelined) msg.put("fast",true)
                        if (deltaPayload) msg.put("base",baseId).put("skip",skipBytes)
                        main.removeCallbacksAndMessages(idToken)
                        main.postAtTime({ slot.compareAndSet(id,0) },idToken,SystemClock.uptimeMillis()+3000)
                        link.send(bundle ?: msg) { ok ->
                            main.removeCallbacksAndMessages(idToken)
                            if (slot.get()==id) {
                                if (!ok) {
                                    slot.compareAndSet(id,0)
                                } else {
                                    if (i+1<chunks.size) sendPart(i+1)
                                    else {
                                        val completed = SystemClock.elapsedRealtime()
                                        samples.addLast(Sample(completed, encodingMs, completed-sdkStart))
                                        sent = true
                                        if (pipelined) {
                                            acknowledged=true
                                            finish(id)
                                            return@send
                                        }
                                        finish(id)
                                        main.postDelayed({
                                            slot.compareAndSet(id,0)
                                        },3000)
                                    }
                                }
                            }
                        }
                    }
                    sendPart(0)
                }
            } catch (e: Exception) { slot.compareAndSet(id,0); Log.w("BandCam","Frame skipped",e) }
        } finally { image.close() }
    }
    fun ack(id: Long, ok: Boolean) {
        if (slot.get()!=id || id==0L) return
        if (!ok) { slot.compareAndSet(id,0); return }
        acknowledged = true
        finish(id)
    }
    private fun finish(id: Long) {
        if (sent && acknowledged && slot.compareAndSet(id,0)) {
            roundTripMs = SystemClock.elapsedRealtime() - began
            delivered(jpegSize)
        }
    }
}
