package io.github.alexeikramm.sovereign.ui

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.alexeikramm.sovereign.asr.AsrModelSpec
import io.github.alexeikramm.sovereign.asr.AsrModels
import io.github.alexeikramm.sovereign.asr.LocalAsrEngine
import io.github.alexeikramm.sovereign.asr.SileroVadConfig
import io.github.alexeikramm.sovereign.audio.WavRecorder
import io.github.alexeikramm.sovereign.asr.ListenerTimings
import io.github.alexeikramm.sovereign.cleanup.CleanupEngine
import io.github.alexeikramm.sovereign.cleanup.LiteRtLmCleanupEngine
import io.github.alexeikramm.sovereign.cleanup.LiteRtLmModelSpec
import io.github.alexeikramm.sovereign.cleanup.LiteRtLmModelStore
import io.github.alexeikramm.sovereign.cleanup.LiteRtLmModels
import io.github.alexeikramm.sovereign.cleanup.LiteRtCompatibilityTester
import io.github.alexeikramm.sovereign.data.AppSettings
import io.github.alexeikramm.sovereign.data.AppThemeMode
import io.github.alexeikramm.sovereign.data.CleaningProfile
import io.github.alexeikramm.sovereign.data.CleanupMode
import io.github.alexeikramm.sovereign.data.DictationHistoryData
import io.github.alexeikramm.sovereign.data.DictationHistoryStore
import io.github.alexeikramm.sovereign.data.FinalizedUtterance
import io.github.alexeikramm.sovereign.data.FinalizedUtteranceRecorder
import io.github.alexeikramm.sovereign.data.LiteRtProcessor
import io.github.alexeikramm.sovereign.data.LiteRtContextWindow
import io.github.alexeikramm.sovereign.data.DictionaryEntry
import io.github.alexeikramm.sovereign.data.DictionaryStore
import io.github.alexeikramm.sovereign.data.AppBackup
import io.github.alexeikramm.sovereign.data.BackupManager
import io.github.alexeikramm.sovereign.data.ProfileStore
import io.github.alexeikramm.sovereign.data.RawTextColorRole
import io.github.alexeikramm.sovereign.data.UsageStatsData
import io.github.alexeikramm.sovereign.data.UsageStatsStore
import io.github.alexeikramm.sovereign.data.WordDiffCalculator
import io.github.alexeikramm.sovereign.dictation.DictationListener
import io.github.alexeikramm.sovereign.dictation.DictationSession
import io.github.alexeikramm.sovereign.dictation.DictationSessionHolder
import io.github.alexeikramm.sovereign.dictation.SessionArbiter
import io.github.alexeikramm.sovereign.ui.transcribe.FileProgressSnapshot
import io.github.alexeikramm.sovereign.ui.transcribe.FileProgressTracker
import java.io.InputStream
import java.io.OutputStream
import io.github.alexeikramm.sovereign.download.DownloadProgress
import io.github.alexeikramm.sovereign.download.DownloadRequest
import io.github.alexeikramm.sovereign.download.DownloadRunState
import io.github.alexeikramm.sovereign.download.DownloadSnapshot
import io.github.alexeikramm.sovereign.download.ModelDownloads
import io.github.alexeikramm.sovereign.download.PresetStage
import io.github.alexeikramm.sovereign.engine.DictationOutcome
import io.github.alexeikramm.sovereign.engine.Engine
import io.github.alexeikramm.sovereign.engine.EnginePreference
import io.github.alexeikramm.sovereign.engine.PipelineTimings
import io.github.alexeikramm.sovereign.engine.TierPolicy
import io.github.alexeikramm.sovereign.net.EXPECTED_CONTRACT_VERSION
import io.github.alexeikramm.sovereign.net.StackHttpException
import io.github.alexeikramm.sovereign.net.StackResponseParseException
import io.github.alexeikramm.sovereign.net.StackUnreachableException
import io.github.alexeikramm.sovereign.net.TranscribeClient
import io.github.alexeikramm.sovereign.ui.onboarding.OnboardingModelPreset
import io.github.alexeikramm.sovereign.ui.onboarding.OnboardingModelPresets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import android.accessibilityservice.AccessibilityServiceInfo
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import io.github.alexeikramm.sovereign.floating.FloatingOverlayService
import io.github.alexeikramm.sovereign.floating.VoiceAccessibilityService

/**
 * The settings/diagnostics screen. It is both:
 * - the app's settings surface — server URL, engine choice, and the model download the IME cannot
 *   do for itself (an IME has no screen and cannot request permission), and
 * - the diagnostics surface for whichever tier is selected — record, transcribe, show exactly what
 *   came back, including the parts that went wrong.
 *
 * The dictation path here uses the *same* engine choice and the same code as the panel
 * (`engine/TierPolicy.kt`, `asr/LocalAsrSession.kt`), so what this screen proves is what the
 * keyboard does. Otherwise there would be two dictation paths and only one of them verified.
 */
sealed interface DictationUiState {
    data object Idle : DictationUiState
    data class Recording(val seconds: Double, val engine: Engine) : DictationUiState
    data class Working(
        val stage: String,
        val engine: Engine,
        val progress: Float? = null,
        val details: String? = null,
        val fileProgress: FileProgressSnapshot? = null,
    ) : DictationUiState
    data class Done(
        val outcome: DictationOutcome,
        val roundTripMs: Long?,
        val rawText: String? = null,
        val diff: io.github.alexeikramm.sovereign.data.WordDiffResult? = null,
    ) : DictationUiState
    data class Failed(val code: String, val message: String) : DictationUiState
}

sealed interface ServerStatus {
    data object Unknown : ServerStatus
    data class Ready(val contractVersion: String) : ServerStatus
    data class VersionMismatch(val contractVersion: String) : ServerStatus
    data class Unreachable(val message: String) : ServerStatus
}

/** State of the on-device model. Never silent: "missing" says what to do about it. */
sealed interface ModelStatus {
    data object Missing : ModelStatus

    /**
     * A download for this model is running, queued behind another one, or waiting for Wi-Fi.
     * [progress] is null until the worker writes its first update — which is exactly what a queued
     * item looks like.
     */
    data class Downloading(
        val progress: DownloadProgress?,
        val queued: Boolean = false,
        val waitingForWifi: Boolean = false,
    ) : ModelStatus

    data object Installed : ModelStatus
    data class Failed(val message: String) : ModelStatus
}

/**
 * A timing field on the settings screen: the text as typed, and whether it currently parses to a usable
 * number. `invalid` is what lets the screen say "that is not a number of seconds" instead of silently
 * keeping the old value.
 */
data class TimingField(val text: String, val seconds: Float?, val invalid: Boolean)



class DictationViewModel(application: Application) : AndroidViewModel(application) {

    private val app: Application = application
    private val settings = AppSettings(application)
    private val dictionaryStore = DictionaryStore(application)
    /**
     * The legacy HTTP tier's recorder. That tier uploads a WAV to the separate `local-voice-stack`
     * and runs no ASR/cleanup on the phone, so it is not a pipeline and keeps its own recorder; it
     * is a separate head slated for deletion (modularization MAP head 3). The local live-mic and
     * audio-file paths no longer use it.
     */
    private val remoteRecorder = WavRecorder()
    private var ticker: Job? = null

    /**
     * The one process-wide pipeline (D-106). The local live-mic and audio-file paths both drive it,
     * exactly as the floating pill and the desktop server do; this ViewModel only adapts it to
     * `DictationUiState`. The engines, their residency and the arbiter are shared, so this screen
     * never constructs a second engine set (D-126).
     */
    private val session get() = DictationSessionHolder.shared(app)

    /** This screen's claim on the shared arbiter while it captures; null when idle. */
    private var transcribeLease: SessionArbiter.Lease? = null

    val asrCatalog: List<AsrModelSpec> = AsrModels.CATALOG

    private val _selectedAsrModel = MutableStateFlow(settings.asrModel)
    val selectedAsrModel: StateFlow<AsrModelSpec> = _selectedAsrModel.asStateFlow()

    private val modelDirectory: File
        get() = _selectedAsrModel.value.directory(app.filesDir)

    /** Cold-load time reported on the utterance that paid it (D-010 rule 2). */
    @Volatile
    private var coldLoadMs = 0L

    @Volatile
    private var paysColdLoad = false

    private val _serverUrl = MutableStateFlow(settings.serverUrl)
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _serverStatus = MutableStateFlow<ServerStatus>(ServerStatus.Unknown)
    val serverStatus: StateFlow<ServerStatus> = _serverStatus.asStateFlow()

    private val _unloadOnScreenOff = MutableStateFlow(settings.unloadOnScreenOff)
    val unloadOnScreenOff: StateFlow<Boolean> = _unloadOnScreenOff.asStateFlow()

    private val _keepScreenOnWhileRecording = MutableStateFlow(settings.keepScreenOnWhileRecording)
    val keepScreenOnWhileRecording: StateFlow<Boolean> = _keepScreenOnWhileRecording.asStateFlow()

    private val _unloadOnKeyboardClose = MutableStateFlow(settings.unloadOnKeyboardClose)
    val unloadOnKeyboardClose: StateFlow<Boolean> = _unloadOnKeyboardClose.asStateFlow()

    private val _modelIdleTimeoutMinutes = MutableStateFlow(settings.modelIdleTimeoutMinutes)
    val modelIdleTimeoutMinutes: StateFlow<Int> = _modelIdleTimeoutMinutes.asStateFlow()

    private val _enginePreference = MutableStateFlow(settings.enginePreference)
    val enginePreference: StateFlow<EnginePreference> = _enginePreference.asStateFlow()

    private val _pauseField = MutableStateFlow(field(settings.pauseSilenceSeconds))
    val pauseField: StateFlow<TimingField> = _pauseField.asStateFlow()

    private val _stopField = MutableStateFlow(field(settings.stopAfterSilenceSeconds))
    val stopField: StateFlow<TimingField> = _stopField.asStateFlow()

    private val _healingSentencesCount = MutableStateFlow(settings.healingSentencesCount)
    val healingSentencesCount: StateFlow<Int> = _healingSentencesCount.asStateFlow()

    private val _rawSeamContext = MutableStateFlow(settings.rawSeamContext)
    val rawSeamContext: StateFlow<Boolean> = _rawSeamContext.asStateFlow()

    private val _maxTurns = MutableStateFlow(settings.maxTurns)
    val maxTurns: StateFlow<Int> = _maxTurns.asStateFlow()

    /** What a timing change actually did, said out loud — notably that one of them rebuilds the model. */
    private val _timingNote = MutableStateFlow<String?>(null)
    val timingNote: StateFlow<String?> = _timingNote.asStateFlow()

    /**
     * Every download request WorkManager knows about, including finished ones. Declared before
     * [currentModelStatus] is first evaluated, because the disk check and the queue are read
     * together.
     */
    private val _downloadSnapshots = MutableStateFlow<List<DownloadSnapshot>>(emptyList())

    private val _modelStatus = MutableStateFlow<ModelStatus>(currentModelStatus())
    val modelStatus: StateFlow<ModelStatus> = _modelStatus.asStateFlow()

    /**
     * The live download for each ASR model, keyed by model id, so the Models list can say "queued"
     * or "waiting for Wi-Fi" about a model that is not the selected one.
     */
    private val _asrDownloads = MutableStateFlow<Map<String, ModelStatus.Downloading>>(emptyMap())
    val asrDownloads: StateFlow<Map<String, ModelStatus.Downloading>> = _asrDownloads.asStateFlow()

    /**
     * Result of the last explicit load check — D-010's cold-load number, obtainable without having
     * to dictate. The keyboard reports the same number in its status line when it pays it for real.
     */
    private val _loadProbe = MutableStateFlow<String?>(null)
    val loadProbe: StateFlow<String?> = _loadProbe.asStateFlow()

    private val _state = MutableStateFlow<DictationUiState>(DictationUiState.Idle)
    val state: StateFlow<DictationUiState> = _state.asStateFlow()

    private var cleanupEngine: CleanupEngine? = null

    /** Non-null while a bench step runs, and it is the step's own description. */
    private val _cleanupBusy = MutableStateFlow<String?>(null)
    val cleanupBusy: StateFlow<String?> = _cleanupBusy.asStateFlow()

    /** Cold-load evidence for the cleanup model (D-010 rule 2), or an unload/failure message. */
    private val _cleanupLoad = MutableStateFlow<String?>(null)
    val cleanupLoad: StateFlow<String?> = _cleanupLoad.asStateFlow()

    fun selectAsrModel(spec: AsrModelSpec) {
        if (spec.id == _selectedAsrModel.value.id) return
        settings.asrModelId = spec.id
        _selectedAsrModel.value = spec
        // The shared session applies the model at its next `begin`; there is no private engine to
        // re-point here (D-126).
        _modelStatus.value = currentModelStatus()
        _loadProbe.value = ""
    }

    // ------------------------------------------------------------------ LLM cleanup (LiteRT-LM)
    val litertCatalog: List<LiteRtLmModelSpec> = LiteRtLmModels.ALL

    private val _selectedLitertModel = MutableStateFlow(settings.litertModel)
    val selectedLitertModel: StateFlow<LiteRtLmModelSpec> = _selectedLitertModel.asStateFlow()

    fun selectLitertModel(spec: LiteRtLmModelSpec) {
        if (spec.id == _selectedLitertModel.value.id) return
        settings.litertModelId = spec.id
        _selectedLitertModel.value = spec
        cleanupEngine?.unload()
        cleanupEngine = null
        _cleanupLoad.value = null
        _cleanupBusy.value = null
        refreshProfiles()
    }

    private val _litertProcessor = MutableStateFlow(settings.litertProcessor)
    val litertProcessor: StateFlow<LiteRtProcessor> = _litertProcessor.asStateFlow()

    private val _litertGpuSupported = MutableStateFlow(settings.litertGpuSupported)
    val litertGpuSupported: StateFlow<Boolean> = _litertGpuSupported.asStateFlow()

    private val _litertCompatibilityNote = MutableStateFlow(settings.litertCompatibilityNote)
    val litertCompatibilityNote: StateFlow<String> = _litertCompatibilityNote.asStateFlow()

    fun setLitertProcessor(processor: LiteRtProcessor) {
        settings.litertProcessor = processor
        _litertProcessor.value = processor
        cleanupEngine?.unload()
        cleanupEngine = null
    }

    private val _litertSpeculativeDecoding = MutableStateFlow(settings.litertSpeculativeDecoding)
    val litertSpeculativeDecoding: StateFlow<Boolean> = _litertSpeculativeDecoding.asStateFlow()

    fun setLitertSpeculativeDecoding(enabled: Boolean) {
        settings.litertSpeculativeDecoding = enabled
        _litertSpeculativeDecoding.value = enabled
        cleanupEngine?.unload()
        cleanupEngine = null
    }

    private val _litertContextWindow = MutableStateFlow(LiteRtContextWindow.fromTokens(settings.litertContextTokens))
    val litertContextWindow: StateFlow<LiteRtContextWindow> = _litertContextWindow.asStateFlow()

    fun setLitertContextWindow(window: LiteRtContextWindow) {
        settings.litertContextTokens = window.tokens
        _litertContextWindow.value = window
        // The cache size is only honoured at engine construction, so a resident engine with the old
        // size has to go; the next load picks up the new window (mirrors the processor switch).
        cleanupEngine?.unload()
        cleanupEngine = null
    }

    fun probeHardwareCompatibility() {
        viewModelScope.launch {
            val result = LiteRtCompatibilityTester.probe(app, saveToSettings = true)
            _litertGpuSupported.value = result.gpuSupported
            _litertCompatibilityNote.value = result.summaryNote
        }
    }

    private val _litertInstalled = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val litertInstalled: StateFlow<Map<String, Boolean>> = _litertInstalled.asStateFlow()

    /**
     * The live download for each cleanup model, keyed by model id, mirroring [asrDownloads]. This is
     * a map rather than a single id because a second request can be queued behind the running one.
     */
    private val _litertDownloads = MutableStateFlow<Map<String, ModelStatus.Downloading>>(emptyMap())
    val litertDownloads: StateFlow<Map<String, ModelStatus.Downloading>> = _litertDownloads.asStateFlow()

    fun refreshLitertInstalled() {
        viewModelScope.launch(Dispatchers.IO) {
            val map = LiteRtLmModels.ALL.associate { it.id to LiteRtLmModelStore.isInstalled(app, it) }
            _litertInstalled.value = map
        }
    }

    /**
     * Queues [spec] for download in the same serial queue as the speech models. Like
     * [downloadModel], a request already in flight for this model is not duplicated.
     */
    fun downloadLitertModel(spec: LiteRtLmModelSpec, allowMetered: Boolean = false) {
        val request = DownloadRequest.LiteRt(spec.id)
        if (_downloadSnapshots.value.any { it.request == request && it.isActive }) return
        ModelDownloads.enqueue(app, request, allowMetered = allowMetered)
    }

    fun deleteLitertModel(spec: LiteRtLmModelSpec) {
        viewModelScope.launch {
            LiteRtLmModelStore.remove(app, spec)
            if (cleanupEngine?.isServing(settings) == true) {
                cleanupEngine?.unload()
                cleanupEngine = null
            }
            refreshLitertInstalled()
        }
    }

    // ------------------------------------------------------------------ theming
    private val _themeMode = MutableStateFlow(settings.themeMode)
    val themeMode: StateFlow<AppThemeMode> = _themeMode.asStateFlow()

    private val _themeSeedColor = MutableStateFlow(settings.themeSeedColor)
    val themeSeedColor: StateFlow<Int> = _themeSeedColor.asStateFlow()

    private val _themePaletteStyle = MutableStateFlow(settings.themePaletteStyle)
    val themePaletteStyle: StateFlow<String> = _themePaletteStyle.asStateFlow()

    private val _themeUseSystemDynamic = MutableStateFlow(settings.themeUseSystemDynamic)
    val themeUseSystemDynamic: StateFlow<Boolean> = _themeUseSystemDynamic.asStateFlow()

    private val _themeDepthMode = MutableStateFlow(settings.themeDepthMode)
    val themeDepthMode: StateFlow<Boolean> = _themeDepthMode.asStateFlow()

    private val _themeDarkBgTone = MutableStateFlow(settings.themeDarkBgTone)
    val themeDarkBgTone: StateFlow<Float> = _themeDarkBgTone.asStateFlow()

    private val _themeDarkCardTone = MutableStateFlow(settings.themeDarkCardTone)
    val themeDarkCardTone: StateFlow<Float> = _themeDarkCardTone.asStateFlow()

    private val _themeDarkBorderTone = MutableStateFlow(settings.themeDarkBorderTone)
    val themeDarkBorderTone: StateFlow<Float> = _themeDarkBorderTone.asStateFlow()

    private val _themeLightBgTone = MutableStateFlow(settings.themeLightBgTone)
    val themeLightBgTone: StateFlow<Float> = _themeLightBgTone.asStateFlow()

    private val _themeLightBorderTone = MutableStateFlow(settings.themeLightBorderTone)
    val themeLightBorderTone: StateFlow<Float> = _themeLightBorderTone.asStateFlow()

    fun setThemeMode(mode: AppThemeMode) {
        settings.themeMode = mode
        _themeMode.value = mode
    }

    fun setThemeSeedColor(color: Int) {
        val argb = color or -0x1000000
        settings.themeSeedColor = argb
        _themeSeedColor.value = argb
    }

    fun setThemePaletteStyle(style: String) {
        settings.themePaletteStyle = style
        _themePaletteStyle.value = style
    }

    fun setThemeUseSystemDynamic(useSystem: Boolean) {
        settings.themeUseSystemDynamic = useSystem
        _themeUseSystemDynamic.value = useSystem
    }

    fun setThemeDepthMode(enabled: Boolean) {
        settings.themeDepthMode = enabled
        _themeDepthMode.value = enabled
    }

    fun setThemeDarkBgTone(tone: Float) {
        settings.themeDarkBgTone = tone
        _themeDarkBgTone.value = tone
    }

    fun setThemeDarkCardTone(tone: Float) {
        settings.themeDarkCardTone = tone
        _themeDarkCardTone.value = tone
    }

    fun setThemeDarkBorderTone(tone: Float) {
        settings.themeDarkBorderTone = tone
        _themeDarkBorderTone.value = tone
    }

    fun setThemeLightBgTone(tone: Float) {
        settings.themeLightBgTone = tone
        _themeLightBgTone.value = tone
    }

    fun setThemeLightBorderTone(tone: Float) {
        settings.themeLightBorderTone = tone
        _themeLightBorderTone.value = tone
    }

    fun resetThemeTones() {
        setThemeDarkBgTone(AppSettings.DEFAULT_THEME_DARK_BG_TONE)
        setThemeDarkCardTone(AppSettings.DEFAULT_THEME_DARK_CARD_TONE)
        setThemeDarkBorderTone(AppSettings.DEFAULT_THEME_DARK_BORDER_TONE)
        setThemeLightBgTone(AppSettings.DEFAULT_THEME_LIGHT_BG_TONE)
        setThemeLightBorderTone(AppSettings.DEFAULT_THEME_LIGHT_BORDER_TONE)
    }

    // ------------------------------------------------------------------ settings

    fun onServerUrlChange(value: String) {
        _serverUrl.value = value
        settings.serverUrl = value
        _serverStatus.value = ServerStatus.Unknown
    }

    fun onUnloadOnScreenOffChange(enabled: Boolean) {
        settings.unloadOnScreenOff = enabled
        _unloadOnScreenOff.value = enabled
    }

    fun onKeepScreenOnWhileRecordingChange(enabled: Boolean) {
        settings.keepScreenOnWhileRecording = enabled
        _keepScreenOnWhileRecording.value = enabled
    }

    fun onUnloadOnKeyboardCloseChange(enabled: Boolean) {
        settings.unloadOnKeyboardClose = enabled
        _unloadOnKeyboardClose.value = enabled
    }

    fun onModelIdleTimeoutMinutesChange(minutes: Int) {
        settings.modelIdleTimeoutMinutes = minutes
        _modelIdleTimeoutMinutes.value = minutes
    }

    fun onEnginePreferenceChange(preference: EnginePreference) {
        settings.enginePreference = preference
        _enginePreference.value = preference
    }

    private fun field(seconds: Float) = TimingField(
        text = ListenerTimings.formatSeconds(seconds),
        seconds = seconds,
        invalid = false,
    )

    /**
     * A timing is applied as it is typed, but **only when the text is a usable number**: while the user is
     * on the way to `2.5` — `2`, then `2.` — the stored value must not lurch, and an unparseable entry
     * leaves the previous value in force while the field says so.
     *
     * The unit pause lives in the recogniser's own config, so changing it rebuilds the recogniser: one cold
     * load, paid on the next load, which the status line reports (D-035).
     */
    fun onPauseFieldChange(text: String) {
        val parsed = ListenerTimings.parseSeconds(text, AppSettings.MAX_TIMING_SECONDS)
        _pauseField.value = TimingField(text, parsed, parsed == null)
        if (parsed == null) return
        settings.pauseSilenceSeconds = parsed
        // Applied by the shared session at its next `begin` (the threshold lives in the recogniser's
        // own config, so it rebuilds the recogniser then). No private engine to re-point (D-035/D-126).
        _loadProbe.value = null
        _timingNote.value = String.format(Locale.US, "Sentence pause set to %.1f s", parsed)
    }

    fun onStopFieldChange(text: String) {
        val parsed = ListenerTimings.parseSeconds(text, AppSettings.MAX_TIMING_SECONDS)
        _stopField.value = TimingField(text, parsed, parsed == null)
        if (parsed == null) return
        settings.stopAfterSilenceSeconds = parsed
        _timingNote.value = if (parsed == 0f) {
            "Auto-stop disabled (manual stop only)"
        } else {
            String.format(Locale.US, "Auto-stop set to %.1f s", parsed)
        }
    }

    /**
     * Slider entry points for the Basic screen's two timing selectors. The slider owns the 0.5 s
     * step; these keep the single write path — settings, the recogniser's config and the status
     * note — in one place rather than duplicating it in the screen.
     */
    fun setPauseSilenceSeconds(seconds: Float) {
        onPauseFieldChange(ListenerTimings.formatSeconds(seconds))
    }

    fun setStopAfterSilenceSeconds(seconds: Float) {
        onStopFieldChange(ListenerTimings.formatSeconds(seconds))
    }

    fun onHealingSentencesCountChange(count: Int) {
        val clamped = count.coerceIn(0, 10)
        _healingSentencesCount.value = clamped
        settings.healingSentencesCount = clamped
    }

    fun setRawSeamContext(enabled: Boolean) {
        _rawSeamContext.value = enabled
        settings.rawSeamContext = enabled
    }

    /** 0 = no turn limit; up to 8 segments. See [AppSettings.maxTurns]. */
    fun onMaxTurnsChange(value: Int) {
        val clamped = value.coerceIn(0, 8)
        _maxTurns.value = clamped
        settings.maxTurns = clamped
    }

    fun resetTimingsToDefaults() {
        onPauseFieldChange(ListenerTimings.formatSeconds(AppSettings.DEFAULT_PAUSE_SILENCE_S))
        onStopFieldChange(ListenerTimings.formatSeconds(AppSettings.DEFAULT_STOP_AFTER_SILENCE_S))
        onHealingSentencesCountChange(AppSettings.DEFAULT_HEALING_SENTENCES_COUNT)
        setRawSeamContext(AppSettings.DEFAULT_RAW_SEAM_CONTEXT)
        onMaxTurnsChange(AppSettings.DEFAULT_MAX_TURNS)
    }

    // ------------------------------------------------------------------ Floating Dictation Pill
    private val _floatingPillEnabled = MutableStateFlow(settings.floatingPillEnabled)
    val floatingPillEnabled: StateFlow<Boolean> = _floatingPillEnabled.asStateFlow()

    private val _floatingPillOnlyWhenKeyboardOpen = MutableStateFlow(settings.floatingPillOnlyWhenKeyboardOpen)
    val floatingPillOnlyWhenKeyboardOpen: StateFlow<Boolean> = _floatingPillOnlyWhenKeyboardOpen.asStateFlow()

    private val _floatingPillAutoCommit = MutableStateFlow(settings.floatingPillAutoCommit)
    val floatingPillAutoCommit: StateFlow<Boolean> = _floatingPillAutoCommit.asStateFlow()

    private val _floatingPillEdgeAnchoring = MutableStateFlow(settings.floatingPillEdgeAnchoring)
    val floatingPillEdgeAnchoring: StateFlow<Boolean> = _floatingPillEdgeAnchoring.asStateFlow()

    private val _quickDictateOnHold = MutableStateFlow(settings.quickDictateOnHold)
    val quickDictateOnHold: StateFlow<Boolean> = _quickDictateOnHold.asStateFlow()

    private val _hapticFeedbackOnHold = MutableStateFlow(settings.hapticFeedbackOnHold)
    val hapticFeedbackOnHold: StateFlow<Boolean> = _hapticFeedbackOnHold.asStateFlow()

    private val _pillFlickFriction = MutableStateFlow(settings.pillFlickFriction)
    val pillFlickFriction: StateFlow<Float> = _pillFlickFriction.asStateFlow()

    private val _pillSnapAttenuation = MutableStateFlow(settings.pillSnapAttenuation)
    val pillSnapAttenuation: StateFlow<Float> = _pillSnapAttenuation.asStateFlow()

    private val _pillSnapStiffness = MutableStateFlow(settings.pillSnapStiffness)
    val pillSnapStiffness: StateFlow<Float> = _pillSnapStiffness.asStateFlow()

    private val _pillSnapDamping = MutableStateFlow(settings.pillSnapDamping)
    val pillSnapDamping: StateFlow<Float> = _pillSnapDamping.asStateFlow()

    private val _streamingPreviewEnabled = MutableStateFlow(settings.streamingPreviewEnabled)
    val streamingPreviewEnabled: StateFlow<Boolean> = _streamingPreviewEnabled.asStateFlow()

    private val _streamingPreviewColorRole = MutableStateFlow(settings.streamingPreviewColorRole)
    val streamingPreviewColorRole: StateFlow<RawTextColorRole> = _streamingPreviewColorRole.asStateFlow()

    private val _streamingPreviewOpacity = MutableStateFlow(settings.streamingPreviewOpacity)
    val streamingPreviewOpacity: StateFlow<Float> = _streamingPreviewOpacity.asStateFlow()

    private val _isOverlayPermissionGranted = MutableStateFlow(Settings.canDrawOverlays(app))
    val isOverlayPermissionGranted: StateFlow<Boolean> = _isOverlayPermissionGranted.asStateFlow()

    private val _isAccessibilityPermissionGranted = MutableStateFlow(checkAccessibilityPermission())
    val isAccessibilityPermissionGranted: StateFlow<Boolean> = _isAccessibilityPermissionGranted.asStateFlow()

    fun refreshFloatingPillPermissions() {
        _isOverlayPermissionGranted.value = Settings.canDrawOverlays(app)
        _isAccessibilityPermissionGranted.value = checkAccessibilityPermission()
    }

    private fun checkAccessibilityPermission(): Boolean {
        return VoiceAccessibilityService.isRunning() || runCatching {
            val am = app.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
            val services = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            services.any { it.resolveInfo.serviceInfo.packageName == app.packageName }
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------------
    // Home dashboard state: permission health, usage stats, profile switcher.
    // ------------------------------------------------------------------------

    private val profileStore = ProfileStore(application)
    private val usageStatsStore = UsageStatsStore(application)

    private val _isMicPermissionGranted = MutableStateFlow(hasMicPermission())
    val isMicPermissionGranted: StateFlow<Boolean> = _isMicPermissionGranted.asStateFlow()

    private val _profiles = MutableStateFlow(profileStore.allProfiles(settings.litertModelId))
    val profiles: StateFlow<List<CleaningProfile>> = _profiles.asStateFlow()

    private val _activeProfileId = MutableStateFlow(profileStore.activeProfile(settings.litertModelId).id)
    val activeProfileId: StateFlow<String> = _activeProfileId.asStateFlow()

    private val _usageStats = MutableStateFlow(usageStatsStore.load())
    val usageStats: StateFlow<UsageStatsData> = _usageStats.asStateFlow()

    private val dictationHistoryStore = DictationHistoryStore(application)
    private val _dictationHistory = MutableStateFlow(dictationHistoryStore.load())
    val dictationHistory: StateFlow<DictationHistoryData> = _dictationHistory.asStateFlow()

    private val _historyEnabled = MutableStateFlow(settings.historyEnabled)
    val historyEnabled: StateFlow<Boolean> = _historyEnabled.asStateFlow()

    private val _cleanupEnabled = MutableStateFlow(settings.cleanupEnabled)
    val cleanupEnabled: StateFlow<Boolean> = _cleanupEnabled.asStateFlow()

    private val _cleanupMode = MutableStateFlow(settings.cleanupMode)
    val cleanupMode: StateFlow<CleanupMode> = _cleanupMode.asStateFlow()

    private val _language = MutableStateFlow(
        io.github.alexeikramm.sovereign.asr.AsrLanguages.normalizeForStream(settings.language),
    )
    val language: StateFlow<String> = _language.asStateFlow()

    fun activeProfileRules(): String = profileStore.activeProfile(settings.litertModelId).rules

    fun setLanguage(code: String) {
        val resolved = io.github.alexeikramm.sovereign.asr.AsrLanguages.normalizeForStream(code)
        settings.language = resolved
        _language.value = resolved
    }

    fun refreshLanguage() {
        _language.value = io.github.alexeikramm.sovereign.asr.AsrLanguages.normalizeForStream(settings.language)
    }

    fun toggleCleanupEnabled() {
        val updated = !settings.cleanupEnabled
        settings.cleanupEnabled = updated
        _cleanupEnabled.value = updated
    }

    fun setCleanupEnabled(enabled: Boolean) {
        settings.cleanupEnabled = enabled
        _cleanupEnabled.value = enabled
    }

    fun setCleanupMode(mode: CleanupMode) {
        settings.cleanupMode = mode
        _cleanupMode.value = mode
    }

    /** The shared dictionary, exposed reactively so Profiles and the pill never disagree. */
    private val _dictionaryEntries = MutableStateFlow(dictionaryStore.getEntries())
    val dictionaryEntries: StateFlow<List<DictionaryEntry>> = _dictionaryEntries.asStateFlow()

    /**
     * Re-reads everything the dashboard shows. Called when Home resumes, because
     * dictation happens in other components (the pill overlay, the IME) whose
     * writes this ViewModel never sees directly.
     */
    fun refreshDashboard() {
        refreshFloatingPillPermissions()
        _isMicPermissionGranted.value = hasMicPermission()
        _modelStatus.value = currentModelStatus()
        refreshProfiles()
        refreshUsageStats()
        refreshInstalledPresets()
        refreshDictionary()
        refreshHistory()
        _cleanupEnabled.value = settings.cleanupEnabled
        _cleanupMode.value = settings.cleanupMode
        refreshLanguage()
    }

    fun refreshHistory() {
        _dictationHistory.value = dictationHistoryStore.load()
        _historyEnabled.value = settings.historyEnabled
    }

    fun setHistoryEnabled(enabled: Boolean) {
        settings.historyEnabled = enabled
        _historyEnabled.value = enabled
    }

    fun deleteHistoryRecord(id: String) {
        dictationHistoryStore.delete(id)
        refreshHistory()
    }

    fun clearHistory() {
        dictationHistoryStore.clear()
        refreshHistory()
    }

    fun refreshProfiles() {
        val modelId = settings.litertModelId
        _profiles.value = profileStore.allProfiles(modelId)
        _activeProfileId.value = profileStore.activeProfile(modelId).id
    }

    fun setActiveProfile(id: String) {
        profileStore.setActiveProfile(id)
        refreshProfiles()
    }

    /** Saves a custom profile (created or edited) and re-reads the list. */
    fun saveCustomProfile(profile: CleaningProfile) {
        profileStore.saveCustomProfile(profile)
        refreshProfiles()
    }

    /** Deletes a custom profile. The store falls back to the built-in when it was active. */
    fun deleteCustomProfile(id: String) {
        profileStore.deleteCustomProfile(id)
        refreshProfiles()
    }

    fun refreshDictionary() {
        _dictionaryEntries.value = dictionaryStore.getEntries()
    }

    /** Adds `incorrect -> correct`, or a bare "always spell" term when `incorrect` is blank. */
    fun addDictionaryCorrection(correct: String, incorrect: String? = null) {
        val heard = incorrect?.trim()?.takeIf { it.isNotBlank() }
        dictionaryStore.addCorrection(correct, listOfNotNull(heard))
        refreshDictionary()
    }

    fun removeDictionaryEntry(correct: String) {
        dictionaryStore.removeEntry(correct)
        refreshDictionary()
    }

    fun removeDictionaryCorrection(correct: String, incorrect: String) {
        dictionaryStore.removeCorrection(correct, incorrect)
        refreshDictionary()
    }

    // ------------------------------------------------------------------------
    // Backup & Restore: single-file JSON configuration round-trip (Step S08)
    // ------------------------------------------------------------------------

    private fun getAppVersionName(): String = try {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
    } catch (_: Exception) {
        "dev"
    }

    fun exportBackup(outputStream: OutputStream): Result<Unit> = runCatching {
        val backup = BackupManager.createBackup(
            dictionaryEntries = dictionaryStore.getEntries(),
            profileData = profileStore.load(),
            settings = settings,
            appVersion = getAppVersionName(),
        )
        BackupManager.exportToStream(outputStream, backup)
    }

    fun inspectBackup(inputStream: InputStream): Result<AppBackup> {
        return BackupManager.importFromStream(inputStream)
    }

    fun restoreBackup(backup: AppBackup): Result<Unit> = runCatching {
        BackupManager.restore(
            backup = backup,
            dictionaryStore = dictionaryStore,
            profileStore = profileStore,
            settings = settings,
        )
        refreshAllAfterRestore()
    }

    fun refreshAllAfterRestore() {
        refreshDictionary()
        refreshProfiles()
        refreshHistory()
        _themeMode.value = settings.themeMode
        _themeSeedColor.value = settings.themeSeedColor
        _themePaletteStyle.value = settings.themePaletteStyle
        _themeUseSystemDynamic.value = settings.themeUseSystemDynamic
        _themeDepthMode.value = settings.themeDepthMode
        _themeDarkBgTone.value = settings.themeDarkBgTone
        _themeDarkCardTone.value = settings.themeDarkCardTone
        _themeDarkBorderTone.value = settings.themeDarkBorderTone
        _themeLightBgTone.value = settings.themeLightBgTone
        _themeLightBorderTone.value = settings.themeLightBorderTone
        _pauseField.value = field(settings.pauseSilenceSeconds)
        _stopField.value = field(settings.stopAfterSilenceSeconds)
        _healingSentencesCount.value = settings.healingSentencesCount
        _rawSeamContext.value = settings.rawSeamContext
        _maxTurns.value = settings.maxTurns
        _floatingPillEnabled.value = settings.floatingPillEnabled
        _floatingPillOnlyWhenKeyboardOpen.value = settings.floatingPillOnlyWhenKeyboardOpen
        _floatingPillAutoCommit.value = settings.floatingPillAutoCommit
        _floatingPillEdgeAnchoring.value = settings.floatingPillEdgeAnchoring
        _quickDictateOnHold.value = settings.quickDictateOnHold
        _hapticFeedbackOnHold.value = settings.hapticFeedbackOnHold
        _pillFlickFriction.value = settings.pillFlickFriction
        _pillSnapAttenuation.value = settings.pillSnapAttenuation
        _pillSnapStiffness.value = settings.pillSnapStiffness
        _pillSnapDamping.value = settings.pillSnapDamping
        _streamingPreviewEnabled.value = settings.streamingPreviewEnabled
        _streamingPreviewColorRole.value = settings.streamingPreviewColorRole
        _streamingPreviewOpacity.value = settings.streamingPreviewOpacity
        _enginePreference.value = settings.enginePreference
        _serverUrl.value = settings.serverUrl
        _litertProcessor.value = settings.litertProcessor
        _litertSpeculativeDecoding.value = settings.litertSpeculativeDecoding
        _litertContextWindow.value = LiteRtContextWindow.fromTokens(settings.litertContextTokens)
        _selectedAsrModel.value = settings.asrModel
        _selectedLitertModel.value = settings.litertModel
        _unloadOnScreenOff.value = settings.unloadOnScreenOff
        _keepScreenOnWhileRecording.value = settings.keepScreenOnWhileRecording
        _unloadOnKeyboardClose.value = settings.unloadOnKeyboardClose
        _modelIdleTimeoutMinutes.value = settings.modelIdleTimeoutMinutes
        _cleanupEnabled.value = settings.cleanupEnabled
        refreshLanguage()
    }

    fun refreshUsageStats() {
        _usageStats.value = usageStatsStore.load()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------------
    // Onboarding wizard: the first-launch flag and the recommended-model download.
    // ------------------------------------------------------------------------

    /**
     * Whether first launch should show the wizard. It is skipped when all three permissions are
     * already granted, so an install that was set up outside the wizard (or an app update on a
     * permissioned device) goes straight to Home.
     *
     * Deliberately a one-shot question, not a live flow: once the wizard is on screen it must not
     * disappear the moment the last permission is granted, because the models step is still ahead.
     */
    fun shouldShowOnboarding(): Boolean =
        !settings.onboardingCompleted &&
            !(hasMicPermission() && Settings.canDrawOverlays(app) && checkAccessibilityPermission())

    /** Finishes the wizard for good. The flag is never cleared, so it shows only once. */
    fun completeOnboarding() {
        settings.onboardingCompleted = true
    }

    /** How the wizard's "download the recommended models" step is getting on. */
    sealed interface OnboardingDownload {
        /** Which half of the preset is being fetched. */
        enum class Stage(val label: String) {
            ASR(PresetStage.SPEECH),
            CLEANUP(PresetStage.CLEANUP),
            ;

            companion object {
                /** Maps the worker's stage label back to the wizard's step, defaulting to the first. */
                fun fromLabel(label: String?): Stage = entries.firstOrNull { it.label == label } ?: ASR
            }
        }

        data object Idle : OnboardingDownload

        data class Running(
            val presetId: String,
            val stage: Stage,
            val overall: Float,
            val waitingForWifi: Boolean = false,
        ) : OnboardingDownload

        data class Ready(val presetId: String) : OnboardingDownload
        data class Failed(val presetId: String, val message: String) : OnboardingDownload
    }

    private val _onboardingDownload = MutableStateFlow<OnboardingDownload>(OnboardingDownload.Idle)
    val onboardingDownload: StateFlow<OnboardingDownload> = _onboardingDownload.asStateFlow()

    /** Presets whose speech **and** cleanup models are both fully on disk. */
    private val _installedPresetIds = MutableStateFlow(installedPresetIds())
    val installedPresetIds: StateFlow<Set<String>> = _installedPresetIds.asStateFlow()

    private fun installedPresetIds(): Set<String> =
        OnboardingModelPresets.ALL
            .filter { preset ->
                preset.asrModel.isInstalled(preset.asrModel.directory(app.filesDir)) &&
                    (preset.llmModel == null || LiteRtLmModelStore.isInstalled(app, preset.llmModel))
            }
            .map { it.id }
            .toSet()

    fun refreshInstalledPresets() {
        _installedPresetIds.value = installedPresetIds()
    }

    /**
     * Applies a preset's models to active settings: selects the ASR model, configures the LLM
     * cleanup model if present, and sets cleanupEnabled accordingly.
     */
    fun applyPreset(preset: OnboardingModelPreset) {
        selectAsrModel(preset.asrModel)
        if (preset.llmModel != null) {
            selectLitertModel(preset.llmModel)
            settings.cleanupEnabled = true
        } else {
            settings.cleanupEnabled = false
        }
    }

    /**
     * Queues a preset for download. If the preset includes an LLM cleanup model, both models are
     * fetched sequentially; otherwise only the speech model is queued. Both the models and
     * cleanup settings become the active selection as soon as the request is accepted.
     */
    fun startOnboardingDownload(preset: OnboardingModelPreset) {
        val request = DownloadRequest.Preset(preset.id)
        if (_downloadSnapshots.value.any { it.request == request && it.isActive }) return
        applyPreset(preset)
        ModelDownloads.enqueue(app, request)
    }

    /**
     * Stops the running download and everything queued behind it, the wizard's preset included.
     * The `.part` files are kept, so a later attempt resumes rather than restarts.
     */
    fun cancelOnboardingDownload() {
        ModelDownloads.cancelAll(app)
    }

    fun setFloatingPillEnabled(enabled: Boolean) {
        settings.floatingPillEnabled = enabled
        _floatingPillEnabled.value = enabled
        if (enabled) {
            if (Settings.canDrawOverlays(app)) {
                FloatingOverlayService.start(app)
            }
        } else {
            FloatingOverlayService.stop(app)
        }
    }

    fun setFloatingPillOnlyWhenKeyboardOpen(enabled: Boolean) {
        settings.floatingPillOnlyWhenKeyboardOpen = enabled
        _floatingPillOnlyWhenKeyboardOpen.value = enabled
        FloatingOverlayService.updateVisibility(app, isKeyboardOpen = false, hasEditableFocus = false)
    }

    fun setFloatingPillAutoCommit(enabled: Boolean) {
        settings.floatingPillAutoCommit = enabled
        _floatingPillAutoCommit.value = enabled
    }

    fun setFloatingPillEdgeAnchoring(enabled: Boolean) {
        settings.floatingPillEdgeAnchoring = enabled
        _floatingPillEdgeAnchoring.value = enabled
    }

    /**
     * The pill reads this at gesture time, so turning it off takes effect on the next press without
     * restarting the overlay.
     */
    fun setQuickDictateOnHold(enabled: Boolean) {
        settings.quickDictateOnHold = enabled
        _quickDictateOnHold.value = enabled
    }

    fun setHapticFeedbackOnHold(enabled: Boolean) {
        settings.hapticFeedbackOnHold = enabled
        _hapticFeedbackOnHold.value = enabled
    }

    /**
     * The pill's flick friction. Written straight through to settings; the overlay service reads it
     * per flick, so the change is felt on the next flick without restarting anything.
     */
    fun setPillFlickFriction(friction: Float) {
        val clamped = friction.coerceIn(
            AppSettings.MIN_PILL_FLICK_FRICTION,
            AppSettings.MAX_PILL_FLICK_FRICTION,
        )
        settings.pillFlickFriction = clamped
        _pillFlickFriction.value = clamped
    }

    fun setPillSnapAttenuation(attenuation: Float) {
        val clamped = attenuation.coerceIn(
            AppSettings.MIN_PILL_SNAP_ATTENUATION,
            AppSettings.MAX_PILL_SNAP_ATTENUATION,
        )
        settings.pillSnapAttenuation = clamped
        _pillSnapAttenuation.value = clamped
    }

    fun setStreamingPreviewEnabled(enabled: Boolean) {
        settings.streamingPreviewEnabled = enabled
        _streamingPreviewEnabled.value = enabled
    }

    fun setStreamingPreviewColorRole(role: RawTextColorRole) {
        settings.streamingPreviewColorRole = role
        _streamingPreviewColorRole.value = role
    }

    fun setStreamingPreviewOpacity(opacity: Float) {
        val clamped = opacity.coerceIn(
            AppSettings.MIN_STREAMING_PREVIEW_OPACITY,
            AppSettings.MAX_STREAMING_PREVIEW_OPACITY,
        )
        settings.streamingPreviewOpacity = clamped
        _streamingPreviewOpacity.value = clamped
    }

    fun setPillSnapStiffness(stiffness: Float) {
        val clamped = stiffness.coerceIn(
            AppSettings.MIN_PILL_SNAP_STIFFNESS,
            AppSettings.MAX_PILL_SNAP_STIFFNESS,
        )
        settings.pillSnapStiffness = clamped
        _pillSnapStiffness.value = clamped
    }

    fun setPillSnapDamping(damping: Float) {
        val clamped = damping.coerceIn(
            AppSettings.MIN_PILL_SNAP_DAMPING,
            AppSettings.MAX_PILL_SNAP_DAMPING,
        )
        settings.pillSnapDamping = clamped
        _pillSnapDamping.value = clamped
    }

    fun checkServer() {
        val url = _serverUrl.value
        if (url.isBlank()) {
            _serverStatus.value = ServerStatus.Unreachable("No server URL set yet.")
            return
        }
        viewModelScope.launch {
            _serverStatus.value = ServerStatus.Unknown
            try {
                val meta = client().meta()
                _serverStatus.value = if (meta.contractVersion == EXPECTED_CONTRACT_VERSION) {
                    ServerStatus.Ready(meta.contractVersion)
                } else {
                    // The contract is pinned: a different version refuses the remote tier rather
                    // than guessing at field meanings.
                    ServerStatus.VersionMismatch(meta.contractVersion)
                }
            } catch (t: Throwable) {
                _serverStatus.value = ServerStatus.Unreachable(t.message ?: t::class.java.simpleName)
            }
        }
    }

    // ------------------------------------------------------------------ model download

    /**
     * Combines what is on disk with what is queued: a background download that finished while the
     * app was closed shows as installed here, because the disk is the source of truth for
     * "installed", not a job object that died with the process.
     */
    private fun currentModelStatus(): ModelStatus = modelStatusFor(
        installed = _selectedAsrModel.value.isInstalled(modelDirectory),
        modelId = _selectedAsrModel.value.id,
        snapshots = _downloadSnapshots.value,
    )

    /**
     * Queues [spec] for download. All requests join one serial queue, so tapping Download on a
     * second model does not start a parallel transfer — it runs when the first finishes, and the
     * Models list shows it as queued.
     */
    fun downloadModel(spec: AsrModelSpec = _selectedAsrModel.value, allowMetered: Boolean = false) {
        val request = DownloadRequest.Asr(spec.id)
        if (_downloadSnapshots.value.any { it.request == request && it.isActive }) return
        ModelDownloads.enqueue(app, request, allowMetered = allowMetered)
    }

    /** Stops the running download and everything queued behind it. The `.part` files are kept. */
    fun cancelModelDownload() {
        ModelDownloads.cancelAll(app)
    }

    /** Lifts the Wi-Fi-only constraint so a download waiting for a network can use mobile data. */
    fun allowDownloadOverMobileData() {
        viewModelScope.launch { ModelDownloads.allowMetered(app) }
    }

    private fun observeModelDownloads() {
        viewModelScope.launch {
            ModelDownloads.observe(app).collect { snapshots ->
                _downloadSnapshots.value = snapshots
                _modelStatus.value = currentModelStatus()
                _asrDownloads.value = asrDownloadStates(snapshots)
                // A cleanup model that finished — or was cancelled — while this screen was open must
                // flip from "Not downloaded" to "Active", and "installed" is a disk fact Compose
                // cannot observe, so re-read it when an active request leaves the queue.
                val previous = _litertDownloads.value.keys
                val now = litertDownloadStates(snapshots)
                _litertDownloads.value = now
                if (previous.any { it !in now.keys }) refreshLitertInstalled()

                // The wizard's step is a view of the same queue, not a second state holder: a job
                // that survives process death is rejoined here, and "installed" is re-read when the
                // preset stops running so the Ready badge appears without a relaunch.
                val previousPreset = (_onboardingDownload.value as? OnboardingDownload.Running)?.presetId
                val nextOnboarding = onboardingDownloadFor(snapshots)
                _onboardingDownload.value = nextOnboarding
                val presetStopped = previousPreset != null &&
                    (nextOnboarding !is OnboardingDownload.Running ||
                        nextOnboarding.presetId != previousPreset)
                if (presetStopped) {
                    refreshInstalledPresets()
                    refreshLitertInstalled()
                }
            }
        }
    }

    /**
     * Loads the recogniser once and reports how long it took. This is the same code path the first
     * dictation takes, so a green result here means the model loads, not merely that it downloaded.
     * Served by the one shared engine (D-126).
     */
    fun probeLocalEngine() {
        val spec = _selectedAsrModel.value
        val dir = spec.directory(app.filesDir)
        if (!spec.isInstalled(dir)) {
            _loadProbe.value = "not installed — nothing to load"
            return
        }
        _loadProbe.value = "loading…"
        viewModelScope.launch {
            val (availability, loadTime) = session.probeAsrLoad()
            _loadProbe.value = when (availability) {
                LocalAsrEngine.Availability.Loaded -> "Verified in ${loadTime} ms (unloaded)"
                LocalAsrEngine.Availability.NotInstalled -> "not downloaded"
                LocalAsrEngine.Availability.NotLoaded -> "not loaded"
                is LocalAsrEngine.Availability.Unavailable -> "Verification failed: ${availability.reason}"
            }
        }
    }

    /**
     * Frees model storage and unloads resident instances.
     */
    fun deleteModel(spec: AsrModelSpec = _selectedAsrModel.value) {
        viewModelScope.launch {
            if (spec.id == _selectedAsrModel.value.id) {
                session.unloadAsr()
            }
            withContext(Dispatchers.IO) {
                spec.directory(app.filesDir).deleteRecursively()
            }
            _modelStatus.value = currentModelStatus()
            _loadProbe.value = ""
        }
    }

    // ------------------------------------------------------------------ cleanup model (D-030)

    // ------------------------------------------------------------------ cleanup test bench

    /**
     * One engine per model, reused across bench runs, so the cold load is paid once.
     */
    private fun engine(): CleanupEngine {
        cleanupEngine?.let { existing ->
            if (existing.isServing(settings)) return existing
            existing.unload()
        }
        return LiteRtLmCleanupEngine(
            context = app,
            modelSpec = settings.litertModel,
            processor = settings.litertProcessor,
            speculativeDecoding = settings.litertSpeculativeDecoding,
            vocabulary = dictionaryStore::getEntries,
            contextWindowTokens = settings.litertContextTokens,
        ).also { cleanupEngine = it }
    }

    fun loadCleanupModel() {
        if (_cleanupBusy.value != null) return
        val effectiveProcName = if (!settings.litertModel.supportsGpu) "CPU" else settings.litertProcessor.name
        val currentLabel = "${settings.litertModel.label} (LiteRT-LM $effectiveProcName)"
        viewModelScope.launch {
            _cleanupBusy.value = "loading $currentLabel…"
            val engine = engine()
            val res = engine.load()
            _cleanupLoad.value = res.fold(
                onSuccess = { "Verified in ${engine.lastLoadMs} ms (unloaded)" },
                onFailure = { "Verification failed: ${it.message}" },
            )
            // Immediately unload to ensure GPU memory is not held resident
            engine.unload()
            cleanupEngine = null
            System.gc()
            _cleanupBusy.value = null
        }
    }

    // ------------------------------------------------------------------ dictation

    fun startRecording() {
        val choice = TierPolicy.choose(settings.enginePreference, session.asrAvailability())
        coldLoadMs = 0L
        if (choice.engine == Engine.LOCAL) {
            startLocalRecording()
        } else {
            startRemoteRecording()
        }
    }

    /**
     * Claim the shared arbiter, then run the one shared session for a live mic capture — the same
     * begin/open/record/finish sequence the pill runs (D-106/D-126). A refusal (the pill or a
     * desktop is already capturing) is surfaced, never silent.
     */
    private fun startLocalRecording() {
        val s = session
        when (val result = s.arbiter.acquire(SessionArbiter.Owner.TRANSCRIBE)) {
            is SessionArbiter.Result.Refused -> {
                _state.value = DictationUiState.Failed("busy", result.holder.busyReason())
                return
            }
            is SessionArbiter.Result.Granted -> transcribeLease = result.lease
        }

        // Queued before the model loads, so the first utterance is not silently truncated.
        paysColdLoad = s.asrAvailability() != LocalAsrEngine.Availability.Loaded
        s.begin(fresh = true, cleanupEnabled = settings.cleanupEnabled)
        s.beginSession()

        runCatching { s.startRecording() }
            .onSuccess {
                _state.value = DictationUiState.Recording(0.0, Engine.LOCAL)
                ticker = viewModelScope.launch {
                    while (isActive) {
                        delay(TICK_MS)
                        if (s.capturedSeconds >= 600.0) {
                            stopAndTranscribe()
                            return@launch
                        }
                        _state.value = DictationUiState.Recording(s.capturedSeconds, Engine.LOCAL)
                    }
                }
                viewModelScope.launch {
                    val availability = s.open(settings.language)
                    if (availability !is LocalAsrEngine.Availability.Loaded) {
                        val reason = (availability as? LocalAsrEngine.Availability.Unavailable)?.reason
                            ?: "model not installed"
                        s.abort()
                        ticker?.cancel()
                        releaseArbiter()
                        _state.value = DictationUiState.Failed("local_engine", reason)
                    } else if (paysColdLoad) {
                        coldLoadMs = s.lastAsrLoadMillis
                    }
                }
            }
            .onFailure {
                s.abort()
                releaseArbiter()
                _state.value = DictationUiState.Failed("audio_init", it.message ?: "AudioRecord failed to start")
            }
    }

    /**
     * The legacy HTTP tier: record a WAV and upload it. It runs no phone engine, so it keeps its own
     * recorder and does not claim the shared arbiter. Slated for deletion (modularization MAP head 3).
     */
    private fun startRemoteRecording() {
        remoteRecorder.frameSink = null
        runCatching { remoteRecorder.start() }
            .onSuccess {
                _state.value = DictationUiState.Recording(0.0, Engine.REMOTE)
                ticker = viewModelScope.launch {
                    while (isActive) {
                        delay(TICK_MS)
                        if (remoteRecorder.capturedSeconds >= 600.0) {
                            stopAndTranscribe()
                            return@launch
                        }
                        _state.value = DictationUiState.Recording(remoteRecorder.capturedSeconds, Engine.REMOTE)
                    }
                }
            }
            .onFailure {
                _state.value = DictationUiState.Failed("audio_init", it.message ?: "AudioRecord failed to start")
            }
    }

    fun stopAndTranscribe() {
        ticker?.cancel()
        ticker = null

        // The recording state carries the engine the capture actually started on, so a settings
        // change mid-capture cannot reroute a half-recorded utterance (D-126).
        val engine = (_state.value as? DictationUiState.Recording)?.engine ?: Engine.LOCAL
        val audioSeconds =
            if (engine == Engine.LOCAL) session.capturedSeconds else remoteRecorder.capturedSeconds

        when (engine) {
            Engine.LOCAL -> transcribeLocally("on-device", audioSeconds)
            Engine.REMOTE -> transcribeOnServer(audioSeconds)
        }
    }

    /**
     * Finalise the shared session and record the utterance. The text, the raw/cleaned split and the
     * ASR/LLM compute totals all come from the one pipeline, so they cannot drift from the pill or
     * the desktop server (D-126).
     */
    private fun transcribeLocally(note: String, audioSeconds: Double) {
        _state.value = DictationUiState.Working("Transcribing on device…", Engine.LOCAL)
        viewModelScope.launch {
            val s = session
            val stoppedAt = SystemClock.elapsedRealtime()
            val delivered = s.finish()
            val rawText = s.rawText
            val asrMs = s.totalActiveAsrMs.takeIf { it > 0L } ?: (SystemClock.elapsedRealtime() - stoppedAt)
            val llmMs = s.totalActiveLlmMs
            val cleanupEngaged = s.isCleanupEngaged
            val droppedFrames = s.droppedFrames
            releaseArbiter()
            s.onCaptureFinished()

            if (delivered.isBlank() && rawText.isBlank()) {
                _state.value = DictationUiState.Done(
                    outcome = DictationOutcome(
                        text = "(no speech recognized)",
                        engine = Engine.LOCAL,
                        note = "No speech detected",
                        audioSeconds = audioSeconds,
                        elapsedMs = asrMs,
                        timings = PipelineTimings(asrActiveMs = asrMs, wallClockMs = asrMs),
                    ),
                    roundTripMs = null,
                    rawText = "",
                    diff = null,
                )
                return@launch
            }

            val text = delivered.ifBlank { rawText }
            val diff = if (cleanupEngaged) {
                WordDiffCalculator.calculate(rawText = rawText, cleanedText = text)
            } else {
                WordDiffCalculator.verbatim(rawText)
            }
            val llmModelLabel = if (cleanupEngaged) settings.litertModel.label else null

            val totalElapsedMs = SystemClock.elapsedRealtime() - stoppedAt
            val activeComputeMs = asrMs + llmMs
            val timings = PipelineTimings(
                asrActiveMs = asrMs,
                llmActiveMs = llmMs,
                wallClockMs = totalElapsedMs,
            )

            // One recorder for both outputs, so the numbers cannot drift from the pill or the server.
            val recorded = FinalizedUtteranceRecorder.record(
                historyStore = dictationHistoryStore,
                usageStatsStore = usageStatsStore,
                historyEnabled = settings.historyEnabled,
                capacity = settings.historyCapacity,
                utterance = FinalizedUtterance(
                    rawText = rawText,
                    cleanedText = text,
                    durationSeconds = audioSeconds,
                    engine = Engine.LOCAL.label,
                    asrModel = settings.asrModel.label,
                    llmModel = llmModelLabel,
                    cleanedByLlm = cleanupEngaged,
                    insertedSuccessfully = false,
                    asrMs = timings.asrActiveMs,
                    llmMs = timings.llmActiveMs,
                    wallClockMs = activeComputeMs,
                    latencyMs = totalElapsedMs,
                ),
            )
            if (recorded != null) refreshHistory()

            _state.value = DictationUiState.Done(
                outcome = DictationOutcome(
                    text = text,
                    engine = Engine.LOCAL,
                    note = buildString {
                        append(note)
                        if (coldLoadMs > 0L) append(" · cold model load $coldLoadMs ms")
                        if (droppedFrames > 0) {
                            append(" · $droppedFrames frame(s) dropped")
                        }
                        if (cleanupEngaged && llmModelLabel != null) {
                            append(" · LLM: $llmModelLabel ($llmMs ms)")
                        }
                        if (timings.asrActiveMs > 0L) {
                            append(" · ASR: %,d ms".format(Locale.US, timings.asrActiveMs))
                        }
                    },
                    audioSeconds = audioSeconds,
                    elapsedMs = totalElapsedMs,
                    timings = timings,
                ),
                roundTripMs = null,
                rawText = rawText,
                diff = diff,
            )
        }
    }

    private fun transcribeOnServer(audioSeconds: Double) {
        _state.value = DictationUiState.Working("Uploading %.1f s of audio, cleaned on the PC…".format(audioSeconds), Engine.REMOTE)
        viewModelScope.launch {
            val wav = remoteRecorder.stop()
            if (wav == null) {
                _state.value = DictationUiState.Failed("empty_recording", "No audio was captured — nothing was sent.")
                return@launch
            }
            try {
                // Same settings the dictation panel uses, so both surfaces send the same thing.
                val (response, roundTripMs) = client().transcribe(
                    wav = wav,
                    cleanup = settings.cleanupRequestValue,
                    language = settings.language,
                )

                val recorded = FinalizedUtteranceRecorder.record(
                    historyStore = dictationHistoryStore,
                    usageStatsStore = usageStatsStore,
                    historyEnabled = settings.historyEnabled,
                    capacity = settings.historyCapacity,
                    utterance = FinalizedUtterance(
                        rawText = response.text,
                        cleanedText = response.text,
                        durationSeconds = audioSeconds,
                        engine = Engine.REMOTE.label,
                        asrModel = "Server",
                        remoteCorrections = response.corrections.size,
                        insertedSuccessfully = false,
                    ),
                )
                if (recorded != null) refreshHistory()

                _state.value = DictationUiState.Done(
                    DictationOutcome(
                        text = response.text,
                        engine = Engine.REMOTE,
                        note = "server",
                        audioSeconds = audioSeconds,
                        elapsedMs = roundTripMs,
                        response = response,
                    ),
                    roundTripMs = roundTripMs,
                )
            } catch (e: StackHttpException) {
                _state.value = DictationUiState.Failed(e.code, "${e.message} (HTTP ${e.status})")
            } catch (e: StackUnreachableException) {
                _state.value = DictationUiState.Failed("unreachable", e.message ?: "Server unreachable")
            } catch (e: StackResponseParseException) {
                // Show the payload: a parse failure is diagnosed from the body, not the exception.
                _state.value = DictationUiState.Failed(
                    "response_unreadable",
                    (e.message ?: "Unparseable response") + "\n\nRaw response:\n" + e.rawBody.take(600),
                )
            } catch (t: Throwable) {
                _state.value = DictationUiState.Failed("client_error", t.message ?: t::class.java.simpleName)
            }
        }
    }

    fun cancelRecording() {
        ticker?.cancel()
        ticker = null
        remoteRecorder.cancel()
        if (transcribeLease != null) {
            session.abort()
            releaseArbiter()
        }
        _state.value = DictationUiState.Idle
    }

    /** Releases this screen's claim on the shared arbiter, if it holds one. Idempotent. */
    private fun releaseArbiter() {
        transcribeLease?.let { session.arbiter.release(it) }
        transcribeLease = null
    }

    fun reset() {
        _state.value = DictationUiState.Idle
    }

    private var fileTranscribeJob: Job? = null

    fun cancelFileTranscription() {
        fileTranscribeJob?.cancel()
        fileTranscribeJob = null
        _state.value = DictationUiState.Idle
    }

    /**
     * Transcribes an audio file through the **same** shared pipeline as a live utterance (D-126).
     * The decoded samples are replayed as 16 kHz frames at full speed; units are cut on pauses by the
     * recogniser's own VAD, which is what bounds a decode window — so the file path no longer
     * pre-segments with `AudioSegmenter` (its 28 s cap duplicated the bound the recogniser already
     * owns). Cleanup runs through the same `CleanupPipeline`.
     */
    fun transcribeAudioFile(samples: FloatArray, fileName: String, audioDurationSec: Float) {
        if (_state.value is DictationUiState.Working || _state.value is DictationUiState.Recording) return
        _state.value = DictationUiState.Working(
            stage = "Preparing audio…",
            engine = Engine.LOCAL,
            progress = 0.05f,
            details = "Analyzing audio file and speech pauses",
        )
        fileTranscribeJob?.cancel()
        fileTranscribeJob = viewModelScope.launch {
            val s = session
            try {
                // A file job is a single user-started task, so it takes the process-wide arbiter for
                // its whole run and refuses the pill/server meanwhile (the accepted trade, D-126).
                when (val result = s.arbiter.acquire(SessionArbiter.Owner.TRANSCRIBE)) {
                    is SessionArbiter.Result.Refused -> {
                        _state.value = DictationUiState.Failed("busy", result.holder.busyReason())
                        return@launch
                    }
                    is SessionArbiter.Result.Granted -> transcribeLease = result.lease
                }

                _state.value = DictationUiState.Working(
                    stage = "Counting segments…",
                    engine = Engine.LOCAL,
                    details = "Scanning audio for speech segments",
                )
                val prepass = withContext(Dispatchers.Default) {
                    SileroVadConfig.countSegments(
                        samples = samples,
                        assetManager = app.assets,
                        modelType = settings.asrModel.type,
                        pauseSilenceSeconds = settings.pauseSilenceSeconds,
                        isCancelled = { !isActive },
                    )
                }
                prepass?.let { Log.i(FILE_PROGRESS_TAG, it.formatLog()) }
                val estimatedSegments = prepass?.estimatedSegments?.takeIf { it > 0 }

                val cleanupEnabled = settings.cleanupEnabled
                val cleanupMode = settings.cleanupMode
                val tracker = FileProgressTracker(
                    cleanupEnabled = cleanupEnabled,
                    cleanupMode = cleanupMode,
                    estimatedSegments = estimatedSegments,
                )
                val publishLock = Any()
                var lastPublishMs = 0L
                // Snapshot and publish under one lock: callbacks arrive from the ASR worker, the
                // cleanup worker and the main thread, and an older snapshot must never overwrite a
                // newer one.
                fun publishProgress(force: Boolean = false) {
                    synchronized(publishLock) {
                        val now = SystemClock.elapsedRealtime()
                        if (!force && now - lastPublishMs < PROGRESS_PUBLISH_INTERVAL_MS) return
                        lastPublishMs = now
                        val snap = tracker.snapshot()
                        val stageLabel = when {
                            !snap.asrFinished -> "Transcribing audio…"
                            snap.cleanupEnabled -> "Cleaning up transcript…"
                            else -> "Finalising transcript…"
                        }
                        _state.value = DictationUiState.Working(
                            stage = stageLabel,
                            engine = Engine.LOCAL,
                            progress = snap.asrProgress,
                            fileProgress = snap,
                        )
                    }
                }

                DictationSessionHolder.setListener(
                    SessionArbiter.Owner.TRANSCRIBE,
                    DictationListener(
                        onUnitCut = {
                            tracker.onUnitCut()
                            publishProgress()
                        },
                        onAsrFinished = {
                            tracker.onAsrFinished()
                            Log.i(FILE_PROGRESS_TAG, tracker.asrCompletionLog())
                            publishProgress(force = true)
                        },
                        onUnitCommitted = {
                            tracker.onUnitCommitted()
                            publishProgress()
                        },
                        onCleanupPass = { pass ->
                            tracker.onCleanupPass(pass)
                        },
                        onCleanupChunk = { chunks ->
                            tracker.onCleanupChunk(chunks)
                        },
                        onCleanupTokens = { tokens ->
                            tracker.onCleanupTokens(tokens)
                            publishProgress()
                        },
                    ),
                )

                val startedAt = SystemClock.elapsedRealtime()
                s.begin(fresh = true, cleanupEnabled = cleanupEnabled)
                s.beginSession()

                val availability = s.open(settings.language)
                if (availability !is LocalAsrEngine.Availability.Loaded) {
                    val reason = (availability as? LocalAsrEngine.Availability.Unavailable)?.reason
                        ?: "model not installed"
                    releaseArbiter()
                    _state.value = DictationUiState.Failed("local_engine", reason)
                    return@launch
                }

                // Replay the whole file as 100 ms frames. The suspending feed waits for the ASR
                // worker rather than dropping: the non-blocking mic path would silently truncate a
                // file fed faster than real time.
                tracker.onReplayStarted()
                publishProgress(force = true)
                var offset = 0
                while (offset < samples.size) {
                    val end = minOf(offset + FILE_FRAME_SAMPLES, samples.size)
                    s.onFramesSuspending(samples.copyOfRange(offset, end))
                    offset = end
                    tracker.onAudioFraction(offset.toFloat() / samples.size)
                    publishProgress()
                }

                finishFileTranscription(s, fileName, audioDurationSec, startedAt, tracker, cleanupEnabled)
            } catch (_: CancellationException) {
                s.abort()
                releaseArbiter()
                _state.value = DictationUiState.Idle
            } catch (e: Exception) {
                s.abort()
                releaseArbiter()
                _state.value = DictationUiState.Failed("transcribe_error", e.message ?: "Transcription failed")
            } finally {
                DictationSessionHolder.clearListener(SessionArbiter.Owner.TRANSCRIBE)
                fileTranscribeJob = null
            }
        }
    }

    /** Drains the shared session, records the file utterance and publishes the result. */
    private suspend fun finishFileTranscription(
        s: DictationSession,
        fileName: String,
        audioDurationSec: Float,
        startedAt: Long,
        tracker: FileProgressTracker,
        cleanupEnabled: Boolean,
    ) {
        val delivered = s.finish()
        if (cleanupEnabled) {
            Log.i(FILE_PROGRESS_TAG, tracker.cleanupCompletionLog())
        }
        val rawText = s.rawText
        val asrMs = s.totalActiveAsrMs
        val llmMs = s.totalActiveLlmMs
        val cleanupEngaged = s.isCleanupEngaged
        releaseArbiter()
        s.onCaptureFinished()

        val wallClockMs = SystemClock.elapsedRealtime() - startedAt
        val text = delivered.ifBlank { rawText }

        if (text.isBlank() && rawText.isBlank()) {
            _state.value = DictationUiState.Done(
                outcome = DictationOutcome(
                    text = "(no speech detected in file)",
                    engine = Engine.LOCAL,
                    note = "Audio file decoded ($audioDurationSec s) but no speech recognized",
                    audioSeconds = audioDurationSec.toDouble(),
                    elapsedMs = wallClockMs,
                    timings = PipelineTimings(asrActiveMs = asrMs, wallClockMs = wallClockMs),
                ),
                roundTripMs = null,
                rawText = "",
                diff = null,
            )
            return
        }

        val diff = if (cleanupEngaged) {
            WordDiffCalculator.calculate(rawText = rawText, cleanedText = text)
        } else {
            WordDiffCalculator.verbatim(rawText)
        }
        val llmModelLabel = if (cleanupEngaged) settings.litertModel.label else null
        val timings = PipelineTimings(
            asrActiveMs = asrMs,
            llmActiveMs = llmMs,
            wallClockMs = wallClockMs,
        )

        FinalizedUtteranceRecorder.record(
            historyStore = dictationHistoryStore,
            usageStatsStore = usageStatsStore,
            historyEnabled = settings.historyEnabled,
            capacity = settings.historyCapacity,
            utterance = FinalizedUtterance(
                rawText = rawText,
                cleanedText = text,
                durationSeconds = audioDurationSec.toDouble(),
                engine = Engine.LOCAL.label,
                asrModel = settings.asrModel.label,
                llmModel = llmModelLabel,
                cleanedByLlm = cleanupEngaged,
                insertedSuccessfully = false,
                asrMs = timings.asrActiveMs,
                llmMs = timings.llmActiveMs,
                wallClockMs = wallClockMs,
            ),
        )
        refreshUsageStats()
        refreshHistory()

        _state.value = DictationUiState.Done(
            outcome = DictationOutcome(
                text = text,
                engine = Engine.LOCAL,
                note = "File: $fileName (${String.format(Locale.US, "%.1f", audioDurationSec)}s) · ${timings.formatSummary()}",
                audioSeconds = audioDurationSec.toDouble(),
                elapsedMs = wallClockMs,
                timings = timings,
            ),
            roundTripMs = null,
            rawText = rawText,
            diff = diff,
        )
    }

    private fun client() = TranscribeClient(_serverUrl.value)

    fun onAppBackgrounded() {
        ticker?.cancel()
        // The shared session's engines and residency are process-wide (D-106): this screen only
        // abandons its own capture, it does not unload models the pill or a desktop may still want.
        // Only a live mic recording is abandoned. A file job or a capture that is already finishing
        // keeps its lease through screen-off: releasing it would drop its progress events (the
        // router delivers only to the holder) and let the pill or server start on the same pipeline
        // mid-run (D-126). Every such job releases the lease itself when it ends.
        if (transcribeLease != null && session.isRecording) {
            session.abort()
            releaseArbiter()
        }
        if (_state.value is DictationUiState.Recording) {
            _state.value = DictationUiState.Idle
        }
    }

    /**
     * Deliberately the last declaration in the class.
     *
     * These three launch coroutines that write to `StateFlow` fields declared further down the
     * class body, and `launch(Dispatchers.IO)` can run on a worker thread *while the constructor is
     * still initialising fields on the main thread*. That is a null-pointer crash rather than a
     * theoretical race: it is what took the app out on launch when WorkManager's initialisation
     * shifted the startup timing. Running the initialiser after every property is declared removes
     * the window entirely.
     */
    init {
        refreshLitertInstalled()
        probeHardwareCompatibility()
        observeModelDownloads()
        settings.observeTheme {
            _themeMode.value = settings.themeMode
            _themeSeedColor.value = settings.themeSeedColor
            _themePaletteStyle.value = settings.themePaletteStyle
            _themeUseSystemDynamic.value = settings.themeUseSystemDynamic
            _themeDepthMode.value = settings.themeDepthMode
            _themeDarkBgTone.value = settings.themeDarkBgTone
            _themeDarkCardTone.value = settings.themeDarkCardTone
            _themeDarkBorderTone.value = settings.themeDarkBorderTone
            _themeLightBgTone.value = settings.themeLightBgTone
            _themeLightBorderTone.value = settings.themeLightBorderTone
        }
    }

    override fun onCleared() {
        settings.removeThemeModeObserver()
        ticker?.cancel()
        // The engines belong to the process-wide session now (D-106/D-126); this ViewModel only
        // abandons its own capture and its transient cleanup-bench model.
        if (transcribeLease != null) {
            if (session.isRecording) session.abort()
            releaseArbiter()
        }
        cleanupEngine?.unload()
        cleanupEngine = null
        remoteRecorder.cancel()
        super.onCleared()
    }

    companion object {
        private const val TICK_MS = 200L

        /** 100 ms of 16 kHz mono audio — the same frame size the mic capture path reads. */
        private const val FILE_FRAME_SAMPLES = 1_600

        /** Throttle file-progress UI publishes to ~2/s so per-unit/per-token callbacks never flood Compose. */
        private const val PROGRESS_PUBLISH_INTERVAL_MS = 500L

        private const val FILE_PROGRESS_TAG = "FileProgress"
    }
}
