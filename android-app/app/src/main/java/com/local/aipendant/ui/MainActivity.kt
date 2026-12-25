package com.local.aipendant.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.local.aipendant.ai.LiveUiState
import com.local.aipendant.ai.LocalAiEngine
import com.local.aipendant.ai.MeetingAnalysis
import com.local.aipendant.ble.PendantBleService
import com.local.aipendant.ble.PendantState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val SPEAKER_COLORS = listOf(
    Color(0xFF1565C0), // Speaker 1 - Blue
    Color(0xFF2E7D32), // Speaker 2 - Green
    Color(0xFF6A1B9A), // Speaker 3 - Purple
    Color(0xFFEF6C00), // Speaker 4 - Orange
    Color(0xFFC62828), // Speaker 5 - Red
    Color(0xFF00838F), // Speaker 6 - Teal
    Color(0xFFAD1457), // Speaker 7 - Pink
    Color(0xFF4E342E), // Speaker 8 - Brown
    Color(0xFF283593), // Speaker 9 - Indigo
    Color(0xFF558B2F)  // Speaker 10 - Olive
)

class MainActivity : ComponentActivity() {

    private var service by mutableStateOf<PendantBleService?>(null)
    private var mediaPlayer: MediaPlayer? = null
    private var playingFile by mutableStateOf<String?>(null)
    private var segmentStopHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var segmentStopRunnable: Runnable? = null
    private lateinit var aiEngine: LocalAiEngine

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val bleOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            grants[Manifest.permission.BLUETOOTH_SCAN] == true &&
                grants[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else {
            grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        }
        if (bleOk) {
            startPendantService()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as PendantBleService.LocalBinder).service()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        aiEngine = LocalAiEngine(applicationContext)
        requestBlePermissions()

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val s = service
                    val state by (s?.state?.collectAsState() ?: remember { mutableStateOf(PendantState()) })
                    val liveState by (s?.liveState?.collectAsState() ?: remember { mutableStateOf(LiveUiState()) })
                    val scope = rememberCoroutineScope()

                    var taskMode by remember { mutableStateOf("transcribe") }
                    var languageMode by remember { mutableStateOf("hinglish") }
                    var selectedWav by remember { mutableStateOf<File?>(null) }
                    var analysis by remember { mutableStateOf<MeetingAnalysis?>(null) }
                    var aiStatus by remember { mutableStateOf<String?>(null) }
                    var isAnalyzing by remember { mutableStateOf(false) }
                    var renamingSpeakerId by remember { mutableStateOf<String?>(null) }
                    var renamingLiveSpeaker by remember { mutableStateOf(false) }
                    var renameText by remember { mutableStateOf("") }

                    val files = remember(state.currentFile, state.packetsReceived / 25L, isAnalyzing) {
                        s?.recordingsDir()?.listFiles()
                            ?.filter { it.extension == "wav" && it.length() > 44 }
                            ?.sortedByDescending { it.lastModified() }
                            ?: emptyList()
                    }

                    // Rename speaker dialog (works for both live feed and saved meeting transcript)
                    renamingSpeakerId?.let { spkId ->
                        val curAnalysis = analysis
                        val curFile = selectedWav
                        val displayName = if (renamingLiveSpeaker) {
                            liveState.speakerLabels[spkId] ?: spkId
                        } else {
                            curAnalysis?.speakerLabels?.get(spkId) ?: spkId
                        }
                        AlertDialog(
                            onDismissRequest = { renamingSpeakerId = null },
                            title = { Text("Rename $displayName") },
                            text = {
                                OutlinedTextField(
                                    value = renameText,
                                    onValueChange = { renameText = it },
                                    singleLine = true,
                                    label = { Text("Name (e.g. Me, Rahul, Priya)") }
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    if (renameText.isNotBlank()) {
                                        if (renamingLiveSpeaker) {
                                            s?.renameLiveSpeaker(spkId, renameText.trim())
                                        } else if (curAnalysis != null && curFile != null) {
                                            val updated = curAnalysis.copy(
                                                speakerLabels = curAnalysis.speakerLabels.toMutableMap().apply {
                                                    put(spkId, renameText.trim())
                                                }
                                            )
                                            analysis = updated
                                            aiEngine.saveAnalysis(curFile, updated)
                                        }
                                    }
                                    renamingSpeakerId = null
                                }) { Text("Save") }
                            },
                            dismissButton = {
                                TextButton(onClick = { renamingSpeakerId = null }) { Text("Cancel") }
                            }
                        )
                    }

                    PendantScreen(
                        state = state,
                        liveState = liveState,
                        recordings = files,
                        playingFile = playingFile,
                        modelsReady = aiEngine.modelsReady(),
                        taskMode = taskMode,
                        languageMode = languageMode,
                        selectedWav = selectedWav,
                        analysis = analysis,
                        aiStatus = aiStatus,
                        isAnalyzing = isAnalyzing,
                        onToggleLive = { on ->
                            s?.setLiveConfig(taskMode, languageMode)
                            s?.setLiveEnabled(on)
                        },
                        onClearLive = { s?.clearLiveTranscript() },
                        onTapLiveSpeaker = { spkId ->
                            renamingLiveSpeaker = true
                            renameText = liveState.speakerLabels[spkId] ?: spkId
                            renamingSpeakerId = spkId
                        },
                        onTaskMode = {
                            taskMode = it
                            s?.setLiveConfig(it, languageMode)
                        },
                        onLanguageMode = {
                            languageMode = it
                            s?.setLiveConfig(taskMode, it)
                        },
                        onMode = { cmd -> s?.sendMode(cmd) },
                        onNewSession = { s?.startNewRecordingFile() },
                        onTogglePlay = { file -> togglePlay(file) },
                        onPlayTurn = { file, startSec, endSec -> playSegment(file, startSec, endSec) },
                        onOpenTranscript = { file ->
                            selectedWav = file
                            analysis = aiEngine.loadAnalysis(file)
                            aiStatus = null
                        },
                        onAnalyze = { file ->
                            if (isAnalyzing) return@PendantScreen
                            selectedWav = file
                            isAnalyzing = true
                            aiStatus = "Starting offline AI..."
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.Default) {
                                        aiEngine.analyze(file, task = taskMode, language = languageMode) { msg ->
                                            runOnUiThread { aiStatus = msg }
                                        }
                                    }
                                    analysis = result
                                    aiStatus = if (result.lines.isEmpty()) {
                                        "No speech detected in clip."
                                    } else {
                                        "Done: ${result.speakerLabels.size} speaker(s), ${result.lines.size} turn(s)."
                                    }
                                } catch (e: Exception) {
                                    aiStatus = "Error: ${e.message}"
                                } finally {
                                    isAnalyzing = false
                                }
                            }
                        },
                        onBackFromTranscript = {
                            selectedWav = null
                            analysis = null
                            aiStatus = null
                        },
                        onTapSpeaker = { spkId ->
                            renamingLiveSpeaker = false
                            renameText = analysis?.speakerLabels?.get(spkId) ?: spkId
                            renamingSpeakerId = spkId
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        stopPlayback()
        if (service != null) unbindService(connection)
        super.onDestroy()
    }

    private fun togglePlay(file: File) {
        if (playingFile == file.name) {
            stopPlayback()
            return
        }
        stopPlayback()
        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stopPlayback() }
                prepare()
                start()
            }
            playingFile = file.name
        } catch (_: Exception) {
            stopPlayback()
        }
    }

    private fun playSegment(file: File, startSec: Float, endSec: Float) {
        val tag = "${file.name}:${startSec.toInt()}-${endSec.toInt()}"
        if (playingFile == tag) {
            stopPlayback()
            return
        }
        stopPlayback()
        try {
            val startMs = (startSec * 1000f).toInt().coerceAtLeast(0)
            val durMs = (((endSec - startSec) + 0.25f) * 1000f).toInt().coerceAtLeast(300)
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stopPlayback() }
                prepare()
                seekTo(startMs)
                start()
            }
            mediaPlayer = mp
            playingFile = tag
            val stopRun = Runnable { stopPlayback() }
            segmentStopRunnable = stopRun
            segmentStopHandler.postDelayed(stopRun, durMs.toLong())
        } catch (_: Exception) {
            stopPlayback()
        }
    }

    private fun stopPlayback() {
        segmentStopRunnable?.let { segmentStopHandler.removeCallbacks(it) }
        segmentStopRunnable = null
        mediaPlayer?.release()
        mediaPlayer = null
        playingFile = null
    }

    private fun requestBlePermissions() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun startPendantService() {
        val intent = Intent(this, PendantBleService::class.java)
        startForegroundService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }
}

private fun formatTime(sec: Float): String {
    val total = sec.toInt().coerceAtLeast(0)
    return "%02d:%02d".format(total / 60, total % 60)
}

private fun colorForSpeaker(spkId: String): Color {
    val num = spkId.removePrefix("spk_").toIntOrNull() ?: 1
    return SPEAKER_COLORS[(num - 1).coerceAtLeast(0) % SPEAKER_COLORS.size]
}

@Composable
private fun PendantScreen(
    state: PendantState,
    liveState: LiveUiState,
    recordings: List<File>,
    playingFile: String?,
    modelsReady: Boolean,
    taskMode: String,
    languageMode: String,
    selectedWav: File?,
    analysis: MeetingAnalysis?,
    aiStatus: String?,
    isAnalyzing: Boolean,
    onToggleLive: (Boolean) -> Unit,
    onClearLive: () -> Unit,
    onTapLiveSpeaker: (String) -> Unit,
    onTaskMode: (String) -> Unit,
    onLanguageMode: (String) -> Unit,
    onMode: (Char) -> Unit,
    onNewSession: () -> Unit,
    onTogglePlay: (File) -> Unit,
    onPlayTurn: (File, Float, Float) -> Unit,
    onOpenTranscript: (File) -> Unit,
    onAnalyze: (File) -> Unit,
    onBackFromTranscript: () -> Unit,
    onTapSpeaker: (String) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().systemBarsPadding().padding(16.dp)) {
        if (selectedWav != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = onBackFromTranscript) { Text("Back") }
                Button(enabled = !isAnalyzing && modelsReady, onClick = { onAnalyze(selectedWav) }) {
                    Text(if (isAnalyzing) "Running..." else if (taskMode == "translate") "Translate" else "Transcribe")
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(selectedWav.name, style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = taskMode == "transcribe",
                    onClick = { onTaskMode("transcribe") },
                    label = { Text("Transcribe") }
                )
                FilterChip(
                    selected = taskMode == "translate",
                    onClick = { onTaskMode("translate") },
                    label = { Text("Translate → EN") }
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = languageMode == "hinglish",
                    onClick = { onLanguageMode("hinglish") },
                    label = { Text("Hinglish (A-Z)") }
                )
                FilterChip(
                    selected = languageMode == "hi",
                    onClick = { onLanguageMode("hi") },
                    label = { Text("Hindi") }
                )
                FilterChip(
                    selected = languageMode == "en",
                    onClick = { onLanguageMode("en") },
                    label = { Text("English") }
                )
                FilterChip(
                    selected = languageMode == "",
                    onClick = { onLanguageMode("") },
                    label = { Text("Auto") }
                )
            }
            aiStatus?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            if (!modelsReady) {
                Text("Offline models missing in Android/data/com.local.aipendant/files/models", color = Color(0xFFC62828), style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(10.dp))
            val curAnalysis = analysis
            if (curAnalysis != null && curAnalysis.lines.isNotEmpty()) {
                Text("Tap any speaker name to rename across entire meeting:", style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(6.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(curAnalysis.lines) { line ->
                        val label = curAnalysis.speakerLabels[line.speakerId] ?: line.speakerId
                        val color = colorForSpeaker(line.speakerId)
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (line.isOverlap) "$label  [overlap]" else label,
                                        color = color,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.clickable { onTapSpeaker(line.speakerId) }
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            "${formatTime(line.startSec)} – ${formatTime(line.endSec)}",
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                        val turnTag = "${selectedWav.name}:${line.startSec.toInt()}-${line.endSec.toInt()}"
                                        TextButton(onClick = { onPlayTurn(selectedWav, line.startSec, line.endSec) }) {
                                            Text(if (playingFile == turnTag) "Stop" else "Play")
                                        }
                                    }
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(line.text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            } else if (!isAnalyzing) {
                Text(
                    "Tap '${if (taskMode == "translate") "Translate" else "Transcribe"}' to run offline speaker detection + Whisper on this recording.",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            return@Column
        }

        Text("AI Pendant — Local Only", style = MaterialTheme.typography.headlineSmall)
        Text(
            if (modelsReady) "Zero cloud • Offline AI Ready (Whisper + Pyannote + WeSpeaker)"
            else "Zero cloud • No internet permission • Models missing",
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(Modifier.height(12.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Status: ${state.status}", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                val secs = (state.packetsReceived * 0.02f)
                Text("Recorded: %.1fs  •  Dropped: %d  •  Noise: %d".format(secs, state.packetsDropped, state.noiseFloor))
                Text("Bookmarks: ${state.bookmarksCount}")
                state.currentFile?.let { Text("Active: $it", style = MaterialTheme.typography.bodySmall) }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onMode('A') }) { Text("Auto-VAD") }
            OutlinedButton(onClick = { onMode('F') }) { Text("Full") }
            OutlinedButton(onClick = { onMode('P') }) { Text("Pause") }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onMode('B') }) { Text("Bookmark") }
            OutlinedButton(onClick = onNewSession) { Text("Save & New File") }
        }

        Spacer(Modifier.height(10.dp))
        // Real-time Transcription + Speaker Detection Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Live Transcript & Speakers", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${liveState.status}" + if (liveState.queuedCount > 0) " (${liveState.queuedCount} queued)" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (liveState.lines.isNotEmpty()) {
                            TextButton(onClick = onClearLive) { Text("Clear") }
                        }
                        Switch(
                            checked = liveState.enabled,
                            enabled = modelsReady,
                            onCheckedChange = onToggleLive
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = taskMode == "transcribe",
                        onClick = { onTaskMode("transcribe") },
                        label = { Text("Transcribe") }
                    )
                    FilterChip(
                        selected = taskMode == "translate",
                        onClick = { onTaskMode("translate") },
                        label = { Text("→ EN") }
                    )
                    FilterChip(
                        selected = languageMode == "hinglish",
                        onClick = { onLanguageMode("hinglish") },
                        label = { Text("Hinglish") }
                    )
                    FilterChip(
                        selected = languageMode == "en",
                        onClick = { onLanguageMode("en") },
                        label = { Text("EN") }
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (liveState.lines.isNotEmpty()) {
                item {
                    Text(
                        "Live Feed (tap speaker name to rename)",
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                items(liveState.lines.asReversed(), key = { "live_${it.id}" }) { line ->
                    val label = liveState.speakerLabels[line.speakerId] ?: line.speakerId
                    val color = colorForSpeaker(line.speakerId)
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = label,
                                    color = color,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { onTapLiveSpeaker(line.speakerId) }
                                )
                                Text(
                                    "${formatTime(line.startSec)} – ${formatTime(line.endSec)}",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            Text(line.text, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(6.dp))
                Text("Local Recordings (${recordings.size})", style = MaterialTheme.typography.titleMedium)
            }
            items(recordings, key = { it.name }) { file ->
                val isPlaying = playingFile == file.name
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(file.name, style = MaterialTheme.typography.bodyMedium)
                        val durSec = ((file.length() - 44).coerceAtLeast(0)) / 32000f
                        Text("%.1fs  •  %d KB".format(durSec, file.length() / 1024), style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { onTogglePlay(file) }) {
                                Text(if (isPlaying) "Stop" else "Play")
                            }
                            Button(onClick = { onOpenTranscript(file) }) {
                                Text("Speakers & Translate")
                            }
                        }
                    }
                }
            }
        }
    }
}
