package com.aksonocr.scan.data.model

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Resolves and imports the two model files the pipeline needs:
 *
 * ```
 * rec.onnx
 * rec_charset.json
 * ```
 *
 * The project does **not** ship the weights (agent.md: the user supplies them). They are
 * read from the app-specific external directory
 *
 * ```
 * Android/data/com.aksonocr.scan/files/aksonocr/
 * ```
 *
 * which the user can fill with any file manager / `adb push`, or imported at runtime with
 * the storage access framework picker (the app copies the picked stream into the same
 * directory, so there is only one source of truth).
 *
 * No `assets/` fallback and no network download: everything stays offline and local.
 */
class ModelRepository(private val context: Context) {

    data class ModelStatus(
        val ready: Boolean,
        val modelFile: File?,
        val charsetFile: File?,
        val directory: File,
    ) {
        val missingFiles: List<String>
            get() = buildList {
                if (modelFile?.isFile != true) add(MODEL_FILE_NAME)
                if (charsetFile?.isFile != true) add(CHARSET_FILE_NAME)
            }
    }

    sealed interface ImportResult {
        data class Success(val imported: List<String>) : ImportResult
        data class Failure(val message: String) : ImportResult
    }

    /** Directory that holds the model files; created on demand. */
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
        return ModelStatus(
            ready = model.isFile && charset.isFile,
            modelFile = model.takeIf { it.isFile },
            charsetFile = charset.takeIf { it.isFile },
            directory = directory,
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
                Log.i(TAG, "imported $displayName -> ${target.absolutePath} (${target.length()} bytes)")
            } catch (error: Throwable) {
                Log.e(TAG, "import ล้มเหลว: $displayName", error)
                return ImportResult.Failure("คัดลอกไฟล์ \"$displayName\" ไม่สำเร็จ: ${error.message}")
            }
        }
        return ImportResult.Success(imported)
    }

    fun readModelBytes(): ByteArray {
        val file = status().modelFile ?: throw IllegalStateException("ไม่พบไฟล์ $MODEL_FILE_NAME")
        return file.readBytes()
    }

    fun readCharset(): List<String> {
        val file = status().charsetFile ?: throw IllegalStateException("ไม่พบไฟล์ $CHARSET_FILE_NAME")
        return com.aksonocr.scan.data.recognition.CharsetLoader.load(file)
    }

    private fun targetNameFor(displayName: String): String? {
        val lower = displayName.lowercase(Locale.US)
        return when {
            lower.endsWith(".onnx") -> MODEL_FILE_NAME
            lower.endsWith(".json") -> CHARSET_FILE_NAME
            else -> null
        }
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    } catch (error: Throwable) {
        Log.w(TAG, "อ่านชื่อไฟล์ไม่ได้", error)
        null
    }

    companion object {
        private const val TAG = "ModelRepository"

        const val DIRECTORY_NAME = "aksonocr"
        const val MODEL_FILE_NAME = "rec.onnx"
        const val CHARSET_FILE_NAME = "rec_charset.json"

        /** The real rec.onnx is ~4.5 MB; anything this small is a broken copy. */
        private const val MIN_FILE_BYTES = 1024L
    }
}
