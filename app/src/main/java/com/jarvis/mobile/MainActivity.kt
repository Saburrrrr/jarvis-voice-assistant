package com.jarvis.mobile

import android.Manifest
import android.content.Intent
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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ChatLine(val id: Long, val text: String, val fromUser: Boolean, val time: String)

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var speechReady = false
    private val ai by lazy { LocalAiAssistant(applicationContext) }
    private var onChatChanged: (() -> Unit)? = null
    private val prefs by lazy { getSharedPreferences("jarvis_history", MODE_PRIVATE) }
    private val requestAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        if (SpeechRecognizer.isRecognitionAvailable(this)) recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        setContent { JarvisApp() }
        ai.prepare()
    }

    override fun onInit(status: Int) {
        speechReady = status == TextToSpeech.SUCCESS
        applyVoiceSettings()
    }

    private fun applyVoiceSettings() {
        val engine = tts ?: return
        if (!speechReady) return
        val locale = Locale("en", "IN")
        val voice = engine.voices?.filter { it.locale.language == "en" && it.locale.country == "IN" }
            ?.maxByOrNull { it.quality }
        if (voice != null) engine.voice = voice else engine.setLanguage(locale)
        engine.setPitch(prefs.getFloat("voice_pitch", 0.78f))
        engine.setSpeechRate(prefs.getFloat("voice_rate", 0.92f))
    }

    private fun speakJarvis(text: String) {
        val engine = tts ?: return
        if (!speechReady) return
        val isHindiScript = text.any { it in '\u0900'..'\u097F' }
        val targetLocale = if (isHindiScript) Locale("hi", "IN") else Locale("en", "IN")
        val voice = engine.voices?.filter {
            it.locale.language == targetLocale.language && (it.locale.country == "IN" || it.locale.country.isBlank())
        }?.maxByOrNull { it.quality }
        if (voice != null) engine.voice = voice else engine.setLanguage(targetLocale)
        engine.setPitch(prefs.getFloat("voice_pitch", 0.78f))
        engine.setSpeechRate(prefs.getFloat("voice_rate", 0.92f))
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_reply")
    }

    private fun startListening() {
        val r = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (spoken.isNotBlank()) sendToAi(spoken)
            }
            override fun onError(error: Int) {}
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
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

    private fun addAssistantLine(text: String) {
        val arr = JSONArray(prefs.getString("items", "[]"))
        val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        arr.put(JSONObject().put("id", System.currentTimeMillis()).put("text", text).put("user", false).put("time", stamp))
        prefs.edit().putString("items", arr.toString()).apply()
    }

    private fun sendToAi(text: String) {
        if (text.isBlank()) return
        addLine(text, true)
        runOnUiThread { onChatChanged?.invoke() }
        ai.send(text) { reply ->
            runOnUiThread {
                addAssistantLine(reply)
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
        var page by remember { mutableStateOf("chat") }
        var refresh by remember { mutableIntStateOf(0) }
        val dark = prefs.getBoolean("dark_mode", false)
        MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
            Surface(Modifier.fillMaxSize()) {
                when (page) {
                    "settings" -> SettingsScreen(onBack = { page = "chat" }, onSaved = { refresh++ })
                    else -> ChatScreen(onSettings = { page = "settings" }, refreshKey = refresh, ai = ai)
                }
            }
        }
    }

    @Composable
    private fun ChatScreen(onSettings: () -> Unit, refreshKey: Int, ai: LocalAiAssistant) {
        var lines by remember { mutableStateOf(readLines()) }
        var draft by remember { mutableStateOf("") }
        var showHistory by remember { mutableStateOf(false) }
        val aiState by ai.state.collectAsState()
        onChatChanged = { lines = readLines() }
        val appName = prefs.getString("app_name", "J.A.R.V.I.S") ?: "J.A.R.V.I.S"
        val profileName = prefs.getString("profile_name", "") ?: ""
        val logo = prefs.getString("logo_mark", "✦") ?: "✦"
        LaunchedEffect(refreshKey) { lines = readLines() }
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(52.dp)) {
                    Box(contentAlignment = Alignment.Center) { Text(logo, style = MaterialTheme.typography.headlineMedium) }
                }
                Column(Modifier.weight(1f)) {
                    Text(appName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(if (profileName.isBlank()) "Personal voice assistant" else "Welcome, $profileName")
                }
                IconButton(onClick = onSettings) { Text("⚙", style = MaterialTheme.typography.headlineSmall) }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showHistory = !showHistory; lines = readLines() }) { Text(if (showHistory) "Chat" else "History") }
                OutlinedButton(onClick = { prefs.edit().putString("items", "[]").apply(); lines = emptyList() }) { Text("Delete all") }
            }
            Spacer(Modifier.height(10.dp))
            if (aiState.downloading) {
                Text("Downloading free AI model… ${aiState.progress}%")
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (aiState.loading) {
                Text("Loading JARVIS AI model… please wait")
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (!aiState.ready) {
                Button(onClick = { ai.downloadModel() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Download free AI model (about 614 MB)")
                }
            } else {
                Text("● On-device AI ready • Free • Offline", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
            aiState.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (aiState.busy && aiState.reply.isNotBlank()) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("JARVIS is thinking…", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text(aiState.reply)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(lines, key = { it.id }) { line ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(if (line.fromUser) "You" else "JARVIS", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            Text(line.text)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(line.time, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                if (showHistory) TextButton(onClick = { deleteLine(line.id); lines = readLines() }) { Text("Delete") }
                            }
                        }
                    }
                }
            }
            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("Message") }, maxLines = 3)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (draft.isNotBlank() && aiState.ready && !aiState.busy) { sendToAi(draft.trim()); draft = ""; lines = readLines() } }, enabled = aiState.ready && !aiState.busy, modifier = Modifier.weight(1f)) { Text("Send") }
                Button(onClick = {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startListening()
                    else requestAudio.launch(Manifest.permission.RECORD_AUDIO)
                }, enabled = aiState.ready && !aiState.busy, modifier = Modifier.weight(1f)) { Text("Speak  🎙") }
            }
        }
    }

    @Composable
    private fun SettingsScreen(onBack: () -> Unit, onSaved: () -> Unit) {
        var name by remember { mutableStateOf(prefs.getString("profile_name", "") ?: "") }
        var email by remember { mutableStateOf(prefs.getString("profile_email", "") ?: "") }
        var phone by remember { mutableStateOf(prefs.getString("profile_phone", "") ?: "") }
        var about by remember { mutableStateOf(prefs.getString("profile_about", "") ?: "") }
        var appName by remember { mutableStateOf(prefs.getString("app_name", "J.A.R.V.I.S") ?: "J.A.R.V.I.S") }
        var logo by remember { mutableStateOf(prefs.getString("logo_mark", "✦") ?: "✦") }
        var dark by remember { mutableStateOf(prefs.getBoolean("dark_mode", false)) }
        var pitch by remember { mutableFloatStateOf(prefs.getFloat("voice_pitch", 0.78f)) }
        var rate by remember { mutableFloatStateOf(prefs.getFloat("voice_rate", 0.92f)) }
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Back") }
                Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("YOUR PROFILE", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Your name") }, singleLine = true)
                    OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), label = { Text("Email") }, singleLine = true)
                    OutlinedTextField(phone, { phone = it }, Modifier.fillMaxWidth(), label = { Text("Phone") }, singleLine = true)
                    OutlinedTextField(about, { about = it }, Modifier.fillMaxWidth(), label = { Text("About me / notes") }, minLines = 2)
                }
                item {
                    HorizontalDivider()
                    Text("APP PERSONALIZATION", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(appName, { appName = it }, Modifier.fillMaxWidth(), label = { Text("App name") }, singleLine = true)
                    Text("Choose app logo", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("✦", "◈", "⚡", "◎").forEach { mark ->
                            FilterChip(selected = logo == mark, onClick = { logo = mark }, label = { Text(mark, style = MaterialTheme.typography.titleLarge) })
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Dark theme", modifier = Modifier.weight(1f))
                        Switch(checked = dark, onCheckedChange = { dark = it })
                    }
                    Text("Note: App name and logo are shown inside JARVIS. The launcher icon/name will update with the next branded APK release.", style = MaterialTheme.typography.bodySmall)
                }
                item {
                    HorizontalDivider()
                    Text("VOICE", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text("Deep voice pitch")
                    Slider(value = pitch, onValueChange = { pitch = it }, valueRange = 0.55f..1.15f)
                    Text("Speaking speed")
                    Slider(value = rate, onValueChange = { rate = it }, valueRange = 0.75f..1.15f)
                    OutlinedButton(onClick = { speakJarvis("नमस्ते! Hello, I am JARVIS. How can I help you?") }) { Text("Test voice") }
                }
                item {
                    Button(onClick = {
                        prefs.edit()
                            .putString("profile_name", name.trim())
                            .putString("profile_email", email.trim())
                            .putString("profile_phone", phone.trim())
                            .putString("profile_about", about.trim())
                            .putString("app_name", appName.trim().ifBlank { "J.A.R.V.I.S" })
                            .putString("logo_mark", logo)
                            .putBoolean("dark_mode", dark)
                            .putFloat("voice_pitch", pitch)
                            .putFloat("voice_rate", rate)
                            .apply()
                        applyVoiceSettings()
                        onSaved()
                        onBack()
                    }, modifier = Modifier.fillMaxWidth()) { Text("Save settings") }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    override fun onDestroy() {
        recognizer?.destroy()
        ai.close()
        tts?.shutdown()
        super.onDestroy()
    }
}
