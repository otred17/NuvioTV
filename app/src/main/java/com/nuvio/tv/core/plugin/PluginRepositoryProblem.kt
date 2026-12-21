package com.nuvio.tv.core.plugin

/** Structured errors keep user-visible messages localizable without uploading diagnostic data. */
internal class PluginRepositoryProblem(
    val kind: Kind,
    val downloaded: Int = 0,
    val expected: Int = 0,
    val failedLists: Int = 0,
    val invalidEntries: Int = 0
) : Exception(kind.name) {
    enum class Kind { SHORT_CODE, UNRECOGNIZED, DOWNLOADS, PARTIAL }
}
