package com.aksonocr.scan.pipeline

import kotlinx.serialization.Serializable

/** What a known entity is to the person using the app. */
@Serializable
enum class EntityKind {
    /** The person's own account (`ตัวเอง`). */
    SELF,
    PERSON,
    MERCHANT,
    BILLER,
    OTHER,
}

/**
 * One thing the person already knows about: themselves, a relative, a shop, a biller.
 *
 * This is the "dataset" the pipeline is checked against after OCR: a slip that prints an account
 * number, a merchant keyword or a name the person has used before can be labelled without asking.
 * It is supplied by the app (later: the database); the pipeline only reads it.
 */
@Serializable
data class KnownEntity(
    val id: String,
    /** The words the person wants to see: `พ่อ`, `ตัวเอง`, `7-Eleven`. */
    val label: String,
    val kind: EntityKind = EntityKind.PERSON,
    /** Names that match the payee/sender printed on a slip. */
    val names: List<String> = emptyList(),
    /** Free-text hints (`7-11`, `เซเว่น`, `mpay`) found in the payee or the memo. */
    val keywords: List<String> = emptyList(),
    /** Last four digits of this entity's account, as printed on a masked account line. */
    val accountLast4: List<String> = emptyList(),
)

/** How a [Resolution] was reached; the weakest is last. */
@Serializable
enum class MatchKind { NAME, KEYWORD, ACCOUNT }

/** A dataset hit for one record. */
@Serializable
data class Resolution(
    val entityId: String,
    val label: String,
    val kind: EntityKind,
    val matchedBy: MatchKind,
    val confidence: Float,
)

/**
 * Matches a record against the person's known entities.
 *
 * Order matters: a printed **name** is the strongest evidence, then a **keyword** (merchant/biller
 * wording), then the **account last four** (which the slip printed even when the name was lost).
 * Nothing here invents a value: a miss simply means the record keeps whatever OCR read.
 */
object EntityResolver {

    /** Names shorter than this would match by accident (`เจ`, `A`). */
    private const val MIN_NAME_LENGTH = 3

    fun resolve(record: RecordDraft, entities: List<KnownEntity>): Resolution? {
        if (entities.isEmpty()) return null

        val payee = record.payee.value
        val haystack = listOfNotNull(payee, record.memo.value).joinToString(" ")

        // 1) A printed payee matches an entity name (either direction, folded).
        nameMatch(payee, entities)?.let { return it }

        // 2) A keyword in the payee or the note (`7-11`, `เซเว่น`, `mpay`).
        keywordMatch(haystack, entities)?.let { return it }

        // 3) Money in: the sender is the interesting party, so its name is matched too.
        if (record.kind == RecordKind.INCOME) nameMatch(record.sender.value, entities)?.let { return it }

        // 4) The slip printed no name at all: the account it did print is the only evidence left,
        //    and it is only used then. `accountLast4` is the **sender's** account on most layouts,
        //    so matching it while a payee is printed would relabel a shop payment as a self move.
        if (payee.isNullOrBlank()) accountMatch(record.accountLast4.value, entities)?.let { return it }

        return null
    }

    private fun nameMatch(name: String?, entities: List<KnownEntity>): Resolution? {
        val folded = ThaiText.fold(name.orEmpty())
        if (folded.length < MIN_NAME_LENGTH) return null
        return entities.firstOrNull { entity ->
            entity.names.any { candidate ->
                val foldedCandidate = ThaiText.fold(candidate)
                foldedCandidate.length >= MIN_NAME_LENGTH &&
                    (folded == foldedCandidate || folded.contains(foldedCandidate) || foldedCandidate.contains(folded))
            }
        }?.toResolution(MatchKind.NAME, 0.9f)
    }

    private fun keywordMatch(haystack: String, entities: List<KnownEntity>): Resolution? {
        if (haystack.isBlank()) return null
        return entities.firstOrNull { entity ->
            entity.keywords.any { ThaiText.containsFolded(haystack, it) }
        }?.toResolution(MatchKind.KEYWORD, 0.8f)
    }

    private fun accountMatch(last4: String?, entities: List<KnownEntity>): Resolution? {
        if (last4.isNullOrBlank()) return null
        return entities.firstOrNull { entity -> entity.accountLast4.contains(last4) }
            ?.toResolution(MatchKind.ACCOUNT, 0.75f)
    }

    private fun KnownEntity.toResolution(matchedBy: MatchKind, confidence: Float) = Resolution(
        entityId = id,
        label = label,
        kind = kind,
        matchedBy = matchedBy,
        confidence = confidence,
    )
}
