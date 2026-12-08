package com.aksonocr.scan.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aksonocr.scan.R
import com.aksonocr.scan.data.OcrRepository
import com.aksonocr.scan.data.OwnerStore
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.domain.OcrResult
import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.domain.parser.ThaiIdCardParser
import com.aksonocr.scan.domain.parser.ThaiIdChecksum
import com.aksonocr.scan.lab.TrainingStore
import com.aksonocr.scan.util.BitmapLoader
import com.aksonocr.scan.util.BitmapUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Drives the whole OCR flow:
 *
 * * throttle + single-flight guard for realtime frames
 * * auto-capture when the ID checksum passes on consecutive frames
 * * still image / gallery processing
 * * model import through SAF
 *
 * Heavy work always runs inside [OcrRepository], which switches to `Dispatchers.Default`,
 * so this class only touches cheap UI state.
 */
class OcrViewModel(application: Application) : AndroidViewModel(application) {

    private val modelRepository = ModelRepository(application)
    private val ocrRepository = OcrRepository(modelRepository)
    private val ownerStore = OwnerStore(application)

    private val _cameraState = MutableStateFlow(CameraUiState())
    val cameraState: StateFlow<CameraUiState> = _cameraState.asStateFlow()

    private val _resultState = MutableStateFlow(ResultUiState())
    val resultState: StateFlow<ResultUiState> = _resultState.asStateFlow()

    private val _events = MutableSharedFlow<UiEvent>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    /** Single-flight guard: never run two pipeline passes at once. */
    private val processing = AtomicBoolean(false)

    /** Camera frames arrive on a single executor thread, so plain fields are enough. */
    private var lastFrameAt = 0L
    private var consecutiveValidIdFrames = 0
    private var autoCaptureArmed = true

    /** PreviewView width / height, so the detection ROI matches what the user sees. */
    @Volatile
    private var previewAspect = 0f

    /** True after [onCleared]; nothing may touch the repository or the bitmaps afterwards. */
    @Volatile
    private var released = false

    /** A still image taken while a realtime pass was running is kept here, not dropped. */
    private val pendingLock = Any()
    private var pendingStill: Bitmap? = null

    init {
        _cameraState.update { it.copy(statusText = getString(R.string.status_loading_model)) }
        refreshModelStatus()
    }

    // ---------------------------------------------------------------- model files

    fun refreshModelStatus() {
        viewModelScope.launch {
            val status = withContext(Dispatchers.IO) { modelRepository.status() }
            _cameraState.update {
                it.copy(
                    modelReady = status.ready,
                    modelDirectory = status.directory.absolutePath,
                    modelSource = status.description,
                    statusText = if (status.ready) {
                        getString(R.string.status_model_ready)
                    } else {
                        getString(R.string.status_model_missing)
                    },
                )
            }
        }
    }

    fun importModels(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { modelRepository.importFiles(uris) }
            when (result) {
                is ModelRepository.ImportResult.Success -> {
                    // Drop the old session so the next scan uses the freshly imported model.
                    withContext(Dispatchers.Default) { ocrRepository.releaseEngine() }
                    refreshModelStatus()
                    _events.tryEmit(
                        UiEvent.Message(
                            getString(R.string.import_success) + " (" + result.imported.joinToString() + ")",
                        ),
                    )
                }

                is ModelRepository.ImportResult.Failure -> _events.tryEmit(
                    UiEvent.Message(getString(R.string.import_failed) + ": " + result.message),
                )
            }
        }
    }

    // ---------------------------------------------------------------- user actions

    fun setMode(mode: ScanMode) {
        if (_cameraState.value.mode == mode) return
        consecutiveValidIdFrames = 0
        autoCaptureArmed = true
        _cameraState.update { it.copy(mode = mode, liveHint = "") }
    }

    /** Called by the camera screen whenever the preview is laid out. */
    fun setPreviewAspect(aspect: Float) {
        if (aspect in 0.05f..20f) previewAspect = aspect
    }

    /** Called when the camera fragment comes back to the foreground. */
    fun onCameraResumed() {
        consecutiveValidIdFrames = 0
        autoCaptureArmed = true
        _cameraState.update { it.copy(statusText = statusIdleOrMissing(), liveHint = "") }
    }

    fun onCaptureFailed() {
        consecutiveValidIdFrames = 0
        autoCaptureArmed = true
        _events.tryEmit(UiEvent.Message(getString(R.string.status_capture_failed)))
    }

    /** Cheap pre-check used by the analyzer before converting a frame (also applies throttle). */
    fun canAcceptFrame(): Boolean {
        if (released || !_cameraState.value.modelReady) return false
        if (processing.get()) return false
        return SystemClock.elapsedRealtime() - lastFrameAt >= FRAME_INTERVAL_MS
    }

    fun onGalleryImage(uri: Uri) {
        if (!ensureUsable()) {
            _events.tryEmit(UiEvent.Message(getString(R.string.status_model_missing)))
            return
        }
        viewModelScope.launch {
            var loaded: Bitmap? = null
            try {
                _cameraState.update { it.copy(statusText = getString(R.string.status_reading)) }
                loaded = withContext(Dispatchers.IO) { BitmapLoader.load(getApplication(), uri) }
                val bitmap = loaded
                if (bitmap == null) {
                    _events.tryEmit(UiEvent.Message(getString(R.string.status_image_failed)))
                    _cameraState.update { it.copy(statusText = statusIdleOrMissing()) }
                    return@launch
                }
                // Queues behind a running realtime pass instead of silently dropping the image.
                onStillImage(bitmap)
                loaded = null // ownership moved to onStillImage
            } catch (cancelled: CancellationException) {
                BitmapUtils.safeRecycle(loaded)
                throw cancelled
            } catch (error: Exception) {
                BitmapUtils.safeRecycle(loaded)
                Log.w(TAG, "โหลดภาพจากแกลเลอรีล้มเหลว", error)
                _events.tryEmit(UiEvent.Message(getString(R.string.status_image_failed)))
            }
        }
    }

    /** Feeds a still capture (from [com.aksonocr.scan.ui.CameraFragment]) into the pipeline. */
    fun onStillImage(bitmap: Bitmap) {
        if (!ensureUsable()) {
            BitmapUtils.safeRecycle(bitmap)
            if (!released) _events.tryEmit(UiEvent.Message(getString(R.string.status_model_missing)))
            return
        }
        if (!viewModelScope.isActive) {
            BitmapUtils.safeRecycle(bitmap)
            return
        }
        if (!processing.compareAndSet(false, true)) {
            queueStillImage(bitmap)
            return
        }
        val job = viewModelScope.launch {
            try {
                processStill(bitmap)
            } catch (cancelled: CancellationException) {
                BitmapUtils.safeRecycle(bitmap)
                throw cancelled
            } finally {
                finishStillProcessing()
            }
        }
        // The scope was cancelled between the check above and launch(): body never ran.
        if (!job.isActive) {
            BitmapUtils.safeRecycle(bitmap)
            processing.set(false)
        }
    }

    /**
     * Single-slot queue: a newer still replaces (and recycles) an older one that is still
     * waiting, which is the right behaviour for a scanner (the newest photo wins).
     */
    private fun queueStillImage(bitmap: Bitmap) {
        synchronized(pendingLock) {
            pendingStill?.let { BitmapUtils.safeRecycle(it) }
            pendingStill = bitmap
        }
        _events.tryEmit(UiEvent.Message(getString(R.string.status_reading)))
    }

    private fun finishStillProcessing() {
        processing.set(false)
        autoCaptureArmed = true
        _cameraState.update { it.copy(statusText = statusIdleOrMissing()) }
        drainPendingStill()
    }

    /** Starts the queued still, or recycles it when the ViewModel is already cleared. */
    private fun drainPendingStill() {
        val queued = synchronized(pendingLock) { pendingStill.also { pendingStill = null } } ?: return
        if (released) {
            BitmapUtils.safeRecycle(queued)
        } else {
            onStillImage(queued)
        }
    }

    // ---------------------------------------------------------------- realtime frames

    /**
     * Called from the CameraX analyzer thread. The caller hands over ownership of [bitmap].
     */
    fun onCameraFrame(bitmap: Bitmap) {
        if (!ensureUsable() || !viewModelScope.isActive) {
            BitmapUtils.safeRecycle(bitmap)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameAt < FRAME_INTERVAL_MS) {
            BitmapUtils.safeRecycle(bitmap)
            return
        }
        if (!processing.compareAndSet(false, true)) {
            BitmapUtils.safeRecycle(bitmap)
            return
        }
        lastFrameAt = now

        val job = viewModelScope.launch {
            try {
                val mode = _cameraState.value.mode
                // Realtime frames get the visible guide ROI + upscale before ML Kit; stills do not.
                val result = ocrRepository.recognize(
                    bitmap = bitmap,
                    mode = mode,
                    upsideDownCheck = false,
                    useRoi = true,
                    viewAspect = previewAspect,
                    // A live hint never pays for a QR scan or a finance parse.
                    readQr = false,
                    ownerNames = ownerStore.names(),
                )
                handleRealtimeResult(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "อ่านเฟรมกล้องล้มเหลว", error)
                _events.tryEmit(UiEvent.Message(error.message ?: getString(R.string.status_frames_none)))
            } finally {
                BitmapUtils.safeRecycle(bitmap)
                releaseFrameGuard()
            }
        }
        // The scope was cancelled between the check above and launch(): body never ran.
        if (!job.isActive) {
            BitmapUtils.safeRecycle(bitmap)
            processing.set(false)
        }
    }

    /** Frees the single-flight guard and starts a still that was queued meanwhile. */
    private fun releaseFrameGuard() {
        processing.set(false)
        drainPendingStill()
    }

    private fun handleRealtimeResult(result: OcrResult) {
        if (result.isEmpty) {
            _cameraState.update {
                it.copy(
                    liveText = "",
                    liveHint = "ตรวจไม่พบบรรทัดข้อความ — ลองขยับให้ใกล้ขึ้น/ลดแสงสะท้อน",
                    statusText = getString(R.string.status_frames_none),
                )
            }
            consecutiveValidIdFrames = 0
            return
        }

        if (result.mode == ScanMode.ID_CARD) {
            val info = ThaiIdCardParser.parse(result.text)
            val hint = buildString {
                append("พบ ").append(result.lines.size).append(" บรรทัด • ")
                when {
                    info.citizenId == null -> append("ยังไม่พบเลขบัตร")
                    info.checksumValid -> append("เลขบัตรถูกต้อง: ").append(info.citizenId)
                    else -> append("checksum ไม่ผ่าน: ").append(info.citizenId)
                }
                if (result.lowConfidence) {
                    append(" • conf ").append(String.format(Locale.US, "%.2f", result.averageConfidence))
                }
            }
            _cameraState.update {
                it.copy(
                    liveText = result.text.take(MAX_LIVE_TEXT_LENGTH),
                    liveHint = hint,
                    statusText = getString(R.string.status_scanning),
                )
            }

            if (info.citizenId != null && info.checksumValid) {
                consecutiveValidIdFrames++
                if (autoCaptureArmed && consecutiveValidIdFrames >= AUTO_CAPTURE_FRAMES) {
                    autoCaptureArmed = false
                    consecutiveValidIdFrames = 0
                    _cameraState.update {
                        it.copy(statusText = getString(R.string.status_auto_capture))
                    }
                    _events.tryEmit(UiEvent.AutoCapture)
                }
            } else {
                consecutiveValidIdFrames = 0
            }
        } else {
            _cameraState.update {
                it.copy(
                    liveText = result.text.take(MAX_LIVE_TEXT_LENGTH),
                    liveHint = "พบ ${result.lines.size} บรรทัด • conf " +
                        String.format(Locale.US, "%.2f", result.averageConfidence),
                    statusText = getString(R.string.status_scanning),
                )
            }
        }
    }

    // ---------------------------------------------------------------- still pipeline

    private suspend fun processStill(bitmap: Bitmap) {
        val mode = _cameraState.value.mode
        _cameraState.update { it.copy(statusText = getString(R.string.status_reading)) }
        try {
            // Stills get the extra 180° check: cheap enough for a single image.
            val result = ocrRepository.recognize(
                bitmap = bitmap,
                mode = mode,
                upsideDownCheck = true,
                ownerNames = ownerStore.names(),
            )
            publishResult(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "อ่านภาพนิ่งล้มเหลว", error)
            _events.tryEmit(
                UiEvent.Message(
                    getString(R.string.status_image_failed) + ": " + (error.message ?: ""),
                ),
            )
        } finally {
            BitmapUtils.safeRecycle(bitmap)
        }
    }

    private fun publishResult(result: OcrResult) {
        val info = if (result.mode == ScanMode.ID_CARD) ThaiIdCardParser.parse(result.text) else null
        _resultState.value = ResultUiState(
            mode = result.mode,
            rawText = result.text,
            citizenId = info?.citizenId,
            prefix = info?.prefix,
            fullName = info?.fullName,
            birthDate = info?.birthDate,
            birthDateIso = info?.birthDateIso,
            address = info?.address,
            checksumValid = info?.checksumValid ?: false,
            issues = info?.issues ?: emptyList(),
            averageConfidence = result.averageConfidence,
            lowConfidence = result.lowConfidence,
            durationMs = result.durationMs,
            lineCount = result.lines.size,
            run = result.run,
        )
        _events.tryEmit(UiEvent.OpenResult)
    }

    // ---------------------------------------------------------------- result edits

    fun isCitizenIdValid(raw: String): Boolean = ThaiIdChecksum.isValid(raw)

    fun markConfirmed(
        rawText: String,
        citizenId: String,
        fullName: String,
        birthDate: String,
        address: String,
    ) {
        // Every hand edit is a label. Capturing it here is what turns the app into a training
        // loop instead of a demo (`docs/LAB.md`).
        val previous = _resultState.value
        val run = previous.run
        if (run != null && rawText != previous.rawText) {
            TrainingStore.appendCorrection(
                directory = TrainingStore.labDirectory(getApplication<Application>()),
                caseId = run.inputHash.ifEmpty { "live-${run.createdAtEpochMs}" },
                field = "rawText",
                parsed = previous.rawText,
                corrected = rawText,
                engineVersion = run.versions.recognizer,
            )
        }
        _resultState.update {
            it.copy(
                rawText = rawText,
                citizenId = citizenId.ifBlank { null },
                // fullName now holds the edited "prefix + name" string, so the prefix field is cleared
                // to avoid rendering it twice.
                prefix = null,
                fullName = fullName.ifBlank { null },
                birthDate = birthDate.ifBlank { null },
                address = address.ifBlank { null },
                confirmed = true,
                lowConfidence = false,
                issues = emptyList(),
            )
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun ensureUsable(): Boolean = !released && _cameraState.value.modelReady

    private fun statusIdleOrMissing(): String = if (_cameraState.value.modelReady) {
        getString(R.string.status_idle)
    } else {
        getString(R.string.status_model_missing)
    }

    private fun getString(resId: Int, vararg args: Any): String =
        getApplication<Application>().getString(resId, *args)

    override fun onCleared() {
        super.onCleared()
        released = true
        synchronized(pendingLock) {
            pendingStill?.let { BitmapUtils.safeRecycle(it) }
            pendingStill = null
        }
        // Closing the ONNX session may wait for an in-flight run, so never do it on the main
        // thread. The detached scope outlives this ViewModel on purpose.
        val repository = ocrRepository
        CoroutineScope(Dispatchers.IO).launch { runCatching { repository.close() } }
    }

    companion object {
        private const val TAG = "OcrViewModel"

        /** ~3 fps is plenty for a scanner and keeps the device cool. */
        const val FRAME_INTERVAL_MS = 320L

        /** Consecutive frames with a valid ID before auto-capture fires. */
        const val AUTO_CAPTURE_FRAMES = 3

        private const val MAX_LIVE_TEXT_LENGTH = 600
    }
}
