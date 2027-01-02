package com.jarvis.mobile

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LocalAiState(
    val downloading: Boolean = false,
    val progress: Int = 0,
    val loading: Boolean = false,
    val ready: Boolean = false,
    val busy: Boolean = false,
    val reply: String = "",
    val error: String? = null
)

object JarvisAiRuntime {
    @Volatile private var shared: LocalAiAssistant? = null
    fun get(context: Context): LocalAiAssistant = shared ?: synchronized(this) {
        shared ?: LocalAiAssistant(context.applicationContext).also { shared = it }
    }
}
class LocalAiAssistant(context: Context) {
    companion object {
        private const val MODEL_URL = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm"
        private const val MODEL_NAME = "Qwen3-0.6B.litertlm"
        private const val EXPECTED_SHA256 = "c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108"
        private const val MIN_MODEL_BYTES = 550L * 1024L * 1024L
        private const val MAX_MODEL_BYTES = 700L * 1024L * 1024L
    }

    private val appContext = context.applicationContext
    private val modelFile = File(appContext.filesDir, MODEL_NAME)
    private val executor = Executors.newSingleThreadExecutor()
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableState = MutableStateFlow(LocalAiState())
    val state: StateFlow<LocalAiState> = mutableState.asStateFlow()

    private var engine: Engine? = null
    private var conversation: Conversation? = null

    fun prepare() {
        if (mutableState.value.ready || mutableState.value.loading || mutableState.value.downloading) return
        scope.launch {
            if (modelFile.exists() && modelFile.length() in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
                loadModel()
            } else {
                mutableState.update { it.copy(error = null, ready = false) }
            }
        }
    }

    fun downloadModel() {
        if (mutableState.value.downloading || mutableState.value.loading || mutableState.value.ready) return
        scope.launch {
            mutableState.value = LocalAiState(downloading = true)
            try {
                withContext(Dispatchers.IO) {
                    val partial = File(appContext.filesDir, "$MODEL_NAME.part")
                    partial.delete()
                    val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 30000
                        readTimeout = 60000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "JARVIS-Android")
                    }
                    try {
                        connection.connect()
                        if (connection.responseCode !in 200..299) {
                            error("Model server returned HTTP ${connection.responseCode}")
                        }
                        val total = connection.contentLengthLong
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copied = 0L
                        connection.inputStream.use { input ->
                            FileOutputStream(partial).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                    digest.update(buffer, 0, count)
                                    copied += count
                                    if (total > 0) {
                                        val percent = ((copied * 100L) / total).toInt().coerceIn(0, 99)
                                        mutableState.update { it.copy(progress = percent) }
                                    }
                                }
                                output.fd.sync()
                            }
                        }
                        if (copied !in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
                            error("Downloaded model size is invalid (${copied / (1024 * 1024)} MB)")
                        }
                        val hash = digest.digest().joinToString("") { "%02x".format(it) }
                        if (!hash.equals(EXPECTED_SHA256, ignoreCase = true)) {
                            error("Model verification failed. Please retry the download.")
                        }
                        if (!partial.renameTo(modelFile)) error("Could not save the AI model")
                    } finally {
                        connection.disconnect()
                    }
                }
                mutableState.update { it.copy(downloading = false, progress = 100, loading = true, error = null) }
                loadModel()
            } catch (e: Exception) {
                File(appContext.filesDir, "$MODEL_NAME.part").delete()
                mutableState.update { it.copy(downloading = false, loading = false, ready = false, error = e.message ?: "Model download failed") }
            }
        }
    }

    private suspend fun loadModel() {
        mutableState.update { it.copy(loading = true, ready = false, error = null) }
        try {
            val candidate = Engine(
                EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = Backend.CPU(),
                    cacheDir = appContext.cacheDir.absolutePath
                )
            )
            candidate.initialize()
            engine = candidate
            conversation = candidate.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(
                        "You are JARVIS, a helpful personal voice assistant. " +
                            "Reply naturally and concisely. Understand Hindi and English; " +
                            "when the user writes in Hindi or Hinglish, answer in the same style."
                    )
                )
            )
            mutableState.value = LocalAiState(ready = true)
        } catch (e: Exception) {
            conversation = null
            engine = null
            mutableState.update { it.copy(loading = false, ready = false, error = e.message ?: "Could not load the on-device AI model") }
        }
    }

    fun send(text: String, onComplete: (String) -> Unit) {
        scope.launch {
            if (text.isBlank()) return@launch
            if (!mutableState.value.ready) {
                val message = mutableState.value.error ?: "AI model abhi ready nahi hai. Home screen se model download/load karein."
                mutableState.update { it.copy(error = message) }
                onComplete("JARVIS: $message")
                return@launch
            }
            mutableState.update { it.copy(busy = true, reply = "", error = null) }
            try {
                // Run the supported blocking API on the background dispatcher.
                // This avoids a streaming Flow that can finish without delivering UI text.
                val result = checkNotNull(conversation).sendMessage(text).toString().trim()
                if (result.isBlank()) {
                    val message = "AI ne khaali response diya. Dobara try karein."
                    mutableState.update { it.copy(error = message) }
                    onComplete("JARVIS: $message")
                } else {
                    mutableState.update { it.copy(reply = result) }
                    onComplete(result)
                }
            } catch (e: Exception) {
                val message = e.message ?: "AI response failed"
                mutableState.update { it.copy(error = message) }
                onComplete("JARVIS error: $message")
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    fun close() {
        scope.launch {
            try { conversation?.close() } catch (_: Exception) { }
            conversation = null
            try { engine?.close() } catch (_: Exception) { }
            engine = null
            scope.cancel()
            dispatcher.close()
        }
    }
}
