package io.github.alexeikramm.sovereign.ui.diagnostics

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import io.github.alexeikramm.sovereign.asr.AsrLanguages
import io.github.alexeikramm.sovereign.asr.AudioFrames
import io.github.alexeikramm.sovereign.asr.LocalAsrEngine
import io.github.alexeikramm.sovereign.audio.AudioSignalStats
import io.github.alexeikramm.sovereign.audio.WavRecorder
import io.github.alexeikramm.sovereign.data.AppSettings
import io.github.alexeikramm.sovereign.theme.Spacing
import io.github.alexeikramm.sovereign.ui.components.SettingsDivider
import io.github.alexeikramm.sovereign.ui.components.SettingsGroupCard
import io.github.alexeikramm.sovereign.ui.components.SubScreenHost
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class MicSourceOption(
    val sourceId: Int,
    val label: String,
    val note: String,
) {
    VOICE_RECOGNITION(
        sourceId = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        label = "VOICE_RECOGNITION",
        note = "Current production default (Android CDD speech path)",
    ),
    MIC(
        sourceId = MediaRecorder.AudioSource.MIC,
        label = "MIC",
        note = "Standard microphone input",
    ),
    UNPROCESSED(
        sourceId = MediaRecorder.AudioSource.UNPROCESSED,
        label = "UNPROCESSED",
        note = "Raw un-DSP'd mic (when hardware supports it)",
    ),
    VOICE_COMMUNICATION(
        sourceId = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        label = "VOICE_COMMUNICATION",
        note = "VoIP / call processing path",
    ),
}

private data class MicLabTake(
    val id: Long,
    val label: String,
    val pcm16Le: ByteArray,
    val stats: AudioSignalStats,
    val transcript: String? = null,
    val decodeMs: Long? = null,
    val transcribing: Boolean = false,
)

private const val WAV_HEADER_BYTES = 44
private const val MAX_STORED_TAKES = 8

/**
 * Developer diagnostic screen for comparing Android [MediaRecorder.AudioSource] modes and
 * [NoiseSuppressor] / [AutomaticGainControl] effects by ear, objective dBFS metrics, and raw
 * Nemotron ASR output.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MicLabScreen(
    onNavigateUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val settings = remember(appContext) { AppSettings(appContext) }
    val scope = rememberCoroutineScope()

    val nsAvailable = remember { runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false) }
    val agcAvailable = remember { runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false) }

    var selectedSource by remember { mutableStateOf(MicSourceOption.VOICE_RECOGNITION) }
    var enableNs by remember { mutableStateOf(false) }
    var enableAgc by remember { mutableStateOf(false) }

    var isRecording by remember { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableDoubleStateOf(0.0) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var playingTakeId by remember { mutableStateOf<Long?>(null) }
    var nextTakeId by remember { mutableLongStateOf(1L) }
    var takes by remember { mutableStateOf<List<MicLabTake>>(emptyList()) }

    val recorder = remember { WavRecorder() }
    val labAsrEngine = remember {
        LocalAsrEngine(
            modelDirectory = settings.asrModel.directory(appContext.filesDir),
            modelSpec = settings.asrModel,
            assetManager = appContext.assets,
        )
    }
    var playbackJob by remember { mutableStateOf<Job?>(null) }

    fun stopPlayback() {
        playbackJob?.cancel()
        playbackJob = null
        playingTakeId = null
    }

    LaunchedEffect(isRecording) {
        while (isRecording) {
            elapsedSeconds = recorder.capturedSeconds
            delay(100L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopPlayback()
            runCatching { recorder.cancel() }
            runCatching { labAsrEngine.unload() }
        }
    }

    fun startTake() {
        statusError = null
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            statusError = "Microphone permission is required."
            return
        }
        stopPlayback()
        runCatching {
            recorder.start(
                audioSource = selectedSource.sourceId,
                enableNoiseSuppressor = enableNs,
                enableAutomaticGainControl = enableAgc,
            )
            elapsedSeconds = 0.0
            isRecording = true
        }.onFailure { err ->
            statusError = "Failed to start ${selectedSource.label}: ${err.message ?: err::class.java.simpleName}"
            isRecording = false
        }
    }

    fun stopTake() {
        if (!isRecording) return
        isRecording = false
        scope.launch {
            val wav = withContext(Dispatchers.IO) { recorder.stop() }
            if (wav == null || wav.size <= WAV_HEADER_BYTES) {
                statusError = "No audio captured."
                return@launch
            }
            val pcm = wav.copyOfRange(WAV_HEADER_BYTES, wav.size)
            val stats = AudioSignalStats.fromPcm16Le(pcm, WavRecorder.SAMPLE_RATE)
            val effects = buildList {
                if (enableNs && nsAvailable) add("NS")
                if (enableAgc && agcAvailable) add("AGC")
            }
            val tag = if (effects.isEmpty()) selectedSource.label else "${selectedSource.label} + ${effects.joinToString("+")}"
            val take = MicLabTake(
                id = nextTakeId++,
                label = tag,
                pcm16Le = pcm,
                stats = stats,
            )
            takes = (listOf(take) + takes).take(MAX_STORED_TAKES)
        }
    }

    fun togglePlayback(take: MicLabTake) {
        if (playingTakeId == take.id) {
            stopPlayback()
            return
        }
        stopPlayback()
        playingTakeId = take.id
        playbackJob = scope.launch {
            try {
                playPcm16Le(take.pcm16Le, WavRecorder.SAMPLE_RATE)
            } catch (e: Exception) {
                statusError = "Playback failed: ${e.message ?: e::class.java.simpleName}"
            } finally {
                if (playingTakeId == take.id) {
                    playingTakeId = null
                }
            }
        }
    }

    fun transcribeTake(take: MicLabTake) {
        if (take.transcribing) return
        statusError = null
        takes = takes.map { if (it.id == take.id) it.copy(transcribing = true) else it }
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    labAsrEngine.applyModel(settings.asrModel, appContext.filesDir)
                    val avail = labAsrEngine.load()
                    check(avail is LocalAsrEngine.Availability.Loaded) {
                        "ASR model not ready ($avail)"
                    }
                    val floats = AudioFrames.toFloat(take.pcm16Le, take.pcm16Le.size)
                    labAsrEngine.decodeSegmentTimed(floats, settings.language)
                }
            }
            result.onSuccess { res ->
                takes = takes.map {
                    if (it.id == take.id) {
                        it.copy(
                            transcript = res.text.ifBlank { "(empty transcript)" },
                            decodeMs = res.activeMs,
                            transcribing = false,
                        )
                    } else {
                        it
                    }
                }
            }.onFailure { err ->
                statusError = err.message ?: err::class.java.simpleName
                takes = takes.map { if (it.id == take.id) it.copy(transcribing = false) else it }
            }
        }
    }

    SubScreenHost(onNavigateUp = onNavigateUp, modifier = modifier) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = Spacing.screen, vertical = Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.lg),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Mic & Audio Input Lab",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Record short takes across Android AudioSource modes and hardware effects, play back the exact 16 kHz PCM sent to ASR, and compare dBFS & Nemotron output.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // --- AUDIO SOURCE ---
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(
                        text = "AUDIO SOURCE",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MicSourceOption.entries.forEach { option ->
                            FilterChip(
                                selected = selectedSource == option,
                                onClick = { if (!isRecording) selectedSource = option },
                                enabled = !isRecording,
                                label = { Text(option.label, fontSize = 12.sp) },
                            )
                        }
                    }
                    Text(
                        text = selectedSource.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // --- HARDWARE AUDIO EFFECTS ---
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(
                        text = "ANDROID AUDIO EFFECTS",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SettingsGroupCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "NoiseSuppressor",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (nsAvailable) "Available on this device" else "Not available on this hardware",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = enableNs && nsAvailable,
                                onCheckedChange = { enableNs = it },
                                enabled = nsAvailable && !isRecording,
                            )
                        }
                        SettingsDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "AutomaticGainControl",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (agcAvailable) "Available on this device" else "Not available on this hardware",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = enableAgc && agcAvailable,
                                onCheckedChange = { enableAgc = it },
                                enabled = agcAvailable && !isRecording,
                            )
                        }
                    }
                }
            }

            // --- RECORD / STOP ---
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Button(
                        onClick = { if (isRecording) stopTake() else startTake() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = CircleShape,
                        colors = if (isRecording) {
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                    ) {
                        Icon(
                            imageVector = if (isRecording) Icons.Default.Stop else Icons.Default.Mic,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isRecording) {
                                String.format(Locale.US, "Stop recording (%.1fs)", elapsedSeconds)
                            } else {
                                "Record test sample"
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    Text(
                        text = "Active ASR: ${settings.asrModel.label} · Language: ${AsrLanguages.byCode(settings.language).label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    statusError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // --- CAPTURED TAKES ---
            if (takes.isNotEmpty()) {
                item {
                    Text(
                        text = "RECORDED TAKES (SESSION ONLY)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                items(takes, key = { it.id }) { take ->
                    val isPlaying = playingTakeId == take.id
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "#${take.id} · ${take.label}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = String.format(Locale.US, "%.1fs", take.stats.durationSeconds),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }

                            // Objective dBFS & clipping metrics
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                MetricPill(
                                    text = String.format(Locale.US, "Peak %.1f dBFS", take.stats.peakDbfs),
                                )
                                MetricPill(
                                    text = String.format(Locale.US, "RMS %.1f dBFS", take.stats.rmsDbfs),
                                )
                                MetricPill(
                                    text = "Clipped ${take.stats.clippedSamples}",
                                    warn = take.stats.clippedSamples > 0,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { togglePlayback(take) },
                                    modifier = Modifier.weight(1f),
                                    shape = CircleShape,
                                ) {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (isPlaying) "Stop" else "Play")
                                }

                                OutlinedButton(
                                    onClick = { transcribeTake(take) },
                                    enabled = !take.transcribing,
                                    modifier = Modifier.weight(1f),
                                    shape = CircleShape,
                                ) {
                                    if (take.transcribing) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Default.Translate,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (take.transcribing) "Running…" else "Transcribe")
                                }
                            }

                            take.transcript?.let { text ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.GraphicEq,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(14.dp),
                                            )
                                            Text(
                                                text = "Raw ASR (${take.decodeMs ?: 0} ms)",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Text(
                                            text = text,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(Spacing.xl)) }
        }
    }
}

@Composable
private fun MetricPill(
    text: String,
    warn: Boolean = false,
) {
    Surface(
        shape = CircleShape,
        color = if (warn) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = if (warn) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

private suspend fun playPcm16Le(pcm: ByteArray, sampleRate: Int) = withContext(Dispatchers.IO) {
    val minBuf = AudioTrack.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(3200)
    val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setBufferSizeInBytes(minBuf * 2)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    try {
        track.play()
        var offset = 0
        val chunkSize = 3200
        while (offset < pcm.size && isActive) {
            val toWrite = minOf(chunkSize, pcm.size - offset)
            val written = track.write(pcm, offset, toWrite)
            if (written <= 0) break
            offset += written
        }
    } finally {
        runCatching { track.stop() }
        runCatching { track.release() }
    }
}
