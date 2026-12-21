package com.nuvio.tv.core.translate

/**
 * Preserve original whitespace and prefer a sentence or paragraph boundary when
 * dividing long public descriptions into bounded translation requests.
 */
internal const val MAX_TRANSLATION_REQUEST_LENGTH = 1800
internal const val MAX_PUBLIC_METADATA_LENGTH = 24000

internal fun splitPublicMetadata(
    text: String,
    limit: Int = MAX_TRANSLATION_REQUEST_LENGTH
): List<String> {
    require(limit >= 4)
    if (text.length <= limit) return listOf(text)
    val chunks = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        val cap = minOf(text.length, start + limit)
        var end = cap
        if (cap < text.length) {
            val minimum = start + limit / 2
            val sentenceEnd = (cap downTo minimum).firstOrNull { index ->
                text[index - 1].isWhitespace() &&
                    (text[index - 1] == '\n' || text[index - 2] in ".!?؟。！？")
            }
            val wordEnd = (cap downTo minimum).firstOrNull { index ->
                text[index - 1].isWhitespace()
            }
            end = sentenceEnd ?: wordEnd ?: cap
            // A very long unbroken token must not split a Unicode surrogate pair.
            if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        }
        chunks += text.substring(start, end)
        start = end
    }
    return chunks
}
