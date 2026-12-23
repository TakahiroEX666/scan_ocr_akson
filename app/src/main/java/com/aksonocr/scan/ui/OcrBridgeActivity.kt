package com.aksonocr.scan.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.aksonocr.scan.bridge.BridgeContract
import com.aksonocr.scan.data.OcrRepository
import com.aksonocr.scan.data.OwnerStore
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.pipeline.RunRecord
import com.aksonocr.scan.util.BitmapLoader
import com.aksonocr.scan.util.BitmapUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Invisible entry point for other apps: Tasker, adb shell, or the Share sheet.
 *
 * It runs the same still-image path as the scanner (no UI, no camera) and answers with one
 * broadcast ([BridgeContract.ACTION_RESULT]). No token and no package lock — the owner asked for
 * `adb shell am start` to work too, and the app is offline-only.
 *
 * The work happens in a launched coroutine while the activity stays alive with a translucent
 * window, so background-execution limits never kill a 2-second OCR pass.
 */
class OcrBridgeActivity : ComponentActivity() {

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreation (rotation/theme) must not run the same image twice.
        if (savedInstanceState != null) {
            finish()
            return
        }
        val incoming = intent
        lifecycleScope.launch {
            val image = labelOf(incoming)
            var bitmap: android.graphics.Bitmap? = null
            val repository = OcrRepository(ModelRepository(applicationContext))
            try {
                val uri = pickUri(incoming) ?: error("no image in intent (send `path`, `uri` or ACTION_SEND)")
                bitmap = withContext(Dispatchers.IO) {
                    BitmapLoader.load(applicationContext, uri)
                } ?: error("cannot decode image: $uri")
                val result = repository.recognize(
                    bitmap = bitmap,
                    mode = ScanMode.DOCUMENT,
                    // Same settings as the gallery button in the scanner.
                    upsideDownCheck = true,
                    ownerNames = OwnerStore(applicationContext).names(),
                )
                val run = result.run
                if (run == null) {
                    broadcast(BridgeContract.failure("pipeline returned no run", image))
                } else {
                    val payload = json.encodeToString(RunRecord.serializer(), run)
                    broadcast(BridgeContract.fromRun(run, payload, image))
                    // Also on logcat: `adb shell am start` users have no receiver registered, so this
                    // is the only way they see the answer without installing Tasker.
                    Log.i(TAG, "OCR_RESULT $payload")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "bridge OCR ล้มเหลว", error)
                broadcast(BridgeContract.failure(error.message ?: error.javaClass.simpleName, image))
            } finally {
                bitmap?.let { BitmapUtils.safeRecycle(it) }
                runCatching { repository.close() }
                finish()
            }
        }
    }

    /** `path` (a file), `uri` (any URI) or the `ACTION_SEND` stream, in that order. */
    private fun pickUri(intent: Intent?): Uri? {
        if (intent == null) return null
        intent.getStringExtra(BridgeContract.EXTRA_PATH)?.takeIf { it.isNotBlank() }?.let { path ->
            return Uri.fromFile(File(path))
        }
        intent.getStringExtra(BridgeContract.EXTRA_URI)?.takeIf { it.isNotBlank() }?.let { text ->
            return Uri.parse(text)
        }
        @Suppress("DEPRECATION")
        val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (stream != null) return stream
        // Some callers put the URI in the data field (`am start -d content://…`).
        return intent.data
    }

    private fun labelOf(intent: Intent?): String? =
        intent?.getStringExtra(BridgeContract.EXTRA_PATH)
            ?: intent?.getStringExtra(BridgeContract.EXTRA_URI)
            ?: intent?.dataString
            ?: "stream"

    private fun broadcast(result: BridgeContract.Result) {
        // Deliberately no setPackage: any app that registered for the action may listen.
        sendBroadcast(BridgeContract.resultIntent(result))
    }

    private companion object {
        const val TAG = "OcrBridge"
    }
}
