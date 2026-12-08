package com.aksonocr.scan.data.model

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.aksonocr.scan.data.recognition.CharsetLoader
import java.io.File
import java.util.Locale

/**
 * Resolves the two model files the pipeline needs:
 *
 * ```
 * rec.onnx
 * rec_charset.json
 * ```
 *
 * Two sources, in this order:
 *
 * 1. **Imported files** in the app-specific external directory
 *    (`Android/data/com.aksonocr.scan/files/aksonocr/`), which a file manager / `adb push` can
 *    fill, or the in-app picker copies into. This lets the model be swapped without a rebuild.
 * 2. **Bundled assets** (`assets/akson_ocr/`), so a fresh install just works. The model is
 *    Apache-2.0 (see `docs/MODELS.md`), which is why it may ship inside the APK.
 *
 * No network path exists: nothing here downloads anything.
 */
class ModelRepository(private val context: Context) {

    /** Where the bytes came from; a lab result records it so two runs are comparable. */
    enum class Source { IMPORTED, BUNDLED, MISSING }

    data class ModelStatus(
        val ready: Boolean,
        val source: Source,
        val modelFile: File?,
        val charsetFile: File?,
        val directory: File,
        /** True when the optional DB detector (`det.onnx`) is installed too. */
        val detAvailable: Boolean = false,
    ) {
        val missingFiles: List<String>
            get() = if (source == Source.MISSING) listOf(MODEL_FILE_NAME, CHARSET_FILE_NAME) else emptyList()

        val description: String
            get() = when (source) {
                Source.IMPORTED -> "imported"
                Source.BUNDLED -> "bundled"
                Source.MISSING -> "missing"
            }
    }

    sealed interface ImportResult {
        data class Success(val imported: List<String>) : ImportResult
        data class Failure(val message: String) : ImportResult
    }

    /** Cached because computing it reads the bundled model once; re-computed after an import. */
    @Volatile
    private var cachedModelVersion: String? = null

    /** Directory that holds imported model files; created on demand. */
    fun modelDirectory(): File {
        val external = context.getExternalFilesDir(DIRECTORY_NAME)
        val directory = external ?: File(context.filesDir, DIRECTORY_NAME)
        if (!directory.exists()) directory.mkdirs()
        return directory
    }

    fun status(): ModelStatus {
        val directory = modelDirectory()
        val model = File(directory, MODEL_FILE_NAME)
        val charset = File(directory, CHARSET_FILE_NAME)
        val imported = model.isFile && charset.isFile
        val bundled = !imported && hasBundledAssets()
        return ModelStatus(
            ready = imported || bundled,
            source = when {
                imported -> Source.IMPORTED
                bundled -> Source.BUNDLED
                else -> Source.MISSING
            },
            modelFile = model.takeIf { imported },
            charsetFile = charset.takeIf { imported },
            directory = directory,
            detAvailable = File(directory, DET_FILE_NAME).isFile || assetExists(ASSET_DET),
        )
    }

    /** Copies every picked document into [modelDirectory], renaming by extension. */
    fun importFiles(uris: List<Uri>): ImportResult {
        if (uris.isEmpty()) return ImportResult.Failure("ไม่ได้เลือกไฟล์")
        val directory = modelDirectory()
        if (!directory.exists() && !directory.mkdirs()) {
            return ImportResult.Failure("สร้างโฟลเดอร์โมเดลไม่ได้: ${directory.absolutePath}")
        }

        val imported = ArrayList<String>()
        for (uri in uris) {
            val displayName = queryDisplayName(uri) ?: uri.lastPathSegment.orEmpty()
            val targetName = targetNameFor(displayName)
            if (targetName == null) {
                return ImportResult.Failure("ไฟล์ \"$displayName\" ไม่ใช่ .onnx หรือ .json")
            }
            val target = File(directory, targetName)
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: return ImportResult.Failure("เปิดไฟล์ \"$displayName\" ไม่ได้")
                input.use { source ->
                    target.outputStream().use { sink -> source.copyTo(sink) }
                }
                if (target.length() <= MIN_FILE_BYTES) {
                    target.delete()
                    return ImportResult.Failure("ไฟล์ \"$displayName\" ว่างหรือเสียหาย")
                }
                imported += targetName
                Log.i(
                    TAG,
                    "imported $displayName -> ${target.absolutePath} (${target.length()} bytes)",
                )
            } catch (error: Throwable) {
                Log.e(TAG, "import ล้มเหลว: $displayName", error)
                return ImportResult.Failure("คัดลอกไฟล์ \"$displayName\" ไม่สำเร็จ: ${error.message}")
            }
        }
        cachedModelVersion = null
        return ImportResult.Success(imported)
    }

    /**
     * Bytes of the optional DB detector, or null when none is installed.
     *
     * PP-OCRv6_tiny_det (`det.onnx`, Apache-2.0) is the intended model. It is an asset, imported the
     * same way as `rec.onnx`, so the APK stays small and nothing is downloaded at runtime.
     */
    fun detModelBytes(): ByteArray? {
        File(modelDirectory(), DET_FILE_NAME).takeIf { it.isFile }?.let { file ->
            return runCatching { file.readBytes() }.getOrNull()
        }
        return runCatching { context.assets.open(ASSET_DET).use { it.readBytes() } }.getOrNull()
    }

    /** `imported/1234B`, `bundled/1234B` or `none`, stored with every run. */
    fun detVersionText(): String {
        File(modelDirectory(), DET_FILE_NAME).takeIf { it.isFile }?.let { return "imported/${it.length()}B" }
        val size = bundledSizeBytes(ASSET_DET)
        return if (size > 0L) "bundled/${size}B" else "none"
    }

    fun readModelBytes(): ByteArray {
        val status = status()
        status.modelFile?.let { return it.readBytes() }
        return try {
            context.assets.open(ASSET_MODEL).use { it.readBytes() }
        } catch (error: Throwable) {
            throw IllegalStateException(
                "ไม่พบโมเดล $MODEL_FILE_NAME (ทั้งไฟล์ที่นำเข้าและใน assets)",
                error,
            )
        }
    }

    fun readCharset(): List<String> {
        val status = status()
        status.charsetFile?.let { return CharsetLoader.load(it) }
        val raw = try {
            context.assets.open(ASSET_CHARSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (error: Throwable) {
            throw IllegalStateException(
                "ไม่พบ $CHARSET_FILE_NAME (ทั้งไฟล์ที่นำเข้าและใน assets)",
                error,
            )
        }
        return CharsetLoader.parse(raw)
    }

    /**
     * Short, human readable model identity for the lab and the pipeline version string. It is
     * size based on purpose: hashing 4.5 MB on every scan would be wasteful, and a changed model
     * file always changes its size in practice.
     */
    fun modelVersionText(): String {
        cachedModelVersion?.let { return it }
        val status = status()
        val size = status.modelFile?.length() ?: bundledSizeBytes(ASSET_MODEL)
        val text = "${status.description}/${size}B"
        cachedModelVersion = text
        return text
    }

    private fun bundledSizeBytes(assetPath: String): Long = try {
        context.assets.open(assetPath).use { stream ->
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                total += read
            }
            total
        }
    } catch (error: Throwable) {
        Log.w(TAG, "อ่านขนาด $assetPath ใน assets ไม่ได้", error)
        0L
    }

    private fun hasBundledAssets(): Boolean = assetExists(ASSET_MODEL) && assetExists(ASSET_CHARSET)

    private fun assetExists(path: String): Boolean = try {
        context.assets.open(path).close()
        true
    } catch (error: Throwable) {
        false
    }

    private fun targetNameFor(displayName: String): String? {
        val lower = displayName.lowercase(Locale.US)
        return when {
            // `det.onnx` is the detector; any other .onnx is the recognizer.
            lower.endsWith(".onnx") && lower.contains("det") -> DET_FILE_NAME
            lower.endsWith(".onnx") -> MODEL_FILE_NAME
            lower.endsWith(".json") -> CHARSET_FILE_NAME
            else -> null
        }
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    } catch (error: Throwable) {
        Log.w(TAG, "อ่านชื่อไฟล์ไม่ได้: $uri", error)
        null
    }

    companion object {
        private const val TAG = "ModelRepository"

        const val MODEL_FILE_NAME = "rec.onnx"
        const val CHARSET_FILE_NAME = "rec_charset.json"

        /** Optional DB detector (PP-OCRv6_tiny_det, Apache-2.0). */
        const val DET_FILE_NAME = "det.onnx"
        private const val DIRECTORY_NAME = "aksonocr"

        /** Bundled copy, shipped in the APK (Apache-2.0). */
        private const val ASSET_MODEL = "akson_ocr/rec.onnx"
        private const val ASSET_CHARSET = "akson_ocr/rec_charset.json"
        private const val ASSET_DET = "akson_ocr/det.onnx"

        private const val MIN_FILE_BYTES = 1024L
    }
}
