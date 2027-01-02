package com.jarvis.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class AlwaysOnJarvisService : Service(), TextToSpeech.OnInitListener {
    companion object {
        const val ACTION_START = "com.jarvis.mobile.START_ALWAYS_ON"
        const val ACTION_STOP = "com.jarvis.mobile.STOP_ALWAYS_ON"
        private const val CHANNEL = "jarvis_always_on"
        private const val NOTIFICATION_ID = 701
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private lateinit var ai: LocalAiAssistant
    private var windowManager: WindowManager? = null
    private var popup: LinearLayout? = null
    private var captionView: TextView? = null
    private var statusView: TextView? = null
    private var expanded = false
    private var speaking = false
    private var ttsReady = false
    private var waitingForCommand = false
    private var stopped = false
    private var currentStatus = "LISTENING"
    private var glowView: TextView? = null
    private val collapseAndGlow = Runnable {
        collapsePopup()
        showCameraGlow()
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, notification())
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        ai = JarvisAiRuntime.get(applicationContext)
        ai.prepare()
        tts = TextToSpeech(this, this)
        showPopup("JARVIS is active. Say “Hey JARVIS”.", "LISTENING")
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            startRecognition()
        } else {
            updatePopup("Speech recognition is unavailable on this phone.", "ERROR")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "JARVIS voice assistant", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("JARVIS is listening")
            .setContentText("Say “Hey JARVIS” to talk. Open JARVIS to manage wake listening.")
            .setOngoing(true).build()
    }

    private fun showPopup(caption: String, status: String) {
        if (!android.provider.Settings.canDrawOverlays(this)) return
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(9), dp(15), dp(9))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(5, 10, 18))
                cornerRadius = dp(36).toFloat()
                setStroke(dp(1), Color.rgb(35, 92, 125))
            }
            elevation = dp(14).toFloat()
        }
        val orb = TextView(this).apply {
            text = "✦"
            setTextColor(Color.rgb(90, 220, 255))
            textSize = 19f
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(15, 42, 60))
                shape = android.graphics.drawable.GradientDrawable.OVAL
            }
            val s = dp(34)
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = dp(9) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val header = TextView(this).apply {
            text = "JARVIS  •  $status"
            setTextColor(Color.rgb(100, 220, 255))
            textSize = 10f
            maxLines = 1
        }
        val caption = TextView(this).apply {
            text = caption
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        texts.addView(header)
        texts.addView(caption)
        root.addView(orb)
        root.addView(texts, LinearLayout.LayoutParams(dp(178), LinearLayout.LayoutParams.WRAP_CONTENT))
        root.setOnClickListener {
            expanded = !expanded
            caption.maxLines = if (expanded) 8 else 1
            caption.textSize = if (expanded) 15f else 12f
            header.text = if (expanded) "JARVIS  •  LIVE MINI SCREEN" else "JARVIS  •  $currentStatus"
            val p = root.layoutParams as? WindowManager.LayoutParams
            p?.width = if (expanded) dp(320) else dp(240)
            p?.height = WindowManager.LayoutParams.WRAP_CONTENT
            if (p != null) try { windowManager?.updateViewLayout(root, p) } catch (_: Exception) {}
            handler.removeCallbacks(collapseAndGlow)
            if (expanded) handler.postDelayed(collapseAndGlow, 2800)
        }
        val params = WindowManager.LayoutParams(
            dp(240),
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // Anchor the compact pill on the camera cutout itself, never below it.
            y = dp(cameraCutoutTopDp()) - dp(22)
            x = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        try {
            popup?.let { windowManager?.removeView(it) }
            popup = root
            captionView = caption
            statusView = header
            windowManager?.addView(root, params)
        } catch (_: Exception) { }
    }

    private fun cameraCutoutTopDp(): Int {
        if (Build.VERSION.SDK_INT < 28) return 0
        return try {
            val cutout = if (Build.VERSION.SDK_INT >= 30) {
                windowManager?.currentWindowMetrics?.windowInsets?.displayCutout
            } else null
            val top = cutout?.boundingRects?.minOfOrNull { it.top } ?: 0
            (top / resources.displayMetrics.density).toInt()
        } catch (_: Exception) { 0 }
    }

    private fun cameraCutoutBottomDp(): Int {
        if (Build.VERSION.SDK_INT < 28) return 0
        return try {
            val cutout = if (Build.VERSION.SDK_INT >= 30) {
                windowManager?.currentWindowMetrics?.windowInsets?.displayCutout
            } else null
            val bottom = cutout?.boundingRects?.maxOfOrNull { it.bottom }
            if (bottom != null) (bottom / resources.displayMetrics.density).toInt()
            else cameraCutoutTopDp() + 36
        } catch (_: Exception) { cameraCutoutTopDp() + 36 }
    }

    private fun collapsePopup() {
        expanded = false
        val p = popup?.layoutParams as? WindowManager.LayoutParams
        p?.width = (240 * resources.displayMetrics.density).toInt()
        if (p != null) try { windowManager?.updateViewLayout(popup, p) } catch (_: Exception) {}
        captionView?.maxLines = 1
        captionView?.textSize = 12f
        statusView?.text = "JARVIS  •  $currentStatus"
    }

    private fun showCameraGlow() {
        if (Build.VERSION.SDK_INT < 28 || stopped) return
        val wm = windowManager ?: return
        try {
            val cutout = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.windowInsets.displayCutout else null
            val rect = cutout?.boundingRects?.firstOrNull()
            val metrics = resources.displayMetrics
            val cx = rect?.centerX() ?: (metrics.widthPixels / 2)
            val cy = rect?.centerY() ?: (cameraCutoutBottomDp() * metrics.density / 2f).toInt()
            val size = maxOf(rect?.width() ?: 0, rect?.height() ?: 0, (26 * metrics.density).toInt()) + (18 * metrics.density).toInt()
            val ring = TextView(this).apply {
                text = ""
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke((2 * metrics.density).toInt().coerceAtLeast(2), Color.rgb(70, 220, 255))
                }
                alpha = 0.15f
                scaleX = 0.82f
                scaleY = 0.82f
                elevation = (12 * metrics.density)
            }
            val params = WindowManager.LayoutParams(
                size, size,
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = cx - size / 2
                y = cy - size / 2
                if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            glowView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            glowView = ring
            wm.addView(ring, params)
            ring.animate().alpha(0.95f).scaleX(1.12f).scaleY(1.12f).setDuration(420).withEndAction {
                ring.animate().alpha(0.12f).scaleX(1.38f).scaleY(1.38f).setDuration(900).withEndAction {
                    try { wm.removeView(ring) } catch (_: Exception) {}
                    if (glowView === ring) glowView = null
                }.start()
            }.start()
        } catch (_: Exception) { }
    }

    private fun updatePopup(caption: String, status: String) {
        handler.post {
            currentStatus = status
            if (popup == null) showPopup(caption, status) else {
                captionView?.text = caption
                statusView?.text = "✦  J.A.R.V.I.S     •     $status"
            }
        }
    }

    private fun startRecognition() {
        if (stopped || speaking) return
        val r = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { updatePopup("Say “Hey JARVIS” to begin.", "LISTENING") }
            override fun onBeginningOfSpeech() { updatePopup("I’m listening…", "LISTENING") }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { updatePopup("Processing your words…", "HEARING") }
            override fun onError(error: Int) {
                if (!stopped && !speaking) handler.postDelayed({ startRecognition() }, 900)
            }
            override fun onResults(results: Bundle?) {
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                val match = Regex("(?i)(hey|हे|हाय)[ ,]+(jarvis|जार्विस)").find(heard)
                if (match != null) {
                    val command = heard.substring(match.range.last + 1).trim(' ', ',', '.', '!')
                    waitingForCommand = command.isBlank()
                    updatePopup(if (command.isBlank()) "Yes, I’m listening. What can I do for you?" else command, if (command.isBlank()) "LISTENING" else "THINKING")
                    if (command.isNotBlank()) answer(command) else handler.postDelayed({ startRecognition() }, 350)
                } else if (waitingForCommand && heard.isNotBlank()) {
                    waitingForCommand = false
                    answer(heard)
                } else {
                    updatePopup("Say “Hey JARVIS” to wake me.", "LISTENING")
                    handler.postDelayed({ startRecognition() }, 350)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (partial.isNotBlank() && (partial.contains("jarvis", true) || waitingForCommand)) updatePopup(partial, "LISTENING")
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        try { r.startListening(intent) } catch (_: Exception) { handler.postDelayed({ startRecognition() }, 1200) }
    }

    private fun answer(command: String) {
        if (!ai.state.value.ready) {
            updatePopup("AI model is still loading. Please wait…", "THINKING")
            handler.postDelayed({ if (ai.state.value.ready) answer(command) else if (!stopped) answer(command) }, 1800)
            return
        }
        updatePopup(command, "THINKING")
        ai.send(command) { reply ->
            handler.post {
                updatePopup(reply, "JARVIS REPLY")
                if (ttsReady) {
                    speaking = true
                    tts?.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "jarvis_voice_reply")
                } else {
                    speaking = false
                    handler.postDelayed({ startRecognition() }, 500)
                }
            }
        }
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (!ttsReady) { speaking = false; handler.postDelayed({ startRecognition() }, 500); return }
        tts?.language = Locale("en", "IN")
        tts?.setSpeechRate(0.95f)
        tts?.setPitch(0.88f)
        tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { handler.post { speaking = false; startRecognition() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { handler.post { speaking = false; startRecognition() } }
        })
    }

    override fun onDestroy() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) { }
        recognizer = null
        try { popup?.let { windowManager?.removeView(it) } } catch (_: Exception) { }
        try { glowView?.let { windowManager?.removeView(it) } } catch (_: Exception) { }
        popup = null
        glowView = null
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
