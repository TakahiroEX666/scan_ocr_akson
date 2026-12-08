package com.aksonocr.scan.lab

import com.aksonocr.scan.pipeline.KnownEntity
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The lab's copy of the person's dataset (`ocrlab/entities.json`).
 *
 * The pipeline only reads entities; the app will fill them from its database once the ledger
 * exists. Until then a JSON file next to the cases is enough to prove the whole flow:
 * `OCR → resolve against the dataset → record with an explanation`.
 */
object LabEntities {

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    const val FILE_NAME = "entities.json"

    fun file(labDirectory: File): File = File(labDirectory, FILE_NAME)

    /** The entities in the file, or an empty list when there is none or it is unreadable. */
    fun load(labDirectory: File): List<KnownEntity> {
        val source = file(labDirectory)
        if (!source.isFile) return emptyList()
        return try {
            json.decodeFromString(ListSerializer, source.readText())
        } catch (error: Throwable) {
            emptyList()
        }
    }

    /** Writes a starter file when there is none, so the format is visible on the phone. */
    fun seedIfMissing(labDirectory: File): File? {
        val target = file(labDirectory)
        if (target.isFile) return target
        return try {
            labDirectory.mkdirs()
            target.writeText(json.encodeToString(ListSerializer, SEED))
            target
        } catch (error: Throwable) {
            null
        }
    }

    private val ListSerializer = kotlinx.serialization.builtins.ListSerializer(KnownEntity.serializer())

    /** A starting point that matches the slips already in the lab. */
    private val SEED: List<KnownEntity> = listOf(
        KnownEntity(
            id = "self",
            label = "ตัวเอง",
            kind = com.aksonocr.scan.pipeline.EntityKind.SELF,
            names = listOf("ฐิติรัตน์"),
            accountLast4 = listOf("2914", "1663", "7547"),
        ),
        KnownEntity(
            id = "seven_eleven",
            label = "7-Eleven",
            kind = com.aksonocr.scan.pipeline.EntityKind.MERCHANT,
            keywords = listOf("7-11", "7eleven", "เซเว่น", "counter service"),
        ),
        KnownEntity(
            id = "mpay",
            label = "MPAY",
            kind = com.aksonocr.scan.pipeline.EntityKind.BILLER,
            keywords = listOf("mpay"),
        ),
        KnownEntity(
            id = "dad",
            label = "พ่อ",
            kind = com.aksonocr.scan.pipeline.EntityKind.PERSON,
            names = listOf("สมชาย"),
        ),
    )
}
