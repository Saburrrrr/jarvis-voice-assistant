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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    private val prefs by lazy { getSharedPreferences("jarvis_history", MODE_PRIVATE) }
    private val requestAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        if (SpeechRecognizer.isRecognitionAvailable(this)) recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        setContent { JarvisScreen() }
    }

    override fun onInit(status: Int) {
        speechReady = status == TextToSpeech.SUCCESS
        if (speechReady) {
            // Prefer an Indian English voice as the default; use a lower pitch and
            // slightly slower rate for a deeper, calmer JARVIS-style delivery.
            val engine = tts ?: return
            val voices = engine.voices ?: emptySet()
            val indianEnglish = voices
                .filter { it.locale.language == "en" && it.locale.country == "IN" }
                .maxByOrNull { it.quality }
            if (indianEnglish != null) engine.voice = indianEnglish
            engine.setPitch(0.78f)
            engine.setSpeechRate(0.92f)
        }
    }

    private fun speakJarvis(text: String) {
        val engine = tts ?: return
        if (!speechReady) return
        val isHindiScript = text.any { it in '\\u0900'..'\\u097F' }
        val targetLocale = if (isHindiScript) Locale("hi", "IN") else Locale("en", "IN")
        val voice = engine.voices
            ?.filter { it.locale.language == targetLocale.language && (it.locale.country == "IN" || it.locale.country.isBlank()) }
            ?.maxByOrNull { it.quality }
        if (voice != null) engine.voice = voice else engine.setLanguage(targetLocale)
        engine.setPitch(0.78f)
        engine.setSpeechRate(0.92f)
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
                if (spoken.isNotBlank()) addLine(spoken, true)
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
        val item = JSONObject().put("id", System.currentTimeMillis()).put("text", text)
            .put("user", user).put("time", SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
        arr.put(item)
        prefs.edit().putString("items", arr.toString()).apply()
        if (user) {
            val reply = "आपकी बात सुन ली। AI service connect होने के बाद मैं इसका जवाब दे पाऊँगा।"
            val next = JSONObject().put("id", System.currentTimeMillis() + 1).put("text", reply)
                .put("user", false).put("time", SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
            arr.put(next)
            prefs.edit().putString("items", arr.toString()).apply()
            speakJarvis(reply)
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
    private fun JarvisScreen() {
        var lines by remember { mutableStateOf(readLines()) }
        var showHistory by remember { mutableStateOf(false) }
        var draft by remember { mutableStateOf("") }
        MaterialTheme {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    Text("J.A.R.V.I.S", style = MaterialTheme.typography.headlineMedium)
                    Text("Hindi + English voice assistant")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { showHistory = !showHistory; lines = readLines() }) { Text(if (showHistory) "Chat" else "History") }
                        OutlinedButton(onClick = { prefs.edit().putString("items", "[]").apply(); lines = emptyList() }) { Text("Delete all") }
                    }
                    Spacer(Modifier.height(12.dp))
                    LazyColumn(Modifier.weight(1f)) {
                        items(lines, key = { it.id }) { line ->
                            Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(if (line.fromUser) "You" else "JARVIS", style = MaterialTheme.typography.labelMedium)
                                    Text(line.text)
                                    Text(line.time, style = MaterialTheme.typography.labelSmall)
                                    if (showHistory) TextButton(onClick = { deleteLine(line.id); lines = readLines() }) { Text("Delete this") }
                                }
                            }
                        }
                    }
                    OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("Message") })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (draft.isNotBlank()) { addLine(draft, true); draft = ""; lines = readLines() }
                        }) { Text("Send") }
                        Button(onClick = {
                            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startListening()
                            else requestAudio.launch(Manifest.permission.RECORD_AUDIO)
                        }) { Text("Speak") }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}
