package com.livesubs.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * Foreground service: captures audio, chops it into speech chunks, runs Whisper on each chunk,
 * and shows the result in the floating overlay.
 */
class CaptionService : Service() {

    companion object {
        const val TAG = "LiveSubs"
        const val ACTION_START = "com.livesubs.app.START"
        const val ACTION_STOP = "com.livesubs.app.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_SOURCE = "source"
        private const val CHANNEL = "captions"
        private const val NOTIF_ID = 1
        private const val RATE = 48000

        @Volatile var running = false
            private set
        var onStateChanged: (() -> Unit)? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var overlay: CaptionOverlay? = null
    private var captureThread: Thread? = null
    private var workerThread: Thread? = null
    @Volatile private var stopping = false
    private val finals = LinkedBlockingQueue<Chunk>()
    private val latestPartial = AtomicReference<Chunk?>(null)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running || intent == null) return START_NOT_STICKY

        prefs = Prefs(this)
        val source = intent.getStringExtra(EXTRA_SOURCE) ?: "mic"
        val internal = source == "internal"

        // Must be in the foreground (with the right type) BEFORE touching MediaProjection / mic.
        createChannel()
        val type = if (internal) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                   else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            startForeground(NOTIF_ID, buildNotification(), type)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            toast("Couldn't start: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            recorder = if (internal) {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                else intent.getParcelableExtra(EXTRA_DATA)
                if (data == null) throw IllegalStateException("No screen-capture permission")
                createPlaybackRecorder(code, data)
            } else {
                createMicRecorder()
            }
        } catch (e: Exception) {
            Log.e(TAG, "recorder failed", e)
            toast("Couldn't capture audio: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        running = true
        Transcript.start(prefs.keepTranscript, internal, prefs.translate)
        onStateChanged?.invoke()

        overlay = CaptionOverlay(this, prefs) { stopSelf() }.also {
            try { it.show() } catch (e: Exception) {
                Log.e(TAG, "overlay failed", e)
                toast("Overlay permission missing")
                stopSelf()
                return START_NOT_STICKY
            }
            it.setStatus("Loading model…")
        }

        startWorker(internal)
        return START_NOT_STICKY
    }

    // ---------- audio sources ----------

    private fun format() = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .build()

    private fun bufferSize(): Int {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return max(minBuf, RATE * 2)  // ~1 s
    }

    @SuppressLint("MissingPermission")
    private fun createPlaybackRecorder(code: Int, data: Intent): AudioRecord {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
            ?: throw IllegalStateException("Screen-capture permission was not granted")
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        projection = proj
        val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val rec = AudioRecord.Builder()
            .setAudioFormat(format())
            .setBufferSizeInBytes(bufferSize())
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("Audio capture not available")
        }
        return rec
    }

    @SuppressLint("MissingPermission")
    private fun createMicRecorder(): AudioRecord {
        val rec = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(format())
            .setBufferSizeInBytes(bufferSize())
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("Microphone not available")
        }
        return rec
    }

    // ---------- threads ----------

    private fun startWorker(internal: Boolean) {
        val model = Models.byId(prefs.modelId)
        val modelPath = Models.file(this, model).absolutePath
        val translate = prefs.translate
        val fast = prefs.fastMode
        val threads = min(4, max(1, Runtime.getRuntime().availableProcessors() - 2))
        val targetLabel = if (translate) "en" else "original"

        workerThread = Thread({
            val ctx = Whisper.nativeInit(modelPath)
            if (ctx == 0L) {
                ui { overlay?.setStatus("Couldn't load the model. Re-download it in the app.") }
                return@Thread
            }
            Log.i(TAG, "whisper: " + Whisper.nativeSystemInfo())
            ui { overlay?.setStatus(if (internal) "Listening to phone audio…" else "Listening via microphone…") }
            startCapture(internal, fast)

            // Language: either fixed by the user, or auto-detected. Detection on short clips is
            // unreliable, so in auto mode we detect only on finished sentences using the full
            // 30 s encoder window (accurate but slow), and lock the language in after 3 matches.
            val fixedLang = prefs.sourceLang.takeIf { it != "auto" }
            var lockedLang: String? = fixedLang
            var lastLang = ""
            var streak = 0
            var finalsSinceCheck = 0
            var lastFinalId = 0L
            var lastFinalText = ""

            fun translateChunk(samples: FloatArray, live: Boolean): Pair<Whisper.Result, Float> {
                val s = if (samples.size < 16000) samples.copyOf(16000 + 1600) else samples
                val secs = s.size / 16000f
                val reduced = min(1500, (((secs + 1f) * 50).toInt() + 63) / 64 * 64)
                var audioCtx = if (fast || live) reduced else 0

                var lang = lockedLang ?: lastLang.ifEmpty { "auto" }
                var detecting = false
                if (fixedLang == null && !live) {
                    finalsSinceCheck++
                    if (lockedLang == null || finalsSinceCheck >= 40) {
                        lang = "auto"; detecting = true; audioCtx = 0; finalsSinceCheck = 0
                    }
                }
                if (live && lang == "auto") return Whisper.Result("", "") to 0f  // wait for first detection

                val t0 = SystemClock.elapsedRealtime()
                val res = Whisper.run(ctx, s, threads, translate, audioCtx, lang, careful = !live)
                val took = (SystemClock.elapsedRealtime() - t0) / 1000f
                if (detecting && res.lang.isNotEmpty()) {
                    if (res.lang == lastLang) streak++ else { streak = 1; lastLang = res.lang }
                    lockedLang = if (streak >= 3) res.lang else null
                }
                Log.i(TAG, "%s %.1fs audio -> %.2fs [%s/%s] %s".format(
                    if (live) "live " else "FINAL", secs, took, lang, res.lang, res.text))
                return res to took
            }

            try {
                while (!stopping) {
                    val fin = finals.poll(30, TimeUnit.MILLISECONDS)
                    if (fin != null) {
                        // Finished sentence. If we've fallen behind, merge the backlog to catch up.
                        var samples = fin.samples
                        var id = fin.id
                        while (finals.isNotEmpty() && samples.size < 16000 * 12) {
                            val next = finals.poll() ?: break
                            samples += next.samples
                            id = next.id
                        }
                        lastFinalId = id
                        val (res, took) = translateChunk(samples, live = false)
                        var text = TextCleanup.clean(res.text)
                        if (text.isNotEmpty() && TextCleanup.nearDuplicate(lastFinalText, text)) text = ""
                        if (text.isNotEmpty()) lastFinalText = text
                        val lang = res.lang.ifEmpty { "?" }
                        if (text.isNotEmpty()) Transcript.add(res.lang, text)
                        ui {
                            overlay?.setStatus("%s → %s · %.1fs".format(lang, targetLabel, took))
                            overlay?.commit(text)
                        }
                        continue
                    }

                    // Nothing finished yet: re-translate the sentence that's still being spoken.
                    val part = latestPartial.getAndSet(null) ?: continue
                    if (part.id <= lastFinalId) continue
                    val (res, took) = translateChunk(part.samples, live = true)
                    if (took == 0f || finals.isNotEmpty()) continue   // the final version is about to replace it
                    val text = TextCleanup.clean(res.text)
                    val lang = res.lang.ifEmpty { "?" }
                    val id = part.id
                    ui {
                        overlay?.setStatus("%s → %s · live %.1fs".format(lang, targetLabel, took))
                        if (text.isNotEmpty()) overlay?.setProvisional(id, text)
                    }
                }
            } finally {
                Whisper.nativeFree(ctx)
            }
        }, "whisper-worker").apply { start() }
    }

    private fun startCapture(internal: Boolean, fast: Boolean) {
        val rec = recorder ?: return
        captureThread = Thread({
            val down = Downsampler3()
            val segmenter = Segmenter(
                maxSeconds = if (fast) 6f else 10f,
                partialEveryMs = if (fast) 700 else 1000
            ) { chunk ->
                if (chunk.final) {
                    // Keep only the freshest audio if Whisper can't keep up.
                    while (finals.size >= 3) finals.poll()
                    finals.offer(chunk)
                } else {
                    latestPartial.set(chunk)   // only the newest snapshot matters
                }
            }
            val buf = ShortArray(RATE / 10)  // 100 ms
            var zeroMs = 0
            var warned = false
            try {
                rec.startRecording()
            } catch (e: Exception) {
                ui { overlay?.setStatus("Audio capture failed: ${e.message}") }
                return@Thread
            }
            while (!stopping) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) { if (n < 0) SystemClock.sleep(20); continue }

                // Blocked apps come through as pure digital silence.
                if (internal) {
                    var allZero = true
                    for (i in 0 until n) if (buf[i].toInt() != 0) { allZero = false; break }
                    if (allZero) {
                        zeroMs += n * 1000 / RATE
                        if (zeroMs > 12_000 && !warned) {
                            warned = true
                            ui { overlay?.setStatus("No audio. If something's playing, that app blocks capture. Try Microphone mode.") }
                        }
                    } else {
                        if (warned) ui { overlay?.setStatus("Listening to phone audio…") }
                        zeroMs = 0; warned = false
                    }
                }
                segmenter.push(down.process(buf, n))
            }
        }, "audio-capture").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    // ---------- teardown ----------

    override fun onDestroy() {
        stopping = true
        try { recorder?.stop() } catch (_: Exception) {}
        try { captureThread?.join(500) } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { overlay?.remove() } catch (_: Exception) {}
        overlay = null
        finals.clear()
        latestPartial.set(null)
        // The worker thread frees the whisper context itself when it sees `stopping`.
        val wasRunning = running
        running = false
        if (wasRunning) {
            Transcript.finish()
            if (Transcript.pendingReview) {
                // Bring the app up so the user can save or discard the transcript.
                // (Allowed from the background because we hold "display over other apps".)
                try {
                    startActivity(Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(MainActivity.EXTRA_REVIEW, true))
                } catch (e: Exception) {
                    Log.w(TAG, "couldn't open app for transcript review", e)
                }
            }
        }
        onStateChanged?.invoke()
        super.onDestroy()
    }

    // ---------- helpers ----------

    private fun ui(block: () -> Unit) { main.post(block) }

    private fun toast(msg: String) {
        main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Live captions", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, CaptionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("LiveSubs is captioning")
            .setContentText("Tap to open · Stop to end")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }
}
