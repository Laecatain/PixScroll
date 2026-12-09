package com.example.reader.data.classification

import java.text.Normalizer
import java.util.Locale

internal const val MAX_OPEN_TAGS = 8
internal const val MAX_OPEN_LABEL_DECISIONS = 128
internal const val MAX_RAW_OPEN_LABEL_LENGTH = 256
internal const val MAX_OPEN_TAG_SUPPORT = 256

internal data class OpenTag(val name: String, val supportFrames: Int)
internal data class OpenLabelDecision(val candidate: String, val acceptedName: String?)

/** Use the same bounded plain-text vocabulary for report suggestions and user-entered names. */
internal fun normalizeOpenLabel(raw: String): String? {
    if (raw.length > MAX_RAW_OPEN_LABEL_LENGTH || raw.any {
        it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
    }) return null

    val compatible = Normalizer.normalize(raw, Normalizer.Form.NFKC)
    val cleaned = StringBuilder()
    var offset = 0
    var spaces = 0
    var spacePending = false
    var hasLetter = false
    while (offset < compatible.length) {
        val cp = compatible.codePointAt(offset)
        offset += Character.charCount(cp)
        val type = Character.getType(cp)
        if (type == Character.SPACE_SEPARATOR.toInt()) {
            spacePending = cleaned.isNotEmpty()
            continue
        }
        val letter = Character.isLetter(cp)
        val number = type == Character.DECIMAL_DIGIT_NUMBER.toInt() || type == Character.LETTER_NUMBER.toInt() ||
            type == Character.OTHER_NUMBER.toInt()
        val mark = type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt()
        if (!(letter || number || mark || cp == '-'.code) || cleaned.isEmpty() && !(letter || number)) return null
        if (spacePending) {
            if (++spaces >= 4) return null
            cleaned.append(' ')
            spacePending = false
        }
        cleaned.appendCodePoint(cp)
        if (cleaned.length > 32) return null
        hasLetter = hasLetter || letter
    }
    return cleaned.toString().takeIf { hasLetter }
}

internal fun openLabelKey(name: String): String = name.lowercase(Locale.ROOT)
