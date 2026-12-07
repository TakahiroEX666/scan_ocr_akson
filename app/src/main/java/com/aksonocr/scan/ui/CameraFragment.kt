package com.aksonocr.scan.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.aksonocr.scan.R
import com.aksonocr.scan.databinding.FragmentCameraBinding
import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.util.BitmapLoader
import com.aksonocr.scan.util.BitmapUtils
import com.aksonocr.scan.util.ImageProxyConverter
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Camera scanner screen.
 *
 * Realtime path: CameraX `ImageAnalysis` (RGBA_8888, KEEP_ONLY_LATEST, 1280x720) -> upright
 * Bitmap -> [OcrViewModel.onCameraFrame] (throttled inside the ViewModel).
 *
 * The `ImageProxy` is closed in `finally` right after the pixels are copied into a Bitmap,
 * which is even stricter than closing it in `addOnCompleteListener`: no ML Kit task holds a
 * MediaImage reference, and no ImageReader buffer stays checked out.
 */
class CameraFragment : Fragment(R.layout.fragment_camera) {

    private var _binding: FragmentCameraBinding? = null
    private val binding get() = _binding!!

    private val viewModel: OcrViewModel by activityViewModels()

    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var torchEnabled = false
    private var cameraStarted = false

    /** True while a still capture is in flight; blocks overlapping takePicture calls. */
    @Volatile
    private var capturing = false

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                _binding?.statusText?.text = getString(R.string.status_camera_permission_denied)
            }
        }

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) viewModel.onGalleryImage(uri)
        }

    private val pickModelFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (!uris.isNullOrEmpty()) viewModel.importModels(uris)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentCameraBinding.bind(view)
        cameraExecutor = Executors.newSingleThreadExecutor()

        binding.guideOverlay.mode = viewModel.cameraState.value.mode
        binding.previewView.doOnLayout { view ->
            // fillCenter crops the analysis frame; the OCR ROI uses this aspect to match it.
            if (view.height > 0) {
                viewModel.setPreviewAspect(view.width.toFloat() / view.height.toFloat())
            }
        }
        binding.modeToggleGroup.check(
            if (viewModel.cameraState.value.mode == ScanMode.ID_CARD) {
                R.id.buttonModeIdCard
            } else {
                R.id.buttonModeDocument
            },
        )

        binding.buttonCapture.setOnClickListener { captureStill() }
        binding.buttonGallery.setOnClickListener {
            pickImage.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        }
        binding.buttonFlash.setOnClickListener { toggleTorch() }
        binding.buttonImportModel.setOnClickListener {
            // "*/*" because .onnx has no registered MIME type on most devices.
            pickModelFiles.launch(arrayOf("*/*"))
        }
        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.buttonModeIdCard) ScanMode.ID_CARD else ScanMode.DOCUMENT
            viewModel.setMode(mode)
            binding.guideOverlay.mode = mode
        }

        observeState()
        ensureCameraPermission()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onCameraResumed()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        imageCapture = null
        camera = null
        cameraStarted = false
        capturing = false
        if (::cameraExecutor.isInitialized) cameraExecutor.shutdown()
        _binding = null
    }

    // ---------------------------------------------------------------- state

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.cameraState.collect { render(it) } }
                launch { viewModel.events.collect { handleEvent(it) } }
            }
        }
    }

    private fun render(state: CameraUiState) {
        val binding = _binding ?: return
        binding.statusText.text = state.statusText
        binding.liveText.text = buildString {
            append(state.liveText.ifBlank { getString(R.string.status_frames_none) })
            if (state.liveHint.isNotBlank()) {
                append('\n')
                append(state.liveHint)
            }
        }
        binding.liveTextScroll.post { binding.liveTextScroll.fullScroll(View.FOCUS_DOWN) }

        binding.modelBanner.visibility = if (state.modelReady) View.GONE else View.VISIBLE
        binding.buttonCapture.isEnabled = state.modelReady && !capturing
        binding.guideOverlay.mode = state.mode

        val targetButton = if (state.mode == ScanMode.ID_CARD) {
            R.id.buttonModeIdCard
        } else {
            R.id.buttonModeDocument
        }
        if (binding.modeToggleGroup.checkedButtonId != targetButton) {
            binding.modeToggleGroup.check(targetButton)
        }
    }

    private fun handleEvent(event: UiEvent) {
        when (event) {
            is UiEvent.AutoCapture -> if (viewModel.cameraState.value.modelReady) captureStill()
            is UiEvent.OpenResult -> (activity as? com.aksonocr.scan.MainActivity)?.showResult()
            is UiEvent.Message -> toast(event.text)
        }
    }

    // ---------------------------------------------------------------- camera

    private fun ensureCameraPermission() {
        val granted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED

        if (granted) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        if (cameraStarted || _binding == null) return
        cameraStarted = true
        val context = requireContext().applicationContext
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                runCatching { future.get() }
                    .onSuccess { provider ->
                        if (_binding != null) bindUseCases(provider)
                    }
                    .onFailure { error ->
                        Log.e(TAG, "ขอ ProcessCameraProvider ไม่สำเร็จ", error)
                        toast(getString(R.string.status_capture_failed))
                    }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    private fun bindUseCases(provider: ProcessCameraProvider) {
        val binding = _binding ?: return

        val preview = Preview.Builder().build()
        preview.setSurfaceProvider(binding.previewView.surfaceProvider)

        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                ),
            )
            .build()

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis.setAnalyzer(cameraExecutor, OcrFrameAnalyzer())

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()

        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(
                viewLifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis,
                capture,
            )
            cameraProvider = provider
            imageCapture = capture
            torchEnabled = false
            binding.buttonFlash.text = getString(R.string.btn_flash_on)
        } catch (error: Throwable) {
            Log.e(TAG, "ผูก use case ไม่สำเร็จ", error)
            toast(getString(R.string.status_capture_failed))
        }
    }

    private fun toggleTorch() {
        val camera = camera ?: return
        if (!camera.cameraInfo.hasFlashUnit()) {
            toast(getString(R.string.btn_flash_on))
            return
        }
        torchEnabled = !torchEnabled
        camera.cameraControl.enableTorch(torchEnabled)
        _binding?.buttonFlash?.text = getString(
            if (torchEnabled) R.string.btn_flash_off else R.string.btn_flash_on,
        )
    }

    private fun captureStill() {
        val capture = imageCapture ?: run {
            toast(getString(R.string.status_capture_failed))
            return
        }
        if (capturing) return
        capturing = true
        _binding?.buttonCapture?.isEnabled = false

        try {
            capture.takePicture(
                cameraExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            var bitmap = ImageProxyConverter.toBitmap(image)
                            if (bitmap == null) {
                                viewModel.onCaptureFailed()
                                return
                            }
                            val rotated = BitmapUtils.rotate(bitmap, image.imageInfo.rotationDegrees)
                            if (rotated !== bitmap) {
                                bitmap.recycle()
                                bitmap = rotated
                            }
                            val scaled = BitmapUtils.scaleDown(bitmap, BitmapLoader.DEFAULT_MAX_DIMENSION)
                            if (scaled !== bitmap) bitmap.recycle()
                            viewModel.onStillImage(scaled)
                        } finally {
                            image.close()
                            enableCaptureButton()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Log.e(TAG, "takePicture ล้มเหลว", exception)
                        viewModel.onCaptureFailed()
                        enableCaptureButton()
                    }
                },
            )
        } catch (error: Throwable) {
            // takePicture can throw synchronously (use case unbound); never leave the flag set.
            Log.e(TAG, "เริ่มการถ่ายภาพล้มเหลว", error)
            enableCaptureButton()
            viewModel.onCaptureFailed()
        }
    }

    private fun enableCaptureButton() {
        capturing = false
        val binding = _binding ?: return
        binding.buttonCapture.post {
            binding.buttonCapture.isEnabled = viewModel.cameraState.value.modelReady
        }
    }

    // ---------------------------------------------------------------- analyzer

    private inner class OcrFrameAnalyzer : ImageAnalysis.Analyzer {

        private var frameCounter = 0

        override fun analyze(image: ImageProxy) {
            try {
                // Log the real stream size/rotation: OCR tuning depends on it and CameraX is
                // free to pick a different size than the one requested.
                if (frameCounter++ % FRAME_LOG_INTERVAL == 0) {
                    Log.d(
                        TAG,
                        "analysis ${image.width}x${image.height} rot=${image.imageInfo.rotationDegrees} format=${image.format}",
                    )
                }

                // Cheap guards first: skip conversion entirely for a dropped frame.
                if (!viewModel.canAcceptFrame()) return

                val bitmap = ImageProxyConverter.toBitmap(image) ?: return
                val upright = BitmapUtils.rotate(bitmap, image.imageInfo.rotationDegrees)
                if (upright !== bitmap) bitmap.recycle()
                viewModel.onCameraFrame(upright)
            } catch (error: Throwable) {
                Log.w(TAG, "analyze frame ล้มเหลว", error)
            } finally {
                // Always release the ImageReader buffer, on every code path.
                image.close()
            }
        }
    }

    private fun toast(text: String) {
        if (!isAdded) return
        Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        private const val TAG = "CameraFragment"

        /**
         * Upper bound for the analysis stream; CameraX picks the closest supported size at or
         * below it, so 720p-only devices still work.
         *
         * 720p was too small for Thai text in testing: a full page gave ~14 px high lines and
         * ML Kit's Latin detector returned no boxes at all. 4:3 ~1.9 MP gives ~23 px lines and
         * the recognition threshold drops noticeably. Frames are still throttled to ~3 fps.
         */
        const val ANALYSIS_WIDTH = 1600
        const val ANALYSIS_HEIGHT = 1200

        private const val FRAME_LOG_INTERVAL = 30
    }
}
