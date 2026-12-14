package com.aksonocr.scan.data

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.aksonocr.scan.BuildConfig
import com.aksonocr.scan.data.detection.DetectMode
import com.aksonocr.scan.data.detection.HybridTextDetector
import com.aksonocr.scan.data.detection.MlKitTextDetector
import com.aksonocr.scan.data.detection.OnnxDbTextDetector
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.data.qr.ZxingQrReader
import com.aksonocr.scan.data.recognition.AksonRecognitionEngine
import com.aksonocr.scan.data.recognition.RecognitionEngine
import com.aksonocr.scan.domain.LineBox
import com.aksonocr.scan.domain.OcrResult
import com.aksonocr.scan.domain.RecognizedLine
import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.pipeline.AdviceRequest
import com.aksonocr.scan.pipeline.BoxArtifact
import com.aksonocr.scan.pipeline.BoxSplitter
import com.aksonocr.scan.pipeline.ConfidenceAdvisor
import com.aksonocr.scan.pipeline.ENGINE_AKSON_THAI
import com.aksonocr.scan.pipeline.ENGINE_STRIP_CONFIRMED
import com.aksonocr.scan.pipeline.ENGINE_STRIP_RECOVERY
import com.aksonocr.scan.pipeline.PartyExtractor
import com.aksonocr.scan.pipeline.TextMetrics
import com.aksonocr.scan.pipeline.EngineVersions
import com.aksonocr.scan.pipeline.FinancePipeline
import com.aksonocr.scan.pipeline.KnownEntity
import com.aksonocr.scan.pipeline.LineArtifact
import com.aksonocr.scan.pipeline.NoopAdvisor
import com.aksonocr.scan.pipeline.PIPELINE_VERSION
import com.aksonocr.scan.pipeline.PageArtifact
import com.aksonocr.scan.pipeline.RunRecord
import com.aksonocr.scan.pipeline.StageError
import com.aksonocr.scan.pipeline.ThaiText
import com.aksonocr.scan.pipeline.withAdvice
import com.aksonocr.scan.util.BitmapUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Single entry point of the OCR pipeline:
 *
 * ```text
 * upright Bitmap
 *   -> (realtime) crop the visible guide area + upscale so ML Kit sees big glyphs
 *   -> MlKitTextDetector      (bounding boxes only)
 *   -> map boxes back to the full bitmap
 *   -> reading-order sort     (top->bottom, left->right per row)
 *   -> crop with OCR padding  (25 % above / 20 % below, 15 % sideways of the box height)
 *   -> AksonRecognitionEngine (rec.onnx, Thai recognition)
 *   -> PageArtifact           (text + geometry + confidence + versions, serializable)
 *   -> ZxingQrReader          (stills only) -> SlipQr TLV/CRC
 *   -> FinancePipeline        (doc type, records, safety decision, reasons)
 *   -> OcrResult
 * ```
 *
 * Detection tuning follows the reference app that reads Thai reliably (OpenJot
 * `AksonLocalOcr.kt` + `MooJotScanner.kt`): show ML Kit glyphs at roughly the size of a
 * 1400-1600 px photo, then crop the recognizer input from the **original** pixels so no
 * detail is lost.
 */
class OcrRepository(
    private val modelRepository: ModelRepository,
    qrReader: ZxingQrReader = ZxingQrReader(),
) : Closeable {

    /**
     * ML Kit for frames, the DB detector for stills, both when the model is installed
     * (`data/detection/HybridTextDetector.kt`). Built lazily because the ONNX session reads and
     * parses `det.onnx` on first use.
     */
    private val detectorDelegate = lazy { HybridTextDetector(onnx = createOnnxDetector()) }
    private val detector: HybridTextDetector by detectorDelegate

    private val qrReader = qrReader

    private fun createOnnxDetector(): OnnxDbTextDetector? {
        val bytes = modelRepository.detModelBytes() ?: return null
        return runCatching { OnnxDbTextDetector(bytes) }
            .onFailure { Log.w(TAG, "โหลด det.onnx ไม่สำเร็จ — ใช้ ML Kit แทน", it) }
            .getOrNull()
    }

    @Volatile
    private var engine: AksonRecognitionEngine? = null
    private val engineLock = Any()

    /** Cached `info` of the live engine, so a result can record which model produced it. */
    @Volatile
    private var engineInfo: String = ""

    /**
     * A bitmap handed to ML Kit when the coroutine was cancelled mid-detection. `await()` does
     * not cancel the underlying task, so the pixels must survive until the next pass.
     */
    private val deferredLock = Any()
    private var deferredRecycle: Bitmap? = null

    private val activeDetections = AtomicInteger(0)

    @Volatile
    private var closeRequested = false

    val isModelReady: Boolean get() = modelRepository.status().ready

    fun modelDirectoryPath(): String = modelRepository.modelDirectory().absolutePath

    /** Human readable source of the model files ("bundled" / "imported"), for the UI. */
    fun modelSourceText(): String = modelRepository.status().description

    /**
     * Runs detection + recognition on an **upright** bitmap.
     *
     * @param upsideDownCheck also retry detection/recognition on the 180 degree rotated image
     *   (stills only).
     * @param useRoi crop the visible guide area before detection. Use it for realtime
     *   frames, where the page occupies only part of the frame and its glyphs are small.
     * @param viewAspect width / height of the preview view; used to work out which part of the
     *   analysis frame the user actually sees (PreviewView uses centre-crop).
     * @param readQr read the slip QR and run the finance pipeline. Realtime frames turn it off:
     *   three frames a second must not pay for a QR scan and a parse they will throw away.
     */
    suspend fun recognize(
        bitmap: Bitmap,
        mode: ScanMode,
        upsideDownCheck: Boolean = false,
        useRoi: Boolean = false,
        viewAspect: Float = 0f,
        readQr: Boolean = true,
        /** Date to fall back on when the slip's own date cannot be read (the file's date). */
        fallbackDateIso: String? = null,
        /** The person's own names, for self-transfer detection (see `OwnerStore`). */
        ownerNames: List<String> = emptyList(),
        /** Known entities, used to label a record (`พ่อ`, `7-Eleven`). */
        entities: List<KnownEntity> = emptyList(),
        /** Optional second opinion before a record is auto-imported (`pipeline/Advice.kt`). */
        advisor: ConfidenceAdvisor = NoopAdvisor,
        /** Detector for stills. ML Kit is disabled for now while the DB detector is being fixed. */
        detectMode: DetectMode = DetectMode.ONNX,
    ): OcrResult = withContext(Dispatchers.Default + CoroutineName("ocr-pipeline")) {
        releaseDeferredRecycle()

        val startedAt = SystemClock.elapsedRealtime()
        val errors = ArrayList<StageError>()

        // A still is one shot, so it may read far more lines than a live frame: a bank-app
        // screenshot can easily hold 40+ rows, and the old 32 line cap silently dropped them.
        val maxLines = if (useRoi) MAX_REALTIME_LINES else MAX_STILL_LINES

        // A full-frame retry doubles detector cost, so it is only done where it pays off:
        // still images (processed once) and ID cards (small, dense text).
        val allowFullFrameRetry = !useRoi || mode == ScanMode.ID_CARD

        // ML Kit is disabled for now: frames go through the same detector as stills, so the lab
        // measures the DB detector only (the camera preview is slower until it is fixed).
        val effectiveDetectMode = detectMode

        val detectionStarted = SystemClock.elapsedRealtime()
        var detection = runDetection(
            source = bitmap,
            mode = mode,
            useRoi = useRoi,
            targetWidth = REALTIME_DETECTION_TARGET_WIDTH,
            maxLines = maxLines,
            viewAspect = viewAspect,
            detectMode = effectiveDetectMode,
        )
        var boxes = detection.boxes
        detection.failure?.let { errors += StageError("detect", it) }

        if (boxes.isEmpty() && allowFullFrameRetry) {
            detection = runDetection(
                source = bitmap,
                mode = mode,
                useRoi = false,
                targetWidth = FALLBACK_DETECTION_TARGET_WIDTH,
                maxLines = maxLines,
                viewAspect = viewAspect,
                detectMode = effectiveDetectMode,
            )
            boxes = detection.boxes
            detection.failure?.let { errors += StageError("detect-retry", it) }
        }

        // Upside-down photos: the Latin detector usually returns nothing for a rotated page,
        // so retry once on the rotated image and flip the boxes back.
        var readUpsideDown = false
        if (boxes.isEmpty() && upsideDownCheck) {
            val rotated = BitmapUtils.rotate(bitmap, 180)
            if (rotated !== bitmap) {
                var detectionCompleted = false
                try {
                    val run = runDetection(
                        source = rotated,
                        mode = mode,
                        useRoi = useRoi,
                        targetWidth = REALTIME_DETECTION_TARGET_WIDTH,
                        maxLines = maxLines,
                        viewAspect = viewAspect,
                        detectMode = effectiveDetectMode,
                    )
                    detectionCompleted = true
                    if (run.boxes.isNotEmpty()) {
                        boxes = run.boxes.map { flip180(it, bitmap.width, bitmap.height) }
                        readUpsideDown = true
                    }
                    run.failure?.let { errors += StageError("detect-180", it) }
                } finally {
                    if (detectionCompleted) {
                        rotated.recycle()
                    } else {
                        // ML Kit may still be reading it; free it on the next pass instead.
                        deferRecycle(rotated)
                    }
                }
            }
        }

        val detectMs = SystemClock.elapsedRealtime() - detectionStarted
        // The DB detector's own statistics, exported with the page: a wrong map and wrong thresholds
        // look identical in the text, and only one of them is fixed by tuning.
        if (detection.diagnostics.isNotBlank()) {
            errors += StageError("det-map", detection.diagnostics)
        }
        Log.d(
            TAG,
            "detect ${bitmap.width}x${bitmap.height} roi=$useRoi boxes=${boxes.size} flipped=$readUpsideDown",
        )

        val recognizeStarted = SystemClock.elapsedRealtime()
        val ordered = LineAggregator.sortReadingOrder(boxes)
        // ML Kit sometimes returns one box for a name and the bank line under it; the recognizer
        // then reads only the sharper line and the party name is lost. Tall boxes are split back
        // into the lines they contain (`pipeline/BoxSplitter.kt`).
        val medianHeight = BoxSplitter.medianHeight(ordered)
        val linesToRead = ordered.flatMap { box -> BoxSplitter.split(box, medianHeight) }
        val recognized = ArrayList<RecognizedLine>(linesToRead.size)
        val emptyBoxes = ArrayList<BoxArtifact>()

        var skippedBoxes = 0
        // Recognition is most of the wall time on a still, and every crop is independent: lines are
        // read two at a time (the ONNX session allows concurrent Run calls). Each batch is appended
        // in box order, so the parser sees the same reading order it always did.
        coroutineScope {
            for (batch in linesToRead.chunked(RECOGNITION_PARALLELISM)) {
                val outcomes = batch.map { box ->
                    async(Dispatchers.Default) {
                        recognizeBox(box, bitmap, upsideDownCheck || readUpsideDown)
                    }
                }.awaitAll()
                for (outcome in outcomes) {
                    when (outcome) {
                        is LineOutcome.Skipped -> skippedBoxes++
                        is LineOutcome.Empty -> emptyBoxes += outcome.box
                        is LineOutcome.Text -> recognized += outcome.line
                        is LineOutcome.Failed -> errors += StageError("recognize", outcome.message)
                    }
                }
            }
        }
        // ML Kit never boxes the payer/payee name on some slips, and the bundled ONNX detector
        // returned **0 boxes on every one of the 12 lab slips** (measured, see `docs/STATUS.md`),
        // so it cannot fix that. The fallback is a bounded strip sweep over the payer block,
        // filtered by the same name rules the parser uses. It only runs when no name was read, so
        // the common case pays nothing. A recovered name never auto-imports: the gate keeps the
        // record a draft (`PAYEE_FROM_RECOVERY`).
        val primaryLineCount = recognized.size
        if (readQr && PartyExtractor.needsRecovery(recognized.map { it.text })) {
            val extra = recoverNameLines(
                bitmap = bitmap,
                medianHeight = BoxSplitter.medianHeight(linesToRead),
                upsideDown = upsideDownCheck || readUpsideDown,
            )
            if (extra.isNotEmpty()) {
                recognized += extra
                // The parser reads parties by line order, so a recovered line must sit where it is
                // printed, not at the end of the page.
                recognized.sortWith(compareBy({ it.box.top }, { it.box.left }))
                // Visible in the lab JSON: how many lines came back and how many were read twice.
                val confirmed = extra.count { it.engineId == ENGINE_STRIP_CONFIRMED }
                errors += StageError("recover", "names=${extra.size} confirmed=$confirmed")
            }
        }
        val recoveredNames = recognized.size - primaryLineCount

        // A silent skip is how "12 boxes, 0 lines, 0 empty" happened — it must be visible.
        if (skippedBoxes > 0) {
            errors += StageError(
                "recognize",
                "ข้าม $skippedBoxes/${linesToRead.size} กล่อง (เล็กเกินหรือ crop ไม่ได้)",
            )
        }
        val recognizeMs = SystemClock.elapsedRealtime() - recognizeStarted

        // The QR is machine readable, so it is read before anything is parsed. Realtime frames
        // skip it: a live hint does not need an identity, and three QR scans a second is waste.
        val qrStarted = SystemClock.elapsedRealtime()
        val qrRaw = if (readQr) {
            runCatching { qrReader.read(bitmap) }
                .onFailure { errors += StageError("qr", it.message ?: "unknown") }
                .getOrNull()
        } else {
            null
        }
        val qrMs = SystemClock.elapsedRealtime() - qrStarted

        val text = LineAggregator.join(recognized)
        val average = LineAggregator.averageConfidence(recognized)
        val totalMs = SystemClock.elapsedRealtime() - startedAt

        val page = PageArtifact(
            lines = recognized.map { line ->
                LineArtifact(
                    text = line.text,
                    box = BoxArtifact.from(line.box),
                    confidence = line.confidence,
                    geometricConfidence = line.geometricConfidence,
                    engineId = line.engineId.ifEmpty { ENGINE_AKSON_THAI },
                    upsideDown = line.upsideDown,
                    normalized = ThaiText.normalize(line.text),
                )
            },
            imageWidth = bitmap.width,
            imageHeight = bitmap.height,
            upsideDown = readUpsideDown,
            qrRaw = qrRaw,
            detectedBoxes = linesToRead.size,
            recoveredNames = recoveredNames,
            onnxBoxes = detection.onnxBoxes,
            mlkitBoxes = detection.mlkitBoxes,
            detInputWidth = detection.inputWidth,
            detInputHeight = detection.inputHeight,
            emptyBoxes = emptyBoxes.toList(),
            timingsMs = mapOf(
                "detectMs" to detectMs,
                "recognizeMs" to recognizeMs,
                "qrMs" to qrMs,
                "totalMs" to totalMs,
            ),
            errors = errors.toList(),
            versions = EngineVersions(
                recognizer = engineVersionText(),
                detector = detectorVersionText(),
                preprocess = engineInfo.takeIf { it.isNotEmpty() } ?: "",
                pipeline = PIPELINE_VERSION,
            ),
        )

        // Parsing is pure and cheap, but only the still path pays for it.
        val analyzed = if (readQr) {
            runCatching {
                FinancePipeline.analyze(
                    page = page,
                    todayIso = todayIso(),
                    ownerNames = ownerNames,
                    createdAtEpochMs = System.currentTimeMillis(),
                    // A slip's date we could not read still needs something in the record; the
                    // pipeline marks it FILE_DATE so the gate keeps it as a draft.
                    fallbackDateIso = fallbackDateIso ?: todayIso(),
                    entities = entities,
                )
            }.onFailure { errors += StageError("finance", it.message ?: "unknown") }.getOrNull()
        } else {
            null
        }
        val run = analyzed?.let { adviseRun(it, advisor) }

        Log.d(
            TAG,
            String.format(
                Locale.US,
                "ocr %dx%d lines=%d avg=%.3f qr=%s %dms",
                bitmap.width,
                bitmap.height,
                recognized.size,
                average,
                if (qrRaw == null) "none" else "yes",
                totalMs,
            ),
        )

        OcrResult(
            mode = mode,
            text = text,
            lines = recognized,
            averageConfidence = average,
            lowConfidence = recognized.isEmpty() || average < LOW_CONFIDENCE_THRESHOLD,
            durationMs = totalMs,
            artifact = page,
            run = run,
            qrRaw = qrRaw,
        )
    }

    // ---------------------------------------------------------------- detection helpers

    /**
     * The detector's answer, in **source** coordinates.
     *
     * Deliberately separate from [com.aksonocr.scan.data.detection.DetectionResult]: this one has the
     * boxes mapped back out of the ROI crop. When a new diagnostic field is added to the detector
     * result, it must be carried here too — forgetting that is a compile error at the `PageArtifact`
     * call site, not a silent zero.
     */
    private class DetectionRun(
        val boxes: List<LineBox>,
        val failure: String?,
        val onnxBoxes: Int = 0,
        val mlkitBoxes: Int = 0,
        /** The tensor size the DB detector fed the model (0 when it did not run). */
        val inputWidth: Int = 0,
        val inputHeight: Int = 0,
        /** Probability-map statistics from the DB detector, empty when it did not run. */
        val diagnostics: String = "",
    )

    /**
     * Runs ML Kit on a (possibly cropped + upscaled) copy and returns boxes in the
     * coordinate system of [source], so the recognizer always crops original pixels.
     */
    private suspend fun runDetection(
        source: Bitmap,
        mode: ScanMode,
        useRoi: Boolean,
        targetWidth: Int,
        maxLines: Int,
        viewAspect: Float,
        detectMode: DetectMode,
    ): DetectionRun {
        // The DB detector does its own resize (long side 960). Upscaling first and then shrinking
        // resamples the image twice, and that is exactly what the reference app does not do: it
        // feeds the detector the *original* pixels. On the lab slips the double resample was the
        // difference between `from`/`to`/payee lines being found and being missed entirely, so a
        // detection pass that involves ONNX takes the source width as its target (no upscale).
        val upscaleTarget = if (detectMode == DetectMode.ONNX || detectMode == DetectMode.HYBRID) {
            0
        } else {
            targetWidth
        }
        val input = buildDetectionInput(source, mode, useRoi, upscaleTarget, viewAspect)
        var detectionFinished = false
        activeDetections.incrementAndGet()
        try {
            val result = detector.detectLineBoxes(input.bitmap, maxLines, detectMode)
            detectionFinished = true
            return DetectionRun(
                boxes = result.boxes.map { input.mapToSource(it) },
                failure = result.failure,
                onnxBoxes = result.onnxBoxes,
                mlkitBoxes = result.mlkitBoxes,
                // Passed through unchanged: the tensor size is a property of the model input, not
                // of the source-coordinate mapping.
                inputWidth = result.inputWidth,
                inputHeight = result.inputHeight,
                diagnostics = result.diagnostics,
            )
        } finally {
            val remaining = activeDetections.decrementAndGet()
            when {
                // Finished: ML Kit is done with the pixels.
                detectionFinished && input.ownsBitmap -> input.bitmap.recycle()
                // Cancelled mid-detection: the task may still be reading them.
                !detectionFinished && input.ownsBitmap -> deferRecycle(input.bitmap)
                else -> Unit
            }
            if (remaining == 0 && closeRequested) closeDetectorOnce()
        }
    }

    /**
     * Reads a few horizontal strips of the payer block and keeps only the ones that look like names.
     *
     * Why this exists: two KBank slips print the payer's name but ML Kit boxes neither, and the ONNX
     * detector contributed zero boxes on all 12 lab slips, so "detect better" was not an option that
     * worked. What *does* work is the recognizer — so the fallback asks it directly, over a bounded
     * part of the page, and keeps a line only when [PartyExtractor.cleanedName] accepts it (no bank
     * names, no captions, no amounts, no dates, no account masks).
     *
     * Cost is bounded on purpose: at most [MAX_RECOVERY_STRIPS] reads of a page-height fraction the
     * payer block occupies, and nothing at all when a name was already found.
     */
    private suspend fun recoverNameLines(
        bitmap: Bitmap,
        medianHeight: Int,
        upsideDown: Boolean,
    ): List<RecognizedLine> {
        if (bitmap.isRecycled) return emptyList()
        val engine = runCatching { engineOrCreate() }.getOrNull() ?: return emptyList()

        val lineHeight = medianHeight.coerceAtLeast(MIN_RECOVERY_LINE_HEIGHT)
        val stripHeight = (lineHeight * RECOVERY_STRIP_FACTOR)
            .toInt()
            // `coerceIn` throws when the bitmap is shorter than the minimum; clamp instead.
            .coerceAtLeast(MIN_RECOVERY_STRIP_HEIGHT)
            .coerceAtMost(bitmap.height)
        val regionBottom = (bitmap.height * RECOVERY_REGION_RATIO)
            .toInt()
            .coerceIn(stripHeight, bitmap.height)
        // Overlap is not optional: the step must be at most (strip − one line), otherwise a printed
        // line straddles two strips and is never read twice. On the first attempt the step was 63 px
        // with a 96 px strip and 40 px lines (safe maximum 56 px), so no line was ever confirmed.
        val step = (stripHeight - lineHeight).coerceAtLeast(1)
        val lastTop = (regionBottom - stripHeight).coerceAtLeast(0)
        val stripCount = (lastTop / step + 1).coerceIn(1, MAX_RECOVERY_STRIPS)

        val found = ArrayList<RecognizedLine>()
        val occurrences = ArrayList<Int>()
        for (index in 0 until stripCount) {
            val top = index * step
            val box = LineBox(0, top, bitmap.width, (top + stripHeight).coerceAtMost(bitmap.height))
            val crop = BitmapUtils.crop(bitmap, box) ?: continue
            try {
                val recognition = engine.recognize(crop, upsideDown)
                val text = recognition.text.trim()
                if (text.isEmpty()) continue
                // The same rules the parser applies: an amount line, a bank line or a caption is
                // not a party, however confident the recognizer was.
                val cleaned = PartyExtractor.cleanedName(text, -1)?.value
                // A name read at 0.63 (`วิโรอ` for `วิโรจน์`) is noise from a crop edge; keeping it
                // split the line into two half-readings and blocked the two-reading confirmation.
                val confidentName = cleaned?.takeIf { recognition.confidence >= MIN_RECOVERY_CONFIDENCE }
                // A garbled status line (`โดนเงินสำเร็จ` for `โอนเงินสำเร็จ`) is not a name, but it is
                // the only direction evidence on the slip — it is added verbatim while the name
                // rules keep it out of the payee slot. Without this the direction stays UNKNOWN and
                // a slip we can fully read stays a draft.
                val value = confidentName
                    ?: text.takeIf { PartyExtractor.looksLikeStatusLine(it) }
                    ?: continue
                // Overlapping strips read the same printed line twice. Comparing those two readings
                // is the whole point: agreement promotes the payee to ENGINE_STRIP_CONFIRMED (see
                // SafetyGate), while a single reading stays a draft.
                val existing = found.indexOfFirst { candidate -> sameReading(candidate.text, value) }
                if (existing >= 0) {
                    occurrences[existing] = occurrences[existing] + 1
                    val current = found[existing]
                    // Two crops of one line differ by the neighbour's tail (`จักรินทร์ 6` vs
                    // `จักรินทร์`), so the cleaner text wins before confidence does.
                    val better = when {
                        isCleaner(value, current.text) -> true
                        isCleaner(current.text, value) -> false
                        else -> recognition.confidence > current.confidence
                    }
                    if (better) {
                        found[existing] = current.copy(
                            text = value,
                            confidence = recognition.confidence,
                            geometricConfidence = recognition.geometricConfidence,
                        )
                    }
                    continue
                }
                found += RecognizedLine(
                    text = value,
                    confidence = recognition.confidence,
                    box = box,
                    upsideDown = recognition.upsideDown,
                    geometricConfidence = recognition.geometricConfidence,
                    engineId = ENGINE_STRIP_RECOVERY,
                )
                occurrences += 1
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A broken strip must not stop the sweep; the other strips may still find the name.
                Log.w(TAG, "กู้ชื่อจากแถบล้มเหลว box=$box", error)
            } finally {
                crop.recycle()
            }
        }
        // Prefer what two strips agreed on, then the more confident reading. The cap is applied
        // *after* the sweep: stopping early is what hid the second reading of every line before.
        val ranked = found.indices.sortedWith(
            compareByDescending<Int> { occurrences[it] }
                .thenByDescending { found[it].confidence },
        )
        return ranked
            .take(MAX_RECOVERED_NAMES)
            .map { position ->
                val line = found[position]
                if (occurrences[position] >= STRIP_CONFIRMATIONS) {
                    line.copy(engineId = ENGINE_STRIP_CONFIRMED)
                } else {
                    line
                }
            }
            .sortedWith(compareBy({ it.box.top }, { it.box.left }))
    }

    /** Letters only, so a neighbour's digits cannot stop two readings of one name from matching. */
    private fun lettersOnly(text: String): String = ThaiText.normalize(text).filter { it.isLetter() }

    /** True when two strip readings are the same printed line. */
    private fun sameReading(left: String, right: String): Boolean {
        val a = lettersOnly(left)
        val b = lettersOnly(right)
        if (a.isEmpty() || b.isEmpty()) return false
        val score = TextMetrics.similarity(a, b) ?: return false
        return score >= SAME_READING
    }

    /** Fewer non-letters means less of the neighbouring line leaked into the crop. */
    private fun isCleaner(candidate: String, current: String): Boolean =
        candidate.count { !it.isLetter() } < current.count { !it.isLetter() }

    /** One box's outcome, so the batched loop can collect results in box order. */
    private sealed interface LineOutcome {
        data class Text(val line: RecognizedLine) : LineOutcome
        data class Empty(val box: BoxArtifact) : LineOutcome
        data class Failed(val message: String) : LineOutcome
        object Skipped : LineOutcome
    }

    /** Crops one line box, recognizes it, and never throws (a broken crop is recorded, not fatal). */
    private suspend fun recognizeBox(box: LineBox, bitmap: Bitmap, upsideDown: Boolean): LineOutcome {
        if (box.height < MIN_DETECTED_LINE_HEIGHT || box.width < MIN_DETECTED_LINE_WIDTH) {
            return LineOutcome.Skipped
        }
        // 25 % above / 20 % below keeps Thai tone marks inside the crop.
        val padded = box.paddedForRecognition(bitmap.width, bitmap.height)
        val crop = BitmapUtils.crop(bitmap, padded) ?: return LineOutcome.Skipped
        try {
            // Resolved per line: if the model was re-imported mid-scan, the remaining lines simply
            // use the new engine instead of failing on a closed session.
            val recognition = engineOrCreate().recognize(crop, upsideDown)
            if (recognition.text.isBlank()) {
                // Detected but unreadable: kept so the lab can show DET vs REC at a glance.
                return LineOutcome.Empty(BoxArtifact.from(padded))
            }
            val line = RecognizedLine(
                text = recognition.text.trim(),
                confidence = recognition.confidence,
                box = padded,
                upsideDown = recognition.upsideDown,
                geometricConfidence = recognition.geometricConfidence,
            )
            if (BuildConfig.DEBUG) {
                Log.d(
                    TAG,
                    String.format(
                        Locale.US,
                        "line conf=%.3f box=%s text=%s",
                        line.confidence,
                        padded,
                        line.text,
                    ),
                )
            }
            return LineOutcome.Text(line)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // One broken crop must never kill the whole scan, but it must be recorded.
            Log.w(TAG, "อ่านบรรทัดล้มเหลว box=$padded", error)
            return LineOutcome.Failed("box=$padded: ${error.message ?: "unknown"}")
        } finally {
            crop.recycle()
        }
    }

    private fun buildDetectionInput(
        source: Bitmap,
        mode: ScanMode,
        useRoi: Boolean,
        targetWidth: Int,
        viewAspect: Float,
    ): DetectionInput {
        var offsetX = 0
        var offsetY = 0
        var region: Bitmap = source
        var ownsRegion = false

        if (useRoi) {
            val visible = visibleRegion(source, viewAspect)
            val roiWidth = (visible.width * ROI_WIDTH_RATIO).toInt().coerceIn(1, visible.width)
            val roiHeight = (if (mode == ScanMode.ID_CARD) {
                roiWidth / ID_CARD_ASPECT_RATIO
            } else {
                roiWidth * DOCUMENT_HEIGHT_RATIO
            }).toInt().coerceIn(1, visible.height)

            val left = (visible.left + (visible.width - roiWidth) / 2)
                .coerceIn(0, source.width - roiWidth)
            val top = (visible.top + (visible.height - roiHeight) / 2 -
                visible.height * ROI_VERTICAL_OFFSET_RATIO)
                .toInt()
                .coerceIn(0, source.height - roiHeight)

            val cropped = BitmapUtils.crop(
                source,
                LineBox(left, top, left + roiWidth, top + roiHeight),
            )
            if (cropped != null) {
                region = cropped
                ownsRegion = true
                offsetX = left
                offsetY = top
            }
        }

        val pixelBudgetScale = sqrt(
            MAX_DETECTION_PIXELS.toDouble() /
                (region.width.toDouble() * region.height.toDouble()).coerceAtLeast(1.0),
        ).toFloat()
        val requestedScale = if (region.width < targetWidth) {
            targetWidth.toFloat() / region.width.toFloat()
        } else {
            1f
        }
        val scale = requestedScale
            .coerceIn(1f, MAX_UPSCALE)
            .coerceAtMost(pixelBudgetScale.coerceAtLeast(1f))

        if (scale <= 1.01f) {
            return DetectionInput(region, ownsRegion, offsetX, offsetY, 1f)
        }

        val scaledWidth = (region.width * scale).toInt().coerceAtLeast(1)
        val scaledHeight = (region.height * scale).toInt().coerceAtLeast(1)
        val scaled = runCatching {
            Bitmap.createScaledBitmap(region, scaledWidth, scaledHeight, true)
        }.getOrNull() ?: return DetectionInput(region, ownsRegion, offsetX, offsetY, 1f)

        if (ownsRegion && scaled !== region) region.recycle()
        return DetectionInput(
            bitmap = scaled,
            ownsBitmap = scaled !== source,
            offsetX = offsetX,
            offsetY = offsetY,
            scale = scale,
        )
    }

    /**
     * Part of [source] that the user actually sees in the preview.
     *
     * `PreviewView` uses `fillCenter` (centre-crop), so on a portrait phone the visible bitmap
     * is narrower than the analysis frame. Using the visible rect keeps the ROI aligned with
     * the guide overlay and keeps glyphs as large as the tuning assumes.
     */
    private fun visibleRegion(source: Bitmap, viewAspect: Float): LineBox {
        val frameAspect = source.width.toFloat() / source.height.toFloat()
        val aspect = if (viewAspect in 0.05f..20f) viewAspect else frameAspect

        return if (aspect < frameAspect) {
            val height = (source.width / aspect).toInt().coerceIn(1, source.height)
            val top = (source.height - height) / 2
            LineBox(0, top, source.width, top + height)
        } else {
            val width = (source.height * aspect).toInt().coerceIn(1, source.width)
            val left = (source.width - width) / 2
            LineBox(left, 0, left + width, source.height)
        }
    }

    /** Mirrors a box that was found on the 180 degree rotated image back onto the original. */
    private fun flip180(box: LineBox, imageWidth: Int, imageHeight: Int): LineBox = LineBox(
        left = (imageWidth - box.right).coerceIn(0, imageWidth),
        top = (imageHeight - box.bottom).coerceIn(0, imageHeight),
        right = (imageWidth - box.left).coerceIn(0, imageWidth),
        bottom = (imageHeight - box.top).coerceIn(0, imageHeight),
    )

    /**
     * @param bitmap what ML Kit sees.
     * @param ownsBitmap true when [bitmap] must be recycled after detection.
     */
    private class DetectionInput(
        val bitmap: Bitmap,
        val ownsBitmap: Boolean,
        private val offsetX: Int,
        private val offsetY: Int,
        private val scale: Float,
    ) {
        fun mapToSource(box: LineBox): LineBox = LineBox(
            left = (box.left / scale).toInt() + offsetX,
            top = (box.top / scale).toInt() + offsetY,
            // Round outward so the mapped box never loses a pixel to truncation.
            right = ceil(box.right / scale).toInt() + offsetX,
            bottom = ceil(box.bottom / scale).toInt() + offsetY,
        )
    }

    // ---------------------------------------------------------------- recycle bookkeeping

    private fun deferRecycle(bitmap: Bitmap) {
        val previous = synchronized(deferredLock) {
            deferredRecycle.also { deferredRecycle = bitmap }
        }
        // The previous deferred bitmap has had a whole pass to finish; it is safe now.
        BitmapUtils.safeRecycle(previous)
    }

    private fun releaseDeferredRecycle() {
        val previous = synchronized(deferredLock) {
            deferredRecycle.also { deferredRecycle = null }
        }
        BitmapUtils.safeRecycle(previous)
    }

    // ---------------------------------------------------------------- engine lifecycle

    private fun engineOrCreate(): RecognitionEngine {
        engine?.let { return it }
        return synchronized(engineLock) {
            engine ?: createEngine().also {
                engine = it
                engineInfo = it.info
                Log.i(TAG, "engine ready: ${it.info}")
            }
        }
    }

    private fun createEngine(): AksonRecognitionEngine {
        val status = modelRepository.status()
        if (!status.ready) {
            throw IllegalStateException(
                "ไม่พบไฟล์โมเดล: ${status.missingFiles.joinToString()} ใน ${status.directory.absolutePath}",
            )
        }
        val modelBytes = modelRepository.readModelBytes()
        val charset = modelRepository.readCharset()
        return AksonRecognitionEngine(modelBytes = modelBytes, charset = charset)
    }

    /** Drops the ONNX session so a re-imported model is picked up on the next scan. */
    fun releaseEngine() {
        synchronized(engineLock) {
            engine?.close()
            engine = null
            engineInfo = ""
        }
    }

    override fun close() {
        releaseEngine()
        releaseDeferredRecycle()
        closeRequested = true
        // ML Kit's close() must not race an in-flight process(); wait for the counter.
        if (activeDetections.get() == 0) closeDetectorOnce()
    }

    @Synchronized
    private fun closeDetectorOnce() {
        if (!closeRequested) return
        // Never build the detector (and its ONNX session) just to close it.
        if (!detectorDelegate.isInitialized()) return
        runCatching { detector.close() }
            .onFailure { Log.w(TAG, "ปิด detector ไม่สำเร็จ", it) }
    }

    /**
     * Gives the optional advisor a look at a finished run.
     *
     * The advisor may only hold records back (`pipeline/Advice.kt`), so a quiet, broken or
     * over-eager advisor can never create money — the worst it can do is ask a human.
     */
    private suspend fun adviseRun(run: RunRecord, advisor: ConfidenceAdvisor): RunRecord {
        val request = AdviceRequest(
            docType = run.docType,
            lines = run.page.normalizedLines,
            records = run.records.map { it.record },
            reasons = run.reasons,
        )
        val advice = runCatching { advisor.advise(request) }.getOrNull() ?: return run
        return run.withAdvice(advice)
    }

    private fun engineVersionText(): String =
        "akson-thai/${modelRepository.modelVersionText()}"

    /** `hybrid/bundled-1234B` — which detector ran and which model bytes it used. */
    private fun detectorVersionText(): String =
        "${detector.lastMode.name.lowercase(Locale.US)}/${modelRepository.detVersionText()}"

    private fun todayIso(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    companion object {
        private const val TAG = "OcrRepository"

        /** Matches `GuideOverlayView` (86 % wide, shifted up by 6 % of the visible height). */
        const val ROI_WIDTH_RATIO = 0.86f
        const val ROI_VERTICAL_OFFSET_RATIO = 0.06f

        /** ISO/IEC 7810 ID-1 card: width / height. */
        const val ID_CARD_ASPECT_RATIO = 1.586f

        /** A4 portrait: height / width. */
        const val DOCUMENT_HEIGHT_RATIO = 1.414f

        /** Target width for the bitmap handed to ML Kit (reference app uses ~1400 px). */
        const val REALTIME_DETECTION_TARGET_WIDTH = 1600
        const val FALLBACK_DETECTION_TARGET_WIDTH = 2000
        const val MAX_UPSCALE = 2.5f

        /** Keeps a single detection pass under ~16 MB of ARGB_8888. */
        const val MAX_DETECTION_PIXELS = 4_000_000L

        const val MIN_DETECTED_LINE_HEIGHT = 6

        /** How many lines are recognized concurrently (each crop is independent). */
        private const val RECOGNITION_PARALLELISM = 2

        // ---- strip-sweep recovery (see `recoverNameLines`)

        /** Share of the page height the payer block occupies, top-down. */
        private const val RECOVERY_REGION_RATIO = 0.62f

        /** A strip is this many median line heights tall, so one line never gets cut in half. */
        private const val RECOVERY_STRIP_FACTOR = 2.4f

        private const val MIN_RECOVERY_LINE_HEIGHT = 24
        private const val MIN_RECOVERY_STRIP_HEIGHT = 40

        /** How many strips at most: the overlap rule decides the real number, this is the guard. */
        private const val MAX_RECOVERY_STRIPS = 14

        /** More than a few candidates means the sweep found junk, not a party. */
        private const val MAX_RECOVERED_NAMES = 5

        /** Two readings this close are the same printed line. */
        private const val SAME_READING = 0.90f

        /** A name read below this is a crop-edge artefact, not a second opinion. */
        private const val MIN_RECOVERY_CONFIDENCE = 0.70f

        /** How many readings of one line count as a confirmation. */
        private const val STRIP_CONFIRMATIONS = 2
        const val MIN_DETECTED_LINE_WIDTH = 10

        /** A live frame only needs the lines inside the guide. */
        const val MAX_REALTIME_LINES = 32

        /** A still may be a bank-app screenshot with 40+ transaction rows. */
        const val MAX_STILL_LINES = 200

        /** Below this mean character probability the result is flagged "needs review". */
        const val LOW_CONFIDENCE_THRESHOLD = 0.75f

        const val DETECTOR_ID = "mlkit-latin-detector/16.0.1"
    }
}
