package com.bandcam.app

import android.content.Context
import android.os.*
import android.util.Log
import org.json.JSONObject

class Transport(context: Context, private val status: (String)->Unit, private val command: (JSONObject)->Unit): Link {
    private val handler=Handler(Looper.getMainLooper())
    private var count=0
    private var bytes=0
    private var start=0L
    private var active=false
    override fun start() {
        active=true
        start=SystemClock.elapsedRealtime()
        status("Mock · локальный приёмник")
        command(packet("cmd").put("a","start_stream"))
    }
    override fun stop() { active=false; handler.removeCallbacksAndMessages(null) }
    override fun reconnect() {
        if (!active) return
        status("Mock · синхронизация…")
        handler.post {
            if (!active) return@post
            command(packet("cmd").put("a","start_stream"))
            status("Mock · локальный приёмник")
        }
    }
    override fun send(message: JSONObject, done: (Boolean)->Unit) {
        handler.post {
            done(true)
            if (message.optString("t")=="frame") {
                if (message.getInt("i")==0) bytes=0
                bytes+=message.getString("data").length
                if (message.getInt("i")+1==message.getInt("n")) {
                    count++
                    val elapsed=SystemClock.elapsedRealtime()-start
                    if (elapsed>=1000) {
                        Log.i("BandCam","Mock JPEG ~"+bytes*3/4+" bytes; FPS="+(count*1000.0/elapsed))
                        count=0; start=SystemClock.elapsedRealtime()
                    }
                    command(packet("cmd").put("a","ack").put("id",message.getLong("id")))
                }
            }
        }
    }
}
