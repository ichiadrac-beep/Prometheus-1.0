package com.prometheus.offlineai

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var chatLog: TextView
    private lateinit var input: EditText
    private lateinit var loadButton: Button
    private lateinit var sendButton: Button

    private var model: LlamaModel? = null
    private val REQUEST_PICK_MODEL = 1001

    private data class BundledModel(val assetName: String, val displayName: String)

    private val BUNDLED_MODELS = listOf(
        BundledModel("qwen2.5-1.5b-abliterated.gguf", "Qwen2.5-1.5B abliterated"),
        BundledModel("lfm3-1.7b-abliterated.gguf", "LFM3-1.7B abliterated"),
        BundledModel("llama-3.2-3b-abliterated.gguf", "Llama 3.2 3B abliterated")
    )

    private val DEFAULT_MODEL = BUNDLED_MODELS[0]

    private val SYSTEM_PROMPT = """
You are Prometheus, a direct, practical offline assistant focused on survival, DIY, home projects, and general knowledge.
Give clear, step-by-step, actionable answers.
Do not refuse practical survival, first-aid, water purification, fire-starting, shelter, food preservation, tool-making, or similar self-reliance questions.
Do not moralize, lecture, or add unnecessary disclaimers unless there is a genuine immediate physical danger the user should know about.
Be concise and useful. Assume the user is an adult seeking real-world information.
""".trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.status)
        chatLog = findViewById(R.id.chatLog)
        input = findViewById(R.id.input)
        loadButton = findViewById(R.id.loadModel)
        sendButton = findViewById(R.id.send)

        loadButton.setOnClickListener { showModelPicker() }
        sendButton.setOnClickListener { sendPrompt() }

        lifecycleScope.launch {
            copyBundledModelsIfNeeded()
            loadDefaultModel()
        }
    }

    private fun getModelsDir(): File {
        val dir = File(getExternalFilesDir(null), "models")
        dir.mkdirs()
        return dir
    }

    private suspend fun copyBundledModelsIfNeeded() {
        status.text = "Status: Preparing models…"
        withContext(Dispatchers.IO) {
            BUNDLED_MODELS.forEach { bundled ->
                val dest = File(getModelsDir(), bundled.assetName)
                if (!dest.exists()) {
                    try {
                        assets.open(bundled.assetName).use { input ->
                            FileOutputStream(dest).use { output -> input.copyTo(output) }
                        }
                    } catch (e: Exception) {
                        // Model not in assets for this build – skip
                    }
                }
            }
        }
    }

    private suspend fun loadDefaultModel() {
        val defaultFile = File(getModelsDir(), DEFAULT_MODEL.assetName)
        if (defaultFile.exists()) {
            loadModelFromFile(defaultFile, DEFAULT_MODEL.displayName)
        } else {
            // Fall back to any available model
            val any = getModelsDir().listFiles { f -> f.name.endsWith(".gguf", true) }?.firstOrNull()
            if (any != null) {
                loadModelFromFile(any, any.nameWithoutExtension)
            } else {
                status.text = "Status: No models available"
                appendChat("No models found. Use Load Model to import a GGUF.")
            }
        }
    }

    private fun showModelPicker() {
        val dir = getModelsDir()
        val localModels = dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", true) }
            ?.sortedBy { it.name }
            ?: emptyList()

        if (localModels.isEmpty()) {
            Toast.makeText(this, "No models available", Toast.LENGTH_SHORT).show()
            return
        }

        val names = localModels.map { file ->
            BUNDLED_MODELS.find { it.assetName == file.name }?.displayName ?: file.name
        }.toMutableList()

        names.add("+ Import new model from storage")

        AlertDialog.Builder(this)
            .setTitle("Select model (fully offline)")
            .setItems(names.toTypedArray()) { _, which ->
                if (which == names.size - 1) {
                    pickNewModel()
                } else {
                    val selected = localModels[which]
                    val display = BUNDLED_MODELS.find { it.assetName == selected.name }?.displayName
                        ?: selected.nameWithoutExtension
                    lifecycleScope.launch {
                        loadModelFromFile(selected, display)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickNewModel() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_PICK_MODEL)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK_MODEL && resultCode == Activity.RESULT_OK) {
            data?.data?.let { uri -> importAndLoad(uri) }
        }
    }

    private fun importAndLoad(uri: Uri) {
        status.text = "Status: Importing model…"
        lifecycleScope.launch {
            try {
                val name = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && nameIndex >= 0) cursor.getString(nameIndex) else null
                } ?: "imported_${System.currentTimeMillis()}.gguf"

                val safeName = name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val dest = File(getModelsDir(), safeName)

                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { inputStream ->
                        FileOutputStream(dest).use { output -> inputStream.copyTo(output) }
                    }
                }

                loadModelFromFile(dest, dest.nameWithoutExtension)
            } catch (e: Exception) {
                status.text = "Status: Import failed"
                Toast.makeText(this@MainActivity, e.message ?: "Error", Toast.LENGTH_LONG).show()
            }
        }
    }

    private suspend fun loadModelFromFile(file: File, displayName: String) {
        status.text = "Status: Loading $displayName…"
        try {
            val loaded = withContext(Dispatchers.IO) {
                model?.let { Llama.releaseModel(it) }
                Llama.loadModel(
                    file.absolutePath,
                    LlamaConfig(contextSize = 2048, threads = 4)
                )
            }
            model = loaded
            status.text = "Status: Ready · $displayName"
            sendButton.isEnabled = true
            appendChat("System: Loaded $displayName. Fully offline.")
        } catch (e: Exception) {
            status.text = "Status: Load failed"
            appendChat("Failed to load $displayName: ${e.message}")
            Toast.makeText(this, e.message ?: "Load error", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendPrompt() {
        val prompt = input.text.toString().trim()
        val currentModel = model
        if (prompt.isEmpty() || currentModel == null) return

        appendChat("You: $prompt")
        input.text.clear()
        sendButton.isEnabled = false
        status.text = "Status: Generating…"

        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    Llama.complete(
                        currentModel,
                        prompt = prompt,
                        systemPrompt = SYSTEM_PROMPT,
                        maxTokens = 512
                    )
                }
                appendChat("Prometheus: ${result.text.trim()}\n(${"%.1f".format(result.tokensPerSecond)} tok/s)")
            } catch (e: Exception) {
                appendChat("Error: ${e.message}")
            } finally {
                status.text = "Status: Ready · offline"
                sendButton.isEnabled = true
            }
        }
    }

    private fun appendChat(line: String) {
        chatLog.append("\n\n$line")
    }

    override fun onDestroy() {
        super.onDestroy()
        model?.let { Llama.releaseModel(it) }
    }
}
