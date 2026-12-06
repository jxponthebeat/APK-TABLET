package app.tessera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Packet layout (matches server/server.js):
 *   [type:1][timestampUs:8 big-endian][payload]
 *   1 = H.264 config (Annex B SPS/PPS), 2 = key frame, 3 = delta frame, 4 = PCM s16le 48 kHz stereo
 */
class MirrorService : Service() {
    companion object { @Volatile var running = false }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var surface: Surface? = null
    private var audio: AudioRecord? = null
    private var wake: PowerManager.WakeLock? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    @Volatile private var ws: WebSocket? = null
    @Volatile private var lastConfig: ByteArray? = null
    @Volatile private var needKey = true
    @Volatile private var stopping = false
    private var url = ""
    private var key = ""

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { shutdown(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        val data = intent?.getParcelableExtra<Intent>("data")
        val code = intent?.getIntExtra("code", 0) ?: 0
        url = intent?.getStringExtra("url").orEmpty(); key = intent?.getStringExtra("key").orEmpty()
        if (data == null || url.isEmpty()) { stopSelf(); return START_NOT_STICKY }

        startAsForeground()
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mgr.getMediaProjection(code, data)
        // Android 14+ requires a callback before creating the virtual display.
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { shutdown() } }
        }, main)

        running = true; stopping = false
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tessera:stream").apply { acquire() }
        connect()
        try { startVideo() } catch (e: Exception) { shutdown(); return START_NOT_STICKY }
        try { startAudio() } catch (_: Exception) { /* video-only if audio capture is refused */ }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val ch = "tessera"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(ch, "Streaming", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, MirrorService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, ch).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Tessera is streaming").setContentText("Screen and sound are going to your PC")
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    /* ---------------- network ---------------- */
    private fun base(): String {
        var s = url.trim().trimEnd('/')
        s = s.replaceFirst(Regex("^http", RegexOption.IGNORE_CASE), "ws")
        return if (Regex("^wss?://", RegexOption.IGNORE_CASE).containsMatchIn(s)) s else "ws://$s"
    }

    private fun connect() {
        if (stopping) return
        val req = Request.Builder().url(base() + "/ingest?key=" + java.net.URLEncoder.encode(key, "UTF-8")).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(w: WebSocket, r: Response) { needKey = true; lastConfig?.let { w.send(it.toByteString()) }; requestSync() }
            override fun onMessage(w: WebSocket, text: String) { if (text == "keyframe") requestSync() }
            override fun onClosed(w: WebSocket, code: Int, reason: String) { retry(w) }
            override fun onFailure(w: WebSocket, t: Throwable, r: Response?) { retry(w) }
        })
    }

    private fun retry(w: WebSocket) {
        if (ws === w) ws = null
        if (!stopping) main.postDelayed({ if (ws == null) connect() }, 1500)
    }

    private fun send(pkt: ByteArray, type: Int) {
        val w = ws ?: return
        val q = w.queueSize()
        when (type) {
            3 -> { if (needKey) return; if (q > 1_500_000) { needKey = true; requestSync(); return } }
            4 -> if (q > 1_000_000) return
            2 -> needKey = false
        }
        w.send(pkt.toByteString())
    }

    private fun requestSync() {
        try { encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {}
    }

    /* ---------------- video ---------------- */
    private fun startVideo() {
        val dm = resources.displayMetrics
        val scale = min(1f, 1920f / max(dm.widthPixels, dm.heightPixels))
        val w = max(16, ((dm.widthPixels * scale).toInt() / 16) * 16)
        val h = max(16, ((dm.heightPixels * scale).toInt() / 16) * 16)

        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        fun fmt(rich: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 10_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)   // keep frames flowing on a still screen
            if (rich) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)                      // real-time
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
            }
        }
        try { enc.configure(fmt(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
        catch (_: Exception) { enc.reset(); enc.configure(fmt(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
        surface = enc.createInputSurface(); enc.start(); encoder = enc

        display = projection!!.createVirtualDisplay("tessera", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)

        videoThread = Thread({
            val info = MediaCodec.BufferInfo()
            while (running) {
                val e = encoder ?: break
                val i = try { e.dequeueOutputBuffer(info, 100_000) } catch (_: Exception) { break }
                if (i < 0) continue
                if (info.size > 0) {
                    val buf = e.getOutputBuffer(i)!!
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    val type = when {
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> 1
                        info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 -> 2
                        else -> 3
                    }
                    val pkt = ByteArray(9 + info.size)
                    ByteBuffer.wrap(pkt).put(type.toByte()).putLong(info.presentationTimeUs)
                    buf.get(pkt, 9, info.size)
                    if (type == 1) lastConfig = pkt
                    send(pkt, type)
                }
                try { e.releaseOutputBuffer(i, false) } catch (_: Exception) { break }
            }
        }, "tessera-video").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    /* ---------------- audio ---------------- */
    private fun startAudio() {
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val af = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val chunk = 960 * 4                                   // 20 ms of stereo s16
        val minBuf = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder().setAudioFormat(af).setAudioPlaybackCaptureConfig(cfg)
            .setBufferSizeInBytes(max(minBuf, chunk * 4)).build()
        rec.startRecording(); audio = rec
        audioThread = Thread({
            while (running) {
                val pkt = ByteArray(9 + chunk)
                var got = 0
                while (got < chunk && running) {
                    val n = rec.read(pkt, 9 + got, chunk - got)
                    if (n <= 0) break
                    got += n
                }
                if (got < chunk) { if (!running) break else continue }
                ByteBuffer.wrap(pkt).put(4.toByte()).putLong(System.nanoTime() / 1000)
                send(pkt, 4)
            }
        }, "tessera-audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    /* ---------------- teardown ---------------- */
    private fun shutdown() {
        if (stopping && !running) return
        stopping = true; running = false
        try { videoThread?.join(300) } catch (_: Exception) {}
        try { audioThread?.join(300) } catch (_: Exception) {}
        try { audio?.stop(); audio?.release() } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}
        try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
        try { surface?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { ws?.close(1000, null) } catch (_: Exception) {}
        try { wake?.release() } catch (_: Exception) {}
        audio = null; display = null; encoder = null; surface = null; projection = null; ws = null
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onDestroy() { shutdown(); super.onDestroy() }
}
