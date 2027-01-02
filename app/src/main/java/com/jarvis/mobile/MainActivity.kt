package com.jarvis.mobile

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ChatLine(val id: Long, val text: String, val fromUser: Boolean, val time: String)

private val JarvisTypography = Typography().let { base ->
    base.copy(
        headlineLarge = base.headlineLarge.copy(fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.SansSerif),
        headlineMedium = base.headlineMedium.copy(fontSize = 25.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.SansSerif),
        headlineSmall = base.headlineSmall.copy(fontSize = 21.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.SansSerif),
        titleLarge = base.titleLarge.copy(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.SansSerif),
        titleMedium = base.titleMedium.copy(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.SansSerif),
        bodyLarge = base.bodyLarge.copy(fontSize = 15.sp, lineHeight = 23.sp, fontFamily = FontFamily.SansSerif),
        bodyMedium = base.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp, fontFamily = FontFamily.SansSerif),
        bodySmall = base.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp, fontFamily = FontFamily.SansSerif),
        labelLarge = base.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.SansSerif)
    )
}

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var speechReady = false
    private var alwaysOnActive by mutableStateOf(false)
    private var miniPopupVisible by mutableStateOf(false)
    private var miniPopupStatus by mutableStateOf("READY")
    private var miniPopupCaption by mutableStateOf("Tap Speak, then say “Hey JARVIS”.")
    private val ai by lazy { JarvisAiRuntime.get(applicationContext) }
    private var onChatChanged: (() -> Unit)? = null
    private val prefs by lazy { getSharedPreferences("jarvis_history", MODE_PRIVATE) }
    private val requestAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && prefs.getBoolean("pending_always_on", false)) {
            if (android.provider.Settings.canDrawOverlays(this)) startAlwaysOnService()
            else openOverlayPermission()
        } else if (granted) startListening()
        else prefs.edit().putBoolean("pending_always_on", false).apply()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        if (SpeechRecognizer.isRecognitionAvailable(this)) recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        alwaysOnActive = prefs.getBoolean("always_on_enabled", false)
        setContent { JarvisApp() }
        ai.prepare()
    }

    private fun enableAlwaysOn() {
        prefs.edit().putBoolean("pending_always_on", true).apply()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestAudio.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            openOverlayPermission()
            return
        }
        requestBatteryExemptionIfNeeded()
        if (prefs.getBoolean("pending_always_on", false)) startAlwaysOnService()
    }

    private fun openOverlayPermission() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            prefs.edit().putBoolean("pending_always_on", false).apply()
        }
    }

    private fun requestBatteryExemptionIfNeeded() {
        val power = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (android.os.Build.VERSION.SDK_INT >= 23 && !power.isIgnoringBatteryOptimizations(packageName) &&
            !prefs.getBoolean("battery_request_shown", false)) {
            prefs.edit().putBoolean("battery_request_shown", true).apply()
            try {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) { }
        }
    }
    private fun startAlwaysOnService() {
        prefs.edit().putBoolean("pending_always_on", false).putBoolean("always_on_enabled", true).apply()
        alwaysOnActive = true
        val intent = Intent(this, AlwaysOnJarvisService::class.java).apply { action = AlwaysOnJarvisService.ACTION_START }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun disableAlwaysOn() {
        stopService(Intent(this, AlwaysOnJarvisService::class.java).apply { action = AlwaysOnJarvisService.ACTION_STOP })
        prefs.edit().putBoolean("always_on_enabled", false).putBoolean("pending_always_on", false).apply()
        alwaysOnActive = false
    }

    override fun onResume() {
        super.onResume()
        // The AI runtime is process-scoped. Re-check model readiness whenever the app returns.
        ai.prepare()
        if (prefs.getBoolean("pending_always_on", false) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            android.provider.Settings.canDrawOverlays(this)) startAlwaysOnService()
    }
    override fun onInit(status: Int) {
        speechReady = status == TextToSpeech.SUCCESS
        applyVoiceSettings()
    }

    private fun applyVoiceSettings() {
        val engine = tts ?: return
        if (!speechReady) return
        val locale = Locale("en", "IN")
        val savedVoice = prefs.getString("voice_name", "") ?: ""
        val voice = engine.voices?.firstOrNull { it.name == savedVoice }
            ?: engine.voices?.filter { it.locale.language == "en" && it.locale.country == "IN" }?.maxByOrNull { it.quality }
        if (voice != null) engine.voice = voice else engine.setLanguage(locale)
        engine.setPitch(prefs.getFloat("voice_pitch", 0.88f))
        engine.setSpeechRate(prefs.getFloat("voice_rate", 0.95f))
    }

    private fun speakJarvis(text: String) {
        val engine = tts ?: return
        if (!speechReady) return
        val isHindiScript = text.any { it in '\u0900'..'\u097F' }
        val targetLocale = if (isHindiScript) Locale("hi", "IN") else Locale("en", "IN")
        val savedVoice = prefs.getString("voice_name", "") ?: ""
        val voice = engine.voices?.firstOrNull { it.name == savedVoice && it.locale.language == targetLocale.language }
            ?: engine.voices?.filter {
                it.locale.language == targetLocale.language && (it.locale.country == "IN" || it.locale.country.isBlank())
            }?.maxByOrNull { it.quality }
        if (voice != null) engine.voice = voice else engine.setLanguage(targetLocale)
        engine.setPitch(prefs.getFloat("voice_pitch", 0.88f))
        engine.setSpeechRate(prefs.getFloat("voice_rate", 0.95f))
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_reply")
    }

    private fun startListening() {
        val r = recognizer ?: return
        miniPopupVisible = true
        miniPopupStatus = "LISTENING"
        miniPopupCaption = "I’m listening…"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                runOnUiThread {
                    if (spoken.isNotBlank()) {
                        val command = spoken.replace(Regex("(?i)^\\s*hey[ ,]+jarvis[ ,]*"), "").trim()
                        miniPopupCaption = spoken
                        if (command.isNotBlank()) sendToAi(command) else {
                            miniPopupStatus = "LISTENING"
                            miniPopupCaption = "Yes, I’m listening. Speak your command."
                            startListening()
                        }
                    } else {
                        miniPopupStatus = "READY"
                        miniPopupCaption = "I didn’t catch that. Tap the mic to try again."
                    }
                }
            }
            override fun onError(error: Int) { runOnUiThread { miniPopupStatus = "READY"; miniPopupCaption = "I couldn’t hear that. Tap the mic to retry."; onChatChanged?.invoke() } }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (partial.isNotBlank()) runOnUiThread { miniPopupCaption = partial }
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(intent)
    }

    private fun addLine(text: String, user: Boolean) {
        val arr = JSONArray(prefs.getString("items", "[]"))
        val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        arr.put(JSONObject().put("id", System.currentTimeMillis()).put("text", text).put("user", user).put("time", stamp))
        prefs.edit().putString("items", arr.toString()).apply()
    }

    private fun addAssistantLine(text: String) = addLine(text, false)

    private fun sendToAi(text: String) {
        if (text.isBlank()) return
        miniPopupVisible = true
        miniPopupStatus = "THINKING"
        miniPopupCaption = text
        addLine(text, true)
        runOnUiThread { onChatChanged?.invoke() }
        ai.send(text) { reply ->
            runOnUiThread {
                addAssistantLine(reply)
                miniPopupStatus = "JARVIS REPLY"
                miniPopupCaption = reply
                speakJarvis(reply)
                onChatChanged?.invoke()
            }
        }
    }

    private fun readLines(): List<ChatLine> {
        val arr = JSONArray(prefs.getString("items", "[]"))
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            ChatLine(o.optLong("id"), o.optString("text"), o.optBoolean("user"), o.optString("time"))
        }
    }

    private fun deleteLine(id: Long) {
        val arr = JSONArray()
        readLines().filterNot { it.id == id }.forEach {
            arr.put(JSONObject().put("id", it.id).put("text", it.text).put("user", it.fromUser).put("time", it.time))
        }
        prefs.edit().putString("items", arr.toString()).apply()
    }

    @Composable
    private fun JarvisApp() {
        var page by remember { mutableStateOf("Home") }
        var refresh by remember { mutableIntStateOf(0) }
        var dark by remember { mutableStateOf(prefs.getBoolean("dark_mode", true)) }
        val scheme = if (dark) darkColorScheme(
            primary = androidx.compose.ui.graphics.Color(0xFF65D7FF),
            secondary = androidx.compose.ui.graphics.Color(0xFF9AABFF),
            background = androidx.compose.ui.graphics.Color(0xFF090F19),
            surface = androidx.compose.ui.graphics.Color(0xFF111B2A)
        ) else lightColorScheme(
            primary = androidx.compose.ui.graphics.Color(0xFF075D91),
            secondary = androidx.compose.ui.graphics.Color(0xFF5265A8)
        )
        MaterialTheme(colorScheme = scheme, typography = JarvisTypography) {
            if (miniPopupVisible) JarvisMiniPopup(status = miniPopupStatus, caption = miniPopupCaption, onDismiss = { miniPopupVisible = false }, onMic = {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startListening()
                else requestAudio.launch(Manifest.permission.RECORD_AUDIO)
            })
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                bottomBar = {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        listOf("Home" to "⌂", "Assistant" to "✦", "History" to "◷", "Profile" to "◉", "Settings" to "⚙").forEach { (label, mark) ->
                            NavigationBarItem(
                                selected = page == label,
                                onClick = { page = label; refresh++ },
                                icon = { Text(mark, fontSize = 20.sp) },
                                label = { Text(label, fontSize = 10.sp, maxLines = 1) }
                            )
                        }
                    }
                }
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    when (page) {
                        "Home" -> HomeScreen(
                            onAssistant = { page = "Assistant" },
                            onHistory = { page = "History"; refresh++ },
                            onProfile = { page = "Profile" },
                            onSettings = { page = "Settings" },
                            refreshKey = refresh
                        )
                        "Assistant" -> AssistantScreen(refreshKey = refresh)
                        "History" -> HistoryScreen(refreshKey = refresh)
                        "Profile" -> ProfileScreen(refreshKey = refresh)
                        else -> SettingsScreen(
                            onSaved = { isDark ->
                                dark = isDark
                                refresh++
                            }
                        )
                    }
                }
            }
        }
    }


    @Composable
    private fun JarvisMiniPopup(status: String, caption: String, onDismiss: () -> Unit, onMic: () -> Unit) {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Column(modifier = Modifier.fillMaxSize().padding(top = 8.dp, start = 12.dp, end = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Card(modifier = Modifier.fillMaxWidth(0.96f), shape = RoundedCornerShape(28.dp),
                    colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color(0xFF080F1C)),
                    elevation = CardDefaults.cardElevation(defaultElevation = 18.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(shape = CircleShape, color = androidx.compose.ui.graphics.Color(0xFF123A54), modifier = Modifier.size(42.dp)) {
                                Box(contentAlignment = Alignment.Center) { Text("✦", color = androidx.compose.ui.graphics.Color(0xFF72DEFF), fontSize = 24.sp) }
                            }
                            Column(Modifier.weight(1f)) {
                                Text("J.A.R.V.I.S", color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp)
                                Text(status, color = androidx.compose.ui.graphics.Color(0xFF72DEFF), style = MaterialTheme.typography.labelSmall, letterSpacing = 1.4.sp)
                            }
                            TextButton(onClick = onDismiss) { Text("✕", color = androidx.compose.ui.graphics.Color.LightGray) }
                        }
                        Box(Modifier.fillMaxWidth().height(3.dp).background(androidx.compose.ui.graphics.Color(0xFF18364B), RoundedCornerShape(50))) {
                            Box(Modifier.fillMaxWidth(if (status == "THINKING") 0.72f else 1f).fillMaxHeight().background(androidx.compose.ui.graphics.Color(0xFF57D7FF), RoundedCornerShape(50)))
                        }
                        Text(caption.ifBlank { "I’m listening…" }, color = androidx.compose.ui.graphics.Color(0xFFE8F6FF), style = MaterialTheme.typography.bodyLarge)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("VOICE • LIVE CAPTIONS", color = androidx.compose.ui.graphics.Color(0xFF8EA9BB), style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                            FilledTonalButton(onClick = onMic) { Text("🎙 Speak") }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PageHeader(title: String, subtitle: String) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.headlineLarge)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    @Composable
    private fun HomeScreen(
        onAssistant: () -> Unit,
        onHistory: () -> Unit,
        onProfile: () -> Unit,
        onSettings: () -> Unit,
        refreshKey: Int
    ) {
        val state by ai.state.collectAsState()
        val name = prefs.getString("profile_name", "")?.trim().orEmpty()
        val appName = prefs.getString("app_name", "J.A.R.V.I.S") ?: "J.A.R.V.I.S"
        val logo = prefs.getString("logo_mark", "✦") ?: "✦"
        val count = readLines().size
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(52.dp)) {
                    Box(contentAlignment = Alignment.Center) { Text(logo, fontSize = 27.sp, fontWeight = FontWeight.Bold) }
                }
                Column(Modifier.weight(1f)) {
                    Text(appName, style = MaterialTheme.typography.titleLarge)
                    Text("PERSONAL AI SYSTEM", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.5.sp)
                }
                TextButton(onClick = onSettings) { Text("⚙") }
            }
            Box(
                modifier = Modifier.fillMaxWidth().height(176.dp)
                    .background(
                        Brush.linearGradient(listOf(Color(0xFF123A56), Color(0xFF101D32), Color(0xFF090F1B))),
                        RoundedCornerShape(26.dp)
                    ).padding(18.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Surface(
                        shape = CircleShape,
                        color = Color(0xFF0C2438),
                        modifier = Modifier.size(82.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("✦", color = Color(0xFF71E0FF), fontSize = 43.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("PERSONAL INTELLIGENCE", color = Color(0xFF8CCBE8), style = MaterialTheme.typography.labelSmall, letterSpacing = 1.5.sp)
                        Text("J.A.R.V.I.S", color = Color.White, style = MaterialTheme.typography.headlineMedium)
                        Text(
                            if (state.ready) "CORE ONLINE  •  READY" else if (state.loading) "CORE INITIALISING…" else "CORE STANDBY  •  SETUP REQUIRED",
                            color = Color(0xFF73DFFF), style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                Text(
                    if (name.isBlank()) "YOUR PERSONAL AI SYSTEM" else "WELCOME BACK, ${name.uppercase()}",
                    color = Color(0xFF9DB8CA), style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.BottomStart)
                )
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("SYSTEM STATUS", style = MaterialTheme.typography.labelLarge, letterSpacing = 1.3.sp, modifier = Modifier.weight(1f))
                        Text(if (state.ready) "● READY" else if (state.loading) "● LOADING" else "● SETUP", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                    Text(
                        when {
                            state.ready -> "On-device AI is ready. Your chats run locally on this phone."
                            state.loading -> "Preparing the AI model. This can take a little time."
                            state.downloading -> "Downloading AI model: ${state.progress}%"
                            else -> "The free on-device AI model needs to be installed."
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (state.downloading) LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    if (!state.ready && !state.loading && !state.downloading) {
                        Button(onClick = { ai.downloadModel() }, modifier = Modifier.fillMaxWidth()) { Text("Download free AI model") }
                    }
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }
            Text("QUICK ACCESS", style = MaterialTheme.typography.labelLarge, letterSpacing = 1.4.sp, color = MaterialTheme.colorScheme.primary)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                QuickAction("✦", "AI Assistant", "Ask anything or use voice input", onAssistant)
                QuickAction("◷", "Conversation history", "$count saved messages · Manage them anytime", onHistory)
                QuickAction("◉", "Your profile", "Personal details and preferences", onProfile)
                QuickAction("⚙", "App settings", "Appearance, voice and app options", onSettings)
            }
        }
    }

    @Composable
    private fun QuickAction(mark: String, title: String, subtitle: String, action: () -> Unit) {
        Card(onClick = action, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(42.dp)) {
                    Box(contentAlignment = Alignment.Center) { Text(mark, fontSize = 21.sp, color = MaterialTheme.colorScheme.onPrimaryContainer) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("›", fontSize = 25.sp, color = MaterialTheme.colorScheme.primary)
            }
        }
    }

    @Composable
    private fun AssistantScreen(refreshKey: Int) {
        var lines by remember { mutableStateOf(readLines()) }
        var draft by remember { mutableStateOf("") }
        val aiState by ai.state.collectAsState()
        onChatChanged = { lines = readLines() }
        LaunchedEffect(refreshKey) { lines = readLines() }
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 18.dp)) {
            PageHeader("AI Assistant", "Talk to JARVIS in Hindi or English.")
            Spacer(Modifier.height(10.dp))
            Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("Hey JARVIS hands-free", style = MaterialTheme.typography.titleMedium)
                        Text(if (alwaysOnActive) "Wake phrase listening is enabled. A notification stays visible." else "Enable the wake phrase and top-screen mini popup.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (alwaysOnActive) OutlinedButton(onClick = { disableAlwaysOn() }) { Text("Stop") }
                    else Button(onClick = { enableAlwaysOn() }) { Text("Enable") }
                }
            }
            Spacer(Modifier.height(8.dp))
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (aiState.ready) "●" else "◌", color = if (aiState.ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(if (aiState.ready) "On-device AI ready" else if (aiState.loading) "Loading AI model…" else "AI model not ready", style = MaterialTheme.typography.titleSmall)
                        Text(if (aiState.ready) "Free · Runs on this device" else "Check Home for setup and download", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (aiState.downloading) Text("${aiState.progress}%", style = MaterialTheme.typography.labelLarge)
                }
                if (!aiState.ready && !aiState.loading && !aiState.downloading) {
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { ai.downloadModel() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Install free AI model · about 600 MB")
                    }
                }
                if (aiState.downloading) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { aiState.progress / 100f }, modifier = Modifier.fillMaxWidth())
                }
            }
            aiState.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (aiState.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("JARVIS is preparing a reply…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                items(lines, key = { it.id }) { line ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (line.fromUser) Arrangement.End else Arrangement.Start) {
                        Card(
                            modifier = Modifier.fillMaxWidth(0.88f),
                            shape = RoundedCornerShape(17.dp),
                            colors = CardDefaults.cardColors(containerColor = if (line.fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                        ) {
                            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(if (line.fromUser) "YOU" else "JARVIS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.sp)
                                Text(line.text, style = MaterialTheme.typography.bodyLarge)
                                Text(line.time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.End))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Write a message…") },
                maxLines = 4,
                shape = RoundedCornerShape(18.dp)
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Button(
                    onClick = {
                        val message = draft.trim()
                        if (message.isNotBlank() && aiState.ready && !aiState.busy) {
                            sendToAi(message)
                            draft = ""
                            lines = readLines()
                        }
                    },
                    enabled = aiState.ready && !aiState.busy && draft.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) { Text("Send  ➤") }
                OutlinedButton(
                    onClick = {
                        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startListening()
                        else requestAudio.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    enabled = aiState.ready && !aiState.busy
                ) { Text("🎙 Voice") }
            }
        }
    }

    @Composable
    private fun HistoryScreen(refreshKey: Int) {
        var lines by remember { mutableStateOf(readLines()) }
        var confirmClear by remember { mutableStateOf(false) }
        LaunchedEffect(refreshKey) { lines = readLines() }
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { PageHeader("History", "Your conversations stay saved on this device.") }
                if (lines.isNotEmpty()) TextButton(onClick = { confirmClear = true }) { Text("Clear all") }
            }
            Spacer(Modifier.height(14.dp))
            if (lines.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("◷", fontSize = 42.sp, color = MaterialTheme.colorScheme.primary)
                        Text("No conversations yet", style = MaterialTheme.typography.titleLarge)
                        Text("Your chats will appear here.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    items(lines.asReversed(), key = { it.id }) { line ->
                        Card(shape = RoundedCornerShape(15.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(13.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(34.dp)) {
                                    Box(contentAlignment = Alignment.Center) { Text(if (line.fromUser) "Y" else "J", fontWeight = FontWeight.Bold) }
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(if (line.fromUser) "You" else "JARVIS", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                    Text(line.text, style = MaterialTheme.typography.bodyMedium)
                                    Text(line.time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { deleteLine(line.id); lines = readLines() }) { Text("Delete") }
                            }
                        }
                    }
                }
            }
        }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("Delete all history?") },
                text = { Text("This permanently removes all saved messages from this device.") },
                confirmButton = { TextButton(onClick = { prefs.edit().putString("items", "[]").apply(); lines = emptyList(); confirmClear = false }) { Text("Delete all") } },
                dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } }
            )
        }
    }

    @Composable
    private fun ProfileScreen(refreshKey: Int) {
        var name by remember(refreshKey) { mutableStateOf(prefs.getString("profile_name", "") ?: "") }
        var email by remember(refreshKey) { mutableStateOf(prefs.getString("profile_email", "") ?: "") }
        var phone by remember(refreshKey) { mutableStateOf(prefs.getString("profile_phone", "") ?: "") }
        var about by remember(refreshKey) { mutableStateOf(prefs.getString("profile_about", "") ?: "") }
        var saved by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PageHeader("Your profile", "Add details to personalise your JARVIS experience.")
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(72.dp)) {
                        Box(contentAlignment = Alignment.Center) { Text(name.trim().firstOrNull()?.uppercase() ?: "◉", fontSize = 30.sp, fontWeight = FontWeight.Bold) }
                    }
                    Text(name.ifBlank { "Your name" }, style = MaterialTheme.typography.titleLarge)
                    Text(email.ifBlank { "Add your email address" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            OutlinedTextField(name, { name = it; saved = false }, Modifier.fillMaxWidth(), label = { Text("Full name") }, singleLine = true)
            OutlinedTextField(email, { email = it; saved = false }, Modifier.fillMaxWidth(), label = { Text("Email address") }, singleLine = true)
            OutlinedTextField(phone, { phone = it; saved = false }, Modifier.fillMaxWidth(), label = { Text("Phone number") }, singleLine = true)
            OutlinedTextField(about, { about = it; saved = false }, Modifier.fillMaxWidth(), label = { Text("About you / notes") }, minLines = 3)
            Button(onClick = {
                prefs.edit().putString("profile_name", name.trim()).putString("profile_email", email.trim())
                    .putString("profile_phone", phone.trim()).putString("profile_about", about.trim()).apply()
                saved = true
            }, modifier = Modifier.fillMaxWidth()) { Text("Save profile") }
            if (saved) Text("Profile saved on this device.", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
        }
    }

    @Composable
    private fun SettingsScreen(onSaved: (Boolean) -> Unit) {
        var appName by remember { mutableStateOf(prefs.getString("app_name", "J.A.R.V.I.S") ?: "J.A.R.V.I.S") }
        var logo by remember { mutableStateOf(prefs.getString("logo_mark", "✦") ?: "✦") }
        var dark by remember { mutableStateOf(prefs.getBoolean("dark_mode", true)) }
        var pitch by remember { mutableFloatStateOf(prefs.getFloat("voice_pitch", 0.88f)) }
        var rate by remember { mutableFloatStateOf(prefs.getFloat("voice_rate", 0.95f)) }
        val voiceChoices = remember { tts?.voices?.filter { it.locale.language == "en" || it.locale.language == "hi" }?.sortedBy { it.name } ?: emptyList() }
        var selectedVoice by remember { mutableStateOf(prefs.getString("voice_name", "") ?: "") }
        var voiceMenuExpanded by remember { mutableStateOf(false) }
        var saved by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 20.dp)) {
            PageHeader("Settings", "Make JARVIS work the way you like.")
            Spacer(Modifier.height(12.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(13.dp)) {
                item {
                    SettingsSection("APP IDENTITY", "Personalise the name and in-app logo.") {
                        OutlinedTextField(appName, { appName = it; saved = false }, Modifier.fillMaxWidth(), label = { Text("App display name") }, singleLine = true)
                        Text("Logo symbol", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("✦", "◈", "⚡", "◎", "✧").forEach { mark ->
                                FilterChip(selected = logo == mark, onClick = { logo = mark; saved = false }, label = { Text(mark, fontSize = 19.sp) })
                            }
                        }
                    }
                }
                item {
                    SettingsSection("APPEARANCE", "Choose a comfortable viewing theme.") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Dark appearance", style = MaterialTheme.typography.titleMedium)
                                Text("Use a darker colour palette", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = dark, onCheckedChange = { dark = it; saved = false })
                        }
                    }
                }
                item {
                    SettingsSection("VOICE", "Adjust JARVIS spoken replies.") {
                        Text("Voice type", style = MaterialTheme.typography.titleMedium)
                        Box {
                            OutlinedButton(onClick = { voiceMenuExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                                val chosen = voiceChoices.firstOrNull { it.name == selectedVoice }
                                Text(chosen?.let { "${it.locale.displayName} · ${it.name}" } ?: "Default system voice")
                            }
                            DropdownMenu(expanded = voiceMenuExpanded, onDismissRequest = { voiceMenuExpanded = false }) {
                                DropdownMenuItem(text = { Text("Default system voice") }, onClick = { selectedVoice = ""; voiceMenuExpanded = false; saved = false })
                                voiceChoices.forEach { choice ->
                                    DropdownMenuItem(text = { Text("${choice.locale.displayName} · ${choice.name}") }, onClick = {
                                        selectedVoice = choice.name
                                        voiceMenuExpanded = false
                                        saved = false
                                    })
                                }
                            }
                        }
                        if (voiceChoices.isEmpty()) Text("Available voices depend on your phone's installed text-to-speech engine.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Voice pitch", style = MaterialTheme.typography.titleMedium)
                        Slider(value = pitch, onValueChange = { pitch = it; saved = false }, valueRange = 0.65f..1.2f)
                        Text("Speaking speed", style = MaterialTheme.typography.titleMedium)
                        Slider(value = rate, onValueChange = { rate = it; saved = false }, valueRange = 0.7f..1.2f)
                        OutlinedButton(onClick = { speakJarvis("नमस्ते! Hello, I am JARVIS. How can I help you?") }) { Text("▶ Test voice") }
                    }
                }
                item {
                    SettingsSection("AI & PRIVACY", "Your downloaded model and chat history stay on this phone.") {
                        Text("AI engine: On-device Qwen model", style = MaterialTheme.typography.bodyMedium)
                        Text("No paid API key is required for local AI. Model download requires an internet connection.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Conversation history is kept until you manually delete messages.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                item {
                    Button(onClick = {
                        prefs.edit().putString("app_name", appName.trim().ifBlank { "J.A.R.V.I.S" })
                            .putString("logo_mark", logo).putBoolean("dark_mode", dark)
                            .putFloat("voice_pitch", pitch).putFloat("voice_rate", rate).putString("voice_name", selectedVoice).apply()
                        applyVoiceSettings()
                        saved = true
                        onSaved(dark)
                    }, modifier = Modifier.fillMaxWidth()) { Text("Save settings") }
                    if (saved) Text("Settings saved.", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }

    @Composable
    private fun SettingsSection(title: String, description: String, content: @Composable ColumnScope.() -> Unit) {
        Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = {
                Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.2.sp)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                content()
            })
        }
    }

    override fun onDestroy() {
        recognizer?.destroy()
        // Do not close the shared AI engine with an Activity: Android may recreate
        // this Activity while the process is alive, and the singleton must remain usable.
        tts?.shutdown()
        super.onDestroy()
    }
}
