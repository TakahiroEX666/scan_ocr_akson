package com.aksonocr.scan.data.detection

/**
 * Which detector runs for an image, per scenario.
 *
 * The app has three very different budgets (see `docs/DETECTION.md`):
 * * live camera frames — must stay at a few frames per second, so ML Kit only;
 * * a still slip or receipt — accuracy first, so the ONNX detector (polygon + score) leads;
 * * a first-run batch of hundreds of slips — a fast pass first, then a refine pass for the drafts.
 */
enum class DetectMode {
    /** ML Kit Latin boxes only. Fast, no model asset, no per-box score. */
    ML_KIT,

    /** The bundled ONNX DB detector only. Slower, polygon-quality boxes, per-box score. */
    ONNX,

    /** ONNX first, then ML Kit for whatever it did not find. Highest recall, highest cost. */
    HYBRID,
}
