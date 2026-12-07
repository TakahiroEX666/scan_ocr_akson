// Root build file. Plugin versions are pinned here so the CI build is reproducible.
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    // Needed for the pipeline artifacts (PageArtifact / RunRecord / lab results) that the
    // debug "OCR Lab" screen writes and reads as JSON.
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
}
