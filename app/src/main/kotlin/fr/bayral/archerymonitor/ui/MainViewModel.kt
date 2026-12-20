package fr.bayral.archerymonitor.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import fr.bayral.archerymonitor.core.interfaces.*
import fr.bayral.archerymonitor.core.renderer.VideoExporter
import fr.bayral.archerymonitor.core.utils.MatrixUtils
import fr.bayral.archerymonitor.core.utils.OrientationMonitor
import fr.bayral.archerymonitor.core.utils.PostureModuleFactory
import fr.bayral.archerymonitor.core.utils.SettingsManager
import fr.bayral.archerymonitor.feature_camera.H264Decoder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import javax.inject.Inject

/**
 * Data class for Badge definitions.
 */
data class Badge(val id: String, val labelResId: Int, val minScore: Float, val durationSeconds: Long)

@HiltViewModel
class MainViewModel @Inject constructor(
    private val cameraProvider: ICameraProvider,
    private val poseAnalyzer: IPoseAnalyzer,
    private val syncEngine: ISyncEngine,
    private val bufferManager: IBufferManager,
    private val settingsManager: SettingsManager,
    private val decoder: H264Decoder,
    private val moduleFactory: PostureModuleFactory,
    orientationMonitor: OrientationMonitor,
    private val videoExporter: VideoExporter
) : ViewModel() {

    fun getAvailableModules(): List<IPostureModule> = moduleFactory.getCompatibleModules(_uiState.value.archerySettings)

    fun onStartCapture(lifecycleOwner: androidx.lifecycle.LifecycleOwner, surfaceProvider: androidx.camera.core.Preview.SurfaceProvider) {
        if (_uiState.value.appState == AppState.RECORDING) {
            _uiState.value = _uiState.value.copy(
                appState = AppState.BUFFERING,
                currentPose = null,
                analysisResult = null
            )
            cameraProvider.prepareRecording()
            cameraProvider.setRecording(true)
        }

        cameraProvider.startCapture(
            lifecycleOwner = lifecycleOwner,
            surfaceProvider = surfaceProvider,
            onResolutionChanged = { w, h, rot ->
                _uiState.value = _uiState.value.copy(
                    videoWidth = w,
                    videoHeight = h,
                    videoRotation = rot
                )
                if (_uiState.value.appState == AppState.RECORDING || _uiState.value.appState == AppState.BUFFERING) {
                    currentSurface?.let { startDelayedPlayback(it) }
                }
            },
            lowResAnalysis = { image, timestamp ->
                if (_uiState.value.isAiEnabled &&
                    (_uiState.value.appState == AppState.RECORDING || _uiState.value.appState == AppState.BUFFERING)
                ) {
                    poseAnalyzer.analyze(image, timestamp)
                }
            },
            useFrontCamera = _uiState.value.useFrontCamera
        )

        if (_uiState.value.appState == AppState.RECORDING || _uiState.value.appState == AppState.BUFFERING) {
            currentSurface?.let { startDelayedPlayback(it) }
        }
    }

    fun stopCapture() {
        cameraProvider.stopCapture()
        decoder.stop()
    }

    fun toggleRecording() {
        val newState = if (_uiState.value.appState != AppState.IDLE) {
            bufferingJob?.cancel()
            decoder.stop()
            cameraProvider.setRecording(false)
            replayPackets = emptyList()
            replayCodecConfig = null
            AppState.IDLE
        } else {
            cameraProvider.prepareRecording()
            cameraProvider.setRecording(true)
            AppState.BUFFERING
        }
        _uiState.value = _uiState.value.copy(
            appState = newState,
            isReplayPlaying = false,
            replayFrameCount = 0,
            currentPose = null,
            analysisResult = null
        )

        if (newState == AppState.BUFFERING) {
            currentSurface?.let { startDelayedPlayback(it) }
        }
    }

    fun toggleAi() {
        val newAiEnabled = !_uiState.value.isAiEnabled
        if (newAiEnabled) {
            syncEngine.clear()
        }
        _uiState.value = _uiState.value.copy(
            isAiEnabled = newAiEnabled,
            currentPose = null,
            analysisResult = null
        )
    }

    fun toggleCamera() {
        val newUseFront = !_uiState.value.useFrontCamera
        _uiState.value = _uiState.value.copy(useFrontCamera = newUseFront)
        settingsManager.useFrontCamera = newUseFront
    }

    fun toggleCalibration() {
        _uiState.value = _uiState.value.copy(isCalibrationMode = !_uiState.value.isCalibrationMode)
    }

    fun setDelay(seconds: Float) {
        _uiState.value = _uiState.value.copy(delaySeconds = seconds)
        settingsManager.recordingDelay = seconds
        if (_uiState.value.appState == AppState.RECORDING) {
            currentSurface?.let { startDelayedPlayback(it) }
        }
    }

    fun selectModule(module: IPostureModule?) {
        _uiState.value = _uiState.value.copy(selectedModule = module, analysisResult = null)
        settingsManager.selectedModuleId = module?.let { it::class.java.simpleName }
    }

    fun setLaterality(laterality: Laterality) {
        val newSettings = _uiState.value.archerySettings.copy(laterality = laterality)
        settingsManager.laterality = laterality

        val compatibleModules = moduleFactory.getCompatibleModules(newSettings)
        val currentModule = _uiState.value.selectedModule
        val newSelected = if (compatibleModules.contains(currentModule)) currentModule else compatibleModules.firstOrNull()

        _uiState.value = _uiState.value.copy(
            archerySettings = newSettings,
            selectedModule = newSelected
        )
    }

    fun setBowType(bowType: BowType) {
        val newSettings = _uiState.value.archerySettings.copy(bowType = bowType)
        settingsManager.bowType = bowType

        val compatibleModules = moduleFactory.getCompatibleModules(newSettings)
        val currentModule = _uiState.value.selectedModule
        val newSelected = if (compatibleModules.contains(currentModule)) currentModule else compatibleModules.firstOrNull()

        _uiState.value = _uiState.value.copy(
            archerySettings = newSettings,
            selectedModule = newSelected
        )
    }

    fun startDelayedPlayback(surface: android.view.Surface) {
        currentSurface = surface
        if (_uiState.value.appState == AppState.RECORDING || _uiState.value.appState == AppState.BUFFERING) {
            val isPortrait = (_uiState.value.videoRotation == 90) || (_uiState.value.videoRotation == 270)
            val decodeW = if (isPortrait) _uiState.value.videoHeight else _uiState.value.videoWidth
            val decodeH = if (isPortrait) _uiState.value.videoWidth else _uiState.value.videoHeight

            decoder.start(surface, decodeW, decodeH, _uiState.value.delaySeconds) {
                onDecoderStarted()
            }
        }
    }

    fun onDecoderStarted() {
        if (_uiState.value.appState == AppState.BUFFERING) {
            bufferingJob?.cancel()
            bufferingJob = viewModelScope.launch {
                val waitTime = (_uiState.value.delaySeconds * 1000).toLong().coerceAtLeast(500L)
                delay(waitTime)
                if (_uiState.value.appState == AppState.BUFFERING) {
                    _uiState.value = _uiState.value.copy(appState = AppState.RECORDING)
                }
            }
        }
    }

    fun enterReplayMode(): Boolean {
        if (bufferManager.getReplayPackets().isEmpty()) return false

        bufferingJob?.cancel()
        decoder.stop()
        cameraProvider.setRecording(false)
        currentSurface = null

        val packets = bufferManager.getReplayPackets()
        if (packets.isEmpty()) {
            cameraProvider.prepareRecording()
            cameraProvider.setRecording(true)
            _uiState.update { it.copy(appState = AppState.BUFFERING) }
            return false
        }

        replayPackets = packets
        replayCodecConfig = bufferManager.getCodecConfigPacket()
        _uiState.update {
            it.copy(
                appState = AppState.REPLAY,
                replayFrameCount = packets.size,
                isReplayPlaying = true,
                currentPose = null,
                analysisResult = null
            )
        }
        return true
    }

    fun startReplayPlayback(surface: android.view.Surface) {
        if (_uiState.value.appState != AppState.REPLAY || replayPackets.isEmpty()) return

        val isPortrait = (_uiState.value.videoRotation == 90) || (_uiState.value.videoRotation == 270)
        val decodeW = if (isPortrait) _uiState.value.videoHeight else _uiState.value.videoWidth
        val decodeH = if (isPortrait) _uiState.value.videoWidth else _uiState.value.videoHeight

        decoder.startReplay(
            surface = surface,
            width = decodeW,
            height = decodeH,
            packets = replayPackets,
            codecConfig = replayCodecConfig,
            initialIndex = decoder.replayIndex.value,
            startPlaying = true,
            initialSpeed = _uiState.value.replaySpeed
        )
    }

    fun exitReplayMode() {
        if (_uiState.value.isExporting) return

        decoder.stop()
        replayPackets = emptyList()
        replayCodecConfig = null
        syncEngine.clear()
        cameraProvider.prepareRecording()
        cameraProvider.setRecording(true)

        _uiState.update {
            it.copy(
                appState = AppState.BUFFERING,
                isReplayPlaying = false,
                replayFrameCount = 0,
                currentPose = null,
                analysisResult = null
            )
        }
    }

    fun toggleReplayPlayback() {
        if (_uiState.value.appState != AppState.REPLAY) return
        decoder.toggleReplayPlayback()
    }

    fun pauseReplayPlayback() {
        decoder.pauseReplayPlayback()
    }

    fun cycleReplaySpeed() {
        decoder.cycleReplaySpeed()
    }

    fun setReplayIndex(index: Int, pausePlayback: Boolean = true) {
        if (_uiState.value.appState != AppState.REPLAY) return
        decoder.seekReplayTo(index, pausePlayback)
    }

    fun exportReplay(
        outputFile: java.io.File,
        speed: Float = _uiState.value.replaySpeed,
        onComplete: (Boolean) -> Unit
    ) {
        if (_uiState.value.isExporting || replayPackets.isEmpty()) {
            onComplete(false)
            return
        }
        decoder.pauseReplayPlayback()

        val state = _uiState.value
        val isPortrait = (state.videoRotation == 90) || (state.videoRotation == 270)
        val outW = if (isPortrait) state.videoHeight else state.videoWidth
        val outH = if (isPortrait) state.videoWidth else state.videoHeight

        val matrix = if (state.isAiEnabled) {
            MatrixUtils.getTransformationMatrix(
                srcWidth = state.videoWidth,
                srcHeight = state.videoHeight,
                viewWidth = outW,
                viewHeight = outH,
                rotationDegrees = state.videoRotation,
                isMirrored = state.useFrontCamera
            )
        } else {
            null
        }

        val overlayProvider: ((Long) -> Pair<PoseResult?, AnalysisResult?>)? = if (state.isAiEnabled) {
            { ptsUs ->
                val pose = syncEngine.getSyncPose(ptsUs)
                val analysis = pose?.let { state.selectedModule?.analyze(it, state.archerySettings) }
                pose to analysis
            }
        } else {
            null
        }

        _uiState.update { it.copy(isExporting = true) }
        viewModelScope.launch {
            val success = try {
                videoExporter.exportFromPackets(
                    packets = replayPackets,
                    codecConfig = replayCodecConfig,
                    outputFile = outputFile,
                    width = outW,
                    height = outH,
                    speed = speed,
                    overlayProvider = overlayProvider,
                    transformationMatrix = matrix,
                    laterality = state.archerySettings.laterality
                )
            } finally {
                _uiState.update { it.copy(isExporting = false) }
            }
            onComplete(success)
        }
    }

    private val _uiState = MutableStateFlow(
        MainUiState(
            delaySeconds = settingsManager.recordingDelay,
            useFrontCamera = settingsManager.useFrontCamera,
            archerySettings = ArcherySettings(
                laterality = settingsManager.laterality,
                bowType = settingsManager.bowType
            )
        ).let { state ->
            val compatible = moduleFactory.getCompatibleModules(state.archerySettings)
            state.copy(
                selectedModule = compatible.find { it::class.java.simpleName == settingsManager.selectedModuleId }
                    ?: compatible.firstOrNull()
            )
        }
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val replayIndex: StateFlow<Int> = decoder.replayIndex

    private val badgeDefinitions = listOf(
        Badge("PERFECT_1S", fr.bayral.archerymonitor.resources.R.string.badge_perfect_1s, 0.95f, 1),
        Badge("SOLID_5S", fr.bayral.archerymonitor.resources.R.string.badge_solid_5s, 0.85f, 5),
        Badge("STATUE_15S", fr.bayral.archerymonitor.resources.R.string.badge_statue_15s, 0.80f, 15)
    )

    private val badgeIcons = mapOf(
        "PERFECT_1S" to "🎯",
        "SOLID_5S" to "🏅",
        "STATUE_15S" to "🗿"
    )

    private val _lastUnlockedBadge = MutableStateFlow<Pair<String, String>?>(null)
    val lastUnlockedBadge: StateFlow<Pair<String, String>?> = _lastUnlockedBadge.asStateFlow()

    fun getBadgeIcon(id: String) = badgeIcons[id] ?: "🏆"
    fun getBadgeDefinitions() = badgeDefinitions
    val unlockedBadges: Set<String> get() = settingsManager.unlockedBadges

    private val badgeProgress = mutableMapOf<String, Long>()

    init {
        orientationMonitor.start()

        orientationMonitor.tilt
            .onEach { tilt ->
                _uiState.value = _uiState.value.copy(
                    archerySettings = _uiState.value.archerySettings.copy(deviceTilt = tilt)
                )
            }
            .launchIn(viewModelScope)

        decoder.isReplayPlaying
            .onEach { playing ->
                _uiState.update { it.copy(isReplayPlaying = playing) }
            }
            .launchIn(viewModelScope)

        decoder.replaySpeed
            .onEach { speed ->
                _uiState.update { it.copy(replaySpeed = speed) }
            }
            .launchIn(viewModelScope)

        decoder.currentPlaybackTimestamp
            .onEach { pts ->
                val state = _uiState.value
                val isSyncActive = state.isAiEnabled &&
                    (state.appState == AppState.RECORDING || state.appState == AppState.REPLAY)

                if (isSyncActive) {
                    val syncedPose = syncEngine.getSyncPose(pts)
                    var analysisResult: AnalysisResult? = null

                    if (syncedPose != null) {
                        analysisResult = state.selectedModule?.analyze(
                            syncedPose,
                            state.archerySettings
                        )
                        if (state.appState == AppState.RECORDING) {
                            updateBadgeProgress(analysisResult?.score ?: 0f)
                        }
                    }

                    _uiState.value = _uiState.value.copy(
                        currentPose = syncedPose,
                        analysisResult = analysisResult
                    )
                } else if (!state.isAiEnabled && state.currentPose != null) {
                    _uiState.value = _uiState.value.copy(currentPose = null, analysisResult = null)
                }
            }
            .launchIn(viewModelScope)
    }

    private fun updateBadgeProgress(currentScore: Float) {
        val now = System.currentTimeMillis()
        badgeDefinitions.forEach { badge ->
            if (settingsManager.unlockedBadges.contains(badge.id)) return@forEach

            if (currentScore >= badge.minScore) {
                val startTime = badgeProgress[badge.id] ?: now
                badgeProgress[badge.id] = startTime

                val durationMs = now - startTime
                if (durationMs >= badge.durationSeconds * 1000) {
                    settingsManager.unlockBadge(badge.id)
                    _lastUnlockedBadge.value = badge.id to getBadgeIcon(badge.id)
                    viewModelScope.launch {
                        delay(3000)
                        _lastUnlockedBadge.value = null
                    }
                }
            } else {
                badgeProgress.remove(badge.id)
            }
        }
    }

    private var currentSurface: android.view.Surface? = null
    private var bufferingJob: Job? = null
    private var replayPackets: List<EncodedPacket> = emptyList()
    private var replayCodecConfig: EncodedPacket? = null

    override fun onCleared() {
        super.onCleared()
        stopCapture()
    }
}

data class MainUiState(
    val appState: AppState = AppState.IDLE,
    val delaySeconds: Float = 6f,
    val isAiEnabled: Boolean = true,
    val currentPose: PoseResult? = null,
    val analysisResult: AnalysisResult? = null,
    val selectedModule: IPostureModule? = null,
    val useFrontCamera: Boolean = false,
    val videoWidth: Int = 1280,
    val videoHeight: Int = 720,
    val videoRotation: Int = 0,
    val isCalibrationMode: Boolean = false,
    val archerySettings: ArcherySettings = ArcherySettings(),
    val isReplayPlaying: Boolean = false,
    val replaySpeed: Float = 1f,
    val replayFrameCount: Int = 0,
    val isExporting: Boolean = false
)
